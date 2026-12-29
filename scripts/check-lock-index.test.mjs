// scripts/check-lock-index.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { execFileSync } from 'node:child_process';
import {
  EXEMPT, baseExemptFrom, exemptProblems, fingerprint, lockedTables, main, problemsOf, risk, scanFile, scanRepo, schemaFrom,
} from './check-lock-index.mjs';

// #223 的表：两个能用的二级索引（唯一键 (category, email) 的首列也是 category）
const V1 = `CREATE TABLE alert_recipient (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  category VARCHAR(32) NOT NULL,
  email VARCHAR(255) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_alert_recipient (category, email),
  KEY idx_alert_recipient_cat (category, id)
);
CREATE TABLE customer (id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY, email_lc VARCHAR(255) NOT NULL, status VARCHAR(16) NOT NULL,
  UNIQUE KEY uk_customer_email (email_lc));
CREATE TABLE note (id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT, customer_id BIGINT UNSIGNED NOT NULL, kind VARCHAR(16) NOT NULL, PRIMARY KEY (id),
  KEY idx_note_customer (customer_id), CONSTRAINT fk_note_customer FOREIGN KEY (customer_id) REFERENCES customer (id));`;
const SCHEMA = schemaFrom({ 'V1__init.sql': V1 });

/** 一段 Java 方法体里的加锁读 → 有问题的条数 */
const bad = (body, schema = SCHEMA) => scanFile('X.java', `class X { void t() { ${body} } }`, schema).filter((f) => f.problem).length;
const all = (body, schema = SCHEMA) => scanFile('X.java', `class X { void t() { ${body} } }`, schema);

test('#223 的原写法：锁一类那一句没 FORCE INDEX，拦下，提示文件、行号、两个索引和建议用哪个', () => {
  const src = 'class AlertRecipientRepo {\n  static final String LOCK_CATEGORY_SQL = "SELECT a.id, a.email FROM alert_recipient a WHERE a.category = ?"\n'
    + '      + " ORDER BY a.id FOR UPDATE OF a";\n}';
  const p = scanFile('AlertRecipientRepo.java', src, SCHEMA).filter((f) => f.problem);
  assert.equal(p.length, 1);
  assert.equal(p[0].line, 2);
  assert.match(p[0].problem, /uk_alert_recipient \(category, email\)/);
  assert.match(p[0].problem, /idx_alert_recipient_cat \(category, id\)/);
  assert.match(p[0].problem, /FORCE INDEX \(uk_alert_recipient 或 idx_alert_recipient_cat\)/);
  const msg = problemsOf([{ file: 'AlertRecipientRepo.java', ...p[0] }], {});
  assert.match(msg[0], /^AlertRecipientRepo\.java:2：锁 alert_recipient/);
});

test('正例：#223 修过的写法、按主键 / 唯一键取一行、只有一个能用的二级索引、不加锁的读，都不报', () => {
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a FORCE INDEX (idx_alert_recipient_cat) WHERE a.category = ? ORDER BY a.id FOR UPDATE OF a");'), 0);
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.id = ? FOR UPDATE");'), 0);
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.category = ? AND a.email = ? FOR UPDATE");'), 0);
  assert.equal(bad('q("SELECT c.id FROM customer c WHERE c.email_lc = ? FOR UPDATE OF c");'), 0);
  assert.equal(bad('q("SELECT n.id FROM note n WHERE n.customer_id = ? ORDER BY n.id FOR UPDATE OF n");'), 0);
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.category = ?");'), 0);
  assert.equal(all('q("SELECT a.id FROM alert_recipient a WHERE a.id = ? FOR UPDATE");').length, 1, '没问题的也列出来（--list 用）');
});

test('绕过：FOR SHARE、LOCK IN SHARE MODE、NOWAIT、大写、反引号、AS 别名、不写别名都认得出', () => {
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.category = ? FOR SHARE OF a");'), 1);
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.category = ? LOCK IN SHARE MODE");'), 1);
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.category = ? FOR UPDATE NOWAIT");'), 1);
  assert.equal(bad('q("SELECT A.ID FROM ALERT_RECIPIENT A WHERE A.CATEGORY = ? FOR UPDATE OF A");'), 1);
  assert.equal(bad('q("SELECT `a`.`id` FROM `alert_recipient` `a` WHERE `a`.`category` = ? FOR UPDATE");'), 1);
  assert.equal(bad('q("SELECT x.id FROM alert_recipient AS x WHERE x.category = ? FOR UPDATE OF x");'), 1);
  assert.equal(bad('q("SELECT id FROM alert_recipient WHERE category = ? FOR UPDATE");'), 1);
});

test('加锁子句后面跟"跳过已锁的行"（SKIP LOCKED）也认得出', () => {
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.category = ? FOR UPDATE SK" + "IP LOCKED");'), 1);
});

test('绕过：条件拆在几段字面量、同文件常量、片段常量拼起来的整句里，照样拦', () => {
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a" + " WHERE a.category" + " = ? FOR UPDATE");'), 1);
  const src = 'class X {\n  static final String COLS = "SELECT a.id FROM alert_recipient a";\n  static final String BY_CAT = " WHERE a.category IN (";\n'
    + '  static final String LOCK = ") ORDER BY a.id FOR UPDATE OF a";\n  void t(int n) { q(COLS + BY_CAT + marks(n) + LOCK); }\n}';
  const p = scanFile('X.java', src, SCHEMA).filter((f) => f.problem);
  assert.equal(p.length, 1, '只由常量拼成的整句也要读出来');
  assert.equal(p[0].table, 'alert_recipient');
});

test('绕过：USE INDEX / IGNORE INDEX 不算钉死；FORCE INDEX 写在别的表上不算；JOIN 里没锁的表钉了不算', () => {
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a USE INDEX (idx_alert_recipient_cat) WHERE a.category = ? FOR UPDATE");'), 1);
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a IGNORE INDEX (uk_alert_recipient) WHERE a.category = ? FOR UPDATE");'), 1);
  assert.match(all('q("SELECT a.id FROM alert_recipient a USE INDEX (idx_alert_recipient_cat) WHERE a.category = ? FOR UPDATE");')[0].problem, /USE INDEX 不算钉死/);
  assert.equal(bad('q("SELECT a.id FROM customer c FORCE INDEX (PRIMARY) JOIN alert_recipient a ON a.category = c.status WHERE c.id = ? FOR UPDATE OF a");'), 1);
  assert.equal(bad('q("SELECT a.id FROM customer c FORCE INDEX (PRIMARY) JOIN alert_recipient a ON a.category = c.status WHERE c.id = ? FOR UPDATE OF c");'), 0);
});

test('绕过：条件写在 JOIN … ON 里、没有 OF（锁 FROM 里全部的表）、OF 列几个别名，都算', () => {
  assert.equal(bad('q("SELECT 1 FROM customer c JOIN alert_recipient a ON a.category = c.status WHERE c.id = ? FOR UPDATE");'), 1);
  assert.equal(bad('q("SELECT 1 FROM customer c JOIN alert_recipient a ON a.category = c.status WHERE c.id = ? FOR UPDATE OF c, a");'), 1);
  assert.equal(bad('q("SELECT 1 FROM customer c, alert_recipient a WHERE a.category = c.status AND c.id = ? FOR UPDATE");'), 1);
});

test('绕过：认不出锁的哪张表（表名是变量、OF 的别名不在 FROM 里、派生表）、表在迁移里找不到，都报', () => {
  assert.match(all('q("SELECT 1 FROM " + table + " t WHERE t.k = ? FOR UPDATE");')[0].problem, /认不出|找不到/);
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.id = ? FOR UPDATE OF b");'), 1);
  assert.match(all('q("SELECT x.id FROM (SELECT id FROM alert_recipient) x WHERE x.id = ? FOR UPDATE");')[0].problem, /派生表/);
  assert.match(all('q("SELECT t.id FROM nosuch t WHERE t.k = ? FOR UPDATE");')[0].problem, /迁移里找不到/);
  assert.match(all('q(" ORDER BY a.id FOR UPDATE OF a");')[0].problem, /没有 SELECT/);
});

test('绕过：Java 注释、SQL 注释、引号字面量里的 FORCE INDEX 不算', () => {
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a /* FORCE INDEX (idx_alert_recipient_cat) */ WHERE a.category = ? FOR UPDATE");'), 1);
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.category = \'FORCE INDEX (x)\' FOR UPDATE");'), 1);
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a" /* + " FORCE INDEX (idx_alert_recipient_cat)" */ + " WHERE a.category = ? FOR UPDATE");'), 1);
});

test('唯一键要全部列都是等值条件才算取一行：只用到前一列、或用 <、LIKE、<> 不算', () => {
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.category = ? AND a.email LIKE ? FOR UPDATE");'), 1);
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.category = ? AND a.email <> ? FOR UPDATE");'), 1);
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.category = ? AND a.email IN (?, ?) FOR UPDATE");'), 0);
  assert.equal(bad('q("SELECT a.id FROM alert_recipient a WHERE a.id > ? AND a.category = ? FOR UPDATE");'), 1);
});

test('表结构：迁移里后加的索引、CREATE INDEX、外键自动建的索引、DROP INDEX、版本号排序都推得出', () => {
  const s = schemaFrom({
    'V2__more.sql': 'ALTER TABLE t ADD KEY idx_t_b (b, id);',
    'V1__t.sql': 'CREATE TABLE p (id BIGINT PRIMARY KEY); CREATE TABLE t (id BIGINT NOT NULL, a BIGINT, b VARCHAR(8), PRIMARY KEY (id),'
      + ' CONSTRAINT fk_t_p FOREIGN KEY (a) REFERENCES p (id));',
    'V10__idx.sql': 'CREATE INDEX idx_t_ab ON t (a, b); DROP INDEX idx_t_b ON t;',
    'V3__u.sql': 'CREATE UNIQUE INDEX uk_t_b ON t (b);',
  });
  const names = s.get('t').indexes.map((x) => x.name).sort();
  // V10 的 idx_t_ab 以 a 打头，替掉了外键自动建的 fk_t_p（InnoDB 的做法）；idx_t_b 在 V10 删了
  assert.deepEqual(names, ['PRIMARY', 'idx_t_ab', 'uk_t_b']);
  const before = schemaFrom({ 'V1__t.sql': 'CREATE TABLE p (id BIGINT PRIMARY KEY); CREATE TABLE t (id BIGINT NOT NULL PRIMARY KEY, a BIGINT, b INT, KEY idx_t_b (b),'
    + ' CONSTRAINT fk_t_p FOREIGN KEY (a) REFERENCES p (id));' });
  assert.deepEqual(before.get('t').indexes.map((x) => x.name).sort(), ['PRIMARY', 'fk_t_p', 'idx_t_b']);
  // 外键自动建的索引也算"能用的二级索引"
  assert.equal(bad('q("SELECT t.id FROM t WHERE t.a = ? AND t.b = ? FOR UPDATE");', before), 1);
  assert.equal(bad('q("SELECT t.id FROM t WHERE t.a = ? FOR UPDATE");', before), 0);
});

test('lockedTables / risk：用到的列只算这张表自己的列，AND / IS / NULL 这些词不算', () => {
  const [lt] = lockedTables('SELECT a.id FROM alert_recipient a WHERE a.category = ? AND a.email IS NULL ORDER BY a.id FOR UPDATE OF a', SCHEMA);
  assert.deepEqual([...lt.used].sort(), ['category', 'email']);
  assert.deepEqual([...lt.eq], ['category']);
  assert.equal(risk(lt, SCHEMA).candidates.length, 2);
});

test('例外名单：理由太短、不再命中、比 base 多出来的，都报；base 上还没有本脚本时只查前两条', () => {
  const findings = [{ file: 'X.java', line: 1, sql: 's', table: 't', key: 'X.java#t#abc', problem: '有风险' }];
  assert.deepEqual(exemptProblems(findings, { 'X.java#t#abc': '老代码等迁移改完再钉死索引' }, null), []);
  assert.match(exemptProblems(findings, { 'X.java#t#abc': '短' }, null)[0], /理由要写清楚/);
  assert.match(exemptProblems([], { 'X.java#t#abc': '老代码等迁移改完再钉死索引' }, null)[0], /不命中.*删掉这一行/);
  assert.match(exemptProblems(findings, { 'X.java#t#abc': '老代码等迁移改完再钉死索引' }, {})[0], /只许变短/);
  assert.deepEqual(exemptProblems(findings, { 'X.java#t#abc': '老代码等迁移改完再钉死索引' }, { 'X.java#t#abc': '老代码等迁移改完再钉死索引', 'Y': '已经删掉的那条例外' }), []);
  assert.deepEqual(problemsOf(findings, { 'X.java#t#abc': '老代码等迁移改完再钉死索引' }), []);
  assert.equal(problemsOf(findings, {}).length, 1);
});

test('绕过：例外名单只许变短——base 那一版用 TypeScript 解析，键写成标识符、双引号都读得出，计算属性、展开、不是对象字面量直接报', () => {
  assert.equal(baseExemptFrom(null), null);
  assert.deepEqual(baseExemptFrom("export const EXEMPT = { 'a#t#1': '理由一', b: '理由二', \"c\": '理由三' };"), { 'a#t#1': '理由一', b: '理由二', c: '理由三' });
  assert.deepEqual(Object.keys(baseExemptFrom("export const EXEMPT = { 'a#t#1': '理由', b: '理由' };")), ['a#t#1', 'b']);
  assert.throws(() => baseExemptFrom("export const EXEMPT = { ...OTHER };"), /只许写 键: 值/);
  assert.throws(() => baseExemptFrom("export const EXEMPT = { [k]: 'x' };"), /字符串字面量/);
  assert.throws(() => baseExemptFrom("export const EXEMPT = OTHER;"), /找不到 EXEMPT 对象字面量/);
});

test('指纹：只看去掉空白、转小写后的整条语句，前面一样后面不一样的两句不撞', () => {
  assert.equal(fingerprint('SELECT a\n  FROM t'), fingerprint('select a from t'));
  assert.notEqual(fingerprint('SELECT ' + 'x, '.repeat(40) + ' FROM t WHERE a = 1'), fingerprint('SELECT ' + 'x, '.repeat(40) + ' FROM t WHERE b = 1'));
});

/** 造一个临时仓库：迁移 + 一个 Java 文件 + 本脚本（EXEMPT 换成给定的），提交成 base */
function fixtureRepo(java, exempt = {}) {
  const dir = mkdtempSync(join(tmpdir(), 'lock-index-'));
  mkdirSync(join(dir, 'crm-app/src/main/resources/db/migration'), { recursive: true });
  mkdirSync(join(dir, 'crm-app/src/main/java/app'), { recursive: true });
  mkdirSync(join(dir, 'scripts'), { recursive: true });
  writeFileSync(join(dir, 'crm-app/src/main/resources/db/migration/V1__init.sql'), V1);
  writeFileSync(join(dir, 'crm-app/src/main/java/app/X.java'), java);
  const body = Object.entries(exempt).map(([k, v]) => `  '${k}': '${v}',`).join('\n');
  writeFileSync(join(dir, 'scripts/check-lock-index.mjs'), `export const EXEMPT = {\n${body}\n};\n`);
  const git = (...a) => execFileSync('git', a, { cwd: dir, stdio: 'ignore' });
  git('init', '-q');
  git('-c', 'user.name=t', '-c', 'user.email=t@example.test', 'add', '.');
  git('-c', 'user.name=t', '-c', 'user.email=t@example.test', 'commit', '-q', '-m', 'base');
  return dir;
}

test('整仓扫：临时仓库里的 #223 原写法报 1 处；不给 --base-ref 直接报；修好以后通过', () => {
  const badJava = 'class X { void t() { q("SELECT a.id FROM alert_recipient a WHERE a.category = ? FOR UPDATE OF a"); } }';
  const dir = fixtureRepo(badJava);
  assert.equal(scanRepo(dir).filter((f) => f.problem).length, 1);
  assert.match(main([], dir).problems[0], /要给 --base-ref/);
  assert.equal(main(['--base-ref', 'HEAD'], dir).problems.length, 1);
  const okDir = fixtureRepo(badJava.replace('alert_recipient a', 'alert_recipient a FORCE INDEX (idx_alert_recipient_cat)'));
  assert.deepEqual(main(['--base-ref', 'HEAD'], okDir).problems, []);
  assert.throws(() => main(['--base-ref', 'nosuchref'], okDir), /找不到 nosuchref/);
});

test('本仓库：现在的例外名单每条都有理由，crm-app 里没有没钉死索引的加锁读', () => {
  for (const [k, why] of Object.entries(EXEMPT)) assert.ok([...why].length >= 10, k);
  const findings = scanRepo();
  assert.ok(findings.length > 50, `扫到 ${findings.length} 条加锁读，太少说明解析坏了`);
  assert.deepEqual([...problemsOf(findings, EXEMPT), ...exemptProblems(findings, EXEMPT, null)], []);
});
