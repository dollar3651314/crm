// scripts/check-test-sql-type.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { checkFile, checkRepo, sqlProblems, sqlWords } from './check-test-sql-type.mjs';

const java = (body) => checkFile('X.java', `class X { void t() { ${body} } }`).length;
const e2e = (body) => checkFile('x.spec.ts', body).length;

test('正例：带了类型列、只在 SELECT 列表里读 actor_id、INSERT 没有条件部分、别的列，都不报', () => {
  assert.equal(java('q("SELECT COUNT(*) FROM audit_log WHERE actor_type = \'STAFF\' AND actor_id = ?", id);'), 0);
  assert.equal(java('q("SELECT actor_id, high_risk FROM audit_log WHERE action = \'x\' AND object_id = ?", id);'), 0);
  assert.equal(java('q("INSERT INTO audit_log (actor_type, actor_id) VALUES (?, ?)");'), 0);
  assert.equal(java('q("SELECT COUNT(*) FROM approval WHERE initiator_type = \'STAFF\' AND initiator_id = ?");'), 0);
  assert.equal(java('q("SELECT 1 FROM x WHERE object_id = ?"); String s = "actor_id";'), 0);
  assert.equal(e2e("sql(`SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ${k1.id};`);"), 0);
});

test('第 3 次撞号的原写法（StaffPageTest）：拦下并给出行号', () => {
  const p = checkFile('StaffPageTest.java', 'class T {\n  void t() {\n    jdbc.queryForList("SELECT action FROM audit_log WHERE actor_id = ?", id);\n  }\n}');
  assert.equal(p.length, 1);
  assert.match(p[0], /^StaffPageTest\.java:3：按 actor_id 找行没带 actor_type/);
});

test('绕过：类型列只写在 SELECT 列表、SQL 注释、引号字符串、Java 注释里都不算', () => {
  assert.equal(java('q("SELECT actor_type FROM audit_log WHERE actor_id = ?");'), 1);
  assert.equal(java('q("SELECT 1 FROM audit_log WHERE actor_id = ? /* actor_type */");'), 1);
  assert.equal(java('q("SELECT 1 FROM audit_log WHERE actor_id = ? -- actor_type\\n");'), 1);
  assert.equal(java('q("SELECT 1 FROM audit_log WHERE actor_id = ? AND reason = \'actor_type\'");'), 1);
  assert.equal(java('q("SELECT 1 FROM audit_log WHERE actor_id = ?" /* + " AND actor_type = \'STAFF\'" */);'), 1);
});

test('绕过：大写、反引号、表别名、JOIN … ON、子查询、HAVING 都认得出', () => {
  assert.equal(java('q("SELECT 1 FROM AUDIT_LOG WHERE ACTOR_ID = ?");'), 1);
  assert.equal(java('q("SELECT 1 FROM audit_log WHERE `actor_id` = ?");'), 1);
  assert.equal(java('q("SELECT 1 FROM audit_log a WHERE a.actor_id = ?");'), 1);
  assert.equal(java('q("SELECT 1 FROM staff s JOIN audit_log a ON a.actor_id = s.id");'), 1);
  assert.equal(java('q("SELECT 1 FROM x WHERE id IN (SELECT object_id FROM audit_log WHERE initiator_id = ?)");'), 1);
  assert.equal(java('q("SELECT updated_by FROM customer GROUP BY updated_by HAVING updated_by = 1");'), 1);
});

test('绕过：拆成几段拼接、中间夹常量或方法调用、文本块、\\u 转义拼列名，都连成一条再查', () => {
  assert.equal(java('q("SELECT 1 FROM audit_log WHERE action = \'" + A.ACTION + "\' AND actor_id = ?");'), 1);
  assert.equal(java('q("SELECT 1 FROM audit_log WHERE action = " + f(x, "y") + " AND act" + "or_id = ?");'), 1);
  assert.equal(java('q("""\n  SELECT 1 FROM audit_log\n  WHERE actor_id = ?\n""");'), 1);
  assert.equal(java('q("SELECT 1 FROM audit_log WHERE actor\\u005fid = ?");'), 1);
  // 拆开的两段里类型列在后一段：连起来就带了，不报
  assert.equal(java('q("SELECT 1 FROM audit_log WHERE actor_id = ?" + " AND actor_type = \'STAFF\'");'), 0);
});

test('绕过：e2e 的模板字符串（${…} 当占位）、+ 拼接、括号也查', () => {
  assert.equal(e2e('sql(`SELECT COUNT(*) FROM audit_log WHERE action = \'查看证件\' AND actor_id = ${k1.id};`);'), 1);
  assert.equal(e2e("sql('SELECT 1 FROM approval WHERE ' + ('initiator_id = ' + id));"), 1);
  assert.equal(e2e('const s = `SELECT 1 FROM audit_log WHERE ${w} AND actor_id = 1`;'), 1);
  assert.match(checkFile('x.spec.ts', 'sql(`SELECT ').join(), /解析不了/);
});

test('SQL 词法：去注释和字符串、反引号当标识符', () => {
  assert.deepEqual(sqlWords("SELECT `a b`, 'actor_type' FROM t # x\nWHERE c = 1"), ['select', 'a b', 'from', 't', 'where', 'c', '1']);
  assert.equal(sqlProblems('SELECT 1 FROM audit_log WHERE actor_id = 1').length, 1);
  assert.equal(sqlProblems('not sql at all actor_id').length, 0);
});

// PR #45 审查 🔴1 的 8 个漏报样例：以前一段字面量没有 WHERE / ON / HAVING 就放过
const javaFile = (src) => checkFile('X.java', src);

test('绕过：①帮手方法传条件片段 audits("actor_id = 5")，调用的方法里没有 actor_type → 报', () => {
  const src = 'class X {\n  long audits(String cond) { return count("SELECT COUNT(*) FROM audit_log WHERE " + cond); }\n  void t() {\n    assertThat(audits("actor_id = 5")).isEqualTo(1);\n  }\n}';
  const p = javaFile(src);
  assert.equal(p.length, 1);
  assert.match(p[0], /^X\.java:4：SQL 片段按 actor_id 找行/);
  // 同一个方法里带了类型列比较：不报
  assert.equal(java('assertThat(audits("actor_type = \'STAFF\' AND actor_id = 5")).isEqualTo(1);'), 0);
});

test('绕过：②同文件常量 BY = " AND actor_id = ?" 拼进完整 SQL → 代进去再查，报；常量里带了类型列不报', () => {
  const bad = 'class X {\n  static final String BY = " AND actor_id = ?";\n  void t() {\n    q("SELECT 1 FROM audit_log WHERE action = \'x\'" + BY, 5);\n  }\n}';
  assert.ok(javaFile(bad).some((x) => /^X\.java:4：按 actor_id 找行没带 actor_type/.test(x)));
  const ok = 'class X {\n  static final String BY = " AND actor_type = \'STAFF\' AND actor_id = ?";\n  void t() {\n    q("SELECT 1 FROM audit_log WHERE action = \'x\'" + BY, 5);\n  }\n}';
  assert.deepEqual(javaFile(ok), []);
  // 常量里再引用常量、写在前面
  const nested = 'class X {\n  private static final String A = " actor";\n  static final String W = "SELECT 1 FROM audit_log WHERE";\n  void t() { q(W + " actor_id = ?"); }\n}';
  assert.ok(javaFile(nested).some((x) => /按 actor_id 找行没带 actor_type/.test(x)));
});

test('绕过：③④q += " AND actor_id = ?"、new StringBuilder("…WHERE ").append("actor_id = ?") → 片段，方法里没有类型列，报', () => {
  assert.equal(java('String q = "SELECT 1 FROM audit_log WHERE action = \'x\'"; q += " AND actor_id = ?"; jdbc.queryForList(q, 5);'), 1);
  assert.equal(java('var sb = new StringBuilder("SELECT 1 FROM audit_log WHERE "); sb.append("actor_id = ?"); jdbc.queryForList(sb.toString(), 5);'), 1);
  assert.equal(java('var sb = new StringBuilder("SELECT 1 FROM audit_log WHERE "); sb.append("actor_id = ?").append(" AND actor_type = \'STAFF\'");'), 0);
});

test('绕过：⑤String.format("…WHERE %s = ?", "actor_id") 和 formatted 把参数代进 %s，报', () => {
  assert.equal(java('q(String.format("SELECT 1 FROM audit_log WHERE %s = ?", "actor_id"), 5);'), 1);
  assert.equal(java('q("SELECT 1 FROM audit_log WHERE %s = ? AND %s = 1".formatted("actor_id", x.y()), 5);'), 1);
  assert.equal(java('q(String.format("SELECT 1 FROM audit_log WHERE %2$s = \'STAFF\' AND %1$s = ?", "actor_id", "actor_type"), 5);'), 0);
});

test('绕过：⑥子查询按 actor_id 找、外层带 actor_type → 子查询单独一层，报', () => {
  assert.equal(java('q("SELECT COUNT(*) FROM audit_log WHERE actor_type = \'STAFF\' AND id IN (SELECT id FROM audit_log WHERE actor_id = ?)");'), 1);
  assert.equal(java('q("SELECT COUNT(*) FROM audit_log WHERE id IN (SELECT id FROM audit_log WHERE actor_type = \'STAFF\' AND actor_id = ?)");'), 0);
  // 不是子查询的括号不分层
  assert.equal(java('q("SELECT 1 FROM audit_log WHERE (actor_type = \'STAFF\' AND actor_id = ?)");'), 0);
});

test('绕过：⑦⑧e2e 中间夹变量的拼接、[...].join(\' \')、同文件 const 常量', () => {
  assert.equal(e2e("const w = ' WHERE '; sql('SELECT COUNT(*) FROM audit_log' + w + 'actor_id = 1');"), 1);
  assert.equal(e2e("function f(w: string) { return sql('SELECT COUNT(*) FROM audit_log' + w + 'actor_id = 1'); }"), 1);
  assert.equal(e2e("sql(['SELECT COUNT(*) FROM audit_log', 'WHERE', 'actor_id = 1'].join(' '));"), 1);
  // 常量定义处（片段）和用的地方（代进去成完整 SQL）各报一次
  assert.equal(e2e("const BY = 'actor_id = 1'; sql(`SELECT 1 FROM audit_log WHERE ${BY}`);"), 2);
  assert.equal(e2e("sql(['SELECT COUNT(*) FROM audit_log', \"WHERE actor_type = 'STAFF' AND\", 'actor_id = 1'].join(' '));"), 0);
});

test('比较的各种写法都算按 id 找行：IN、NOT IN、IS NULL、<>、!=、<=>、反过来写 ? = actor_id', () => {
  for (const c of ['actor_id IN (1, 2)', 'actor_id NOT IN (1)', 'actor_id IS NULL', 'actor_id <> 1', 'actor_id != 1', 'actor_id <=> 1', '? = actor_id', 'actor_id LIKE \'1%\'', 'actor_id BETWEEN 1 AND 2']) {
    assert.equal(sqlProblems(`SELECT 1 FROM audit_log WHERE ${c}`).length, 1, c);
  }
  // 片段单独看也报
  assert.equal(sqlProblems(' AND actor_id = ?').length, 1);
});

test('不误报：UPDATE … SET actor_id = ? 是赋值、rs.get("actor_id") 读列、INSERT … ON DUPLICATE KEY UPDATE', () => {
  assert.equal(java('q("UPDATE audit_log SET actor_id = ? WHERE id = ?", 1, 2);'), 0);
  assert.equal(java('assertThat(((Number) row.get("actor_id")).longValue()).isEqualTo(1L);'), 0);
  assert.equal(java('q("INSERT INTO t (actor_id) VALUES (?) ON DUPLICATE KEY UPDATE actor_id = VALUES(actor_id)");'), 0);
  // SET 之后的 WHERE 里照样查
  assert.equal(java('q("UPDATE audit_log SET reason = ? WHERE actor_id = ?", 1, 2);'), 1);
});

test('仓库里现在的测试全部通过', () => {
  assert.deepEqual(checkRepo(), []);
});
