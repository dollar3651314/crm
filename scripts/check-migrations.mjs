#!/usr/bin/env node
// 迁移脚本检查（技术方案 13.2 只加不删；8.6 审计只增）。不依赖任何库。CI basic 跑。
// 用法：node scripts/check-migrations.mjs [迁移目录] [--base-ref origin/staging]
//
// 白名单（运维安全审查 🔴2：黑名单能绕过，改成只放行认识的语句）。每条语句只能是：
//   CREATE TABLE [IF NOT EXISTS] 表 (...)          （不许 TEMPORARY；建新表不伤旧数据）
//   CREATE [UNIQUE] INDEX 名 ON 表 (...)
//   ALTER TABLE 表 ADD ...[, ADD ...]              （每个子句都要以 ADD 开头；不许 DROP / CHANGE / RENAME / ALTER 列）
//   两个 Amos 明确同意的窄口子（2026-12-11，第 1 批 D3b PR #19），只为这两种情况，别的照拦：
//     UPDATE permission SET high_risk = 0|1 WHERE code = 'XX-00'   （给权限点改 ★，checkHighRiskUpdate）
//     ALTER TABLE mail_outbox MODIFY 列 更大的类型 ...             （只放宽、不缩小、不改能否为空，widenProblem；表名不带库名、大小写和原来建表时一样）
//   同名的表（不分大小写、带不带库名）只许建一次：再建会让"原来的定义"被伪造（PR #19 第 4 轮复审 🟡1）。
//   迁移文件名只认 Flyway 的版本迁移 V<版本>__<说明>.sql（R__ 可重复迁移、U__ 撤销迁移不许，复审 🟢2）。
//   INSERT INTO 表 ...                               （不许 ON DUPLICATE KEY UPDATE：那是改旧行）
//   对 audit_log（带不带库名都算）：只许 CREATE TABLE 和 INSERT（审计只增，第 1 批建表）。
//   CREATE TRIGGER 只认一种写法（第 1 批 B，技术方案 8.6）：给只增的表（audit_log、approval_step，后者 PR #17 运维安全审查 🟡5；staff_notice、notice_read，第 1 批 D3a）加"拦改删"的触发器——
//     CREATE TRIGGER 名 BEFORE UPDATE|DELETE ON 只增表 FOR EACH ROW SIGNAL SQLSTATE '45000' [SET MESSAGE_TEXT = '…']
//     触发器体里只有一条 SIGNAL，不能写别的（不能借触发器改别的表）；别的表、AFTER、INSERT 触发器一律拦；DROP TRIGGER 不在白名单。
//     窄口子（Amos 2026-12-21 同意，只限 deal_copy）：deal_copy_no_update（BEFORE UPDATE）、deal_copy_no_delete（BEFORE DELETE）两个，写法同上，见 DEAL_COPY_TRIGGERS。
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

/**
 * 迁移检查的窄口子（Amos 2026-12-21 同意，第 5 批 B5-2 PR #94）：成交副本 deal_copy 只追加，加两个"拦改删"触发器。
 * 只认这一张表、这两个名字、各自的事件（BEFORE UPDATE / BEFORE DELETE），触发器体照只增表一样只能是一条 SIGNAL SQLSTATE '45000'。
 * deal_copy 不进 append-only.json（那份名单还管运行账号权限、AppendOnlyTriggersTest）；别的表要加先交 Amos 审，审过再改这里。
 */
export const DEAL_COPY_TABLE = 'deal_copy';
export const DEAL_COPY_TRIGGERS = new Map([
  ['deal_copy_no_update', 'UPDATE'],
  ['deal_copy_no_delete', 'DELETE'],
]);

/** 只许"只增表拦改删"的触发器：BEFORE UPDATE / DELETE ON 只增表（APPEND_ONLY）FOR EACH ROW SIGNAL SQLSTATE '45000' [SET MESSAGE_TEXT = '字符串'] */
function checkTrigger(toks) {
  const why = '只许给只增的表（audit_log、approval_step、staff_notice、notice_read）加"拦改删"的触发器（BEFORE UPDATE / DELETE … FOR EACH ROW SIGNAL SQLSTATE \'45000\'）';
  const { name, next } = readName(toks, 2);
  if (!name) return 'CREATE TRIGGER 没有名字';
  let p = next;
  if (!W(toks[p], 'BEFORE') || !W(toks[p + 1], 'UPDATE', 'DELETE') || !W(toks[p + 2], 'ON')) return why;
  const tbl = readName(toks, p + 3);
  if (!APPEND_ONLY.has(tbl.name)) {
    // 窄口子：deal_copy 只追加（Amos 12-21 同意，只限这一张表）。表名、触发器名、事件三样都要和 DEAL_COPY_TRIGGERS 一字不差，都不许带库名
    const event = toks[p + 1].v.toUpperCase();
    if (!(tbl.name === DEAL_COPY_TABLE && tbl.next === p + 4 && next === 3 && DEAL_COPY_TRIGGERS.get(name) === event)) return why;
  }
  p = tbl.next;
  if (!W(toks[p], 'FOR') || !W(toks[p + 1], 'EACH') || !W(toks[p + 2], 'ROW')) return why;
  if (!W(toks[p + 3], 'SIGNAL') || !W(toks[p + 4], 'SQLSTATE') || toks[p + 5]?.t !== 'str' || toks[p + 5].v !== '45000') return why;
  p += 6;
  if (p === toks.length) return null;
  if (W(toks[p], 'SET') && W(toks[p + 1], 'MESSAGE_TEXT') && toks[p + 2]?.v === '=' && toks[p + 3]?.t === 'str' && p + 4 === toks.length) return null;
  return why;
}

// ---- Amos 明确同意的两个窄口子（第 1 批 D3b PR #19，2026-12-11 Amos 回复"都按默认"）----
// 只为这两种情况开，别的 UPDATE / MODIFY 照样拦；要再开口子先交 Amos 审，审过再改这里。

/**
 * 口子 1：给权限点改 ★（运维安全审查 🟡1，XT-06 标 ★，说明书 31 由产品更新）。只认这一种写法：
 *   UPDATE permission SET high_risk = 0|1 WHERE code = '两个大写字母-两位数字'
 * 表名不带库名，只改 high_risk 一列，条件只有 code = 一个字面量；别的列、别的表、没 WHERE、LIKE / IN、子查询、多条件一律拦。
 */
export const HIGH_RISK_UPDATE_WHY = '只许 UPDATE permission SET high_risk = 0 或 1 WHERE code = \'XX-00\'（Amos 同意的唯一一种 UPDATE）';
function checkHighRiskUpdate(toks) {
  const why = HIGH_RISK_UPDATE_WHY;
  const word = (tk, v) => tk && (tk.t === 'word' || tk.t === 'ident') && tk.v.toLowerCase() === v;
  if (toks.length !== 10) return why;
  if (!word(toks[1], 'permission')) return why;
  if (!W(toks[2], 'SET') || !word(toks[3], 'high_risk') || toks[4].t !== 'punct' || toks[4].v !== '=') return why;
  if (toks[5].t !== 'word' || !/^[01]$/.test(toks[5].v)) return why;
  if (!W(toks[6], 'WHERE') || !word(toks[7], 'code') || toks[8].t !== 'punct' || toks[8].v !== '=') return why;
  if (toks[9].t !== 'str' || !/^[A-Z]{2}-\d{2}$/.test(toks[9].v)) return why;
  return null;
}

/**
 * 口子 2：只放宽、不缩小的 MODIFY，只在 WIDEN_TABLES 里的表（发件箱装不下长邮件，测试审查 🔴1）。
 *   ALTER TABLE mail_outbox MODIFY [COLUMN] 列 新类型 [NOT NULL | NULL] [COMMENT '…']
 * 新类型只能比原来大：VARCHAR(n) → 更大的 VARCHAR / TEXT / MEDIUMTEXT；TEXT → MEDIUMTEXT / LONGTEXT。
 * 原来的定义从前面的迁移（CREATE TABLE、ADD COLUMN）里读；能不能为空必须和原来一样（MODIFY 不写 NOT NULL 会变成可以为空），
 * 不许写 DEFAULT、字符集、排序规则、位置（FIRST / AFTER）等任何别的东西；原来带 DEFAULT、字符集、排序规则的列不许 MODIFY（MODIFY 会把它们丢掉）。
 */
export const WIDEN_TABLES = new Set(['mail_outbox']);
const WIDER = { VARCHAR: ['VARCHAR', 'TEXT', 'MEDIUMTEXT'], TEXT: ['MEDIUMTEXT', 'LONGTEXT'] };
const COLUMN_SKIP = new Set(['PRIMARY', 'KEY', 'INDEX', 'UNIQUE', 'CONSTRAINT', 'FOREIGN', 'FULLTEXT', 'SPATIAL', 'CHECK']);
const COLUMN_EXTRA = new Set(['DEFAULT', 'CHARACTER', 'CHARSET', 'COLLATE', 'GENERATED', 'AS', 'AUTO_INCREMENT', 'ON', 'BINARY', 'SRID', 'VISIBLE', 'INVISIBLE', 'STORAGE', 'COLUMN_FORMAT']);

/** 读一个列定义（从列名开始）：{ col, type, size, notNull, extra }；读不懂返回 null */
function readColumn(cl) {
  const nameTk = cl[0];
  if (!nameTk || (nameTk.t !== 'word' && nameTk.t !== 'ident')) return null;
  const typeTk = cl[1];
  if (!typeTk || typeTk.t !== 'word') return null;
  let p = 2;
  let size = null;
  if (cl[p]?.v === '(') {
    if (cl[p + 1]?.t !== 'word' || !/^\d+$/.test(cl[p + 1].v) || cl[p + 2]?.v !== ')') return { col: nameTk.v.toLowerCase(), type: typeTk.v.toUpperCase(), size: null, notNull: false, extra: true, rest: cl.slice(p) };
    size = Number(cl[p + 1].v);
    p += 3;
  }
  const rest = cl.slice(p);
  let notNull = false;
  let extra = false;
  for (let k = 0; k < rest.length; k++) {
    if (W(rest[k], 'NOT') && W(rest[k + 1], 'NULL')) notNull = true;
    if (rest[k].t === 'word' && COLUMN_EXTRA.has(rest[k].v.toUpperCase())) extra = true;
  }
  return { col: nameTk.v.toLowerCase(), type: typeTk.v.toUpperCase(), size, notNull, extra, rest };
}

/** 表名原样（最后一段，不转小写）和带没带库名 */
function tableRef(toks, pos) {
  const { name, next } = readName(toks, pos);
  if (!name) return { name, raw: null, qualified: false, next };
  let dots = 0;
  for (let k = pos; k < next; k++) if (toks[k].t === 'punct' && toks[k].v === '.') dots++;
  return { name, raw: toks[next - 1].v, qualified: dots > 0, next };
}

/** 把一条语句里建的表、加的列记进 schema（Map<表, Map<列, 定义>>），给后面的 MODIFY 核对用 */
export function recordSchema(toks, schema) {
  if (W(toks[0], 'CREATE') && W(toks[1], 'TABLE')) {
    let p = 2;
    if (W(toks[p], 'IF')) p += 3;
    const { name, next, raw, qualified } = tableRef(toks, p);
    // 已经记过的表不覆盖（复审 🟡1：CREATE TABLE IF NOT EXISTS 同名表在 MySQL 里不生效，覆盖了就等于伪造了原来的定义；checkStatement 也会拦）
    if (!name || toks[next]?.v !== '(' || schema.has(name)) return;
    let depth = 0;
    let end = next;
    for (; end < toks.length; end++) {
      if (toks[end].v === '(' && toks[end].t === 'punct') depth++;
      if (toks[end].v === ')' && toks[end].t === 'punct' && --depth === 0) break;
    }
    const cols = new Map();
    for (const cl of splitClauses(toks.slice(next + 1, end))) {
      if (!cl[0] || (cl[0].t === 'word' && COLUMN_SKIP.has(cl[0].v.toUpperCase()))) continue;
      const c = readColumn(cl);
      if (c) cols.set(c.col, c);
    }
    cols.raw = raw;
    cols.qualified = qualified;
    schema.set(name, cols);
    return;
  }
  if (W(toks[0], 'ALTER') && W(toks[1], 'TABLE')) {
    const { name, next, raw, qualified } = tableRef(toks, 2);
    const cols = schema.get(name);
    // 只有写法和原来建表时一模一样（不带库名、大小写一样）才是同一张表；别的写法可能是另一张表，不记
    if (!cols || qualified || cols.qualified || raw !== cols.raw) return;
    for (const cl of splitClauses(toks.slice(next))) {
      if (W(cl[0], 'ADD')) {
        const body = W(cl[1], 'COLUMN') ? cl.slice(2) : cl.slice(1);
        if (body[0]?.t === 'word' && COLUMN_SKIP.has(body[0].v.toUpperCase())) continue;
        const c = readColumn(body);
        if (c) cols.set(c.col, c);
      } else if (W(cl[0], 'MODIFY')) {
        const c = readColumn(W(cl[1], 'COLUMN') ? cl.slice(2) : cl.slice(1));
        if (c) cols.set(c.col, c);
      }
    }
  }
}

/** 一个 MODIFY 子句的问题（没问题返回 null）。schema 没给或找不到原来的列一律拦 */
function widenProblem(table, cl, schema, ref) {
  const pre = `ALTER TABLE ${table} MODIFY`;
  if (!WIDEN_TABLES.has(table)) return `ALTER TABLE ${table} 里有不是 ADD 的子句（只许加，不许删、改、改名；只放宽的 MODIFY 只许用在 ${[...WIDEN_TABLES].join('、')}）`;
  // 复审 🟡1：只认不带库名、大小写和原来 CREATE TABLE 一样的表名（Linux 上 MAIL_OUTBOX、other.mail_outbox 是别的表）
  if (ref.qualified) return `${pre}：表名不能带库名（只放宽的 MODIFY 只认和原来建表时一样的写法）`;
  const tbl = schema?.get(table);
  if (tbl && (tbl.qualified || tbl.raw !== ref.raw)) return `${pre}：表名要和原来建表时一样（原来写的是 ${tbl.raw}）`;
  const body = W(cl[1], 'COLUMN') ? cl.slice(2) : cl.slice(1);
  const now = readColumn(body);
  if (!now) return `${pre} 读不懂`;
  const old = schema?.get(table)?.get(now.col);
  if (!old) return `${pre} ${now.col}：前面的迁移里找不到这一列原来的定义`;
  if (old.extra) return `${pre} ${now.col}：原来的列带 DEFAULT、字符集或别的属性，MODIFY 会把它们丢掉`;
  if (!(WIDER[old.type] || []).includes(now.type)) return `${pre} ${now.col}：${old.type} 只能放宽成 ${(WIDER[old.type] || ['（不许改）']).join(' / ')}，不能改成 ${now.type}`;
  if (now.type === 'VARCHAR' && !(now.size > old.size)) return `${pre} ${now.col}：VARCHAR(${old.size}) 只能改大，不能改成 VARCHAR(${now.size ?? '?'})`;
  if (now.type !== 'VARCHAR' && now.size !== null) return `${pre} ${now.col}：${now.type} 不写长度`;
  // 剩下只许 [NOT NULL | NULL] [COMMENT '…']，能不能为空和原来一样
  let r = now.rest;
  let notNull = false;
  if (W(r[0], 'NOT') && W(r[1], 'NULL')) { notNull = true; r = r.slice(2); } else if (W(r[0], 'NULL')) r = r.slice(1);
  if (W(r[0], 'COMMENT') && r[1]?.t === 'str') r = r.slice(2);
  if (r.length) return `${pre} ${now.col}：只许写新类型、NOT NULL / NULL、COMMENT，多了 ${r.slice(0, 3).map((t) => t.v).join(' ')}`;
  if (notNull !== old.notNull) return `${pre} ${now.col}：能不能为空要和原来一样（原来${old.notNull ? ' NOT NULL' : '可以为空'}）`;
  return null;
}

/** 一条语句的问题（没有问题返回 null） */
function checkStatement(toks, schema) {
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
      if (!name) return 'CREATE TABLE 没有表名';
      // 复审 🟡1：同名表（不分大小写、带不带库名、带不带 IF NOT EXISTS）前面的迁移已经建过，再建一次要么不生效、要么是另一张同名表，都会让检查记错原来的定义
      if (schema?.has(name)) return `CREATE TABLE ${name}：前面的迁移已经建过同名的表（IF NOT EXISTS 在 MySQL 里不生效；大小写不同、带库名的是另一张表），不许再建`;
      return null;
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
    const ref = tableRef(toks, 2);
    const { name, next } = ref;
    if (!name) return 'ALTER TABLE 没有表名';
    if (name === 'audit_log') return '改 audit_log 的表结构（审计只增；要加列先交审）';
    const clauses = splitClauses(toks.slice(next));
    for (const cl of clauses) {
      if (W(cl[0], 'MODIFY')) {
        const w = widenProblem(name, cl, schema, ref);
        if (w) return w;
        continue;
      }
      if (!W(cl[0], 'ADD')) return `ALTER TABLE ${name} 里有不是 ADD 的子句（只许加，不许删、改、改名）：${cl.slice(0, 3).map((t) => t.v).join(' ')}`;
      const bad = cl.find((t) => t.t === 'word' && FORBIDDEN_IN_ADD.has(t.v.toUpperCase()));
      if (bad) return `ALTER TABLE ${name} 的 ADD 子句里出现 ${bad.v.toUpperCase()}`;
    }
    return null;
  }
  if (W(toks[0], 'UPDATE')) return checkHighRiskUpdate(toks);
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
  return `不在白名单里的语句（只许 CREATE TABLE、CREATE INDEX、ALTER TABLE … ADD、INSERT INTO，只增表拦改删的触发器，和 Amos 同意的两个窄口子）：${head}`;
}

/** schema：前面迁移建的表和列（recordSchema 记的），给只放宽的 MODIFY 核对原来的定义；不给就不认任何 MODIFY。检查完会把这个文件的建表、加列也记进去 */
export function checkSql(name, sql, schema = new Map()) {
  let stmts;
  try {
    stmts = tokenize(sql);
  } catch (e) {
    return [`${name}：${e.message}`];
  }
  const out = [];
  for (const s of stmts) {
    const why = checkStatement(s, schema);
    if (why) out.push(`${name}：${why}`);
    recordSchema(s, schema);
  }
  return out;
}

/** 文件名只认版本迁移 V<数字>[._<数字>]__<说明>.sql（复审 🟢2：R__ 可重复迁移 Flyway 最后才跑、每次内容变了就重跑，U__ 是撤销迁移，都不在这套"只加不删"的检查里） */
export function fileNameProblem(f) {
  return /^V\d+(?:[._]\d+)*__[^/\\]+\.sql$/.test(f) ? null : `${f}：迁移文件名只许 V<版本>__<说明>.sql（不许 R__ 可重复迁移、U__ 撤销迁移或别的名字）`;
}

/** 按 Flyway 的版本号排（V10 在 V9 后面），只放宽的 MODIFY 要按顺序读前面的列定义 */
export function byVersion(a, b) {
  const v = (f) => (/^V(\d+(?:[._]\d+)*)__/.exec(f)?.[1] ?? '').split(/[._]/).map(Number);
  const x = v(a), y = v(b);
  for (let k = 0; k < Math.max(x.length, y.length); k++) {
    const d = (x[k] ?? -1) - (y[k] ?? -1);
    if (d) return d;
  }
  return a.localeCompare(b);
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

/** 主版本号（V22__x.sql → 22，V22_1__x.sql → 22） */
const major = (f) => Number(/^V(\d+)/.exec(f)?.[1]);

/**
 * 预留迁移号（db/migration-reserved.json，2026-12-16：第 3 批任务书 v2 给外包排了 V21～V27，我方 PR #42 又占了 V21，
 * 《任务书没对照最新仓库和预检核对》已升做法 06 还犯 → C165 ③ 改机器检查）。
 * 比基准新加的迁移：分支名以 outsource/ 开头的（外包）不管；我方的不许用预留号，也不许大于还没合进来的预留号（Flyway 不许乱序，
 * 测试服已跑过大号再来小号会启动失败）。要加就先改预留表、通知外包新号，审查看得见。
 * baseNames / nowNames：文件名集合；reserved：{ "22": "外包 B3-1", ... }；headRef：分支名（CI 里是 GITHUB_HEAD_REF）。
 */
export function checkReserved(baseNames, nowNames, reserved, headRef) {
  if (/^outsource\//.test(headRef ?? '')) return [];
  const merged = new Set([...baseNames].map(major));
  const open = Object.keys(reserved).map(Number).filter((v) => !merged.has(v));
  const out = [];
  for (const f of nowNames) {
    if (baseNames.has(f) || !/^V\d/.test(f)) continue;
    const v = major(f);
    if (reserved[v] !== undefined) out.push(`${f}：V${v} 预留给${reserved[v]}（db/migration-reserved.json）；我方要加迁移先改预留表、通知外包新号`);
    else {
      const lower = open.filter((r) => r < v).sort((x, y) => x - y)[0];
      if (lower !== undefined) out.push(`${f}：V${lower} 预留给${reserved[lower]}、还没合进来，我方不能用更大的号（Flyway 不许乱序）；先改预留表、通知外包新号`);
    }
  }
  return out;
}

/** 新加的迁移版本必须大于基准上最大的版本（PR #44 审查 🟡1：V22 合进来后再加 V21_1 会让 Flyway 乱序，测试服启动失败）。所有分支都管 */
export function checkNewerThanBase(baseNames, nowNames) {
  const old = [...baseNames].filter((f) => /^V\d/.test(f)).sort(byVersion);
  const top = old[old.length - 1];
  if (!top) return [];
  return [...nowNames].filter((f) => !baseNames.has(f) && /^V\d/.test(f) && byVersion(f, top) < 0).map((f) => `${f}：新迁移的版本要大于基准上最大的 ${top}（Flyway 不许乱序）`);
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
  const oi = args.indexOf('--outsource');
  const outsource = oi >= 0 && Boolean(args.splice(oi, 1));
  const dir = args[0] ? resolve(args[0]) : DEFAULT_DIR;
  if (!existsSync(dir)) {
    console.log(`没有迁移目录：${dir}`);
    process.exit(1);
  }
  const files = readdirSync(dir).filter((f) => f.endsWith('.sql')).sort(byVersion);
  const now = new Map(files.map((f) => [f, readFileSync(join(dir, f), 'utf8')]));
  const schema = new Map();
  const problems = files.map(fileNameProblem).filter(Boolean);
  problems.push(...files.flatMap((f) => checkSql(f, now.get(f), schema)));
  if (ref) {
    const base = baseFiles(ref, dir);
    if (base === null) console.log(`${ref} 上还没有迁移目录，这次不查"已有迁移不能改"`);
    else {
      problems.push(...checkImmutable(base, now));
      problems.push(...checkNewerThanBase(new Set(base.keys()), new Set(now.keys())));
      // 预留表读基准上的那份（PR #44 审查 🟡2：同一个 PR 里删预留项再占号骗不过）；工作区改了表只提示
      const rel = relative(ROOT, join(dirname(dir), 'migration-reserved.json')).split('\\').join('/');
      let baseTable = null;
      try {
        baseTable = execFileSync('git', ['show', `${ref}:${rel}`], { cwd: ROOT, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] });
      } catch {
        baseTable = null;
      }
      const rf = join(ROOT, rel);
      const table = baseTable ?? (existsSync(rf) ? readFileSync(rf, 'utf8') : null);
      if (baseTable !== null && existsSync(rf) && readFileSync(rf, 'utf8') !== baseTable) console.log(`注意：本分支改了 ${rel}，这次按 ${ref} 上的那份查；改预留表要通知外包新号`);
      const reserved = table ? JSON.parse(table).reserved ?? {} : {};
      const head = outsource ? 'outsource/precheck' : process.env.GITHUB_HEAD_REF || execFileSync('git', ['rev-parse', '--abbrev-ref', 'HEAD'], { cwd: ROOT, encoding: 'utf8' }).trim();
      problems.push(...checkReserved(new Set(base.keys()), new Set(now.keys()), reserved, head));
    }
  }
  if (problems.length) {
    console.log(`迁移脚本检查没有通过（${problems.length} 处）：`);
    for (const p of problems) console.log('- ' + p);
    process.exit(1);
  }
  console.log(`迁移脚本检查通过：${files.length} 个文件，只有建表、建索引、加列、插数据（和只增表拦改删的触发器、Amos 同意的窄口子：权限点改 ★、mail_outbox 放宽、deal_copy 只追加触发器）${ref ? `；${ref} 上已有的迁移没改` : ''}`);
}
