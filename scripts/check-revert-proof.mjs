#!/usr/bin/env node
// 碰到并发或状态的 PR 要在正文写"## 回退验证"（crm-revert-check#1；C165 ③：
//   "撤掉修复，测试照样过"已经第 3 次——#166 backup_prune；#293 KYC 并发用例，换回旧代码 29 条全绿；#290 applyPayoutInTx 写死 PAYING，变异 52 条全绿。
//   研发交付前清单第 67 行早就写了"去掉锁的变异是否真变红"，还是犯，改成机器检查。案例：agents 仓库 岗位/研发/案例/断言对象本来不会动.md）。
// CI basic 跑：node scripts/check-revert-proof.mjs --base-ref origin/staging（PR 正文经环境变量 PR_BODY 传，不插进 run 脚本）。
//
// 触发（宁可宽）：和 --base-ref 比（git diff base...HEAD），正式代码（crm-app、mt-gateway、mt5-sim 的 src/main 下）新加或删掉的行里有：
//   ① FOR UPDATE / FOR SHARE / LOCK IN SHARE MODE；
//   ② 带状态条件的更新：这一行写了 status 条件（status = / <> / != / IN），前后 10 行内（新文件或旧文件里）有 UPDATE；
//   ③ LockOrder（锁顺序类，名字里带 LockOrder 的都算），或改到文件名带 LockOrder / Locks 的类。
//   删掉的行也算（拿掉一把锁、去掉一个状态条件同样要证明测试抓得到）。
// 触发了，PR 正文必须有一节"## 回退验证"（到下一个 ## 标题为止，代码块里的不算），并且下面二选一：
//   - 至少一行"回退 <哪个文件、哪一处> → <哪个用例> 红"（箭头 → 或 ->，行里要有"红"；照抄模板里的 <文件…> / <用例…> 不算）；
//     crm-revert-check#2（#295 审查 🟡1、🟡2）再核三样：① 这一节里任何一行"回退 … →"写了没红 / 不红 / 未红 / 没有红 / 没变红 / 仍绿 / 还是绿 之类，
//     整节不合格（撤掉修复测试不红 = 测试抓不到，先补测试；"红"字出现在否定里不能算数）；② 箭头左边要提到这次触发检查的文件之一（按文件名比，
//     XRepo.java 或 XRepo 都行）；③ 箭头右边的用例名（XxxTest 或 XxxTest.方法）要在 crm-app / mt-gateway / mt5-sim 的 src/test 里真有
//     （类按文件名找，写了方法的再核文件里有这个方法名）。判断前先去掉 HTML 注释 <!-- --> 里的内容（整节写在注释里不算）。
//   - 标题写成"## 回退验证：不适用（原因）"，括号里的原因不能空（误报时用；审查看原因站不站得住）。
// 不是 PR 的运行（GitHub Actions 里 push 到 staging / main、手动运行）：没有正文，只打印、不报（合进来之前那个 PR 已经查过）。
// 本机（pre-push-basic）：没有 GITHUB_EVENT_NAME 时照样要正文——用 node scripts/pre-push-basic.mjs --body <正文文件> 传。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：一节写在代码块里；只写标题没内容；照抄模板；不适用但括号空；没有箭头或没有"红"；锁写在删掉的行里；
//     FOR SHARE / LOCK IN SHARE MODE、小写；status 条件和 UPDATE 不在同一行；改 LockOrder 的调用；
//     （#2）"→ XTest 没红 / 不红"这类否定写法；随便写个不存在的用例名；左边不提触发的文件；整节写在 HTML 注释里。
//   拦不了（靠审查）：写了回退验证但没真回退过（这里只核写没写，真不真靠审查照着做一遍）；锁、状态条件是变量拼出来的、写在别处；
//     不在上面三类里的并发 / 状态修复（Redis 锁、乐观锁版本号、synchronized 之类）；
//     （#295 审查 🟢1）状态列不叫 status 的（payout_state、kyc_locked 等，只认 status 这个词）、乐观锁 version = ?、MySQL 的 <=>（null 安全等于）；
//     用例名真有，但它测的不是这处（只核存在，测得对不对靠审查）；否定换了说法（"测试照样过""全部通过"）——审查照着做一遍。
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = fileURLToPath(new URL('..', import.meta.url));
const CODE = /^(crm-app|mt-gateway|mt5-sim)\/src\/main\//;
const LOCK = /\bFOR\s+UPDATE\b|\bFOR\s+SHARE\b|\bLOCK\s+IN\s+SHARE\s+MODE\b/i;
const STATUS = /\bstatus\b\s*(=|<>|!=|\bIN\b|\bNOT\s+IN\b)/i;
const UPDATE = /\bUPDATE\b/i;
const LOCK_ORDER = /LockOrder/;
const WINDOW = 10;

/** git diff -U10 的文本 → 每个改动行 { file, line, side: '+'|'-', text, near: [前后 10 行的文本] } */
export function changedLines(diffText) {
  const out = [];
  let file = null;
  let hunk = [];
  const flush = () => {
    for (let i = 0; i < hunk.length; i++) {
      const h = hunk[i];
      if (h.side === ' ') continue;
      // 同一侧（新文件 = 上下文 + 新加的，旧文件 = 上下文 + 删掉的）前后 WINDOW 行
      const same = hunk.filter((x) => x.side === ' ' || x.side === h.side);
      const k = same.indexOf(h);
      out.push({ file, line: h.line, side: h.side, text: h.text, near: same.slice(Math.max(0, k - WINDOW), k + WINDOW + 1).map((x) => x.text) });
    }
    hunk = [];
  };
  let oldNo = 0;
  let newNo = 0;
  for (const raw of diffText.split('\n')) {
    if (raw.startsWith('diff --git ')) {
      flush();
      file = null;
      continue;
    }
    if (raw.startsWith('+++ ')) {
      const p = raw.slice(4);
      file = p === '/dev/null' ? file : p.replace(/^b\//, '');
      continue;
    }
    if (raw.startsWith('--- ')) {
      const p = raw.slice(4);
      if (p !== '/dev/null') file = p.replace(/^a\//, '');
      continue;
    }
    const m = /^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@/.exec(raw);
    if (m) {
      flush();
      oldNo = Number(m[1]);
      newNo = Number(m[2]);
      continue;
    }
    if (file == null) continue;
    const c = raw[0];
    if (c === '+') hunk.push({ side: '+', line: newNo++, text: raw.slice(1) });
    else if (c === '-') hunk.push({ side: '-', line: oldNo++, text: raw.slice(1) });
    else if (c === ' ') {
      hunk.push({ side: ' ', line: newNo, text: raw.slice(1) });
      oldNo++;
      newNo++;
    }
  }
  flush();
  return out;
}

/** 改动行 → 触发的地方 [{ where, why }]（只看正式代码） */
export function triggers(lines) {
  const hits = [];
  for (const l of lines) {
    if (!CODE.test(l.file)) continue;
    const where = `${l.file}:${l.line}（${l.side === '+' ? '新加' : '删掉'}）`;
    const file = l.file;
    if (LOCK.test(l.text)) hits.push({ file, where, why: '加锁读（FOR UPDATE / FOR SHARE）' });
    else if (STATUS.test(l.text) && l.near.some((t) => UPDATE.test(t))) hits.push({ file, where, why: '带状态条件的更新（UPDATE … WHERE … status）' });
    else if (LOCK_ORDER.test(l.text) || /(LockOrder|Locks)[A-Za-z]*\.java$/.test(l.file)) hits.push({ file, where, why: '锁顺序（LockOrder / *Locks 类）' });
  }
  return hits;
}

/** PR 正文 → { ok, why }：有没有合格的"## 回退验证" */
// 否定写法："红"字在里面但意思是没红（#295 审查 🟡1）
const NEG = /(没有?|不|未)(会|曾|再)?(变)?红|(仍然?|还是|依然|照样|照旧)(是|全)?绿/;
const TEST_NAME = /\b([A-Za-z_][A-Za-z0-9_]*Test)(?:\.([\p{L}\p{N}_$]+))?/gu;
const escapeRe = (x) => x.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

/**
 * PR 正文 → { ok, why }：有没有合格的"## 回退验证"。
 * ctx.files：这次触发检查的文件路径（给了就核箭头左边提到其中之一）；ctx.tests：用例类名 → 文件内容（没有这个类回 null；给了就核箭头右边的用例真有）
 */
export function checkBody(body, ctx = {}) {
  // 先去掉 HTML 注释（没闭合的算到结尾），里面的不算（#295 审查 🟡2）
  const text = String(body ?? '').replace(/\r\n/g, '\n').replace(/<!--[\s\S]*?(-->|$)/g, '');
  // 去掉代码块（``` 或 ~~~ 围起来的），里面的不算
  const lines = [];
  let fence = null;
  for (const l of text.split('\n')) {
    const f = /^\s*(```|~~~)/.exec(l);
    if (f) {
      if (fence == null) fence = f[1];
      else if (f[1] === fence) fence = null;
      continue;
    }
    if (fence == null) lines.push(l);
  }
  const start = lines.findIndex((l) => /^##\s*回退验证/.test(l.trim()));
  if (start < 0) return { ok: false, why: '正文里没有"## 回退验证"一节' };
  const head = lines[start].trim();
  const na = /^##\s*回退验证\s*[:：]\s*不适用\s*[（(](.*)[）)]\s*$/.exec(head);
  if (na) {
    if (na[1].trim() === '' || /^原因$/.test(na[1].trim())) return { ok: false, why: '"不适用"要在括号里写原因（不能空、不能只写"原因"）' };
    return { ok: true, why: `不适用：${na[1].trim()}` };
  }
  if (/不适用/.test(head)) return { ok: false, why: '不适用要写成"## 回退验证：不适用（原因）"，括号里写原因' };
  const sec = [];
  for (let i = start + 1; i < lines.length && !/^#{1,2}\s/.test(lines[i].trim()); i++) sec.push(lines[i]);
  const claims = sec.filter((l) => /回退\s*\S.*?(→|->)/.test(l));
  const neg = claims.find((l) => NEG.test(l.split(/→|->/).slice(1).join('→')));
  if (neg) return { ok: false, why: `"## 回退验证"里有一行写的是没红（${neg.trim().slice(0, 80)}）：撤掉修复测试不红，说明测试抓不到，先补能变红的用例；真的不适用写"## 回退验证：不适用（原因）"` };
  const good = claims.filter((l) => /回退\s*\S.*?(→|->)\s*\S.*红/.test(l) && !/<\s*(文件|用例)/.test(l));
  if (!good.length) return { ok: false, why: '"## 回退验证"下面没有一行"回退 <哪个文件、哪一处> → <哪个用例> 红"（模板原样照抄不算）' };
  for (const l of good) {
    const [left, ...rest] = l.split(/→|->/);
    const right = rest.join('→');
    if (ctx.files && ctx.files.length) {
      const stems = [...new Set(ctx.files.map((f) => f.split('/').pop().replace(/\.[A-Za-z]+$/, '')))];
      if (!stems.some((st) => new RegExp(`(^|[^A-Za-z0-9_])${escapeRe(st)}([^A-Za-z0-9_]|$)`).test(left)))
        return { ok: false, why: `这一行箭头左边没提到这次触发检查的文件（${stems.slice(0, 5).join('、')} 之一）：${l.trim().slice(0, 80)}` };
    }
    if (ctx.tests) {
      const names = [...right.matchAll(TEST_NAME)];
      if (!names.length) return { ok: false, why: `这一行箭头右边没写用例名（XxxTest 或 XxxTest.方法）：${l.trim().slice(0, 80)}` };
      for (const [, cls, method] of names) {
        const src = ctx.tests(cls);
        if (src == null) return { ok: false, why: `用例 ${cls} 在 src/test 里找不到：${l.trim().slice(0, 80)}` };
        if (method && !src.includes(method)) return { ok: false, why: `${cls} 里没有 ${method}：${l.trim().slice(0, 80)}` };
      }
    }
  }
  return { ok: true, why: `${good.length} 行回退验证` };
}

export const TEMPLATE = [
  '## 回退验证',
  '- 回退 crm-app/…/XxxService.java 的 FOR UPDATE（改回不加锁）→ XxxConcurrencyTest.两个人同时提交只成功一个 红',
  '- 回退 …Repo.java 第 N 行的 status 条件 → XxxTest.已经付过的不再付 红',
  '（误报时写：## 回退验证：不适用（原因））',
].join('\n');

/** 整体判断：触发了、正文不合格 → 返回要打印的问题；否则 [] */
export function check({ diff, body, event, tests = () => null }) {
  const hits = triggers(changedLines(diff));
  if (!hits.length) return { problems: [], note: '没有碰到加锁读、带状态条件的更新、锁顺序，不用写回退验证' };
  if (event && event !== 'pull_request') return { problems: [], note: `不是 PR（${event}），没有正文，不查（合进来之前的 PR 已经查过）` };
  const b = checkBody(body, { files: hits.map((h) => h.file), tests });
  if (b.ok) return { problems: [], note: `碰到 ${hits.length} 处并发 / 状态代码，回退验证：${b.why}` };
  return {
    problems: [
      `这个 PR 碰到了并发 / 状态代码（${hits.length} 处），${b.why}：`,
      ...hits.slice(0, 20).map((h) => `  ${h.where}：${h.why}`),
      ...(hits.length > 20 ? [`  …还有 ${hits.length - 20} 处`] : []),
      '要证明"撤掉修复，测试会红"（#166、#293、#290 都是撤掉修复测试照样过）：实际回退一处、跑一遍，在 PR 正文写：',
      ...TEMPLATE.split('\n').map((l) => `    ${l}`),
    ],
  };
}

function main(argv) {
  const i = argv.indexOf('--base-ref');
  const base = i >= 0 ? argv[i + 1] : 'origin/staging';
  if (!base) {
    console.error('用法：node scripts/check-revert-proof.mjs --base-ref origin/staging');
    return 2;
  }
  const diff = execFileSync('git', ['diff', '--no-color', '--no-ext-diff', '-U10', `${base}...HEAD`, '--', 'crm-app/src/main', 'mt-gateway/src/main', 'mt5-sim/src/main'], {
    cwd: ROOT,
    encoding: 'utf8',
    maxBuffer: 256 * 1024 * 1024,
  });
  // 用例索引：三个模块 src/test 下的文件，类名（文件名去掉扩展名）→ 路径；内容用到才读
  const idx = new Map();
  const ls = execFileSync('git', ['ls-files', '--', 'crm-app/src/test', 'mt-gateway/src/test', 'mt5-sim/src/test'], { cwd: ROOT, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  for (const f of ls.split('\n').filter(Boolean)) idx.set(f.split('/').pop().replace(/\.[A-Za-z]+$/, ''), f);
  const tests = (cls) => (idx.has(cls) ? readFileSync(join(ROOT, idx.get(cls)), 'utf8') : null);
  // 本机（没有 GITHUB_EVENT_NAME）当 PR 查；CI 里 push / 手动运行不查
  const r = check({ diff, body: process.env.PR_BODY ?? '', event: process.env.GITHUB_EVENT_NAME || '', tests });
  if (r.problems.length) {
    console.log(r.problems.join('\n'));
    return 1;
  }
  console.log(`回退验证检查通过：${r.note}`);
  return 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exit(main(process.argv.slice(2)));
