// scripts/check-migrations.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { checkSql } from './check-migrations.mjs';

test('加表、加列可以', () => {
  assert.deepEqual(checkSql('V2.sql', 'CREATE TABLE a (id BIGINT);\nALTER TABLE a ADD COLUMN b INT;'), []);
});

test('DROP、RENAME、CHANGE、TRUNCATE 都拦', () => {
  for (const sql of ['DROP TABLE a;', 'ALTER TABLE a DROP COLUMN b;', 'alter table a drop b;', 'ALTER TABLE a RENAME COLUMN b TO c;',
    'RENAME TABLE a TO b;', 'ALTER TABLE a RENAME TO b;', 'ALTER TABLE a CHANGE COLUMN b c INT;', 'TRUNCATE a;']) {
    assert.equal(checkSql('V2.sql', sql).length > 0, true, sql);
  }
});

test('改删 audit_log 拦', () => {
  assert.match(checkSql('V3.sql', 'UPDATE audit_log SET x = 1;').join(), /审计只增/);
  assert.match(checkSql('V3.sql', 'DELETE FROM `audit_log` WHERE id = 1;').join(), /审计只增/);
  assert.match(checkSql('V3.sql', 'ALTER TABLE audit_log ADD COLUMN y INT;').join(), /审计只增/);
  assert.deepEqual(checkSql('V3.sql', 'INSERT INTO audit_log (a) VALUES (1);'), []);
});

test('注释里的字不算', () => {
  assert.deepEqual(checkSql('V1.sql', '-- 不出现 DROP / RENAME 列\n/* DROP TABLE x */\nCREATE TABLE a (id INT);'), []);
});
