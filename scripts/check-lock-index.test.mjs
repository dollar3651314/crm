// scripts/check-lock-index.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { execFileSync } from 'node:child_process';
import {
  EXEMPT, EXEMPT_DML, baseExemptFrom, dmlTables, exemptProblems, fingerprint, isDml, lockedTables, main, problemsOf, risk, scanFile, scanRepo, schemaFrom,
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

// ---------------------------------------------------------------- UPDATE / DELETE（crm-a-batch#3#3，#291 审查 🟡1）

test('#291 的原写法：UPDATE 按走不上索引的列找行（扫全表、锁全表），拦下；带上唯一键 / 按主键 / 走索引的不报', () => {
  // note 只有 idx_note_customer：按 kind 找行走不上索引
  assert.equal(bad('jdbc.update("UPDATE note SET kind=? WHERE kind=? AND id > 0 AND customer_id IS NULL OR kind = ?", a);'), 0, 'id 是主键第一列，算走得上');
  assert.equal(bad('jdbc.update("UPDATE note SET kind=? WHERE kind=?", a, b);'), 1);
  assert.match(all('jdbc.update("UPDATE note SET kind=? WHERE kind=?", a, b);')[0].problem, /UPDATE note 找行走不上索引：条件列（kind）/);
  assert.equal(bad('jdbc.update("UPDATE note SET kind=? WHERE id=?", a, b);'), 0);
  assert.equal(bad('jdbc.update("UPDATE note SET kind=? WHERE customer_id=? AND kind=?", a, b, c);'), 0);
  assert.equal(bad('jdbc.update("UPDATE customer SET status=? WHERE email_lc=?", a, b);'), 0);
  assert.equal(bad('jdbc.update("DELETE FROM note WHERE kind=?", a);'), 1);
  assert.equal(bad('jdbc.update("DELETE FROM note WHERE customer_id=?", a);'), 0);
});

test('绕过：SET 里的"列 = ?"不算找行条件；没有 WHERE、大写小写、反引号、AS 别名、多表 UPDATE / DELETE 都认得出', () => {
  assert.equal(bad('jdbc.update("UPDATE note SET customer_id=?, id=id WHERE kind=?", a, b);'), 1, 'SET 里的 customer_id / id 不算');
  assert.equal(bad('jdbc.update("UPDATE note SET kind=?", a);'), 1, '没有 WHERE');
  assert.equal(bad('jdbc.update("DELETE FROM note", a);'), 1);
  assert.equal(bad('jdbc.update("update `note` as n set n.kind=? where n.kind=?", a, b);'), 1);
  assert.equal(bad('jdbc.update("UPDATE LOW_PRIORITY IGNORE note n SET n.kind=? WHERE n.kind=?", a, b);'), 1);
  assert.equal(bad('jdbc.update("UPDATE note n JOIN customer c ON c.status = n.kind SET n.kind=? WHERE n.kind=?", a);'), 2, '两张表都走不上索引');
  assert.equal(bad('jdbc.update("UPDATE note n JOIN customer c ON c.id = n.customer_id SET n.kind=? WHERE c.status=?", a, b);'), 0, 'JOIN 条件走主键、外键索引的不报');
  assert.equal(bad('jdbc.update("DELETE n FROM note n JOIN customer c ON c.status = n.kind WHERE n.kind=?", a);'), 2, '多表 DELETE：FROM 里的表都算');
  assert.equal(bad('static final String W = " WHERE kind=?"; void u() { jdbc.update("UPDATE note SET kind=?" + W, a, b); }'), 1, '条件在同文件常量里');
});

test('绕过：UPDATE 也按"两个以上能用的二级索引要钉死"报；USE INDEX 不算，FORCE INDEX 算', () => {
  assert.equal(bad('jdbc.update("UPDATE alert_recipient SET email=? WHERE category=?", a, b);'), 1);
  assert.match(all('jdbc.update("UPDATE alert_recipient SET email=? WHERE category=?", a, b);')[0].problem, /^改 alert_recipient 按非唯一列/);
  assert.equal(bad('jdbc.update("UPDATE alert_recipient USE INDEX (idx_alert_recipient_cat) SET email=? WHERE category=?", a, b);'), 1);
  assert.equal(bad('jdbc.update("UPDATE alert_recipient FORCE INDEX (idx_alert_recipient_cat) SET email=? WHERE category=?", a, b);'), 0);
  assert.equal(bad('jdbc.update("UPDATE alert_recipient SET email=? WHERE category=? AND email=?", a, b, c);'), 0, '唯一键');
});

test('不当 SQL 的：不到 3 个词的字符串（命令行参数、权限名）；INSERT … ON DUPLICATE KEY UPDATE 不归这里', () => {
  assert.equal(isDml('update --resume'), false);
  assert.equal(isDml('UPDATE'), false);
  assert.equal(isDml('UPDATE note SET kind=?'), true);
  assert.equal(all('run("update --resume"); grant("DELETE");').length, 0);
  assert.equal(bad('jdbc.update("INSERT INTO note (customer_id, kind) VALUES (?, ?) ON DUPLICATE KEY UPDATE kind = VALUES(kind)", a, b);'), 0);
  assert.deepEqual(dmlTables('UPDATE note SET kind=? WHERE kind=?', SCHEMA).map((t) => [...t.used]), [['kind']]);
});

test('EXEMPT_DML：base 上还没有这张名单 = 第一次引入；之后只许变短；条目不命中要删', () => {
  assert.equal(baseExemptFrom('export const EXEMPT = {};', 'EXEMPT_DML'), null);
  assert.deepEqual(baseExemptFrom("export const EXEMPT = {};\nexport const EXEMPT_DML = { 'a#t#1': '理由理由理由理由理由' };", 'EXEMPT_DML'), { 'a#t#1': '理由理由理由理由理由' });
  const java = 'class X { void t() { jdbc.update("UPDATE note SET kind=? WHERE kind=?", a, b); } }';
  const f = scanFile('X.java', java, SCHEMA);
  const key = f[0].key;
  assert.deepEqual(problemsOf(f.map((x) => ({ file: 'X.java', ...x })), {}, { [key]: '品种表几百行、只有同步写' }), []);
  assert.match(exemptProblems(f, { 'Y.java#note#000000000000': '理由理由理由理由理由' }, null)[0], /不命中/);
  assert.match(exemptProblems(f, { [key]: '理由理由理由理由理由' }, {})[0], /只许变短/);
  // 临时仓库：base 带了 EXEMPT_DML 的旧写法，现在这份加一条 → 报
  const dir = fixtureRepo(java);
  assert.equal(main(['--base-ref', 'HEAD'], dir).problems.length, 1);
});

test('EXEMPT_DML 改名 / 删掉不能当第一次引入（#291 复审 🟡2）：base 上的脚本已经查 UPDATE / DELETE（有 isDml）却找不到这张名单 → 直接报', () => {
  // base 还是 #3#3 之前的脚本（没有 isDml）→ 第一次引入
  assert.equal(baseExemptFrom('export const EXEMPT = {};\nfunction lockedTables() {}', 'EXEMPT_DML'), null);
  // base 已经查 UPDATE / DELETE，名单被改名、删掉、换成别的写法
  for (const src of [
    'export const EXEMPT = {};\nexport function isDml(sql) { return true; }\nexport const EXEMPT_DML2 = {};',
    'export const EXEMPT = {};\nexport function isDml(sql) { return true; }',
    'export const EXEMPT = {};\nconst isDml = (sql) => true;',
    'export const EXEMPT = {};\nconst isDml = function (sql) { return true; };',
  ]) assert.throws(() => baseExemptFrom(src, 'EXEMPT_DML'), /找不到 EXEMPT_DML/, src);
  // 名单不是对象字面量同样报
  assert.throws(() => baseExemptFrom('export const EXEMPT = {};\nexport function isDml() {}\nexport const EXEMPT_DML = Object.assign({}, X);', 'EXEMPT_DML'), /找不到 EXEMPT_DML/);
  // 只是字符串、注释里提到 isDml 不算（不让"注释里写一句"就把检查关掉，也不误报）
  assert.equal(baseExemptFrom('export const EXEMPT = {};\n// isDml 以后再加\nconst s = "function isDml";', 'EXEMPT_DML'), null);
  // 临时仓库：第一个 PR 把名单改名合进 base，第二个 PR 加回一条 → main 直接报错（不再当第一次引入）
  const java = 'class X { void t() { jdbc.update("UPDATE note SET kind=? WHERE kind=?", a, b); } }';
  const dir = fixtureRepo(java);
  writeFileSync(join(dir, 'scripts/check-lock-index.mjs'), 'export const EXEMPT = {};\nexport function isDml(sql) { return true; }\nexport const EXEMPT_DML_OLD = {};\n');
  execFileSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@example.test', 'commit', '-qam', 'rename'], { cwd: dir, stdio: 'ignore' });
  const key = scanFile('X.java', java, SCHEMA)[0].key;
  writeFileSync(join(dir, 'scripts/check-lock-index.mjs'), `export const EXEMPT = {};\nexport function isDml(sql) { return true; }\nexport const EXEMPT_DML = { '${key}': '理由理由理由理由理由' };\n`);
  assert.throws(() => main(['--base-ref', 'HEAD'], dir), /找不到 EXEMPT_DML/);
});

test('本仓库：UPDATE / DELETE 都扫到了，EXEMPT_DML 每条都有理由、都还命中', () => {
  for (const [k, why] of Object.entries(EXEMPT_DML)) assert.ok([...why].length >= 10, k);
  const dml = scanRepo().filter((f) => f.dml);
  assert.ok(dml.length > 100, `扫到 ${dml.length} 条 UPDATE / DELETE，太少说明解析坏了`);
  assert.deepEqual(exemptProblems(dml, EXEMPT_DML, null), []);
});
