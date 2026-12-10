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
    t('l', '    Runnable same = () -> {\n      assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(n);\n    };\n    postJson("/api/admin/staff", IP, m, c).andExpect(status().isConflict());\n    same.run();'),
    t('m', '    Runnable same = () -> {\n      assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(n);\n    };\n    postJson("/api/admin/staff", IP, m, c).andExpect(status().isConflict());'),
    t('n', '    postJson("/api/admin/auth/invite/check", IP, Map.of("token", t1)).andExpect(jsonPath("$.code").value("INVITE_INVALID"));'),
  ].join('\n');
  assert.deepEqual(names(src), ['j', 'm']);
  assert.match(uncheckedRejections(src)[0].why, /审计/);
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
