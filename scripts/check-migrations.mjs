#!/usr/bin/env node
// 迁移脚本检查（技术方案 13.2 只加不删；8.6 审计只增）。不依赖任何库。CI basic 跑。
// 用法：node scripts/check-migrations.mjs [迁移目录] [--base-ref origin/staging]
//
// 白名单（运维安全审查 🔴2：黑名单能绕过，改成只放行认识的语句）。每条语句只能是：
//   CREATE TABLE [IF NOT EXISTS] 表 (...)          （不许 TEMPORARY；建新表不伤旧数据）
//   CREATE [UNIQUE] INDEX 名 ON 表 (...)
//   ALTER TABLE 表 ADD ...[, ADD ...]              （每个子句都要以 ADD 开头；不许 DROP / MODIFY / CHANGE / RENAME / ALTER 列）
//   INSERT INTO 表 ...                               （不许 ON DUPLICATE KEY UPDATE：那是改旧行）
//   对 audit_log（带不带库名都算）：只许 CREATE TABLE 和 INSERT（审计只增，第 1 批建表）。
//   CREATE TRIGGER 只认一种写法（第 1 批 B，技术方案 8.6）：给只增的表（audit_log、approval_step，后者 PR #17 运维安全审查 🟡5；staff_notice、notice_read，第 1 批 D3a）加"拦改删"的触发器——
//     CREATE TRIGGER 名 BEFORE UPDATE|DELETE ON 只增表 FOR EACH ROW SIGNAL SQLSTATE '45000' [SET MESSAGE_TEXT = '…']
//     触发器体里只有一条 SIGNAL，不能写别的（不能借触发器改别的表）；别的表、AFTER、INSERT 触发器一律拦；DROP TRIGGER 不在白名单。
//   外键不许 ON DELETE / ON UPDATE CASCADE、SET NULL、SET DEFAULT（会连带删改旧数据）。
// 词法：先按 MySQL 的规则切出字符串（'' "" ``，反斜杠和双写转义）和注释（-- 加空白、#、/* */），字符串里的 # 和 /* 不算注释；
//   /*! 和 /*+ （MySQL 会执行的注释、优化器提示）、DELIMITER 直接拦。
// --base-ref：已经在 staging 上的 V*.sql 不能改、不能删（Flyway 校验和会变，也等于偷偷改历史）。
// 确实要删的（极少），先交 Amos 审，再另想办法（例如新表 + 迁数据），不在这里开口子。
import { readdirSync, readFileSync, existsSync } from 'node:fs';
import { join, resolve, dirname, relative } from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const DEFAULT_DIR = join(ROOT, 'crm-app', 'src', 'main', 'resources', 'db', 'migration');
/** 只增表名单的唯一一份（crm-app 的 RuntimeGrants.APPEND_ONLY 启动时读同一个文件；PR #18 运维安全审查 🟢1） */
export const APPEND_ONLY_FILE = join(ROOT, 'crm-app', 'src', 'main', 'resources', 'db', 'append-only.json');
/** 从名单文件读：tables 必须是非空的表名数组，否则抛错（检查失败，不当成空名单放过） */
export function loadAppendOnly(text) {
  const j = JSON.parse(text);
  if (!j || !Array.isArray(j.tables) || j.tables.length === 0) throw new Error('append-only.json 的 tables 要是非空数组');
  for (const t of j.tables) if (typeof t !== 'string' || !/^[A-Za-z0-9_]{1,32}$/.test(t)) throw new Error(`append-only.json 里的表名不合法：${t}`);
  return new Set(j.tables);
}
/** 能加"拦改删"触发器的只增表 */
export const APPEND_ONLY = loadAppendOnly(readFileSync(APPEND_ONLY_FILE, 'utf8'));
const FORBIDDEN_IN_ADD = new Set(['DROP', 'MODIFY', 'CHANGE', 'RENAME', 'ALTER', 'TRUNCATE', 'REPLACE']);

/**
 * 切成语句，每条语句是 token 列表：{ t: 'word' | 'str' | 'ident' | 'punct', v }。
 * 出错（没闭合的字符串或注释、可执行注释）抛 Error。
 */
export function tokenize(sql) {
  const stmts = [];
  let cur = [];
  let i = 0;
  const n = sql.length;
  const push = (t, v) => cur.push({ t, v });
  while (i < n) {
    const c = sql[i];
    const c2 = sql.slice(i, i + 2);
    if (/\s/.test(c)) { i++; continue; }
    if (c2 === '/*') {
      if (sql[i + 2] === '!' || sql[i + 2] === '+') throw new Error('出现 /*! 或 /*+（MySQL 会执行的注释）');
      const end = sql.indexOf('*/', i + 2);
      if (end < 0) throw new Error('块注释没有闭合');
      i = end + 2;
      continue;
    }
    if (c === '#' || (c2 === '--' && (i + 2 >= n || /\s/.test(sql[i + 2])))) {
      const end = sql.indexOf('\n', i);
      i = end < 0 ? n : end + 1;
      continue;
    }
    if (c === "'" || c === '"' || c === '`') {
      let j = i + 1;
      let v = '';
      for (;;) {
        if (j >= n) throw new Error(`字符串或标识符没有闭合（从第 ${sql.slice(0, i).split('\n').length} 行起）`);
        if (sql[j] === '\\' && c !== '`') { v += sql[j + 1] ?? ''; j += 2; continue; }
        if (sql[j] === c) {
          if (sql[j + 1] === c) { v += c; j += 2; continue; }
          break;
        }
        v += sql[j++];
      }
      push(c === '`' ? 'ident' : 'str', v);
      i = j + 1;
      continue;
    }
    if (c === ';') {
      if (cur.length) stmts.push(cur);
      cur = [];
      i++;
      continue;
    }
    const m = /^[A-Za-z0-9_$]+/.exec(sql.slice(i, i + 256));
    if (m) {
      push('word', m[0]);
      i += m[0].length;
      continue;
    }
    push('punct', c);
    i++;
  }
  if (cur.length) stmts.push(cur);
  return stmts;
}

const W = (tok, ...words) => tok && tok.t === 'word' && words.includes(tok.v.toUpperCase());

/** 从 pos 读一个表名（可带库名、反引号），返回 { name: 最后一段小写, next } */
function readName(toks, pos) {
  let name = null;
  let p = pos;
  for (;;) {
    const tk = toks[p];
    if (!tk || (tk.t !== 'word' && tk.t !== 'ident')) break;
    name = tk.v.toLowerCase();
    p++;
    if (toks[p]?.t === 'punct' && toks[p].v === '.') { p++; continue; }
    break;
  }
  return { name, next: p };
}

/**
 * 审计表上 Amos 审过的索引（第 1 批 D3a，审计日志页 L12 翻页、按经办人筛；D3 方案"超出要求"第 6 条，Amos 12-10 同意）。
 * 只认名字和列都完全一样、不是 UNIQUE 的（UNIQUE 会让以后写审计失败），语句里不许再有别的东西（USING、注释选项、ALGORITHM……）。
 * 再加别的审计索引照样先交审，审过再列进来。
 */
export const AUDIT_INDEXES = new Map([
  ['idx_audit_at', 'at_utc'],
  ['idx_audit_actor_at', 'actor_type,actor_id,at_utc'],
]);

function auditIndexProblem(toks, namePos, on, next, unique) {
  const why = '改 audit_log 的结构（审计只增；要加索引先交审，审过的列进 AUDIT_INDEXES）';
  if (unique) return why;
  const idx = toks[namePos];
  if (!idx || (idx.t !== 'word' && idx.t !== 'ident') || namePos + 1 !== on) return why;
  const want = AUDIT_INDEXES.get(idx.v.toLowerCase());
  if (!want) return why;
  const rest = toks.slice(next);
  if (rest[0]?.v !== '(' || rest[rest.length - 1]?.v !== ')') return why;
  const inner = rest.slice(1, -1);
  if (inner.some((t) => t.t === 'punct' && t.v !== ',')) return why;
  const cols = inner.filter((t) => !(t.t === 'punct' && t.v === ',')).map((t) => (t.t === 'word' || t.t === 'ident' ? t.v.toLowerCase() : '?'));
  if (inner.length !== cols.length * 2 - 1) return why;
  return cols.join(',') === want ? null : why;
}

/** 按顶层逗号把 token 切成子句 */
function splitClauses(toks) {
  const out = [[]];
  let depth = 0;
  for (const tk of toks) {
    if (tk.t === 'punct' && tk.v === '(') depth++;
    if (tk.t === 'punct' && tk.v === ')') depth--;
    if (depth === 0 && tk.t === 'punct' && tk.v === ',') { out.push([]); continue; }
    out.at(-1).push(tk);
  }
  return out;
}

/** 只许"只增表拦改删"的触发器：BEFORE UPDATE / DELETE ON 只增表（APPEND_ONLY）FOR EACH ROW SIGNAL SQLSTATE '45000' [SET MESSAGE_TEXT = '字符串'] */
function checkTrigger(toks) {
  const why = '只许给只增的表（audit_log、approval_step、staff_notice、notice_read）加"拦改删"的触发器（BEFORE UPDATE / DELETE … FOR EACH ROW SIGNAL SQLSTATE \'45000\'）';
  const { name, next } = readName(toks, 2);
  if (!name) return 'CREATE TRIGGER 没有名字';
  let p = next;
  if (!W(toks[p], 'BEFORE') || !W(toks[p + 1], 'UPDATE', 'DELETE') || !W(toks[p + 2], 'ON')) return why;
  const tbl = readName(toks, p + 3);
  if (!APPEND_ONLY.has(tbl.name)) return why;
  p = tbl.next;
  if (!W(toks[p], 'FOR') || !W(toks[p + 1], 'EACH') || !W(toks[p + 2], 'ROW')) return why;
  if (!W(toks[p + 3], 'SIGNAL') || !W(toks[p + 4], 'SQLSTATE') || toks[p + 5]?.t !== 'str' || toks[p + 5].v !== '45000') return why;
  p += 6;
  if (p === toks.length) return null;
  if (W(toks[p], 'SET') && W(toks[p + 1], 'MESSAGE_TEXT') && toks[p + 2]?.v === '=' && toks[p + 3]?.t === 'str' && p + 4 === toks.length) return null;
  return why;
}

/** 一条语句的问题（没有问题返回 null） */
function checkStatement(toks) {
  const head = toks.slice(0, 3).map((t) => (t.t === 'word' ? t.v.toUpperCase() : t.v)).join(' ');
  if (W(toks[0], 'DELIMITER')) return '出现 DELIMITER';
  // 外键级联（运维安全复审遗留 🟡 c）：ON DELETE / ON UPDATE CASCADE、SET NULL 会在删改父表时连带删改别的表的旧数据，一律拦
  for (let k = 0; k < toks.length - 2; k++) {
    if (W(toks[k], 'ON') && W(toks[k + 1], 'DELETE', 'UPDATE') && (W(toks[k + 2], 'CASCADE') || (W(toks[k + 2], 'SET') && W(toks[k + 3], 'NULL', 'DEFAULT')))) {
      return `外键 ON ${toks[k + 1].v.toUpperCase()} ${toks[k + 2].v.toUpperCase()}${W(toks[k + 2], 'SET') ? ' ' + toks[k + 3].v.toUpperCase() : ''} 会连带删改旧数据（只许 RESTRICT / NO ACTION）`;
    }
  }
  if (W(toks[0], 'CREATE') && W(toks[1], 'TRIGGER')) return checkTrigger(toks);
  if (W(toks[0], 'CREATE')) {
    let p = 1;
    if (W(toks[p], 'TABLE')) {
      p++;
      if (W(toks[p], 'IF')) p += 3;
      const { name } = readName(toks, p);
      return name ? null : 'CREATE TABLE 没有表名';
    }
    const unique = W(toks[p], 'UNIQUE');
    if (unique) p++;
    if (W(toks[p], 'INDEX')) {
      const on = toks.findIndex((t) => W(t, 'ON'));
      const { name, next } = on > 0 ? readName(toks, on + 1) : {};
      if (name === 'audit_log') return auditIndexProblem(toks, p + 1, on, next, unique);
      return name ? null : 'CREATE INDEX 没有 ON 表名';
    }
    return `不在白名单里的 CREATE：${head}`;
  }
  if (W(toks[0], 'ALTER') && W(toks[1], 'TABLE')) {
    const { name, next } = readName(toks, 2);
    if (!name) return 'ALTER TABLE 没有表名';
    if (name === 'audit_log') return '改 audit_log 的表结构（审计只增；要加列先交审）';
    const clauses = splitClauses(toks.slice(next));
    for (const cl of clauses) {
      if (!W(cl[0], 'ADD')) return `ALTER TABLE ${name} 里有不是 ADD 的子句（只许加，不许删、改、改名）：${cl.slice(0, 3).map((t) => t.v).join(' ')}`;
      const bad = cl.find((t) => t.t === 'word' && FORBIDDEN_IN_ADD.has(t.v.toUpperCase()));
      if (bad) return `ALTER TABLE ${name} 的 ADD 子句里出现 ${bad.v.toUpperCase()}`;
    }
    return null;
  }
  if (W(toks[0], 'INSERT')) {
    let p = 1;
    while (W(toks[p], 'LOW_PRIORITY', 'DELAYED', 'HIGH_PRIORITY', 'IGNORE')) p++;
    if (!W(toks[p], 'INTO')) return 'INSERT 后面要跟 INTO';
    const { name } = readName(toks, p + 1);
    if (!name) return 'INSERT INTO 没有表名';
    for (let k = 0; k < toks.length - 1; k++) {
      if (W(toks[k], 'ON') && W(toks[k + 1], 'DUPLICATE')) return 'INSERT ... ON DUPLICATE KEY UPDATE 会改旧行';
    }
    return null;
  }
  return `不在白名单里的语句（只许 CREATE TABLE、CREATE INDEX、ALTER TABLE … ADD、INSERT INTO，和只增表拦改删的触发器）：${head}`;
}

export function checkSql(name, sql) {
  let stmts;
  try {
    stmts = tokenize(sql);
  } catch (e) {
    return [`${name}：${e.message}`];
  }
  const out = [];
  for (const s of stmts) {
    const why = checkStatement(s);
    if (why) out.push(`${name}：${why}`);
  }
  return out;
}

/** 已在基准上的迁移文件不能改、不能删。base / now：Map<文件名, 内容> */
export function checkImmutable(base, now) {
  const out = [];
  for (const [f, text] of base) {
    if (!/^V.*\.sql$/.test(f)) continue;
    if (!now.has(f)) out.push(`${f}：staging 上已有的迁移被删了`);
    else if (now.get(f) !== text) out.push(`${f}：staging 上已有的迁移被改了（只能新加 V 文件）`);
  }
  return out;
}

/** 基准上的迁移文件。取不到 ref 直接抛错（CI 失败）；ref 上确实没有这个目录才返回 null。 */
function baseFiles(ref, dir) {
  const rel = relative(ROOT, dir).split('\\').join('/');
  const git = (...a) => execFileSync('git', a, { cwd: ROOT, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
  try {
    git('rev-parse', '--verify', '-q', `${ref}^{commit}`);
  } catch {
    throw new Error(`取不到 ${ref}`);
  }
  if (!git('ls-tree', '--name-only', ref, '--', rel).trim()) return null;
  const m = new Map();
  for (const f of git('ls-tree', '--name-only', `${ref}:${rel}`).split('\n').filter((x) => x.endsWith('.sql'))) {
    m.set(f, git('show', `${ref}:${rel}/${f}`));
  }
  return m;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  const args = process.argv.slice(2);
  const bi = args.indexOf('--base-ref');
  const ref = bi >= 0 ? args.splice(bi, 2)[1] : null;
  const dir = args[0] ? resolve(args[0]) : DEFAULT_DIR;
  if (!existsSync(dir)) {
    console.log(`没有迁移目录：${dir}`);
    process.exit(1);
  }
  const files = readdirSync(dir).filter((f) => f.endsWith('.sql')).sort();
  const now = new Map(files.map((f) => [f, readFileSync(join(dir, f), 'utf8')]));
  const problems = files.flatMap((f) => checkSql(f, now.get(f)));
  if (ref) {
    const base = baseFiles(ref, dir);
    if (base === null) console.log(`${ref} 上还没有迁移目录，这次不查"已有迁移不能改"`);
    else problems.push(...checkImmutable(base, now));
  }
  if (problems.length) {
    console.log(`迁移脚本检查没有通过（${problems.length} 处）：`);
    for (const p of problems) console.log('- ' + p);
    process.exit(1);
  }
  console.log(`迁移脚本检查通过：${files.length} 个文件，只有建表、建索引、加列、插数据（和只增表拦改删的触发器）${ref ? `；${ref} 上已有的迁移没改` : ''}`);
}
