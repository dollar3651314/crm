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

test('仓库里现在的测试全部通过', () => {
  assert.deepEqual(checkRepo(), []);
});
