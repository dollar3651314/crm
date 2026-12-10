// scripts/check-migrations.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { checkSql, checkImmutable, tokenize } from './check-migrations.mjs';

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
  for (const f of readdirSync(dir).filter((x) => x.endsWith('.sql'))) assert.deepEqual(checkSql(f, readFileSync(new URL(f, dir), 'utf8')), []);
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

test('只增表名单两边一致：check-migrations 的 APPEND_ONLY 和 crm-app RuntimeGrants.APPEND_ONLY（只改一边就红）', async () => {
  const { APPEND_ONLY } = await import('./check-migrations.mjs');
  const java = readFileSync(new URL('../crm-app/src/main/java/app/crm/common/db/RuntimeGrants.java', import.meta.url), 'utf8');
  const javaSet = appendOnlyOfJava(java);
  assert.deepEqual([...javaSet].sort(), [...APPEND_ONLY].sort());
  // 反例：Java 那边少一张、多一张、写在注释里的不算（先确认替换真的改到了，免得反例空转）
  assert.ok(java.includes(', "notice_read"') && java.includes('"audit_log", '));
  assert.notDeepEqual([...appendOnlyOfJava(java.replace(', "notice_read"', ''))].sort(), [...APPEND_ONLY].sort());
  assert.notDeepEqual([...appendOnlyOfJava(java.replace('"audit_log", ', '"audit_log", "x", '))].sort(), [...APPEND_ONLY].sort());
  assert.deepEqual([...appendOnlyOfJava('// APPEND_ONLY = Set.of("a")\npublic static final Set<String> APPEND_ONLY = Set.of("b");')], ['b']);
});

/** 从 RuntimeGrants.java 里读 APPEND_ONLY = Set.of("…", …)：先去掉注释，只认这一处声明里的字符串字面量 */
function appendOnlyOfJava(src) {
  const code = src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/[^\n]*/g, '');
  const m = code.match(/\bSet<String>\s+APPEND_ONLY\s*=\s*Set\.of\(([^)]*)\)/);
  assert.ok(m, '找不到 RuntimeGrants.APPEND_ONLY 的声明');
  return new Set([...m[1].matchAll(/"([^"\\]*)"/g)].map((x) => x[1]));
}
