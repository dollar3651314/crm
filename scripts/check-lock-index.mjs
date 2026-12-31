#!/usr/bin/env node
// 加锁读按非唯一列找行、表上又有两个以上能用的二级索引时，必须 FORCE INDEX（crm-lock-index-check#1；C165 ③：
//   《锁顺序不一致对调操作死锁》已升机器检查（LockOrder），#223 又犯了一次——AlertRecipientRepo 锁一类那一句没指定索引，
//   优化器按统计信息在 uk_alert_recipient 和 idx_alert_recipient_cat 之间换，两个并发删除各走一个索引，锁的顺序不同 → 死锁，
//   CI 上 AlertRecipientTest.AC_08_56 偶发 409 STATE_CHANGED）。CI basic 跑：
//   node scripts/check-lock-index.mjs --base-ref origin/staging
//
// 规则：crm-app/src/main/java 里每一条加锁读（SELECT … FOR UPDATE / FOR SHARE / LOCK IN SHARE MODE），对它锁的每一张表
//   （有 OF 就是 OF 后面的别名，没有就是 FROM / JOIN 里的全部表）：
//   ① 条件（WHERE 和 JOIN … ON，同一层，不进子查询）里用到这张表的列，叫"用到的列"；和 = / IN / <=> 挨着的叫"等值列"；
//   ② 主键或某个唯一索引的列全是等值列 → 按唯一键取一行，不管；
//   ③ 否则数"能用的二级索引"：第一列在"用到的列"里的二级索引（含外键自动建的索引）。有两个以上、这张表又没写 FORCE INDEX → 报，
//      提示文件、行号、语句开头、这几个索引，建议用哪个（和条件列前缀对上最多的那个；一样多就都列出来，按别的并发路径选同一个）。
//   表结构从 crm-app/src/main/resources/db/migration 的 Flyway 迁移按版本顺序推出来（CREATE TABLE、ALTER TABLE … ADD KEY / UNIQUE / CONSTRAINT …
//   FOREIGN KEY、CREATE [UNIQUE] INDEX；外键没有现成索引打头时 InnoDB 自动建一个，之后有了能替它的索引就删掉，这里照样推）。
//   认不出锁的是哪张表（FROM 后面是变量、别的文件的常量）、或者表在迁移里找不到 → 也报（宁可多报），要么改写成能认出来的，要么进例外名单。
// 例外名单 EXEMPT（下面）：键是"文件#表#语句指纹"（语句去掉空白、转小写后的 SHA-256 前 12 位；--list 打印每条加锁读的键），值是理由（至少 10 个字）。
//   名单只许变短：和 --base-ref 那一版的 EXEMPT（用 TypeScript 编译器 API 读）比，多出来的键、改了理由的键直接报；base 上还没有本脚本 = 第一次引入（只查格式）；
//   每一条都要还命中一条加锁读，命中不了（语句改了、删了、补了 FORCE INDEX）就报"删掉这一行"。
// UPDATE / DELETE（crm-a-batch#3#3，#291 审查 🟡1：孤儿导入事务里两条 UPDATE 按 (party, diff_type, ref_no) 找行，走不上索引，
//   data_locks 1040 个行锁 = 整张 recon_diff，别的会话改无关差异行等锁超时）：UPDATE 和 DELETE 找行时扫过的行都加锁，所以也算"加锁"：
//   ④ 改的表按上面 ②③ 判（两个以上能用的二级索引要 FORCE INDEX，UPDATE 单表可以写 UPDATE t FORCE INDEX (…) SET …）；
//   ⑤ 另外：找行条件的列没有一个是主键或任何索引的第一列（含没有 WHERE）→ 扫全表、锁全表，报。改法：带上唯一键的列、加索引并钉死、或事务外先查出主键。
//   例外另一张名单 EXEMPT_DML（同样只许变短；base 上的脚本还不查 UPDATE / DELETE 时没有这张名单 = 第一次引入，已经查了却找不到 = 改名或删掉，直接报）。不到 3 个词的字符串（"update --resume"、权限名 "UPDATE"）不当 SQL。
//   ⑤ 只管 UPDATE / DELETE；拦不了：INSERT … ON DUPLICATE KEY UPDATE、INSERT … SELECT 读源表的锁；条件写成函数（DATE(col) = ?）照样算"走得上"。
// 扫哪些文件：crm-app/src/main/java 下的 .java（测试代码里的加锁读是闸门，不管）。
// 怎么认一条 SQL：用 check-test-sql-type.mjs 的 javaStatements（字符串字面量和 + 连起来、同文件 final String 常量代进去、String.format 的 %s）。
//   SQL 文本用同一个文件的 sqlTokens（去掉注释和引号字面量，按词，不分大小写）。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：FOR SHARE / LOCK IN SHARE MODE / NOWAIT / SKIP LOCKED、大写和反引号、别名和 AS、条件拆在几段字面量和同文件常量里、
//     JOIN … ON 里的列、OF 只锁一张表、USE INDEX / IGNORE INDEX（不算钉死）、FORCE INDEX 写在别的表上、FROM 后面认不出表、迁移里后加的索引、
//     外键自动建的索引、例外名单加一条、例外名单的条目不再命中。
//   拦不了（只能靠审查）：表名、条件列是变量或别的文件的常量拼出来的（条件列认不全会少报）；只有一个二级索引但优化器还会改走主键
//     （#186 ApprovalRepo 那种 ORDER BY id 走 PRIMARY，规则只数二级索引）；子查询里的加锁读按它自己那一层算；不经过 JdbcTemplate 字符串的查法；
//     迁移以外改的索引（手工 ALTER、存储过程）；索引在、但列的类型让它用不上；先在一个 PR 删掉本脚本合进 staging、下一个 PR 再加回带例外的（同 check-scan-registry）。
//   表结构推得对不对：crm-lock-index-check#1 拿迁移跑完的测试库 information_schema.STATISTICS / COLUMNS 逐行核对过（索引 292 行、列 990 行一致）；
//     以后迁移出现新写法推错了，会表现为漏报或误报，--list 打印每条加锁读的判断，可对着 EXPLAIN 查。
//   误报（宁可多报）：条件列在 OR 里、包在函数里也算"用到"；这种情况补 FORCE INDEX，或进例外名单写清理由。
// 用法：node scripts/check-lock-index.mjs [--base-ref origin/staging]（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import ts from 'typescript';
import { javaConstantExprs, javaStatements, sqlTokens } from './check-test-sql-type.mjs';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const MAIN = 'crm-app/src/main/java';
export const MIGRATIONS = 'crm-app/src/main/resources/db/migration';
export const SELF = 'scripts/check-lock-index.mjs';

/**
 * 例外名单：只许变短。键 = 文件#表#语句指纹（fingerprint()），值 = 理由。
 */
export const EXEMPT = {};

/**
 * UPDATE / DELETE 的例外名单（crm-a-batch#3#3 加进来的规则，#291 审查 🟡1）：只许变短；base 上的脚本还不查 UPDATE / DELETE（没有 isDml）时没有这个名单 = 第一次引入（只查格式）；已经查了却找不到 = 被改名或删掉，直接报（#291 复审 🟡2）。
 * 键、值的写法同 EXEMPT。
 */
export const EXEMPT_DML = {
  'crm-app/src/main/java/app/crm/mtsync/internal/MtSyncService.java#mt_symbol#da5f2748ba27':
    '本来就要扫整张品种表：每轮同步把这一轮 MT5 没给的品种标删除；品种表几百行、只有同步写（同步单实例且拿着同步锁），不和别的事务抢行锁',
};

// ---------------------------------------------------------------- 表结构（从迁移推）

const KEYWORDS_COLDEF_END = new Set(['primary', 'unique', 'key', 'index', 'constraint', 'foreign', 'check', 'fulltext', 'spatial']);

/** 记号切成语句（按分号，忽略括号里的） */
function statements(toks) {
  const out = [];
  let cur = [];
  for (const t of toks) {
    if (t.op === ';') {
      if (cur.length) out.push(cur);
      cur = [];
    } else cur.push(t);
  }
  if (cur.length) out.push(cur);
  return out;
}

/** 从 k（指向左括号）读一组括号里的列名：[cols, 右括号后面的下标]。col(10) 的前缀长度、ASC / DESC 去掉 */
function colList(toks, k) {
  const cols = [];
  let j = k + 1;
  let depth = 0;
  let expectName = true;
  for (; j < toks.length; j++) {
    const t = toks[j];
    if (t.op === '(') depth++;
    else if (t.op === ')') {
      if (depth === 0) break;
      depth--;
    } else if (depth === 0 && t.op === ',') expectName = true;
    else if (depth === 0 && expectName && t.w !== undefined) {
      cols.push(t.w);
      expectName = false;
    }
  }
  return [cols, j + 1];
}

/** 把一个顶层逗号分开的定义列表切开 */
function splitTop(toks) {
  const parts = [];
  let cur = [];
  let depth = 0;
  for (const t of toks) {
    if (t.op === '(') depth++;
    if (t.op === ')') depth--;
    if (depth === 0 && t.op === ',') {
      parts.push(cur);
      cur = [];
    } else cur.push(t);
  }
  if (cur.length) parts.push(cur);
  return parts;
}

function table(schema, name) {
  if (!schema.has(name)) schema.set(name, { name, columns: new Set(), indexes: [] });
  return schema.get(name);
}

/** 加一个索引；显式索引能替代外键自动建的索引时，把自动建的删掉（InnoDB 的做法） */
function addIndex(t, idx) {
  if (!idx.auto) {
    t.indexes = t.indexes.filter((x) => !(x.auto && startsWith(idx.cols, x.cols)));
  }
  t.indexes.push(idx);
}

const startsWith = (cols, prefix) => prefix.length <= cols.length && prefix.every((c, i) => cols[i] === c);

/** 外键：没有索引以这几列打头就自动建一个（名字用约束名） */
function addForeignKey(t, name, cols) {
  if (t.indexes.some((x) => startsWith(x.cols, cols))) return;
  addIndex(t, { name: name || `fk_${cols.join('_')}`, cols, unique: false, primary: false, auto: true });
}

/** 一条定义（CREATE TABLE 里的一项，或 ALTER TABLE ADD 后面的一项）：索引、约束、列 */
function definition(t, d, inCreate) {
  if (!d.length) return;
  let k = 0;
  let cname = null;
  if (d[k].w === 'constraint') {
    k++;
    if (d[k] && d[k].w !== undefined && !['primary', 'unique', 'foreign', 'check'].includes(d[k].w)) cname = d[k++].w;
  }
  const w = d[k]?.w;
  if (w === 'primary') {
    const p = d.findIndex((x, i) => i > k && x.op === '(');
    const [cols] = colList(d, p);
    addIndex(t, { name: 'PRIMARY', cols, unique: true, primary: true });
    return;
  }
  if (w === 'unique' || w === 'key' || w === 'index' || w === 'fulltext' || w === 'spatial') {
    const p = d.findIndex((x, i) => i > k && x.op === '(');
    let name = null;
    for (let i = k + 1; i < p; i++) if (d[i].w !== undefined && !['key', 'index', 'using', 'btree', 'hash'].includes(d[i].w)) name = name ?? d[i].w;
    const [cols] = colList(d, p);
    if (w === 'fulltext' || w === 'spatial') return; // 加锁读用不上
    addIndex(t, { name: name || cols[0], cols, unique: w === 'unique', primary: false });
    return;
  }
  if (w === 'foreign') {
    const p = d.findIndex((x, i) => i > k && x.op === '(');
    let name = cname;
    for (let i = k + 2; i < p; i++) if (d[i].w !== undefined) name = name ?? d[i].w;
    const [cols] = colList(d, p);
    addForeignKey(t, name, cols);
    return;
  }
  if (w === 'check') return;
  if (w === 'column') k++;
  // 列定义：名字 类型 …；行内 PRIMARY KEY / UNIQUE
  const col = d[k]?.w;
  if (!col || (inCreate && KEYWORDS_COLDEF_END.has(col))) return;
  t.columns.add(col);
  for (let i = k + 1; i < d.length; i++) {
    if (d[i].w === 'primary' && d[i + 1]?.w === 'key') addIndex(t, { name: 'PRIMARY', cols: [col], unique: true, primary: true });
    else if (d[i].w === 'unique') addIndex(t, { name: col, cols: [col], unique: true, primary: false });
    else if (d[i].w === 'references') addForeignKey(t, null, [col]);
  }
}

/** 一条迁移语句 */
function migrationStatement(schema, s) {
  const w = (i) => s[i]?.w;
  if (w(0) === 'create' && (w(1) === 'table' || (w(1) === 'temporary' && w(2) === 'table'))) {
    let k = w(1) === 'table' ? 2 : 3;
    if (w(k) === 'if') k += 3;
    const name = w(k);
    const p = s.findIndex((x, i) => i > k && x.op === '(');
    if (!name || p < 0) return;
    if (s[k + 1]?.w === 'like') {
      const src = schema.get(s[k + 2]?.w);
      if (src) schema.set(name, { name, columns: new Set(src.columns), indexes: src.indexes.map((x) => ({ ...x })) });
      return;
    }
    let depth = 0;
    let e = p;
    for (; e < s.length; e++) {
      if (s[e].op === '(') depth++;
      if (s[e].op === ')' && --depth === 0) break;
    }
    const t = table(schema, name);
    for (const d of splitTop(s.slice(p + 1, e))) definition(t, d, true);
    return;
  }
  if (w(0) === 'create' && (w(1) === 'index' || (w(1) === 'unique' && w(2) === 'index'))) {
    const unique = w(1) === 'unique';
    const k = unique ? 3 : 2;
    const name = w(k);
    const on = s.findIndex((x) => x.w === 'on');
    const tn = w(on + 1);
    const p = s.findIndex((x, i) => i > on && x.op === '(');
    if (!tn || p < 0) return;
    const [cols] = colList(s, p);
    addIndex(table(schema, tn), { name, cols, unique, primary: false });
    return;
  }
  if (w(0) === 'alter' && w(1) === 'table') {
    const t = table(schema, w(2));
    for (const part of splitTop(s.slice(3))) {
      if (part[0]?.w === 'add') definition(t, part.slice(1), false);
      else if (part[0]?.w === 'drop' && (part[1]?.w === 'index' || part[1]?.w === 'key')) t.indexes = t.indexes.filter((x) => x.name !== part[2]?.w);
      else if (part[0]?.w === 'drop' && part[1]?.w === 'primary') t.indexes = t.indexes.filter((x) => !x.primary);
    }
    return;
  }
  if (w(0) === 'drop' && w(1) === 'index') {
    const on = s.findIndex((x) => x.w === 'on');
    const t = schema.get(w(on + 1));
    if (t) t.indexes = t.indexes.filter((x) => x.name !== w(2));
  }
}

/** 迁移文件名里的版本号（V12__x.sql → [12]；V1_2__x.sql → [1, 2]） */
function version(file) {
  const v = file.slice(1, file.indexOf('__'));
  return v.replaceAll('.', '_').split('_').map(Number);
}
const byVersion = (a, b) => {
  const x = version(a);
  const y = version(b);
  for (let i = 0; i < Math.max(x.length, y.length); i++) if ((x[i] ?? 0) !== (y[i] ?? 0)) return (x[i] ?? 0) - (y[i] ?? 0);
  return 0;
};

/** files：{ 文件名: SQL }（V*.sql）→ Map<表名, { columns, indexes }> */
export function schemaFrom(files) {
  const schema = new Map();
  const names = Object.keys(files).filter((f) => f.startsWith('V') && f.includes('__') && f.endsWith('.sql')).sort(byVersion);
  for (const f of names) for (const s of statements(sqlTokens(files[f]))) migrationStatement(schema, s);
  return schema;
}

// ---------------------------------------------------------------- 加锁读

const LOCK_END = new Set(['group', 'order', 'limit', 'having', 'for', 'lock', 'union', 'window', 'procedure', 'into']);
const JOIN_WORDS = new Set(['join', 'straight_join', 'inner', 'left', 'right', 'cross', 'natural', 'outer']);
const NOT_ALIAS = new Set(['where', 'on', 'using', 'join', 'straight_join', 'inner', 'left', 'right', 'cross', 'natural', 'outer', 'force', 'use', 'ignore',
  'group', 'order', 'limit', 'having', 'for', 'lock', 'union', 'window', 'partition', 'as']);

/** 指纹：语句去掉空白、转小写后的 SHA-256 前 12 位（整条语句都算进去：好多语句开头都是同一个 COLS 常量） */
export function fingerprint(sql) {
  let s = '';
  for (const c of sql.toLowerCase()) if (c !== ' ' && c !== '\t' && c !== '\n' && c !== '\r') s += c;
  return createHash('sha256').update(s).digest('hex').slice(0, 12);
}

/** 加锁子句的位置：[{ at（第一个词的下标）, of（锁的别名，空 = 全部） }] */
function lockClauses(toks, depthOf) {
  const out = [];
  for (let k = 0; k < toks.length; k++) {
    const t = toks[k];
    let len = 0;
    if (t.w === 'for' && (toks[k + 1]?.w === 'update' || toks[k + 1]?.w === 'share')) len = 2;
    else if (t.w === 'lock' && toks[k + 1]?.w === 'in' && toks[k + 2]?.w === 'share' && toks[k + 3]?.w === 'mode') len = 4;
    if (!len) continue;
    const of = [];
    let j = k + len;
    if (toks[j]?.w === 'of') {
      j++;
      while (toks[j]?.w !== undefined) {
        of.push(toks[j].w);
        if (toks[j + 1]?.op === ',') j += 2;
        else break;
      }
    }
    out.push({ at: k, depth: depthOf[k], of });
  }
  return out;
}

/** 一个 SELECT 层（从 select 到加锁子句）：表引用和条件里的列 */
function selectScope(toks, depthOf, start, end) {
  const d = depthOf[start];
  const refs = []; // { table, alias, force: [索引名], hint: 'force' | 'use' | 'ignore' | null }
  const cond = []; // 条件里的列：{ q（限定的别名，可能为 null）, col, eq }
  let clause = 'select';
  let expectTable = false;
  for (let k = start; k < end; k++) {
    if (depthOf[k] !== d) continue;
    const t = toks[k];
    if (t.w === 'from' || JOIN_WORDS.has(t.w)) {
      clause = 'from';
      expectTable = t.w === 'from' || t.w === 'join' || t.w === 'straight_join';
      continue;
    }
    if (t.w === 'where' || t.w === 'on') {
      clause = 'cond';
      continue;
    }
    if (t.w === 'using' && clause === 'from') {
      clause = 'cond';
      continue;
    }
    if (LOCK_END.has(t.w)) {
      clause = 'tail';
      continue;
    }
    if (clause === 'from') {
      if (t.op === ',') {
        expectTable = true;
        continue;
      }
      if (expectTable && t.w !== undefined) {
        // 库名.表名
        let name = t.w;
        let j = k + 1;
        if (toks[j]?.op === '.' && toks[j + 1]?.w !== undefined) {
          name = toks[j + 1].w;
          j += 2;
        }
        let alias = name;
        if (toks[j]?.w === 'as') j++;
        if (toks[j]?.w !== undefined && !NOT_ALIAS.has(toks[j].w)) {
          alias = toks[j].w;
          j++;
        }
        const ref = { table: name, alias, force: [], hint: null, at: k };
        // 索引提示（可以有几个）
        while (['force', 'use', 'ignore'].includes(toks[j]?.w) && (toks[j + 1]?.w === 'index' || toks[j + 1]?.w === 'key')) {
          const hint = toks[j].w;
          let p = j + 2;
          if (toks[p]?.w === 'for') p += toks[p + 1]?.w === 'group' || toks[p + 1]?.w === 'order' ? 3 : 2;
          if (toks[p]?.op !== '(') break;
          const [cols, after] = colList(toks, p);
          if (hint === 'force') ref.force.push(...cols);
          ref.hint = ref.hint ?? hint;
          j = after;
        }
        refs.push(ref);
        expectTable = false;
        k = j - 1;
        continue;
      }
      if (t.op === '(' && expectTable) {
        refs.push({ table: null, alias: null, force: [], hint: null, at: k, derived: true });
        expectTable = false;
      }
      continue;
    }
    if (clause === 'cond' && t.w !== undefined) {
      let q = null;
      let col = t.w;
      let last = k;
      if (toks[k + 1]?.op === '.' && toks[k + 2]?.w !== undefined) {
        q = t.w;
        col = toks[k + 2].w;
        last = k + 2;
      } else if (toks[k - 1]?.op === '.') continue;
      const nx = toks[last + 1];
      const nx2 = toks[last + 2];
      const pv = toks[k - 1];
      const pv2 = toks[k - 2];
      const eqAfter = (nx?.op === '=' && !(pv?.op === '<' || pv?.op === '>' || pv?.op === '!')) || nx?.w === 'in' || (nx?.op === '<' && nx2?.op === '=' && toks[last + 3]?.op === '>');
      const eqBefore = pv?.op === '=' && !(pv2?.op === '<' || pv2?.op === '>' || pv2?.op === '!');
      cond.push({ q, col, eq: Boolean(eqAfter || eqBefore) });
      k = last;
    }
  }
  return { refs, cond };
}

/** SQL → 加锁读的各个表：[{ table, alias, force, hint, used: Set, eq: Set, unknown（看不出表） }] */
export function lockedTables(sql, schema) {
  const toks = sqlTokens(sql);
  const depthOf = [];
  let depth = 0;
  for (const t of toks) {
    if (t.op === '(') {
      depthOf.push(depth);
      depth++;
    } else if (t.op === ')') {
      depth = Math.max(0, depth - 1);
      depthOf.push(depth);
    } else depthOf.push(depth);
  }
  const out = [];
  for (const lc of lockClauses(toks, depthOf)) {
    // 往回找同一层的 select
    let start = -1;
    for (let k = lc.at - 1; k >= 0; k--) {
      if (depthOf[k] < lc.depth) break;
      if (depthOf[k] === lc.depth && toks[k].w === 'select') {
        start = k;
        break;
      }
    }
    if (start < 0) {
      out.push({ unknown: '加锁子句前面同一层没有 SELECT（语句在别处拼的，同文件也没有把它拼完整的语句）', fragment: true });
      continue;
    }
    const { refs, cond } = selectScope(toks, depthOf, start, lc.at);
    if (!refs.length) {
      out.push({ unknown: 'FROM 后面认不出表（表名是变量或别的文件的常量）' });
      continue;
    }
    const locked = lc.of.length ? refs.filter((r) => lc.of.includes(r.alias) || lc.of.includes(r.table)) : refs;
    if (lc.of.length && locked.length !== lc.of.length) out.push({ unknown: `FOR … OF ${lc.of.join(', ')} 里有别名在 FROM 里认不出` });
    out.push(...tablesOf(locked, refs, cond, schema));
  }
  return out;
}

/** 表引用 + 条件列 → 每张锁的表用到哪些列、哪些是等值 */
function tablesOf(locked, refs, cond, schema) {
  const out = [];
  for (const r of locked) {
    if (r.derived) {
      out.push({ unknown: '锁的是派生表（FROM 后面是子查询）' });
      continue;
    }
    const t = schema.get(r.table);
    const used = new Set();
    const eq = new Set();
    for (const c of cond) {
      const mine = c.q !== null ? c.q === r.alias || c.q === r.table : refs.length === 1 || (t && t.columns.has(c.col));
      if (!mine) continue;
      if (t && !t.columns.has(c.col)) continue; // 关键字（AND / IS / NULL）、别的表的列、函数名
      used.add(c.col);
      if (c.eq) eq.add(c.col);
    }
    out.push({ table: r.table, alias: r.alias, force: r.force, hint: r.hint, used, eq });
  }
  return out;
}

/** 语句是不是 UPDATE / DELETE（第一个词） */
export function isDml(sql) {
  const words = sqlTokens(sql).filter((t) => t.w !== undefined);
  // 不到 3 个词的不是 SQL（命令行参数 "update --resume"、权限名 "UPDATE"）
  return words.length >= 3 && (words[0].w === 'update' || words[0].w === 'delete');
}

/**
 * UPDATE / DELETE → 改的各张表（crm-a-batch#3#3，#291 审查 🟡1）：UPDATE 和 DELETE 按 WHERE 找行时，扫过的行都加上锁（RR 下还有间隙锁），
 * 找行走不上索引就把整张表锁到事务结束。改写成 SELECT 的样子再按加锁读的办法认：
 *   UPDATE t [别名] [FORCE INDEX (…)] [JOIN …] SET …  WHERE … → SELECT FROM t … WHERE …（SET 那段去掉：里面的 "列 = ?" 不是找行条件）；
 *   DELETE [t1] FROM t … WHERE … → SELECT FROM t … WHERE …（多表 DELETE 把 FROM 里的表都算上，宁可多报）。
 */
export function dmlTables(sql, schema) {
  const toks = sqlTokens(sql);
  const first = toks.findIndex((t) => t.w !== undefined);
  if (first < 0) return [];
  const depthOf = [];
  let depth = 0;
  for (const t of toks) {
    if (t.op === '(') {
      depthOf.push(depth);
      depth++;
    } else if (t.op === ')') {
      depth = Math.max(0, depth - 1);
      depthOf.push(depth);
    } else depthOf.push(depth);
  }
  const top = (w, from) => {
    for (let k = from; k < toks.length; k++) if (depthOf[k] === 0 && toks[k].w === w) return k;
    return -1;
  };
  let synth;
  if (toks[first].w === 'update') {
    let k = first + 1;
    while (['low_priority', 'ignore'].includes(toks[k]?.w)) k++;
    const set = top('set', k);
    if (set < 0) return [{ unknown: 'UPDATE 后面找不到 SET（语句在别处拼的）', fragment: true }];
    const where = top('where', set);
    synth = [{ w: 'select' }, { w: 'from' }, ...toks.slice(k, set), ...(where < 0 ? [] : toks.slice(where))];
  } else {
    const from = top('from', first + 1);
    if (from < 0) return [{ unknown: 'DELETE 后面找不到 FROM（语句在别处拼的）', fragment: true }];
    synth = [{ w: 'select' }, ...toks.slice(from)];
  }
  const d2 = [];
  depth = 0;
  for (const t of synth) {
    if (t.op === '(') {
      d2.push(depth);
      depth++;
    } else if (t.op === ')') {
      depth = Math.max(0, depth - 1);
      d2.push(depth);
    } else d2.push(depth);
  }
  const { refs, cond } = selectScope(synth, d2, 0, synth.length);
  if (!refs.length) return [{ unknown: 'UPDATE / DELETE 后面认不出表（表名是变量或别的文件的常量）' }];
  return tablesOf(refs, refs, cond, schema);
}

/** 找行走不上任何索引（主键、二级索引的第一列都不在条件里）→ 扫全表、锁全表 */
export function fullScan(lt, schema) {
  const t = schema.get(lt.table);
  if (!t || lt.force.length) return false;
  return !t.indexes.some((x) => lt.used.has(x.cols[0]));
}

/** 一张锁的表有没有风险：null = 没有；否则 { candidates, suggest } */
export function risk(lt, schema) {
  const t = schema.get(lt.table);
  if (!t) return { missing: true };
  if (lt.force.length) return null;
  const uniqueHit = t.indexes.some((x) => (x.unique || x.primary) && x.cols.every((c) => lt.eq.has(c)));
  if (uniqueHit) return null;
  const candidates = t.indexes.filter((x) => !x.primary && lt.used.has(x.cols[0]));
  if (candidates.length < 2) return null;
  const prefix = (x) => {
    let n = 0;
    while (n < x.cols.length && lt.used.has(x.cols[n])) n++;
    return n;
  };
  const best = Math.max(...candidates.map(prefix));
  return { candidates, suggest: candidates.filter((x) => prefix(x) === best) };
}

/** 一个 Java 文件 → [{ line, sql, table, problem }]（problem 为 null 表示没风险） */
export function scanFile(name, src, schema) {
  const out = [];
  const seen = new Set();
  const all = [...javaStatements(src), ...javaConstantExprs(src)].filter((st) => st.sql);
  // 片段（常量 LOCK = " ORDER BY v.id FOR UPDATE OF v"、") AND … FOR SHARE OF r"）：同文件有完整的语句把它拼进去了，按完整的那条算
  const fragmentOf = (sql) => all.some((o) => o.sql !== sql && o.sql.includes(sql.trim()));
  for (const st of all) {
    const sql = st.sql;
    const words = sqlTokens(sql);
    const dml = isDml(sql);
    const hasLock = dml || words.some((t, i) => (t.w === 'for' && (words[i + 1]?.w === 'update' || words[i + 1]?.w === 'share')) || (t.w === 'lock' && words[i + 1]?.w === 'in'));
    if (!hasLock) continue;
    const fp = fingerprint(sql);
    if (seen.has(fp)) continue;
    seen.add(fp);
    for (const lt of dml ? dmlTables(sql, schema) : lockedTables(sql, schema)) {
      if (lt.unknown) {
        if (lt.fragment && fragmentOf(sql)) continue;
        out.push({ line: st.line, sql, table: '?', key: `${name}#?#${fp}`, problem: lt.unknown, dml });
        continue;
      }
      const r = risk(lt, schema);
      const key = `${name}#${lt.table}#${fp}`;
      if (dml && r === null && fullScan(lt, schema)) {
        const cols = lt.used.size ? `条件列（${[...lt.used].join(', ')}）` : '没有找行条件';
        out.push({
          line: st.line, sql, table: lt.table, key, lt, dml,
          problem: `${sqlTokens(sql).find((t) => t.w !== undefined).w.toUpperCase()} ${lt.table} 找行走不上索引：${cols}不是主键或任何索引的第一列，`
            + `会扫全表、把扫过的每一行都锁到事务结束（#291 审查 🟡1：别的会话改无关的行也要等锁）。加索引并 FORCE INDEX，或先在事务外按条件查出主键、事务里按主键改`,
        });
        continue;
      }
      if (r === null) out.push({ line: st.line, sql, table: lt.table, key, problem: null, lt, dml });
      else if (r.missing) out.push({ line: st.line, sql, table: lt.table, key, problem: `表 ${lt.table} 在迁移里找不到`, dml });
      else {
        const names = r.candidates.map((x) => `${x.name} (${x.cols.join(', ')})`).join('、');
        const sug = r.suggest.map((x) => x.name).join(' 或 ');
        const hint = lt.hint ? `（${lt.hint.toUpperCase()} INDEX 不算钉死）` : '';
        out.push({
          line: st.line, sql, table: lt.table, key, lt, candidates: r.candidates, dml,
          problem: `${dml ? '改' : '锁'} ${lt.table} 按非唯一列（${[...lt.used].join(', ')}）找行，能用的二级索引有 ${r.candidates.length} 个：${names}；没写 FORCE INDEX${hint}，`
            + `优化器会随统计信息换索引，两个并发事务走不同的索引就死锁（#223）。在 FROM ${lt.table} ${lt.alias === lt.table ? '' : lt.alias + ' '}后面加 FORCE INDEX (${sug})`
            + `，和锁这张表的别的路径用同一个`,
        });
      }
    }
  }
  return out;
}

function walk(dir, acc = []) {
  if (!existsSync(dir)) return acc;
  for (const e of readdirSync(dir)) {
    const p = join(dir, e);
    if (statSync(p).isDirectory()) walk(p, acc);
    else if (p.endsWith('.java')) acc.push(p);
  }
  return acc;
}

export function loadSchema(root = ROOT) {
  const dir = join(root, MIGRATIONS);
  const files = {};
  for (const f of readdirSync(dir)) if (f.endsWith('.sql')) files[f] = readFileSync(join(dir, f), 'utf8');
  return schemaFrom(files);
}

/** 全仓库扫一遍：[{ file, line, sql, table, key, problem }] */
export function scanRepo(root = ROOT) {
  const schema = loadSchema(root);
  const out = [];
  for (const f of walk(join(root, MAIN)).sort()) {
    const name = relative(root, f).split('\\').join('/');
    for (const r of scanFile(name, readFileSync(f, 'utf8'), schema)) out.push({ file: name, ...r });
  }
  return out;
}

/** 例外名单本身：理由、还命中没有、和 base 比只许变短 */
export function exemptProblems(findings, exempt, baseExempt) {
  const problems = [];
  const keys = new Set(findings.filter((f) => f.problem).map((f) => f.key));
  return problems.concat(exemptCheck(keys, exempt, baseExempt));
}

function exemptCheck(keys, exempt, baseExempt) {
  const problems = [];
  for (const [k, why] of Object.entries(exempt)) {
    if (typeof why !== 'string' || [...why.trim()].length < 10) problems.push(`例外名单 ${k} 的理由要写清楚（至少 10 个字）`);
    if (!keys.has(k)) problems.push(`例外名单 ${k} 已经不命中任何有风险的加锁读了（语句改了、删了或补了 FORCE INDEX），删掉这一行`);
  }
  if (baseExempt) {
    for (const [k, why] of Object.entries(exempt)) {
      if (!Object.hasOwn(baseExempt, k)) problems.push(`例外名单只许变短：${k} 是这次新加的，补 FORCE INDEX，不要加例外`);
      else if (baseExempt[k] !== why) problems.push(`例外名单只许变短：${k} 的理由改了（改字等于删一行加一行，同 check-scan-registry）`);
    }
  }
  return problems;
}

/** 所有问题（不含例外里的） */
export function problemsOf(findings, exempt, exemptDml = EXEMPT_DML) {
  return findings.filter((f) => f.problem && !Object.hasOwn(f.dml ? exemptDml : exempt, f.key)).map((f) => `${f.file}:${f.line}：${f.problem}\n    语句：${f.sql.trim().slice(0, 160)}`);
}

/** 源码里有没有声明名叫 name 的函数（function 声明，或 const name = 箭头函数 / 函数表达式） */
function hasFunction(sf, name) {
  let hit = false;
  const visit = (n) => {
    if (ts.isFunctionDeclaration(n) && n.name?.text === name) hit = true;
    if (ts.isVariableDeclaration(n) && ts.isIdentifier(n.name) && n.name.text === name && n.initializer
      && (ts.isArrowFunction(n.initializer) || ts.isFunctionExpression(n.initializer))) hit = true;
    if (!hit) ts.forEachChild(n, visit);
  };
  visit(sf);
  return hit;
}

/** base 上这个脚本的 EXEMPT（base 上还没有本脚本 → null，算第一次引入）；用 TypeScript 编译器 API 读，只认字符串键、字符串值 */
export function baseExemptFrom(src, name = 'EXEMPT') {
  if (src === null) return null;
  const sf = ts.createSourceFile('base.mjs', src, ts.ScriptTarget.Latest, true, ts.ScriptKind.JS);
  let found = null;
  const visit = (n) => {
    if (ts.isVariableDeclaration(n) && ts.isIdentifier(n.name) && n.name.text === name && n.initializer) found = n.initializer;
    ts.forEachChild(n, visit);
  };
  visit(sf);
  // EXEMPT_DML 是 crm-a-batch#3#3 加的：base 上的脚本还不查 UPDATE / DELETE（没有 isDml）= 第一次引入（只查格式）；
  // base 上已经查 UPDATE / DELETE 却找不到这张名单 = 被改名或删掉了，直接报（#291 复审 🟡2：否则先一个 PR 改名、下一个 PR 就能随便加）
  if (!found && name !== 'EXEMPT' && !hasFunction(sf, 'isDml')) return null;
  if (!found || !ts.isObjectLiteralExpression(found)) throw new Error(`base 上的 check-lock-index.mjs 找不到 ${name} 对象字面量`);
  const out = {};
  for (const p of found.properties) {
    if (!ts.isPropertyAssignment(p)) throw new Error('base 上的 EXEMPT 只许写 键: 值');
    const k = p.name;
    const key = ts.isStringLiteral(k) || ts.isNoSubstitutionTemplateLiteral(k) || ts.isIdentifier(k) ? k.text : null;
    if (key === null) throw new Error('base 上的 EXEMPT 键要是字符串字面量');
    out[key] = ts.isStringLiteralLike(p.initializer) ? p.initializer.text : '';
  }
  return out;
}

function baseSource(ref, root) {
  try {
    return execFileSync('git', ['show', `${ref}:${SELF}`], { cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] });
  } catch {
    try {
      execFileSync('git', ['rev-parse', '--verify', ref], { cwd: root, stdio: 'ignore' });
    } catch {
      throw new Error(`找不到 ${ref}（CI 里先 fetch 目标分支）`);
    }
    return null;
  }
}

export function main(args, root = ROOT) {
  const i = args.indexOf('--base-ref');
  if (i < 0 || !args[i + 1]) return { problems: ['要给 --base-ref（目标分支，例如 origin/staging）：例外名单只许变短，要和它比'], findings: [] };
  const findings = scanRepo(root);
  const base = baseSource(args[i + 1], root);
  // 现在的两张名单按 root 下的本脚本读（本仓库就是上面两个常量；测试用的临时仓库按它自己的那份）
  const here = existsSync(join(root, SELF)) ? readFileSync(join(root, SELF), 'utf8') : null;
  const exempt = root === ROOT ? EXEMPT : baseExemptFrom(here) ?? {};
  const exemptDml = root === ROOT ? EXEMPT_DML : baseExemptFrom(here, 'EXEMPT_DML') ?? {};
  const sel = findings.filter((f) => !f.dml);
  const dml = findings.filter((f) => f.dml);
  const problems = [...problemsOf(findings, exempt, exemptDml), ...exemptProblems(sel, exempt, baseExemptFrom(base)),
    ...exemptProblems(dml, exemptDml, baseExemptFrom(base, 'EXEMPT_DML'))];
  return { problems, findings };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const args = process.argv.slice(2);
  if (args.includes('--list')) {
    for (const f of scanRepo()) console.log(`${f.problem ? "有风险" : "没风险"}\t${f.file}:${f.line}\t${f.table}\t${f.key}\t${f.problem ?? ""}\t${f.sql.trim().slice(0, 140)}`);
    process.exit(0);
  }
  let r;
  try {
    r = main(args);
  } catch (e) {
    console.error(String(e.message ?? e));
    process.exit(1);
  }
  if (r.problems.length) {
    console.error(`加锁读的索引检查没有通过，${r.problems.length} 处：\n  ${r.problems.join('\n  ')}`);
    process.exit(1);
  }
  const nDml = r.findings.filter((f) => f.dml).length;
  console.log(`加锁读的索引检查通过：${r.findings.length - nDml} 处加锁读、${nDml} 处 UPDATE / DELETE，按非唯一列找行、有两个以上能用的二级索引的都写了 FORCE INDEX，`
    + `UPDATE / DELETE 找行都走得上索引（例外 ${Object.keys(EXEMPT).length} + ${Object.keys(EXEMPT_DML).length} 条）`);
}
