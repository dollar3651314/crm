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
    t('k', '    postJson("/api/admin/roles/" + id, IP, req(), c).andExpect(jsonPath("$.code").value("ROLE_CHANGED"));\n    assertThat(audits()).isEqualTo(n);'),
    '  long audits() {\n    return count("SELECT COUNT(*) FROM audit_log");\n  }\n',
    t('l', '    Runnable same = () -> {\n      assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(n);\n    };\n    postJson("/api/admin/staff", IP, m, c).andExpect(status().isConflict());\n    same.run();'),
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
test('骗法①：assertThat(true) 加一个名字带 audit 的变量，不算核对（字面量断言不算，审计要在断言里查 audit_log）', () => {
  const src = [
    t('r1', '    long auditsBefore = 0;\n    postJson("/api/admin/staff/1/disable", IP, req(), c).andExpect(status().isForbidden());\n    assertThat(true).isTrue();'),
    t('r2', '    long auditsBefore = n();\n    postJson("/api/admin/staff/1/disable", IP, req(), c).andExpect(status().isForbidden());\n    assertThat(stOf(1)).isEqualTo("ACTIVE");\n    assertThat(auditsBefore).isEqualTo(auditsBefore);'),
    t('r3', '    postJson("/x", IP, m).andExpect(status().isConflict());\n    assertTrue(true);\n    assertEquals(1, 1);'),
    t('ok', '    postJson("/api/admin/staff/1/disable", IP, req(), c).andExpect(status().isForbidden());\n    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(n);'),
  ].join('\n');
  assert.deepEqual(names(src), ['r1', 'r2', 'r3']);
});

test('骗法②：status().is(409) 这种写法也算被拒', () => {
  const src = [t('s1', '    postJson("/x", IP, m).andExpect(status().is(409));'), t('ok', '    postJson("/x", IP, m).andExpect(status().is(200));')].join('\n');
  assert.deepEqual(names(src), ['s1']);
});

test('骗法③：URL 放在变量里——解析出是员工 / 角色接口就要核审计；解析不出也按员工 / 角色接口算', () => {
  const src = [
    t('u1', '    String url = "/api/admin/staff/" + id + "/disable";\n    postJson(url, IP, req(), c).andExpect(status().isForbidden());\n    assertThat(stOf(id)).isEqualTo("ACTIVE");'),
    t('u2', '    postJson(urlFor(id), IP, req(), c).andExpect(status().isForbidden());\n    assertThat(stOf(id)).isEqualTo("ACTIVE");'),
    t('ok', '    String url = "/api/admin/auth/totp";\n    postJson(url, IP, m).andExpect(status().isUnauthorized());\n    assertThat(liveSessions(1)).isZero();'),
  ].join('\n');
  assert.deepEqual(names(src), ['u1', 'u2']);
  assert.match(uncheckedRejections(src)[1].why, /变量/);
});

test('骗法④：用例后面一个没被调用的方法里的断言，不算进前一个用例（按方法边界切）', () => {
  const src = t('v1', '    postJson("/x", IP, m).andExpect(status().isConflict());') + '\n  private void unused() {\n    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(0);\n  }\n';
  assert.deepEqual(names(src), ['v1']);
});

test('骗法⑤：辅助方法包一层——调用的辅助方法是空的不算核对；被拒写在辅助方法里也照样查；辅助方法里真有断言的算', () => {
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

test('骗法⑥：andReturn() 之后再 assertEquals(403, …getStatus()) / assertThat(…getStatus()).isEqualTo(409) 也算被拒，后面要核对', () => {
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
