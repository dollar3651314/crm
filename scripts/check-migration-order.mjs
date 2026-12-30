#!/usr/bin/env node
// 迁移号顺序检查（crm-migration-order-check#1；C165 ③：《迁移号提前分配后合并顺序一变就撞》第 2 次起改成机器检查）。CI basic 跑：
//   node scripts/check-migration-order.mjs --base-ref origin/staging
//
// 迁移号 = 合进目标分支的先后顺序，派工时定不下来；几个 PR 并行时，谁先合谁拿"当时最大号 + 1"，后合的要改文件名再推。
// Flyway 不许乱序（outOfOrder 关着）：测试服已经跑过 V68，再来一个 V67 或第二个 V68 就启动失败。
//
// 规则（迁移目录 crm-app/src/main/resources/db/migration，**连子目录一起扫**——Flyway 递归读 classpath:db/migration）：
//   ① 整棵树（不只是新加的）：同一个版本号只许一个文件。版本按 Flyway 的算法比：V067 = V67，V68.0 = V68_0 = V68（去掉前导 0 和末尾的 .0）；
//      合进来以后目标分支上自己跑（push 事件）也查这一条，两个并行 PR 各拿同一个号、先后合进来的情况在这里露出来。
//   ② 文件名认不出版本（不是 V<数字>[._<数字>]__<说明>.sql，例如 R__、U__、小写 v、两个下划线写成一个）、放在子目录里 → 报。
//   ③ 目标分支上已有的迁移不许删、不许改名（改名 = 删一个加一个，Flyway 会把旧号当成"已应用但找不到"）。
//   ④ 本 PR 新加的（目标分支上没有这个路径的）：
//      - 只许整数号（V69__x.sql）；V68_1 这种小版本号插在已合的号后面，看着大、其实容易和别人的 V69 前后颠倒，一律不用；
//      - 号要大于目标分支上的最大号；≤ 最大号（含和已有的号重复）→ 报"先合最新 <目标分支>，把迁移改名为 V<最大号+1>"；
//      - 新加的几个号要从"最大号 + 1"起连续（中间跳过的只许是 db/migration-reserved.json 里还没合进来的预留号，表读目标分支上那份）；
//        缺号报出来——空出来的号以后谁也插不进去（会 ≤ 最大号），而且多半是改名时漏改了一个。
//   预留号本身（我方不许用预留号、不许大于还没合进来的预留号）由 check-migrations.mjs 的 checkReserved 管，这里不重复。
//   ⑤ 新加的号超过 6 位（V99999999999）直接报号不对（#236 审查 🟡1）；
//   ⑥ 预留表（db/migration-reserved.json）比目标分支多出来的号，PR 正文要逐个写"预留迁移号 V<号>：<原因>"（#236 审查 🟡3，正文经环境变量 PR_BODY 传）；
//      写在 HTML 注释 <!-- --> 里的不算（页面上看不到，#248 审查 🟡4）。
//
// 要不要再查"别的打开的 PR 是不是占了同一个号"：不做，原因：
//   - 结果取决于跑检查那一刻别的 PR 的样子（别人后开、改名、关掉都会让已经绿了的变红或反过来），同一个提交跑两次结论可能不同，
//     又不许盲目重跑 CI，红了也说不清是谁的错；
//   - 两个 PR 都开着时谁先合还没定，这时候判谁"占了"都不对；真正要拦的是"后合的那个没合最新目标分支就合进去"；
//   - CI 的 GITHUB_TOKEN 有 pull-requests: read，权限够；每个 PR 要一次列文件，限流（每小时 1000 次）一般够，但外包仓库 fork 来的 PR、
//     草稿 PR 算不算都要另定，多一处会坏的外部依赖。
//   后合的那个拦法：① 合进去以后目标分支 push 的 CI 会被上面第 ① 条拦红；② 想在合之前就拦，要把目标分支规则集里 required_status_checks 的
//   "合并前分支必须是最新的"（strict_required_status_checks_policy，现在是 false）打开，这样后合的 PR 必须先合最新目标分支、CI 重跑，第 ④ 条就会红。
//   改规则集是 Amos 的事（底线 1），这里只提建议。
//
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs 的"绕过："用例）：前导 0（V067）、.0 / _0 结尾、小版本号、子目录里的迁移、R__ / U__ / 小写 v、同一个 PR 里两个同号、
//     改名旧迁移、目标分支后来又合进了更大的号（分支没合最新）、跳号、拿预留号以外的号跳过去。
//   拦不了（只能靠审查）：Flyway 的 locations 改到别的目录（application*.yml，检查只看这一个目录）、Java 迁移（db/migration 包下的 .java 类）、
//     两个并行 PR 在目标分支规则没开"必须最新"时先后合进去（合进去以后 push 的 CI 才红，见上）、目标分支本身就已经有重复号（第 ① 条会一直红，要先修目标分支）。
// 用法：node scripts/check-migration-order.mjs --base-ref origin/staging（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const MIGRATION_DIR = 'crm-app/src/main/resources/db/migration';
export const RESERVED_FILE = 'crm-app/src/main/resources/db/migration-reserved.json';
/** 新迁移号最多几位（现在两位数；6 位够用几十年） */
export const MAX_DIGITS = 6;

/**
 * 迁移文件（相对迁移目录的路径，子目录用 /）→ Flyway 版本（去掉前导 0、末尾的 0 段，用 . 连）；认不出返回 null。
 * 例：V67__a.sql → "67"；V067__a.sql → "67"；V68_0__a.sql → "68"；V68_1__a.sql → "68.1"；R__a.sql → null
 */
export function versionOf(path) {
  const name = path.split('/').pop();
  // 不用正则（check-checks 要求读文本先选解析器；文件名格式简单，手写逐字认）：V + 数字段（. 或 _ 隔开）+ __ + 说明 + .sql
  if (!name.startsWith('V') || !name.endsWith('.sql') || name.includes('\\')) return null;
  const sep = name.indexOf('__');
  if (sep < 2 || sep + 2 >= name.length - 4) return null;
  const parts = [];
  let cur = '';
  for (const ch of name.slice(1, sep)) {
    if (ch >= '0' && ch <= '9') cur += ch;
    else if ((ch === '.' || ch === '_') && cur) {
      parts.push(cur);
      cur = '';
    } else return null;
  }
  if (!cur) return null;
  parts.push(cur);
  const nums = parts.map((x) => BigInt(x));
  while (nums.length > 1 && nums[nums.length - 1] === 0n) nums.pop();
  return nums.map(String).join('.');
}

/** 版本比大小（"68.1" > "68"） */
export function compareVersion(a, b) {
  const x = a.split('.').map(BigInt), y = b.split('.').map(BigInt);
  for (let i = 0; i < Math.max(x.length, y.length); i++) {
    const d = (x[i] ?? -1n) - (y[i] ?? -1n);
    if (d) return d < 0n ? -1 : 1;
  }
  return 0;
}

/**
 * base / now：迁移目录下的 .sql 路径（相对迁移目录）；reserved：目标分支上的预留表 { "22": "…" }；target：目标分支名（提示用）。
 * 返回问题列表（空 = 通过）。
 */
export function checkOrder({ base, now, reserved = {}, target = 'staging' }) {
  const out = [];
  const baseSet = new Set(base);
  const nowSet = new Set(now);
  // ② 认不出的、子目录里的（只报本次的树；目标分支上的老问题第 ① 条和 check-migrations 会管）
  for (const p of [...now].sort()) {
    if (p.includes('/')) out.push(`${p}：迁移放在子目录里（Flyway 递归读得到，别的检查看不到）；放回 ${MIGRATION_DIR} 下面`);
    else if (versionOf(p) === null) out.push(`${p}：认不出版本号，迁移文件名只许 V<数字>__<说明>.sql（不许 R__、U__、小写 v）`);
  }
  // ① 整棵树同号
  const byVer = new Map();
  for (const p of now) {
    const v = versionOf(p);
    if (v === null) continue;
    if (!byVer.has(v)) byVer.set(v, []);
    byVer.get(v).push(p);
  }
  const baseVersions = base.map(versionOf).filter((v) => v !== null).sort(compareVersion);
  const max = baseVersions[baseVersions.length - 1] ?? null;
  const maxMajor = max === null ? 0n : BigInt(max.split('.')[0]);
  // 提示里直接列出该改成的几个号（#236 审查 🟡2：同一个 PR 两个 V69 时只说"改名为 V69"看着矛盾）：本 PR 新加几个就列几个，多于 5 个写首尾
  const freshCount = BigInt(Math.max(1, now.filter((p) => !baseSet.has(p) && versionOf(p) !== null && !p.includes('/')).length));
  const first = maxMajor + 1n, last = maxMajor + freshCount;
  const names = [];
  if (freshCount <= 5n) for (let k = first; k <= last; k++) names.push(`V${k}`);
  const hint = freshCount === 1n
    ? `先合最新 ${target}，把迁移改名为 V${first}`
    : `先合最新 ${target}，把本 PR 新加的 ${freshCount} 个迁移依次改名为 ${freshCount <= 5n ? names.join('、') : `V${first}～V${last}`}（中间遇到还没合进来的预留号要跳过）`;
  for (const [v, ps] of [...byVer].sort((a, b) => compareVersion(a[0], b[0]))) {
    if (ps.length < 2) continue;
    const fresh = ps.some((p) => !baseSet.has(p));
    out.push(`V${v} 重复：${ps.sort().join('、')}（Flyway 同一个版本只许一个文件）${fresh ? '；' + hint : ''}`);
  }
  // ③ 目标分支上已有的不许删、改名
  for (const p of [...base].sort()) {
    if (!nowSet.has(p)) out.push(`${p}：${target} 上已有的迁移被删了或改了名（只能新加，不能动已合进去的）`);
  }
  // ④ 本 PR 新加的
  const fresh = now.filter((p) => !baseSet.has(p) && versionOf(p) !== null && !p.includes('/'));
  const ints = [];
  for (const p of fresh.sort()) {
    const v = versionOf(p);
    // 号太长（#236 审查 🟡1：V99999999999 这种，下面补缺号的循环会一个个列出来，撑爆内存报"Invalid array length"）：超过 6 位直接报号不对
    if (v.split('.')[0].length > MAX_DIGITS) {
      out.push(`${p}：V${v} 号不对（超过 ${MAX_DIGITS} 位）；${hint}`);
      continue;
    }
    if (v.includes('.')) {
      out.push(`${p}：新迁移只用整数号（V${v} 是小版本号）；${hint}`);
      continue;
    }
    if (max !== null && compareVersion(v, max) <= 0) {
      out.push(`${p}：V${v} 不大于 ${target} 上的最大号 V${max}；${hint}`);
      continue;
    }
    ints.push(BigInt(v));
  }
  const mine = new Set(ints.map(String));
  const merged = new Set(baseVersions);
  const skippable = (n) => reserved[String(n)] !== undefined && !merged.has(String(n)) && !mine.has(String(n));
  const sorted = [...new Set(ints)].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
  let expect = maxMajor + 1n;
  for (const n of sorted) {
    while (expect < n && skippable(expect)) expect++;
    if (n > expect) {
      const miss = [];
      let missCount = 0;
      for (let k = expect; k < n; k++) if (!skippable(k)) { missCount++; if (miss.length < 10) miss.push(`V${k}`); }
      const shown = miss.join('、') + (missCount > miss.length ? ` 等 ${missCount} 个` : '');
      out.push(`缺号：${target} 上最大 V${maxMajor}，本 PR 新加的 V${n} 前面缺 ${shown}（空出来的号以后谁也插不进去；多半是改名漏了一个）`);
    }
    expect = n + 1n;
  }
  return out;
}

/** 工作区迁移目录下的 .sql（连子目录） */
export function listNow(root = ROOT) {
  const dir = join(root, MIGRATION_DIR);
  if (!existsSync(dir)) return [];
  const out = [];
  const walk = (d) => {
    for (const f of readdirSync(d)) {
      const p = join(d, f);
      if (statSync(p).isDirectory()) walk(p);
      else if (f.toLowerCase().endsWith('.sql')) out.push(relative(dir, p).split('\\').join('/'));
    }
  };
  walk(dir);
  return out;
}

const git = (root, ...a) => execFileSync('git', a, { cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });

/** 目标分支上迁移目录下的 .sql（连子目录）；取不到 ref 直接抛错 */
export function listBase(ref, root = ROOT) {
  try {
    git(root, 'rev-parse', '--verify', '-q', `${ref}^{commit}`);
  } catch {
    throw new Error(`找不到 ${ref}（CI 里先 fetch 目标分支）`);
  }
  const lines = git(root, 'ls-tree', '-r', '--name-only', ref, '--', MIGRATION_DIR).split('\n').filter(Boolean);
  return lines.filter((l) => l.toLowerCase().endsWith('.sql')).map((l) => l.slice(MIGRATION_DIR.length + 1));
}

function baseReserved(ref, root) {
  try {
    return JSON.parse(git(root, 'show', `${ref}:${RESERVED_FILE}`)).reserved ?? {};
  } catch {
    return {};
  }
}

function nowReserved(root) {
  const f = join(root, RESERVED_FILE);
  if (!existsSync(f)) return {};
  return JSON.parse(readFileSync(f, 'utf8')).reserved ?? {};
}

/**
 * 去掉 HTML 注释 <!-- … -->（#248 审查 🟡4：注释里的行在 PR 页面上看不到，审查的人没法把关，不能算写明原因）。
 * 没有收尾的 <!-- 按 GitHub 的显示，后面整段都看不到，一起去掉。
 */
export function stripHtmlComments(text) {
  let out = '';
  let i = 0;
  for (;;) {
    const a = text.indexOf('<!--', i);
    if (a < 0) return out + text.slice(i);
    out += text.slice(i, a);
    // 从 <!-- 的第 3 个字符起找：HTML 规定 <!--> 和 <!---> 本身就是完整的空注释，后面的字照常显示
    const b = text.indexOf('-->', a + 2);
    if (b < 0) return out;
    i = b + 3;
  }
}

/**
 * 预留表加号要在 PR 正文写原因（#236 审查 🟡3）：本次的预留表比目标分支上多出来的每个号，正文里要有一行
 * "预留迁移号 V<号>：<原因>"（行首可带"- "，冒号中英文都行，原因不能空）。返回问题列表。
 * 正文谁都能改，脚本只保证"加的号和写明的一一对应"，原因站不站得住由审查看（同 check-shrink-only 的"名单调高"一节）。
 * push 事件没有正文：那时基准就是所在分支自己，预留表不会多出号。
 */
export function checkReservedAdds({ baseRes, nowRes, body }) {
  const added = Object.keys(nowRes).filter((k) => baseRes[k] === undefined).sort((a, b) => Number(a) - Number(b));
  if (!added.length) return [];
  const why = new Map();
  for (const raw of stripHtmlComments(String(body ?? '')).split('\n')) {
    let line = raw.trim();
    if (line.startsWith('- ')) line = line.slice(2).trim();
    const head = '预留迁移号 V';
    if (!line.startsWith(head)) continue;
    let i = head.length, num = '';
    while (i < line.length && line[i] >= '0' && line[i] <= '9') num += line[i++];
    if (!num || (line[i] !== '：' && line[i] !== ':')) continue;
    const reason = line.slice(i + 1).trim();
    if (reason) why.set(String(BigInt(num)), reason);
  }
  return added
    .filter((k) => !why.has(k))
    .map((k) => `${RESERVED_FILE} 新加了预留号 ${k}，PR 正文里要写一行"预留迁移号 V${k}：<为什么要预留、给谁>"（加号要有人把关）`);
}

export function main(args, root = ROOT, body = process.env.PR_BODY) {
  const i = args.indexOf('--base-ref');
  if (i < 0 || !args[i + 1]) return { problems: ['要给 --base-ref（目标分支，例如 origin/staging）：新加的迁移号要和它的最大号比'], count: 0 };
  const ref = args[i + 1];
  const base = listBase(ref, root);
  const now = listNow(root);
  let target = ref;
  for (const pre of ['refs/remotes/origin/', 'origin/', 'refs/heads/']) if (target.startsWith(pre)) target = target.slice(pre.length);
  const baseRes = baseReserved(ref, root);
  const problems = checkOrder({ base, now, reserved: baseRes, target });
  problems.push(...checkReservedAdds({ baseRes, nowRes: nowReserved(root), body }));
  return { problems, count: now.length };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  let r;
  try {
    r = main(process.argv.slice(2));
  } catch (e) {
    console.error(String(e.message ?? e));
    process.exit(1);
  }
  if (r.problems.length) {
    console.error(`迁移号顺序检查没有通过，${r.problems.length} 处：\n  ${r.problems.join('\n  ')}`);
    process.exit(1);
  }
  console.log(`迁移号顺序检查通过：${r.count} 个迁移，没有重复号；新加的都比目标分支的最大号大、连续`);
}
