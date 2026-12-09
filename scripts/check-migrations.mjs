#!/usr/bin/env node
// 迁移脚本检查（技术方案 13.2 只加不删；8.6 审计只增）。不依赖任何库。CI basic 跑。
// 用法：node scripts/check-migrations.mjs [迁移目录]（默认 crm-app/src/main/resources/db/migration）
// 拦：DROP TABLE / DROP COLUMN / ALTER ... DROP、RENAME TABLE / RENAME COLUMN / CHANGE COLUMN（改名）、TRUNCATE；
//     对 audit_log 的 UPDATE、DELETE、ALTER（审计只增，第 1 批建表）。注释里的字不算。
// 确实要删的（极少），先交 Amos 审，再另想办法（例如新表 + 迁数据），不在这里开口子。
import { readdirSync, readFileSync, existsSync } from 'node:fs';
import { join, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const RULES = [
  [/\bDROP\s+(TABLE|COLUMN|INDEX|KEY|PRIMARY|FOREIGN|VIEW|TRIGGER|PROCEDURE|FUNCTION|DATABASE|SCHEMA)\b/i, '出现 DROP（迁移只加不删）'],
  [/\bALTER\s+TABLE\b[^;]*\bDROP\b/i, 'ALTER TABLE 里有 DROP（迁移只加不删）'],
  [/\bRENAME\s+(TABLE|COLUMN|TO|AS|INDEX|KEY)\b/i, '出现 RENAME（改名会让旧代码读不到）'],
  [/\bALTER\s+TABLE\b[^;]*\bCHANGE\s+(COLUMN\s+)?\w+\s+\w+/i, 'ALTER TABLE ... CHANGE（会改列名）'],
  [/\bTRUNCATE\b/i, '出现 TRUNCATE'],
  [/\b(UPDATE|DELETE\s+FROM)\s+`?audit_log`?\b/i, '改删 audit_log（审计只增）'],
  [/\bALTER\s+TABLE\s+`?audit_log`?\b/i, '改 audit_log 的表结构（审计只增；要加列先交审）'],
];

/** 去掉 SQL 注释（-- 行注释、/* 块注释 *\/、# 行注释） */
export function stripComments(sql) {
  return sql.replace(/\/\*[\s\S]*?\*\//g, ' ').replace(/(^|\s)(--|#)[^\n]*/g, '$1');
}

export function checkSql(name, sql) {
  const body = stripComments(sql);
  return RULES.filter(([re]) => re.test(body)).map(([, why]) => `${name}：${why}`);
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  const dir = process.argv[2] || join(ROOT, 'crm-app', 'src', 'main', 'resources', 'db', 'migration');
  if (!existsSync(dir)) {
    console.log(`没有迁移目录：${dir}`);
    process.exit(1);
  }
  const files = readdirSync(dir).filter((f) => f.endsWith('.sql')).sort();
  const problems = files.flatMap((f) => checkSql(f, readFileSync(join(dir, f), 'utf8')));
  if (problems.length) {
    console.log(`迁移脚本检查没有通过（${problems.length} 处）：`);
    for (const p of problems) console.log('- ' + p);
    process.exit(1);
  }
  console.log(`迁移脚本检查通过：${files.length} 个文件，没有删、改名、截断，没有改删 audit_log`);
}
