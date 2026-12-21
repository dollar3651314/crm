// scripts/check-migrations.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';
import { checkSql, checkImmutable, tokenize, byVersion, fileNameProblem, checkReserved, checkNewerThanBase } from './check-migrations.mjs';

const ok = (sql) => assert.deepEqual(checkSql('V2.sql', sql), [], sql);
const bad = (sql, re) => {
  const p = checkSql('V2.sql', sql);
  assert.ok(p.length > 0, `应该拦：${sql}`);
  if (re) assert.match(p.join('\n'), re, sql);
};

test('建表、建索引、加列、插数据可以', () => {
  ok('CREATE TABLE a (id BIGINT);\nALTER TABLE a ADD COLUMN b INT;');
  ok('CREATE TABLE IF NOT EXISTS `crm`.`b` (id BIGINT, note VARCHAR(10) COMMENT \'可以写 drop、rename\');');
  ok('CREATE UNIQUE INDEX ux_a ON a (b);\nCREATE INDEX ix ON a (b, id);');
  ok('ALTER TABLE a ADD COLUMN c INT NOT NULL DEFAULT 0 AFTER b, ADD INDEX ix_c (c), ADD CONSTRAINT fk FOREIGN KEY (c) REFERENCES b (id) ON DELETE RESTRICT ON UPDATE NO ACTION;');
  ok("INSERT INTO doc_seq (type) VALUES ('DEP'), ('it''s'), ('a\\'b');");
  ok('CREATE TABLE audit_log (id BIGINT);\nINSERT INTO audit_log (a) VALUES (1);');
});

test('原来的写法照样拦：DROP、RENAME、CHANGE、MODIFY、TRUNCATE', () => {
  for (const sql of ['DROP TABLE a;', 'ALTER TABLE a DROP COLUMN b;', 'alter table a drop b;', 'ALTER TABLE a RENAME COLUMN b TO c;',
    'RENAME TABLE a TO b;', 'ALTER TABLE a RENAME TO b;', 'ALTER TABLE a CHANGE COLUMN b c INT;', 'TRUNCATE a;',
    'ALTER TABLE a MODIFY b BIGINT;', 'ALTER TABLE a MODIFY COLUMN b VARCHAR(3);', 'ALTER TABLE a ADD COLUMN c INT, DROP COLUMN b;',
    'ALTER TABLE a ALTER COLUMN b SET DEFAULT 1;', 'ALTER TABLE a ADD COLUMN c INT, MODIFY b INT;']) bad(sql);
});

test('绕过：审查列出的绕过写法都拦', () => {
  bad('/*!50000 DROP TABLE a */;', /\/\*!/);
  bad('CREATE TABLE a (id INT) /*!50000 , DROP TABLE b */;', /\/\*!/);
  bad('SELECT /*+ SET_VAR(x=1) */ 1;', /\/\*\+/);
  // 字符串里的 # 和 /* 把后面的语句"吞"进注释：按 MySQL 规则切，字符串里的不算注释
  bad("INSERT INTO a (s) VALUES ('#');\nDROP TABLE b;", /DROP/);
  bad("INSERT INTO a (s) VALUES ('/*');\nDROP TABLE b;\nINSERT INTO a (s) VALUES ('*/');", /DROP/);
  bad('INSERT INTO a (s) VALUES ("--");\nTRUNCATE b;', /TRUNCATE/);
  bad('ALTER TABLE a RENAME b;', /不是 ADD/);
  bad('ALTER TABLE a RENAME AS b;');
  bad('DROP TEMPORARY TABLE a;', /DROP/);
  bad('CREATE TEMPORARY TABLE a (id INT);');
  bad('UPDATE crm.audit_log SET x = 1;');
  bad('UPDATE `crm`.`audit_log` SET x = 1;');
  bad('DELETE audit_log FROM audit_log;');
  bad('DELETE FROM crm.`audit_log` WHERE id = 1;');
  bad('ALTER TABLE crm.audit_log ADD COLUMN y INT;', /audit_log/);
  bad('ALTER TABLE `audit_log` ADD COLUMN y INT;', /audit_log/);
  bad('CREATE INDEX i ON crm.audit_log (a);', /audit_log/);
  bad('REPLACE INTO a VALUES (1);');
  bad('INSERT INTO a (id) VALUES (1) ON DUPLICATE KEY UPDATE id = 2;', /ON DUPLICATE/);
  bad('DELIMITER //\nCREATE PROCEDURE p() BEGIN DROP TABLE a; END //');
  bad('CREATE TRIGGER t BEFORE INSERT ON a FOR EACH ROW SET NEW.x = 1;');
  bad('CREATE OR REPLACE VIEW v AS SELECT 1;');
  bad('SET FOREIGN_KEY_CHECKS = 0;');
  bad('PREPARE s FROM \'DROP TABLE a\';');
  bad("INSERT INTO a (s) VALUES ('没闭合);", /没有闭合/);
  bad('CREATE TABLE a (id INT); /* 没闭合', /没有闭合/);
});

test('触发器：只许给 audit_log 加"拦改删"（BEFORE UPDATE / DELETE，体里只有 SIGNAL），别的写法都拦（技术方案 8.6）', () => {
  ok("CREATE TRIGGER audit_log_no_update BEFORE UPDATE ON audit_log FOR EACH ROW\n  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'audit_log is append-only';");
  ok("CREATE TRIGGER t2 BEFORE DELETE ON `crm`.`audit_log` FOR EACH ROW SIGNAL SQLSTATE '45000';");
  bad("CREATE TRIGGER t BEFORE UPDATE ON a FOR EACH ROW SIGNAL SQLSTATE '45000';", /audit_log/);
  bad("CREATE TRIGGER t AFTER DELETE ON audit_log FOR EACH ROW SIGNAL SQLSTATE '45000';", /audit_log/);
  bad("CREATE TRIGGER t BEFORE INSERT ON audit_log FOR EACH ROW SIGNAL SQLSTATE '45000';", /audit_log/);
  bad('CREATE TRIGGER t BEFORE DELETE ON audit_log FOR EACH ROW DELETE FROM b;', /audit_log/);
  bad("CREATE TRIGGER t BEFORE DELETE ON audit_log FOR EACH ROW SIGNAL SQLSTATE '01000';", /audit_log/);
  bad("CREATE TRIGGER t BEFORE DELETE ON audit_log FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'x', MYSQL_ERRNO = 1;", /audit_log/);
  // approval_step 也是只增表（PR #17 运维安全审查 🟡5）：同样只许 BEFORE UPDATE / DELETE + SIGNAL
  ok("CREATE TRIGGER approval_step_no_delete BEFORE DELETE ON approval_step FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'x';");
  bad("CREATE TRIGGER t BEFORE UPDATE ON approval FOR EACH ROW SIGNAL SQLSTATE '45000';", /audit_log/);
  bad("CREATE TRIGGER t BEFORE INSERT ON approval_step FOR EACH ROW SIGNAL SQLSTATE '45000';", /audit_log/);
  bad('CREATE TRIGGER t BEFORE DELETE ON approval_step FOR EACH ROW DELETE FROM approval;', /audit_log/);
  bad('DROP TRIGGER audit_log_no_update;', /DROP/);
  bad('DROP TRIGGER IF EXISTS crm.audit_log_no_delete;');
});

test('绕过：外键级联拦：CASCADE、SET NULL、SET DEFAULT', () => {
  bad('ALTER TABLE a ADD CONSTRAINT fk FOREIGN KEY (c) REFERENCES b (id) ON DELETE CASCADE;', /ON DELETE CASCADE/);
  bad('CREATE TABLE a (id INT, b INT, FOREIGN KEY (b) REFERENCES t (id) ON UPDATE CASCADE);', /ON UPDATE CASCADE/);
  bad('ALTER TABLE a ADD FOREIGN KEY (c) REFERENCES b (id) ON DELETE SET NULL;', /SET NULL/);
  bad('ALTER TABLE a ADD FOREIGN KEY (c) REFERENCES b (id) on update set default;', /SET DEFAULT/);
  ok("ALTER TABLE a ADD COLUMN note VARCHAR(20) COMMENT 'on delete cascade 只是字';");
});

test('注释里的字不算', () => {
  assert.deepEqual(checkSql('V1.sql', '-- 不出现 DROP / RENAME 列\n# DROP TABLE y\n/* DROP TABLE x */\nCREATE TABLE a (id INT);'), []);
  // 不带空格的 -- 在 MySQL 里不是注释：1--1 是减负数，这里当普通字符处理，不吞后面
  assert.equal(tokenize('INSERT INTO a VALUES (1--1);').length, 1);
});

test('仓库里现有的迁移都通过', () => {
  const dir = new URL('../crm-app/src/main/resources/db/migration/', import.meta.url);
  const schema = new Map();
  for (const f of readdirSync(dir).filter((x) => x.endsWith('.sql')).sort(byVersion)) assert.deepEqual(checkSql(f, readFileSync(new URL(f, dir), 'utf8'), schema), []);
});

test('staging 上已有的迁移不能改、不能删，只能新加', () => {
  const base = new Map([['V1__a.sql', 'CREATE TABLE a (id INT);']]);
  assert.deepEqual(checkImmutable(base, new Map([['V1__a.sql', 'CREATE TABLE a (id INT);'], ['V2__b.sql', 'x']])), []);
  assert.match(checkImmutable(base, new Map([['V1__a.sql', 'CREATE TABLE a (id BIGINT);']])).join(), /被改了/);
  assert.match(checkImmutable(base, new Map()).join(), /被删了/);
});

test('第 1 批 D3a（M6）：站内信、已读记录是只增表，只许 BEFORE UPDATE / DELETE + SIGNAL；反例都拦', () => {
  ok("CREATE TRIGGER staff_notice_no_update BEFORE UPDATE ON staff_notice FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'x';");
  ok("CREATE TRIGGER notice_read_no_delete BEFORE DELETE ON `crm`.`notice_read` FOR EACH ROW SIGNAL SQLSTATE '45000';");
  // 反例 1：AFTER 触发器
  bad("CREATE TRIGGER t AFTER DELETE ON notice_read FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  // 反例 2：触发器体里改别的表（借触发器把已读改回未读）
  bad('CREATE TRIGGER t BEFORE DELETE ON notice_read FOR EACH ROW UPDATE staff_notice SET type = 1;', /只增的表/);
  // 反例 3：删表、删触发器
  bad('DROP TABLE notice_read;');
  bad('DROP TRIGGER staff_notice_no_update;', /DROP/);
  // 反例 4：BEFORE INSERT（会改写新插入的站内信）
  bad("CREATE TRIGGER t BEFORE INSERT ON staff_notice FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  // 反例 5：直接改删
  bad('UPDATE notice_read SET read_at = NULL;');
  bad('DELETE FROM `crm`.staff_notice WHERE id = 1;');
});

test('审计表只许加 Amos 审过的两个索引（AUDIT_INDEXES，名字和列都要一样）；反例都拦', () => {
  ok('CREATE INDEX idx_audit_at ON audit_log (at_utc);');
  ok('CREATE INDEX `idx_audit_actor_at` ON `crm`.`audit_log` (actor_type, actor_id, at_utc);');
  bad('CREATE UNIQUE INDEX idx_audit_at ON audit_log (at_utc);', /AUDIT_INDEXES/);
  bad('CREATE INDEX idx_audit_x ON audit_log (at_utc);', /AUDIT_INDEXES/);
  bad('CREATE INDEX idx_audit_at ON audit_log (category);', /AUDIT_INDEXES/);
  bad('CREATE INDEX idx_audit_at ON audit_log (at_utc, category);', /AUDIT_INDEXES/);
  bad('CREATE INDEX idx_audit_at ON audit_log (at_utc(10));', /AUDIT_INDEXES/);
  bad('CREATE INDEX idx_audit_at ON audit_log (at_utc) USING BTREE;', /AUDIT_INDEXES/);
  bad('CREATE INDEX idx_audit_at ON audit_log (at_utc) ALGORITHM = COPY;', /AUDIT_INDEXES/);
  bad('ALTER TABLE audit_log ADD INDEX idx_audit_at (at_utc);', /audit_log/);
});

test('只增表名单只有一份：check-migrations 读 crm-app 的 db/append-only.json（RuntimeGrants 启动时读同一个文件）；名单坏了就报错、不当成空名单', async () => {
  const { APPEND_ONLY, APPEND_ONLY_FILE, loadAppendOnly } = await import('./check-migrations.mjs');
  assert.match(APPEND_ONLY_FILE, /crm-app[\\/]src[\\/]main[\\/]resources[\\/]db[\\/]append-only\.json$/);
  assert.deepEqual([...APPEND_ONLY].sort(), JSON.parse(readFileSync(APPEND_ONLY_FILE, 'utf8')).tables.sort());
  assert.ok(APPEND_ONLY.has('audit_log') && APPEND_ONLY.has('notice_read'));
  const java = readFileSync(new URL('../crm-app/src/main/java/app/crm/common/db/RuntimeGrants.java', import.meta.url), 'utf8');
  assert.ok(java.includes('"/db/append-only.json"'), 'RuntimeGrants 要读同一个名单文件');
  // 反例：tables 缺了、空的、不是数组、表名不合法、不是 JSON，都抛错
  for (const bad of ['{}', '{"tables": []}', '{"tables": "audit_log"}', '{"tables": ["audit log"]}', '{"tables": [1]}', 'tables: [audit_log]']) {
    assert.throws(() => loadAppendOnly(bad), undefined, bad);
  }
  assert.deepEqual([...loadAppendOnly('{"tables": ["a", "b_1"]}')], ['a', 'b_1']);
});

// ---- Amos 同意的两个窄口子（2026-12-11，第 1 批 D3b PR #19 回复"都按默认"）：只放这两种，每种放宽都有反例 ----
test('口子 1：只许 UPDATE permission SET high_risk = 0|1 WHERE code = 字面量；别的写法都拦', () => {
  ok("UPDATE permission SET high_risk = 1 WHERE code = 'XT-06';");
  ok("update `permission` set `high_risk` = 0 where `code` = 'XT-06';");
  const why = /只许 UPDATE permission SET high_risk/;
  for (const sql of [
    "UPDATE permission SET name = 'x' WHERE code = 'XT-06';", // 别的列
    "UPDATE permission SET high_risk = 1, name = 'x' WHERE code = 'XT-06';", // 多一列
    "UPDATE permission SET name = 1 WHERE code = 'XT-06';", // 别的列（值也是 0 / 1）
    "UPDATE permission SET code = 0 WHERE code = 'XT-06';",
    "UPDATE role SET high_risk = 1 WHERE code = 'XT-06';", // 别的表
    "UPDATE crm.permission SET high_risk = 1 WHERE code = 'XT-06';", // 带库名（可能是别的库）
    "UPDATE other.permission SET high_risk = 1 WHERE code = 'XT-06';",
    'UPDATE permission SET high_risk = 1;', // 没有 WHERE
    "UPDATE permission SET high_risk = 1 WHERE code LIKE 'XT-%';", // LIKE
    "UPDATE permission SET high_risk = 1 WHERE code IN ('XT-06', 'XT-01');", // IN
    "UPDATE permission SET high_risk = 1 WHERE code = (SELECT code FROM permission LIMIT 1);", // 子查询
    "UPDATE permission SET high_risk = 1 WHERE code = 'XT-06' OR 1 = 1;", // 多条件
    "UPDATE permission SET high_risk = 1 WHERE code = 'XT-06' AND name = 'x';",
    "UPDATE permission SET high_risk = 1 WHERE name = 'XT-06';", // 条件不是 code
    'UPDATE permission SET high_risk = 2 WHERE code = \'XT-06\';', // 值不是 0 / 1
    "UPDATE permission SET high_risk = high_risk WHERE code = 'XT-06';",
    "UPDATE permission SET high_risk = 1 WHERE code = 'XT-06' LIMIT 1;", // 多余的
    "UPDATE permission SET high_risk = 1 WHERE code = 'XT-06%';", // 不是权限点编号
    "UPDATE permission SET high_risk = 1 WHERE code = XT;", // 不是字面量
    "UPDATE permission p, role r SET high_risk = 1 WHERE code = 'XT-06';", // 多表
    "UPDATE LOW_PRIORITY permission SET high_risk = 1 WHERE code = 'XT-06';",
  ]) bad(sql, why);
  // 多条语句：合法的一条后面接别的，后面那条照拦
  bad("UPDATE permission SET high_risk = 1 WHERE code = 'XT-06'; UPDATE permission SET name = 'x' WHERE code = 'XT-06';", why);
  bad("UPDATE permission SET high_risk = 1 WHERE code = 'XT-06'; DELETE FROM permission;", /不在白名单/);
});

const V2 = "CREATE TABLE mail_outbox (id BIGINT NOT NULL AUTO_INCREMENT, subject VARCHAR(200) NOT NULL, body TEXT NULL COMMENT 'x', note VARCHAR(10) NULL DEFAULT 'a', name VARCHAR(10) CHARACTER SET latin1 NULL, kind VARCHAR(32) NOT NULL, attempts INT UNSIGNED NOT NULL DEFAULT 0, PRIMARY KEY (id));";
const widen = (sql) => checkSql('V7.sql', sql, (() => { const m = new Map(); assert.deepEqual(checkSql('V2.sql', V2, m), []); return m; })());
test('口子 2：mail_outbox 只放宽的 MODIFY 可以（VARCHAR 改大、改 TEXT / MEDIUMTEXT；TEXT 改 MEDIUMTEXT / LONGTEXT），能否为空和原来一样', () => {
  for (const sql of [
    'ALTER TABLE mail_outbox MODIFY subject VARCHAR(2100) NOT NULL;',
    "ALTER TABLE mail_outbox MODIFY COLUMN subject TEXT NOT NULL COMMENT '中文 / 英文主题', MODIFY COLUMN body MEDIUMTEXT NULL COMMENT '发出后清空';",
    'ALTER TABLE `mail_outbox` MODIFY subject MEDIUMTEXT NOT NULL, MODIFY body LONGTEXT;',
    'ALTER TABLE mail_outbox ADD COLUMN x INT NULL, MODIFY body MEDIUMTEXT NULL;',
  ]) assert.deepEqual(widen(sql), [], sql);
  // 同一个文件里先建表再放宽也认
  assert.deepEqual(checkSql('V9.sql', V2 + '\nALTER TABLE mail_outbox MODIFY body MEDIUMTEXT;'), []);
  // 改过一次以后按新的定义比：TEXT 改成 MEDIUMTEXT 以后不能再改回 TEXT
  assert.match(checkSql('V9.sql', V2 + '\nALTER TABLE mail_outbox MODIFY body MEDIUMTEXT;\nALTER TABLE mail_outbox MODIFY body TEXT;').join(), /只能放宽/);
  // VARCHAR(200) 放宽到 2100 以后，再改成 1000 就是缩小（要按放宽后的定义比，不是按最早的 200）
  assert.match(checkSql('V9.sql', V2 + '\nALTER TABLE mail_outbox MODIFY subject VARCHAR(2100) NOT NULL;\nALTER TABLE mail_outbox MODIFY subject VARCHAR(1000) NOT NULL;').join(), /只能改大/);
  // 跨文件也一样：V7 放宽、V9 再缩
  const m = new Map();
  assert.deepEqual(checkSql('V2.sql', V2, m), []);
  assert.deepEqual(checkSql('V7.sql', 'ALTER TABLE mail_outbox MODIFY subject VARCHAR(2100) NOT NULL;', m), []);
  assert.match(checkSql('V9.sql', 'ALTER TABLE mail_outbox MODIFY subject VARCHAR(1000) NOT NULL;', m).join(), /只能改大/);
});

test('口子 2：缩小、改别的、别的表、找不到原来的定义一律拦', () => {
  const cases = [
    ['ALTER TABLE mail_outbox MODIFY subject VARCHAR(100) NOT NULL;', /只能改大/], // 缩小
    ['ALTER TABLE mail_outbox MODIFY subject VARCHAR(200) NOT NULL;', /只能改大/], // 一样大也不是放宽
    ['ALTER TABLE mail_outbox MODIFY subject VARCHAR NOT NULL;', /只能改大/],
    ['ALTER TABLE mail_outbox MODIFY body VARCHAR(70000) NULL;', /只能放宽/], // TEXT 改回 VARCHAR
    ['ALTER TABLE mail_outbox MODIFY body TINYTEXT NULL;', /只能放宽/], // 缩小
    ['ALTER TABLE mail_outbox MODIFY body TEXT NULL;', /只能放宽/], // 原样
    ['ALTER TABLE mail_outbox MODIFY kind INT NOT NULL;', /只能放宽/], // 换类型
    ['ALTER TABLE mail_outbox MODIFY id BIGINT NOT NULL;', /DEFAULT|只能放宽/], // 原来带 AUTO_INCREMENT
    ['ALTER TABLE mail_outbox MODIFY subject TEXT;', /能不能为空/], // NOT NULL 变成可以为空
    ['ALTER TABLE mail_outbox MODIFY subject TEXT NULL;', /能不能为空/],
    ['ALTER TABLE mail_outbox MODIFY body MEDIUMTEXT NOT NULL;', /能不能为空/], // 可以为空变成 NOT NULL
    ["ALTER TABLE mail_outbox MODIFY body MEDIUMTEXT NULL DEFAULT 'x';", /多了/], // 加默认值
    ['ALTER TABLE mail_outbox MODIFY body MEDIUMTEXT CHARACTER SET latin1 NULL;', /多了/], // 改字符集
    ['ALTER TABLE mail_outbox MODIFY body MEDIUMTEXT NULL COLLATE utf8mb4_general_ci;', /多了/], // 改排序规则
    ['ALTER TABLE mail_outbox MODIFY body MEDIUMTEXT NULL FIRST;', /多了/], // 改位置
    ['ALTER TABLE mail_outbox MODIFY body MEDIUMTEXT(10) NULL;', /不写长度/],
    ['ALTER TABLE mail_outbox MODIFY note VARCHAR(20) NULL;', /DEFAULT/], // 原来有默认值，MODIFY 会丢掉
    ['ALTER TABLE mail_outbox MODIFY name VARCHAR(20) NULL;', /DEFAULT/], // 原来有字符集
    ['ALTER TABLE mail_outbox MODIFY nope TEXT NULL;', /找不到/], // 没有这一列
    ['ALTER TABLE staff MODIFY subject TEXT NOT NULL;', /只许用在 mail_outbox/], // 别的表
    ['ALTER TABLE crm_other.staff MODIFY body MEDIUMTEXT NULL;', /只许用在 mail_outbox/],
    ['ALTER TABLE mail_outbox MODIFY body MEDIUMTEXT NULL, DROP COLUMN kind;', /不是 ADD/], // 放宽后面再接删列
    ['ALTER TABLE mail_outbox CHANGE body body MEDIUMTEXT NULL;', /不是 ADD/], // CHANGE 不算
    ['ALTER TABLE mail_outbox ADD COLUMN y INT, MODIFY body MEDIUMTEXT NULL, ALTER COLUMN kind SET DEFAULT 1;', /不是 ADD/],
  ];
  for (const [sql, re] of cases) {
    const p = widen(sql);
    assert.ok(p.length > 0, `应该拦：${sql}`);
    assert.match(p.join('\n'), re, sql);
  }
  // 没给前面的定义（单独查一个文件）：MODIFY 一律拦
  bad('ALTER TABLE mail_outbox MODIFY body MEDIUMTEXT NULL;', /找不到/);
});

test('按 Flyway 版本号排：V10 在 V9 后面', () => {
  assert.deepEqual(['V10__b.sql', 'V9__a.sql', 'V2_1__c.sql', 'V2__d.sql'].sort(byVersion), ['V2__d.sql', 'V2_1__c.sql', 'V9__a.sql', 'V10__b.sql']);
});

// PR #19 第 4 轮复审 🟡1：用一条不生效的语句（IF NOT EXISTS、另一个大小写、另一个库）伪造"原来的定义"，再让 MODIFY 缩小 / 换类型。
// 两道各自查：同名表不许再建（第一条报错）；就算有人去掉这一道，MODIFY 也按真正的原定义比（第二条报错）。
test('口子 2 复审 🟡1：伪造原来的定义（X1～X5）都拦，CREATE 和后面的 MODIFY 各报一条', () => {
  const cases = [
    // X1 IF NOT EXISTS 伪造成 VARCHAR(10)，再"放宽"到 20（真列是 VARCHAR(200)，等于缩小）
    ['CREATE TABLE IF NOT EXISTS mail_outbox (subject VARCHAR(10) NOT NULL);\nALTER TABLE mail_outbox MODIFY subject VARCHAR(20) NOT NULL;', /只能改大/],
    // X2 伪造成可以为空，再改成可以为空
    ['CREATE TABLE IF NOT EXISTS mail_outbox (subject VARCHAR(10) NULL);\nALTER TABLE mail_outbox MODIFY subject VARCHAR(2200) NULL;', /能不能为空/],
    // X3 伪造 attempts 是 VARCHAR(1)（真列是 INT UNSIGNED DEFAULT 0）
    ['CREATE TABLE IF NOT EXISTS mail_outbox (attempts VARCHAR(1) NOT NULL);\nALTER TABLE mail_outbox MODIFY attempts VARCHAR(2) NOT NULL;', /DEFAULT/],
    // X4 另一个大小写（Linux 上是另一张表）
    ['CREATE TABLE MAIL_OUTBOX (subject VARCHAR(10) NOT NULL);\nALTER TABLE MAIL_OUTBOX MODIFY subject VARCHAR(20) NOT NULL;', /表名要和原来建表时一样/],
    // X5 另一个库
    ['CREATE TABLE IF NOT EXISTS other.mail_outbox (subject VARCHAR(10) NOT NULL);\nALTER TABLE other.mail_outbox MODIFY subject VARCHAR(20) NOT NULL;', /不能带库名/],
  ];
  for (const [sql, re] of cases) {
    const p = widen(sql);
    assert.equal(p.length, 2, `${sql}\n${p.join('\n')}`);
    assert.match(p[0], /前面的迁移已经建过同名的表/, sql);
    assert.match(p[1], re, sql);
  }
});

test('口子 2 复审 🟡1：表名带库名、大小写和原来不一样的 MODIFY 拦；另一个写法的 ADD COLUMN 不算进原来的表；同名表不许再建', () => {
  assert.match(widen('ALTER TABLE crm.mail_outbox MODIFY body MEDIUMTEXT NULL;').join(), /不能带库名/);
  assert.match(widen('ALTER TABLE `crm`.`mail_outbox` MODIFY body MEDIUMTEXT NULL;').join(), /不能带库名/);
  assert.match(widen('ALTER TABLE MAIL_OUTBOX MODIFY body MEDIUMTEXT NULL;').join(), /表名要和原来建表时一样/);
  assert.match(widen('ALTER TABLE Mail_Outbox MODIFY body MEDIUMTEXT NULL;').join(), /表名要和原来建表时一样/);
  // 反引号不算换写法
  assert.deepEqual(widen('ALTER TABLE `mail_outbox` MODIFY body MEDIUMTEXT NULL;'), []);
  // 在 MAIL_OUTBOX（另一张表）上加的列，不能拿来当 mail_outbox 的原定义
  assert.match(widen('ALTER TABLE MAIL_OUTBOX ADD COLUMN z VARCHAR(1) NOT NULL;\nALTER TABLE mail_outbox MODIFY z VARCHAR(2) NOT NULL;').join(), /找不到/);
  assert.match(widen('ALTER TABLE other.mail_outbox ADD COLUMN z VARCHAR(1) NOT NULL;\nALTER TABLE mail_outbox MODIFY z VARCHAR(2) NOT NULL;').join(), /找不到/);
  // 同名表再建：不分大小写、带不带库名、带不带 IF NOT EXISTS
  for (const sql of ['CREATE TABLE mail_outbox (id INT);', 'CREATE TABLE IF NOT EXISTS `crm`.`mail_outbox` (id INT);', 'CREATE TABLE Mail_Outbox (id INT);']) {
    assert.match(widen(sql).join(), /前面的迁移已经建过同名的表/, sql);
  }
  // 没建过的表照常能建；同一个文件里也一样只许一次
  assert.deepEqual(widen('CREATE TABLE notify_x (id INT);'), []);
  assert.match(checkSql('V9.sql', 'CREATE TABLE a (id INT);\nCREATE TABLE IF NOT EXISTS a (id BIGINT);').join(), /已经建过/);
});

test('复审 🟢2：迁移文件名只认 V<版本>__<说明>.sql，R__ / U__ / 别的名字拦', () => {
  for (const f of ['V1__doc_seq.sql', 'V2_1__x.sql', 'V10.2__y.sql']) assert.equal(fileNameProblem(f), null, f);
  for (const f of ['R__views.sql', 'U7__undo.sql', 'V7_mail.sql', 'v8__x.sql', 'V__x.sql', 'notes.sql', 'Vx__a.sql']) assert.match(fileNameProblem(f) ?? '', /只许 V/, f);
});

test('复审 🟢2：命令行跑整个目录时也拦 R__ 文件（不只是函数）', () => {
  const dir = mkdtempSync(join(tmpdir(), 'mig-'));
  writeFileSync(join(dir, 'V1__a.sql'), 'CREATE TABLE a (id INT);');
  const okRun = spawnSync(process.execPath, [new URL('./check-migrations.mjs', import.meta.url).pathname, dir], { encoding: 'utf8' });
  assert.equal(okRun.status, 0, okRun.stdout);
  writeFileSync(join(dir, 'R__view.sql'), 'CREATE TABLE b (id INT);');
  const r = spawnSync(process.execPath, [new URL('./check-migrations.mjs', import.meta.url).pathname, dir], { encoding: 'utf8' });
  assert.equal(r.status, 1);
  assert.match(r.stdout, /R__view\.sql：迁移文件名只许 V/);
});

const RES = { 22: '外包 B3-1', 23: '外包 B3-2' };
const base21 = new Set(['V20__a.sql', 'V21__b.sql']);
test('预留号：外包分支用预留号可以；我方不新加迁移时不管', () => {
  assert.deepEqual(checkReserved(base21, new Set([...base21, 'V22__deposit.sql']), RES, 'outsource/b3-1-deposit'), []);
  assert.deepEqual(checkReserved(base21, base21, RES, 'claude/dev-crm-x'), []);
  // 预留号都合进来了以后，我方接着用 V24 可以
  const all = new Set([...base21, 'V22__a.sql', 'V23__b.sql']);
  assert.deepEqual(checkReserved(all, new Set([...all, 'V24__c.sql']), RES, 'claude/dev-crm-x'), []);
});
test('绕过：我方用预留号、用比没合进来的预留号更大的号、用 V22_1 小版本都拦', () => {
  const now = (f) => new Set([...base21, f]);
  assert.match(checkReserved(base21, now('V22__x.sql'), RES, 'claude/dev-crm-x').join('\n'), /V22 预留给外包 B3-1/);
  assert.match(checkReserved(base21, now('V22_1__x.sql'), RES, 'claude/dev-crm-x').join('\n'), /V22 预留给外包 B3-1/);
  assert.match(checkReserved(base21, now('V29__x.sql'), RES, 'claude/dev-crm-x').join('\n'), /V22 预留给外包 B3-1、还没合进来/);
  // 分支名里带 outsource 但不是 outsource/ 开头的不算外包
  assert.match(checkReserved(base21, now('V22__x.sql'), RES, 'claude/outsource/x').join('\n'), /V22 预留/);
  assert.equal(checkReserved(base21, now('V22__x.sql'), RES, '').length, 1);
});
test('绕过：新迁移版本小于基准最大版本（V22 合进来后加 V21_1）拦；大于的放行', () => {
  const base = new Set(['V21__a.sql', 'V22__b.sql']);
  assert.match(checkNewerThanBase(base, new Set([...base, 'V21_1__x.sql'])).join('\n'), /V21_1__x\.sql：新迁移的版本要大于基准上最大的 V22__b\.sql/);
  assert.deepEqual(checkNewerThanBase(base, new Set([...base, 'V23__x.sql'])), []);
});

test('窄口子：deal_copy 只追加的两个触发器（Amos 12-21 同意，只限 deal_copy；表名 + 触发器名 + 事件精确匹配）', () => {
  ok("CREATE TRIGGER deal_copy_no_update BEFORE UPDATE ON deal_copy FOR EACH ROW\n  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'deal_copy is append-only';");
  ok("CREATE TRIGGER deal_copy_no_delete BEFORE DELETE ON deal_copy FOR EACH ROW SIGNAL SQLSTATE '45000';");
  ok("create trigger DEAL_COPY_NO_DELETE before delete on `deal_copy` for each row signal sqlstate '45000';");
  // 别的表写一模一样的触发器照样拦（含 ib_account_owner：这次不在同意范围里）
  bad("CREATE TRIGGER deal_copy_no_update BEFORE UPDATE ON ib_account_owner FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  bad("CREATE TRIGGER ib_account_owner_no_update BEFORE UPDATE ON ib_account_owner FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  bad("CREATE TRIGGER deal_copy_no_delete BEFORE DELETE ON deal_copy2 FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  bad("CREATE TRIGGER deal_copy_no_delete BEFORE DELETE ON deal_calc FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  // 名字、事件对不上，带库名，AFTER / INSERT：拦
  bad("CREATE TRIGGER deal_copy_guard BEFORE UPDATE ON deal_copy FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  bad("CREATE TRIGGER deal_copy_no_update BEFORE DELETE ON deal_copy FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  bad("CREATE TRIGGER deal_copy_no_delete BEFORE UPDATE ON deal_copy FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  bad("CREATE TRIGGER deal_copy_no_update BEFORE UPDATE ON crm.deal_copy FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  bad("CREATE TRIGGER crm.deal_copy_no_update BEFORE UPDATE ON deal_copy FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  bad("CREATE TRIGGER deal_copy_no_update AFTER UPDATE ON deal_copy FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  bad("CREATE TRIGGER deal_copy_no_update BEFORE INSERT ON deal_copy FOR EACH ROW SIGNAL SQLSTATE '45000';", /只增的表/);
  // 触发器体做了别的事（改数据、改别的表、多条语句）：拦
  bad('CREATE TRIGGER deal_copy_no_update BEFORE UPDATE ON deal_copy FOR EACH ROW SET NEW.login = OLD.login;', /只增的表/);
  bad('CREATE TRIGGER deal_copy_no_delete BEFORE DELETE ON deal_copy FOR EACH ROW DELETE FROM commission_item;', /只增的表/);
  bad("CREATE TRIGGER deal_copy_no_update BEFORE UPDATE ON deal_copy FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'x', MYSQL_ERRNO = 1;", /只增的表/);
  bad("CREATE TRIGGER deal_copy_no_update BEFORE UPDATE ON deal_copy FOR EACH ROW BEGIN SIGNAL SQLSTATE '45000'; END;");
  bad('DROP TRIGGER deal_copy_no_update;', /DROP/);
});
