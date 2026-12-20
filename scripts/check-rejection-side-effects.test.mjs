// scripts/check-rejection-side-effects.mjs 的测试（node --test scripts/）：真仓库里没有漏核副作用的被拒写操作；反例都认得出。
import test from 'node:test';
import assert from 'node:assert/strict';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { scan, stripComments, uncheckedRejections } from './check-rejection-side-effects.mjs';

const root = join(fileURLToPath(import.meta.url), '..', '..');
const t = (name, body) => `  @Test\n  void ${name}() throws Exception {\n${body}\n  }\n`;
const names = (src) => uncheckedRejections(src).map((p) => p.test);

test('真仓库：crm-app、mt-gateway 的 Java 测试里每一处被拒的写操作都核对了副作用', () => {
  const p = scan(['crm-app/src/test', 'mt-gateway/src/test'].map((d) => join(root, d)));
  assert.deepEqual(p.map((x) => `${x.test}：${x.line}`), []);
});

test('反例：只断言状态码、错误码的被拒写操作要报；核了状态的不报；成功的不算被拒', () => {
  const src = [
    t('a', '    postJson("/api/admin/auth/totp", IP, m).andExpect(status().isUnauthorized());'),
    t('b', '    postJson("/api/admin/auth/totp", IP, m).andExpect(jsonPath("$.code").value("BAD_TOTP"));'),
    t('c', '    postJson("/api/admin/auth/totp", IP, m).andExpect(status().isUnauthorized());\n    assertThat(liveSessions(1)).isZero();'),
    t('d', '    postJson("/api/admin/auth/totp", IP, m).andExpect(status().isOk());'),
    t('e', '    mvc.perform(post("/x").content("{}"))\n        .andExpect(status().isForbidden());'),
    t('f', '    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/x")).andExpect(status().isNotFound());\n    assertThat(n()).isOne();'),
  ].join('\n');
  assert.deepEqual(names(src), ['a', 'b', 'e']);
});

test('反例：核对要在"下一次成功的写请求"之前；多处被拒只在最后一处后面核了也算（中间没有成功的写请求）', () => {
  const src = [
    t('g', '    postJson("/x", IP, m).andExpect(status().isConflict());\n    postJson("/x", IP, m2).andExpect(status().isOk());\n    assertThat(n()).isOne();'),
    t('h', '    postJson("/x", IP, m).andExpect(status().isConflict());\n    postJson("/x", IP, m2).andExpect(status().isBadRequest());\n    assertThat(n()).isOne();'),
    t('i', '    for (int i = 0; i < 5; i++) postJson("/x", IP, m).andExpect(status().isBadRequest());\n    getAs("/y", IP).andExpect(status().isOk());'),
  ].join('\n');
  assert.deepEqual(names(src), ['g', 'i']);
});

test('反例：员工、角色的写接口被拒后还要核审计；用例里的 Runnable 被 .run() 调用时算进去；只读的 invite/check 不算', () => {
  const src = [
    t('j', '    postJson("/api/admin/staff/" + id + "/disable", IP, req(), c).andExpect(status().isForbidden());\n    assertThat(stOf(id)).isEqualTo("ACTIVE");'),
    t('k', '    long n = audits();\n    postJson("/api/admin/roles/" + id, IP, req(), c).andExpect(jsonPath("$.code").value("ROLE_CHANGED"));\n    assertThat(audits()).isEqualTo(n);'),
    '  long audits() {\n    return count("SELECT COUNT(*) FROM audit_log");\n  }\n',
    t('l', '    long n = count("SELECT COUNT(*) FROM audit_log");\n    Runnable same = () -> {\n      assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(n);\n    };\n    postJson("/api/admin/staff", IP, m, c).andExpect(status().isConflict());\n    same.run();'),
    t('m', '    Runnable same = () -> {\n      assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(n);\n    };\n    postJson("/api/admin/staff", IP, m, c).andExpect(status().isConflict());'),
    t('n', '    postJson("/api/admin/auth/invite/check", IP, Map.of("token", t1)).andExpect(jsonPath("$.code").value("INVITE_INVALID"));'),
  ].join('\n');
  assert.deepEqual(names(src), ['j', 'm']);
  assert.match(uncheckedRejections(src)[0].why, /audit_log/);
});

test('反例：只写在注释里的 assertThat / audit 不算核对过；字符串里的 http:// 不当注释', () => {
  const src = [
    t('o', '    postJson("/x", IP, m).andExpect(status().isConflict()); // assertThat(n()).isOne();'),
    t('p', '    postJson("/api/admin/staff", IP, m).andExpect(status().isConflict());\n    assertThat(n()).isOne(); /* audit 以后再补 */'),
    t('q', '    postJson("/x", IP, Map.of("u", "http://a")).andExpect(status().isConflict());\n    assertThat(n()).isOne();'),
  ].join('\n');
  assert.deepEqual(names(src), ['o', 'p']);
  assert.equal(stripComments('a("http://x"); // b\n/* c */d'), 'a("http://x"); \nd');
});

// PR #12 运维安全审查 🟢1：第一版能被下面 6 种写法骗过，这一版都要报
test('绕过：骗法①：assertThat(true) 加一个名字带 audit 的变量，不算核对（字面量断言不算，审计要在断言里查 audit_log）', () => {
  const src = [
    t('r1', '    long auditsBefore = 0;\n    postJson("/api/admin/staff/1/disable", IP, req(), c).andExpect(status().isForbidden());\n    assertThat(true).isTrue();'),
    t('r2', '    long auditsBefore = n();\n    postJson("/api/admin/staff/1/disable", IP, req(), c).andExpect(status().isForbidden());\n    assertThat(stOf(1)).isEqualTo("ACTIVE");\n    assertThat(auditsBefore).isEqualTo(auditsBefore);'),
    t('r3', '    postJson("/x", IP, m).andExpect(status().isConflict());\n    assertTrue(true);\n    assertEquals(1, 1);'),
    t('ok', '    long n = count("SELECT COUNT(*) FROM audit_log");\n    postJson("/api/admin/staff/1/disable", IP, req(), c).andExpect(status().isForbidden());\n    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(n);'),
  ].join('\n');
  assert.deepEqual(names(src), ['r1', 'r2', 'r3']);
});

test('绕过：骗法②：status().is(409) 这种写法也算被拒', () => {
  const src = [t('s1', '    postJson("/x", IP, m).andExpect(status().is(409));'), t('ok', '    postJson("/x", IP, m).andExpect(status().is(200));')].join('\n');
  assert.deepEqual(names(src), ['s1']);
});

test('绕过：骗法③：URL 放在变量里——解析出是员工 / 角色接口就要核审计；解析不出也按员工 / 角色接口算', () => {
  const src = [
    t('u1', '    String url = "/api/admin/staff/" + id + "/disable";\n    postJson(url, IP, req(), c).andExpect(status().isForbidden());\n    assertThat(stOf(id)).isEqualTo("ACTIVE");'),
    t('u2', '    postJson(urlFor(id), IP, req(), c).andExpect(status().isForbidden());\n    assertThat(stOf(id)).isEqualTo("ACTIVE");'),
    t('ok', '    String url = "/api/admin/auth/totp";\n    postJson(url, IP, m).andExpect(status().isUnauthorized());\n    assertThat(liveSessions(1)).isZero();'),
  ].join('\n');
  assert.deepEqual(names(src), ['u1', 'u2']);
  assert.match(uncheckedRejections(src)[1].why, /变量/);
});

test('绕过：骗法④：用例后面一个没被调用的方法里的断言，不算进前一个用例（按方法边界切）', () => {
  const src = t('v1', '    postJson("/x", IP, m).andExpect(status().isConflict());') + '\n  private void unused() {\n    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(0);\n  }\n';
  assert.deepEqual(names(src), ['v1']);
});

test('绕过：骗法⑤：辅助方法包一层——调用的辅助方法是空的不算核对；被拒写在辅助方法里也照样查；辅助方法里真有断言的算', () => {
  const src = [
    t('w1', '    postJson("/x", IP, m).andExpect(status().isConflict());\n    sideEffectsChecked();'),
    '  void sideEffectsChecked() {\n  }\n',
    t('w2', '    denyDisable(1);\n    assertThat(stOf(1)).isEqualTo("ACTIVE");'),
    '  void denyDisable(long id) throws Exception {\n    postJson("/api/admin/staff/" + id + "/disable", IP, req(), c).andExpect(status().isForbidden());\n  }\n',
    t('ok', '    postJson("/x", IP, m).andExpect(status().isConflict());\n    nothingChanged();'),
    '  void nothingChanged() {\n    assertThat(n()).isOne();\n  }\n',
  ].join('\n');
  assert.deepEqual(names(src), ['w1', 'denyDisable']);
  // 辅助方法写在所有用例前面：第一版按 @Test 切、把第一个 @Test 前面的整段扔掉了，根本没查
  const before = '  void denyRole(long id) throws Exception {\n    postJson("/api/admin/roles/" + id + "/disable", IP, req(), c).andExpect(status().isConflict());\n  }\n'
    + t('w3', '    denyRole(1);\n    assertThat(n()).isOne();');
  assert.deepEqual(names(before), ['denyRole']);
});

test('绕过：骗法⑥：andReturn() 之后再 assertEquals(403, …getStatus()) / assertThat(…getStatus()).isEqualTo(409) 也算被拒，后面要核对', () => {
  const src = [
    t('x1', '    MvcResult r = postJson("/x", IP, m).andReturn();\n    assertEquals(403, r.getResponse().getStatus());'),
    t('x2', '    var r = mvc.perform(post("/api/admin/roles/1").content("{}")).andReturn();\n    assertThat(r.getResponse().getStatus()).isEqualTo(409);\n    assertThat(version(1)).isEqualTo(v);'),
    t('ok', '    MvcResult r = postJson("/x", IP, m).andReturn();\n    assertEquals(403, r.getResponse().getStatus());\n    assertThat(n()).isOne();'),
    t('ok2', '    MvcResult r = postJson("/x", IP, m).andReturn();\n    assertEquals(200, r.getResponse().getStatus());'),
  ].join('\n');
  assert.deepEqual(names(src), ['x1', 'x2']);
});

test('方法边界：字符串、文本块里的大括号和 // 不影响切分', () => {
  const src = t('y1', '    String j = """\n      {"a": "}"}\n      """;\n    postJson("/x", IP, "{//}").andExpect(status().isConflict());') + t('y2', '    assertThat(n()).isOne();');
  assert.deepEqual(names(src), ['y1']);
});

// ---------------------------------------------------------------- PR #13 测试审查 🟡2 的 7 种绕过

test('绕过：审查 A：审计断言要 isEqualTo(被拒之前用同一条 SQL 读的值)——恒真断言、比较常数、之前没读、读的是别的 SQL、被拒之后才读，都不算；+N（越权多记一条）算', () => {
  const pre = '    long n = count("SELECT COUNT(*) FROM audit_log");\n';
  const deny = '    postJson("/api/admin/staff/1/disable", IP, req(), c).andExpect(status().isForbidden());\n';
  const src = [
    t('a1', pre + deny + '    assertThat(count("SELECT COUNT(*) FROM audit_log")).isGreaterThanOrEqualTo(0);'),
    t('a2', deny + '    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(3);'),
    t('a3', deny + '    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(n);'),
    t('a4', '    long n = count("SELECT COUNT(*) FROM staff");\n' + deny + '    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(n);'),
    t('a5', deny + pre + '    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(n);'),
    t('ok1', pre + deny + '    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(n + 1);'),
    t('ok2', '    long n = audits();\n' + deny + '    assertThat(audits()).as("没多记").isEqualTo(n);'),
    '  long audits() {\n    return count("SELECT  COUNT(*)  FROM audit_log");\n  }\n',
  ].join('\n');
  assert.deepEqual(names(src), ['a1', 'a2', 'a3', 'a4', 'a5']);
});

test('绕过：审查 B：状态码断言写在 lambda 里（andExpect(r -> …403…)）也算被拒', () => {
  const src = [
    t('b1', '    postJson("/x", IP, m).andExpect(r -> assertThat(r.getResponse().getStatus()).isEqualTo(403));'),
    t('b2', '    postJson("/x", IP, m).andExpect(r -> assertEquals(409, r.getResponse().getStatus()));\n    assertThat(n()).isOne();'),
    t('ok', '    postJson("/x", IP, Map.of("id", "403")).andExpect(status().isOk());'),
  ].join('\n');
  assert.deepEqual(names(src), ['b1']);
});

test('绕过：审查 C：assertEquals(FORBIDDEN, …getStatus()) / HttpStatus.CONFLICT.value() 这种 4xx 常量名也算被拒', () => {
  const src = [
    t('c1', '    MvcResult r = postJson("/x", IP, m).andReturn();\n    assertEquals(HttpStatus.FORBIDDEN.value(), r.getResponse().getStatus());'),
    t('c2', '    postJson("/x", IP, m).andExpect(r -> assertEquals(CONFLICT.value(), r.getResponse().getStatus()));'),
    t('ok', '    MvcResult r = postJson("/x", IP, m).andReturn();\n    assertEquals(HttpStatus.OK.value(), r.getResponse().getStatus());'),
  ].join('\n');
  assert.deepEqual(names(src), ['c1', 'c2']);
});

test('绕过：审查 D：perform(request(HttpMethod.POST, url))、perform(multipart(url)) 也算写请求；request(HttpMethod.GET, …) 不算', () => {
  const src = [
    t('d1', '    mvc.perform(request(HttpMethod.POST, "/x").content("{}")).andExpect(status().isForbidden());'),
    t('d2', '    mvc.perform(MockMvcRequestBuilders.request(org.springframework.http.HttpMethod.DELETE, "/api/admin/roles/1")).andExpect(status().isConflict());\n    assertThat(n()).isOne();'),
    t('d3', '    mvc.perform(multipart("/x").file(f)).andExpect(status().isBadRequest());'),
    t('ok', '    mvc.perform(request(HttpMethod.GET, "/x")).andExpect(status().isForbidden());'),
  ].join('\n');
  assert.deepEqual(names(src), ['d1', 'd2', 'd3']);
  assert.match(uncheckedRejections(src)[1].why, /audit_log/);
});

test('绕过：审查 F：isMethodNotAllowed()、isPayloadTooLarge()、isServiceUnavailable() 这类都算被拒；isCreated()、isNoContent() 算成功', () => {
  const src = [
    t('f1', '    postJson("/x", IP, m).andExpect(status().isMethodNotAllowed());'),
    t('f2', '    postJson("/x", IP, m).andExpect(status().isPayloadTooLarge());'),
    t('f3', '    postJson("/x", IP, m).andExpect(status().isServiceUnavailable());'),
    t('ok', '    postJson("/x", IP, m).andExpect(status().isCreated());\n    postJson("/x", IP, m).andExpect(status().isNoContent());'),
  ].join('\n');
  assert.deepEqual(names(src), ['f1', 'f2', 'f3']);
  // 一次成功的写请求（isCreated）也会结束前一处被拒的核对段
  const seg = t('g', '    postJson("/x", IP, m).andExpect(status().isConflict());\n    postJson("/x", IP, m2).andExpect(status().isCreated());\n    assertThat(n()).isOne();');
  assert.deepEqual(names(seg), ['g']);
});

test('检查不到的（写在脚本注释里，只能靠审查）：A 非审计副作用的恒真断言、E 辅助方法里永远不执行的断言——这里固定下来，以后能认出来时改这条', () => {
  const src = [
    t('A', '    postJson("/x", IP, m).andExpect(status().isConflict());\n    assertThat(n()).isGreaterThanOrEqualTo(0);'),
    t('E', '    postJson("/x", IP, m).andExpect(status().isConflict());\n    checked();'),
    '  void checked() {\n    if (false) {\n      assertThat(n()).isOne();\n    }\n  }\n',
  ].join('\n');
  assert.deepEqual(names(src), []);
});

test('绕过：PR #13 运维安全审查 🟢3①：请求对象放在变量里 perform(req)——赋值成写请求的算，赋值成 get 的不算，找不到赋值的按写请求算', () => {
  const src = [
    t('pv1', '    var req = post("/x").content("{}");\n    mvc.perform(req).andExpect(status().isForbidden());'),
    t('pv2', '    var req = get("/x");\n    mvc.perform(req).andExpect(status().isForbidden());'),
    t('pv3', '    var req = post("/x").content("{}");\n    mvc.perform(req).andExpect(status().isForbidden());\n    assertThat(n()).isOne();'),
    '  void send(MockHttpServletRequestBuilder req) throws Exception {\n    mvc.perform(req).andExpect(status().isConflict());\n  }\n',
    t('pv4', '    var req = MockMvcRequestBuilders.request(HttpMethod.DELETE, "/api/admin/roles/" + id);\n    mvc.perform(req).andExpect(status().isConflict());\n    assertThat(stOf(id)).isEqualTo("ACTIVE");'),
  ].join('\n');
  // pv1 没核；pv2 是读请求；send 的参数找不到赋值按写请求算；pv4 是角色接口，没核审计
  assert.deepEqual(names(src), ['pv1', 'send', 'pv4']);
});

test('绕过：PR #13 运维安全审查 🟢3②：status().is(变量)——变量是 4xx（数字、HttpStatus 常量）算被拒，2xx 算成功，找不到赋值按被拒算', () => {
  const src = [
    t('sv1', '    int code = 403;\n    postJson("/x", IP, m).andExpect(status().is(code));'),
    t('sv2', '    int code = HttpStatus.CONFLICT.value();\n    postJson("/x", IP, m).andExpect(status().is(code));'),
    t('sv3', '    int code = 200;\n    postJson("/x", IP, m).andExpect(status().is(code));'),
    '  void expect(int code) throws Exception {\n    postJson("/x", IP, m).andExpect(status().is(code));\n  }\n',
    t('sv4', '    int code = 409;\n    postJson("/x", IP, m).andExpect(status().is(code));\n    assertThat(n()).isOne();'),
    // 2xx 的 is(变量) 算"下一次成功的写请求"：核对写在它后面不算
    t('sv5', '    int ok = 200;\n    postJson("/x", IP, m).andExpect(status().isConflict());\n    postJson("/x", IP, m2).andExpect(status().is(ok));\n    assertThat(n()).isOne();'),
  ].join('\n');
  assert.deepEqual(names(src), ['sv1', 'sv2', 'expect', 'sv5']);
});

test('绕过：PR #14 测试审查 🟢4：status().is(变量) 的三种漏法——赋值里 2xx、4xx 都有按被拒；比较 == 不算赋值；字段赋值 r.code = 不算；只认声明式赋值', () => {
  const src = [
    t('mix', '    int code = strict ? 200 : 403;\n    postJson("/x", IP, m).andExpect(status().is(code));'),
    t('cmp', '    int code = 403;\n    boolean b = code == 200;\n    postJson("/x", IP, m).andExpect(status().is(code));'),
    t('field', '    r.code = 200;\n    int code = 409;\n    postJson("/x", IP, m).andExpect(status().is(code));'),
    t('fieldOnly', '    r.code = 200;\n    postJson("/x", IP, m).andExpect(status().is(code));'),
    // 对照：声明式 2xx 照样算成功；final、HttpStatus 声明也认
    t('ok1', '    final int code = 200;\n    postJson("/x", IP, m).andExpect(status().is(code));'),
    t('rej', '    HttpStatus code = HttpStatus.FORBIDDEN;\n    postJson("/x", IP, m).andExpect(status().is(code));'),
    t('mixChecked', '    int code = strict ? 200 : 403;\n    postJson("/x", IP, m).andExpect(status().is(code));\n    assertThat(n()).isOne();'),
  ].join('\n');
  assert.deepEqual(names(src), ['mix', 'cmp', 'field', 'fieldOnly', 'rej']);
});

test('绕过：第 1 批 D3b：通知模板的保存被拒后也要核审计（只核了模板版本数不算）；被拒前后用同一个辅助方法读审计条数算核对过', () => {
  const src = [
    t('tp1', '    long v0 = versions();\n    postJson("/api/admin/mail-templates/STAFF_CODE", OFFICE_IP, body, sa).andExpect(status().isBadRequest());\n    assertThat(versions()).isEqualTo(v0);'),
    t('tp2', '    postJson(URL + "STAFF_CODE", OFFICE_IP, body, sa).andExpect(status().isConflict());\n    assertThat(versions()).isEqualTo(v0);'),
    t('tp3', '    long a0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'template\'");\n    postJson("/api/admin/mail-templates/STAFF_CODE", OFFICE_IP, body, sa).andExpect(status().isBadRequest());\n    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'template\'")).isEqualTo(a0);'),
    // tp3 只核了审计：PR #19 运维安全审查 🟡4 起也要报（还要核模板版本数或发件箱）；tp4 两样都核了，不报
    t('tp4', '    long a0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'template\'");\n    long v0 = count("SELECT COUNT(*) FROM notify_template");\n    postJson("/api/admin/mail-templates/STAFF_CODE", OFFICE_IP, body, sa).andExpect(status().isBadRequest());\n    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'template\'")).isEqualTo(a0);\n    assertThat(count("SELECT COUNT(*) FROM notify_template")).isEqualTo(v0);'),
  ].join('\n');
  assert.deepEqual(names(src), ['tp1', 'tp2', 'tp3']);
  assert.match(uncheckedRejections(src)[2].why, /notify_template 或 mail_outbox/);
});

test('绕过：第 1 批 D4-c：提醒邮箱接口（/api/admin/alert-recipients，加、删、重发）是高风险名单里的，被拒后只核了行数不算，要核审计（被拒前后同一条 SQL）', () => {
  const src = [
    t('ar1', '    long r0 = rows();\n    postJson("/api/admin/alert-recipients", OFFICE_IP, body, c).andExpect(status().isBadRequest());\n    assertThat(rows()).isEqualTo(r0);'),
    t('ar2', '    long r0 = rows();\n    mvc.perform(delete("/api/admin/alert-recipients/" + id).cookie(c)).andExpect(status().isConflict());\n    assertThat(rows()).isEqualTo(r0);'),
    t('ar3', '    long a0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'alert_recipient\'");\n    postJson("/api/admin/alert-recipients/" + id + "/retry", OFFICE_IP, body, c).andExpect(status().isConflict());\n    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'alert_recipient\'")).isEqualTo(a0);'),
    // 对照：不在名单里的接口只核行数也算核对过
    t('other', '    long r0 = rows();\n    postJson("/api/admin/notices/read", OFFICE_IP, body, c).andExpect(status().isBadRequest());\n    assertThat(rows()).isEqualTo(r0);'),
  ].join('\n');
  assert.deepEqual(names(src), ['ar1', 'ar2']);
  assert.match(uncheckedRejections(src)[0].why, /audit_log/);
});

test('第 3 批 B3-5 派工前登记：资金管理接口（/api/admin/funds/…，人工标完成 / 标失败 ZJ-04 ★）是高风险名单里的，被拒后只核了单子状态不算，要核审计', () => {
  const src = [
    t('fd1', '    String s0 = statusOf(id);\n    postJson("/api/admin/funds/transfers/" + id + "/mark-failed", OFFICE_IP, body, c).andExpect(status().isConflict());\n    assertThat(statusOf(id)).isEqualTo(s0);'),
    t('fd2', '    long a0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'fund_tx\' AND object_id = ?", String.valueOf(id));\n    postJson("/api/admin/funds/transfers/" + id + "/mark-done", OFFICE_IP, body, c).andExpect(status().isForbidden());\n    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'fund_tx\' AND object_id = ?", String.valueOf(id))).isEqualTo(a0);'),
  ].join('\n');
  assert.deepEqual(names(src), ['fd1']);
  assert.match(uncheckedRejections(src)[0].why, /audit_log/);
});

test('第 4 批 B4-2 派工前登记：风控限制接口（/api/admin/risk/…，加 / 解除限制出金 FK-01 高危）是高风险名单里的，被拒后只核了限制条数不算，要核审计', () => {
  const src = [
    t('rk1', '    long n0 = restrictions(id);\n    postJson("/api/admin/risk/restrictions", OFFICE_IP, body, c).andExpect(status().isConflict());\n    assertThat(restrictions(id)).isEqualTo(n0);'),
    t('rk2', '    long a0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'restriction\'");\n    postJson("/api/admin/risk/restrictions/" + rid + "/lift", OFFICE_IP, body, c).andExpect(status().isForbidden());\n    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'restriction\'")).isEqualTo(a0);'),
  ].join('\n');
  assert.deepEqual(names(src), ['rk1']);
  assert.match(uncheckedRejections(src)[0].why, /audit_log/);
});

test('第 5 批 B5-1 派工前登记：返佣接口（/api/admin/rebate/…，方案、复核、应用到 IB）是高风险名单里的，被拒后只核了版本条数不算（网址写纯字面量：拼变量的网址本来就按高风险算，证明不了名单），要核审计', () => {
  const src = [
    t('rb1', '    long n0 = versions(planId);\n    postJson("/api/admin/rebate/plans/apply", OFFICE_IP, body, c).andExpect(status().isConflict());\n    assertThat(versions(planId)).isEqualTo(n0);'),
    t('rb2', '    long a0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'rebate_plan\'");\n    postJson("/api/admin/rebate/plans", OFFICE_IP, body, c).andExpect(status().isBadRequest());\n    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'rebate_plan\'")).isEqualTo(a0);'),
  ].join('\n');
  assert.deepEqual(names(src), ['rb1']);
  assert.match(uncheckedRejections(src)[0].why, /audit_log/);
});

test('绕过：PR #17 测试审查 🟢2：审批接口被拒后也要核审计；写请求包在同目录支撑类的辅助方法里（post(url, who, body) → postJson）也认得出，审计辅助方法（audits(id)）在支撑类里也展开', () => {
  // 同目录支撑类（ApprovalTestSupport）里的辅助方法
  const pkg = [
    ['post', '\n    return postJson(path, OFFICE_IP, body, by.c());\n  '],
    ['audits', '\n    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'approval\' AND object_id = ?", String.valueOf(id));\n  '],
    ['statusOf', '\n    return jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, id);\n  '],
  ];
  const names2 = (src) => uncheckedRejections(src, pkg).map((p) => p.test);
  const src = [
    // 只核了状态、没核审计：审批接口要报（以前不认 post(…) 这一层，整条被拒都看不见）
    t('ap1', '    post("/api/admin/approvals/" + id + "/claim", k2).andExpect(status().isConflict());\n    assertThat(statusOf(id)).isEqualTo("CLAIMED");'),
    // 一个断言都没有
    t('ap2', '    post("/api/admin/approvals/" + id + "/reject", k1, Map.of("reason", "")).andExpect(jsonPath("$.code").value("REASON_REQUIRED"));'),
    // 审计辅助方法在支撑类里：被拒前读、被拒后比，算核对过
    t('ap3', '    long a = audits(id);\n    post("/api/admin/approvals/" + id + "/claim", k2).andExpect(status().isConflict());\n    assertThat(audits(id)).isEqualTo(a);'),
    // 成功的不算被拒
    t('ap4', '    post("/api/admin/approvals/" + id + "/claim", k1).andExpect(status().isOk());'),
  ].join('\n');
  assert.deepEqual(names2(src), ['ap1', 'ap2']);
  // 不给支撑类的方法：post(…) 认不出是写请求（以前的样子），一处都不报——这正是要补的漏洞
  assert.deepEqual(names(src), []);
  // 本文件里的同名方法优先（不是写请求的 post 不算）
  const own = t('ap5', '    post("/api/admin/approvals/1/claim", k2).andExpect(status().isConflict());') + '\n  int post(String p, Object w) {\n    return 1;\n  }\n';
  assert.deepEqual(names2(own), []);
});

test('绕过：只读的 invite/check 成功不截断"被拒之后"那一段：被拒后先 check 再核对，算核对过；只 check 不核对，照样报', () => {
  const pkg = [['ops', '\n    return mvc.perform(post(path).content(json(body)));\n  ']];
  const names2 = (src) => uncheckedRejections(src, pkg).map((p) => p.test);
  const src = [
    t('rc1', '    long n = count("SELECT COUNT(*) FROM staff");\n    ops("/internal/ops/bootstrap-admin", m).andExpect(status().isConflict());\n'
      + '    postJson("/api/admin/auth/invite/check", IP, Map.of("token", t4)).andExpect(status().isOk());\n    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(n);'),
    t('rc2', '    ops("/internal/ops/bootstrap-admin", m).andExpect(status().isConflict());\n'
      + '    postJson("/api/admin/auth/invite/check", IP, Map.of("token", t4)).andExpect(status().isOk());'),
  ].join('\n');
  assert.deepEqual(names2(src), ['rc2']);
});

test('绕过：PR #17 运维安全审查 🟡3：带对象名 / 类名（support.post、ApprovalTestSupport.post）、this.post、网址拆成几段字符串拼、包两层（post2 → post），都认得出', () => {
  const pkg = [
    ['post', '\n    return postJson(path, OFFICE_IP, body, by.c());\n  '],
    ['post2', '\n    return post(path, by, Map.of());\n  '],
    ['audits', '\n    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'approval\' AND object_id = ?", String.valueOf(id));\n  '],
    ['statusOf', '\n    return jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, id);\n  '],
  ];
  const names2 = (src) => uncheckedRejections(src, pkg).map((p) => p.test);
  const src = [
    // ② 带对象名、类名
    t('b2a', '    support.post("/api/admin/approvals/" + id + "/claim", k2).andExpect(status().isConflict());\n    assertThat(statusOf(id)).isEqualTo("CLAIMED");'),
    t('b2b', '    ApprovalTestSupport.post("/api/admin/approvals/" + id + "/claim", k2).andExpect(status().isConflict());\n    assertThat(statusOf(id)).isEqualTo("CLAIMED");'),
    // ③ this.
    t('b3', '    this.post("/api/admin/approvals/" + id + "/claim", k2).andExpect(status().isConflict());\n    assertThat(statusOf(id)).isEqualTo("CLAIMED");'),
    // ④ 网址拆成几段字符串拼（高危前缀被拆开）
    t('b4', '    post("/api/admin/" + "approvals/" + id + "/claim", k2).andExpect(status().isConflict());\n    assertThat(statusOf(id)).isEqualTo("CLAIMED");'),
    // ④ 网址中间夹变量（看不出是什么接口）：按高危算
    t('b4v', '    post("/api/admin/" + kind + "/claim", k2).andExpect(status().isConflict());\n    assertThat(statusOf(id)).isEqualTo("CLAIMED");'),
    // ① 包两层
    t('b1', '    post2("/api/admin/approvals/" + id + "/claim", k2).andExpect(status().isConflict());\n    assertThat(statusOf(id)).isEqualTo("CLAIMED");'),
    // 对照：这些写法核了审计（支撑类的 audits 带类名调用也展开）的不报；网址是纯字面量、不是高危接口的只要有断言就行
    t('ok1', '    long a = audits(id);\n    support.post("/api/admin/approvals/" + id + "/claim", k2).andExpect(status().isConflict());\n    assertThat(support.audits(id)).isEqualTo(a);'),
    t('ok2', '    this.post("/api/admin/" + "auth/logout", k2).andExpect(status().isConflict());\n    assertThat(statusOf(id)).isEqualTo("CLAIMED");'),
  ].join('\n');
  assert.deepEqual(names2(src), ['b2a', 'b2b', 'b3', 'b4', 'b4v', 'b1']);
});

test('PR #19 运维安全审查 🟡4：通知模板接口被拒后，除了审计还要核 notify_template 或 mail_outbox 的条数——只核审计的报；网址写在常量 + 辅助方法里也认得出；别的接口不受影响', () => {
  const audit = '    long a = count("SELECT COUNT(*) FROM audit_log");\n';
  const sameAudit = '    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(a);';
  const deny = '    postJson("/api/admin/mail-templates/STAFF_CODE", IP, m, c).andExpect(status().isBadRequest());\n';
  const src = [
    // 只核了审计：报
    t('m1', audit + deny + sameAudit),
    // 核了模板版本数：不报
    t('ok1', audit + '    long v = count("SELECT COUNT(*) FROM notify_template");\n' + deny + sameAudit + '\n    assertThat(count("SELECT COUNT(*) FROM notify_template")).isEqualTo(v);'),
    // 核了发件箱（经辅助方法）：不报
    t('ok2', audit + '    long o = outbox();\n' + deny + sameAudit + '\n    assertThat(outbox()).isEqualTo(o);'),
    '  long outbox() {\n    return count("SELECT COUNT(*) FROM mail_outbox");\n  }\n',
    // 模板版本数用恒真断言 / 被拒之后才读：不算
    t('m2', audit + deny + sameAudit + '\n    assertThat(count("SELECT COUNT(*) FROM notify_template")).isGreaterThanOrEqualTo(0);'),
    t('m3', audit + deny + sameAudit + '\n    long v = count("SELECT COUNT(*) FROM notify_template");\n    assertThat(count("SELECT COUNT(*) FROM notify_template")).isEqualTo(v);'),
    // 网址在常量里、写请求包在辅助方法里（TemplateAdminTest 的写法），只核审计：报
    '  static final String URL = "/api/admin/mail-templates/";\n',
    '  ResultActions save(String key, Object body) throws Exception {\n    return postJson(URL + key, IP, body, sa);\n  }\n',
    t('m4', audit + '    save("STAFF_CODE", b).andExpect(status().isForbidden());\n' + sameAudit),
    // 同样经辅助方法、网址在常量里（看不出是高危接口），只核了模板版本数、没核审计：也报（通知模板接口按高危算，审计照样要核）
    t('m5', '    long v = count("SELECT COUNT(*) FROM notify_template");\n    save("STAFF_CODE", b).andExpect(status().isForbidden());\n    assertThat(count("SELECT COUNT(*) FROM notify_template")).isEqualTo(v);'),
    // 员工接口只核审计：照旧不报
    t('ok3', audit + '    postJson("/api/admin/staff/1/disable", IP, m, c).andExpect(status().isForbidden());\n' + sameAudit),
  ].join('\n');
  assert.deepEqual(names(src), ['m1', 'm2', 'm3', 'm4', 'm5']);
  assert.match(uncheckedRejections(src)[0].why, /notify_template 或 mail_outbox/);
  assert.match(uncheckedRejections(src)[4].why, /audit_log/);
});
