#!/usr/bin/env node
// 外包交付预检（做法 06 第 2 条；《外包交付只在旧基线上自测》同类第 4 次 → C165 ③ 改成机器检查）。
// 外包交来的分支或 bundle 先跑这个脚本：不过就直接退回，不进人工审查；外包自己交付前也要跑，并把输出附在交付说明里。
// 通过以后转主会话审查（项目索引"外包交付怎么验收"）。CI 不对 PR 跑这个预检（外包分支不走我们的 PR），只跑它自己的测试。
//
// 用法（在 crm 仓库里，scripts/node_modules 已装：npm ci --prefix scripts --ignore-scripts）：
//   git fetch origin staging:refs/remotes/origin/staging
//   node scripts/precheck-outsource.mjs --base origin/staging --head <ref> (--completion <完成表.md> | --no-completion) [--json]
//   bundle：先 git fetch <文件.bundle> <分支>:refs/precheck/<名字>，再 --head refs/precheck/<名字>
//   外包交付必须带 --completion（没传判不通过）；--no-completion 只给我方自己用，第 6 项写"已明确跳过"。两个都传是参数错。
//   输出中文，每项"通过 / 不通过 / 需人工确认 / 跳过（写原因）"。退出码：没有"不通过""需人工确认"才是 0（跳过不算失败，但原因照列；
//   只有两种跳过：--no-completion、本机没有 gitleaks——后者以 CI basic 的 gitleaks 为准）；
//   有"不通过"或"需人工确认"是 1；参数错、取不到 ref 是 2。--json 时只输出一个 JSON（结构见 report()）。
//
// "外包这次改了什么"一律按 分叉点（merge-base(head, base)）→ head 算，基线是不是最新单独由第 1 项查。
// 检查项：
//   1 基线：merge-base(head, base) 必须等于 base 的最新提交；否则"基于旧 staging，先 rebase"，列落后的提交数。
//   2 已有检查全部重跑：在 head 的临时 worktree 里，按 CI basic 的参数跑 base 上 scripts/ 下每一个 check-*.mjs（不含 .test.mjs）。
//     外包改过的检查脚本（head 和分叉点不一样）按 base 上的版本跑，免得改检查放过自己；head 上还没有的（base 新加的）判不通过；check-coverage 照 CI 走 scripts/ci-coverage.sh --static
//     （它固定对 origin/staging 比，--base 不是 origin/staging 时会注明）；check-migrations 带 --base-ref <base>。不复制它们的逻辑，只看退出码。
//   3 迁移编号：crm-app/src/main/resources/db/migration（含子目录）里新加的 V 文件，编号紧接 base 上最大的编号、只许整数、不跳号、不重号；
//     已发布（base 上有、分叉点也有）的迁移不许改、不许删——复用 check-migrations 的 checkImmutable、fileNameProblem、byVersion。
//   4 镜像钉死：Dockerfile、deploy/*.yml、.github/workflows/*.yml 里第三方镜像（复用 check-images 的 imageRefs）分叉点 → head 一处都不许变。
//   5 不许碰的路径：清单 scripts/precheck-outsource.forbidden（读 base 上的那份；base 上还没有时读本地的并注明），改到就列文件。
//   6 完成表的证明测试真实存在（--completion；没传判不通过，--no-completion 明确跳过）：格式见下面"完成表"。
//   7 审计断言要带对象（启发式）：分叉点 → head 新增 / 改过的测试行所在的语句里，查 audit_log 的 SQL 要在 WHERE 里同时有 object_type 和 object_id；
//     AuditQuery.Filter(…) 第 3、4 个参数（objectType、objectId）不许是 null；请求 /api/admin/audit?… 要同时带 objectType= 和 objectId=。
//   8 没有放宽测试（底线 6）：新增行里的 @Disabled、@Ignore、assumeTrue / assumeFalse / assumingThat、.skip、.only、fixme、xit / xdescribe、skip: / only: 选项、
//     --test-skip-pattern 之类 → 不通过；分叉点上有、head 上没了的测试（Java：类名#方法名；JS / TS：文件::用例名）→ 不通过；
//     测试、e2e、CI、pom.xml 里新增的超时 / 等待写法（timeout、atMost、Thread.sleep、waitFor…带数字）→ 需人工确认
//     （不认单独的 Duration.ofXxx(…)：测试里拨时钟常用，误报太多；超时写成常量也认不出）。
//   9 密钥：仓库的密钥扫描是 CI basic 的 gitleaks（gitleaks-action，没有 allowlist 文件）。本机有 gitleaks 命令就对 分叉点..head 跑
//     gitleaks detect --log-opts（不带 --config，不加 allowlist）；没有就跳过并写原因（交给 CI 那一步）。
//  10 提交信息：base..head 每个提交的作者邮箱只许 outsource@example.invalid、GitHub noreply（…@users.noreply.github.com、noreply@github.com）、
//     noreply@anthropic.com；别的判"需人工确认"（可能是真实个人邮箱，不在输出以外的地方转述）。
//
// 完成表（--completion 传的 Markdown）：任意位置一张表，表头有一列叫"证明测试"；这一列每格写一个或多个用反引号包起来的引用（用、或 , 隔开）：
//   Java：`类名#方法名`、`包名.类名#方法名` 或 `crm-app/src/test/java/…/类名.java#方法名`（类名只在 src/test 下找，同名多个要写全路径）；
//   JS / TS：`文件路径::用例名`（用例名是 test( / it( 的第一个字符串参数，一字不差）。
//   例：| 🔴1 验证码错误次数不随回滚 | crm-app/src/main/java/…/Reset2faService.java:120 | `Reset2faTest#wrongCodeSurvivesRollback` |
//   空格子、写"无"、没有反引号引用的行都算"没用例 = 没做"，判不通过。每个引用在 head 上要找到，并且：Java 方法带 @Test 一类注解、
//   方法和类都没有 @Disabled* / @Ignore、方法体里没有 assume* / Assumptions；JS / TS 用例不是 .skip / .only / .todo / .fixme、
//   不带 skip / todo / only 选项、用例体里没有 test.skip( / test.fixme(、文件里没有 describe.skip / describe.only。
//
// **第 7 项查不到的写法**（启发式，只挡"不小心"，故意绕过靠审查）：表名放在常量 / 变量 / String.format / 拼接里（TableNames.AUDIT、"audit" + "_log"）、
//   unicode 转义；SQL 分几条语句拼（StringBuilder.append、先赋值后追加）；WHERE 条件放在变量里（这种会误报）；object_type / object_id 只是出现在
//   WHERE 里但不是等值过滤（IS NOT NULL、OR、在子查询里）；查询写在没改动的辅助方法里（只看改动行所在的语句）；通过别的仓储类或视图读审计；
//   请求地址拼出来的（"/api/admin/audit" + query）；同一语句里别的字符串（断言说明）碰巧含 object_type 会被当成过滤条件；
//   JS 里含引号的正则字面量、模板字符串里嵌套反引号会让切语句出错。变异清单在 PR 说明里。
// **第 8 项查不到的**：断言改弱（isEqualTo → isNotNull）、删断言不删用例、把用例挪进不会跑的类或文件、改 surefire / Playwright 的筛选配置
//   （.github/、e2e/support/、scripts/ 在第 5 项挡）、调大超时但写法不带数字（常量）。
import { execFileSync, spawnSync } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, readdirSync, rmSync, symlinkSync, writeFileSync, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve, basename } from 'node:path';
import { fileURLToPath } from 'node:url';
import { checkImmutable, fileNameProblem, byVersion } from './check-migrations.mjs';
import { imageRefs } from './check-images.mjs';

export const PASS = '通过';
export const FAIL = '不通过';
export const MANUAL = '需人工确认';
export const SKIP = '跳过';

export const MIGRATION_DIR = 'crm-app/src/main/resources/db/migration';
export const FORBIDDEN_FILE = 'scripts/precheck-outsource.forbidden';
const HERE = dirname(fileURLToPath(import.meta.url));

// ---------- git ----------
export function git(repo, args, opts = {}) {
  return execFileSync('git', ['-c', 'core.quotePath=false', ...args], { cwd: repo, encoding: 'utf8', maxBuffer: 256 * 1024 * 1024, stdio: ['ignore', 'pipe', 'pipe'], ...opts });
}
function gitOk(repo, args) {
  try { return git(repo, args); } catch { return null; }
}
/** 某个提交上的文件内容；没有返回 null */
export function show(repo, sha, path) {
  return gitOk(repo, ['show', `${sha}:${path}`]);
}
/** 某个提交上某目录下（递归）的文件路径 */
export function lsTree(repo, sha, dir = '') {
  const out = gitOk(repo, ['ls-tree', '-r', '-z', '--name-only', sha, ...(dir ? ['--', dir] : [])]);
  return out ? out.split('\0').filter(Boolean) : [];
}

/** 解析 ref，建上下文：{ repo, base, head, baseSha, headSha, mb } */
export function context(repo, base, head) {
  const rev = (r) => {
    const s = gitOk(repo, ['rev-parse', '--verify', '-q', `${r}^{commit}`]);
    if (!s) throw new Error(`取不到 ${r}（先 git fetch；bundle 先 git fetch <文件> <分支>:refs/precheck/<名字>）`);
    return s.trim();
  };
  const baseSha = rev(base);
  const headSha = rev(head);
  const mbOut = gitOk(repo, ['merge-base', headSha, baseSha]);
  return { repo, base, head, baseSha, headSha, mb: mbOut ? mbOut.trim() : null };
}
/** 外包这次的起点：分叉点；没有共同祖先时用 base */
const from = (ctx) => ctx.mb ?? ctx.baseSha;

/** 分叉点 → head 改了哪些文件：[{ status, path, old }]（改名的 old 是原路径） */
export function changedFiles(ctx) {
  const out = git(ctx.repo, ['diff', '--name-status', '-z', '-M', from(ctx), ctx.headSha]).split('\0');
  const files = [];
  for (let i = 0; i < out.length - 1;) {
    const st = out[i++];
    if (!st) continue;
    if (st[0] === 'R' || st[0] === 'C') { const old = out[i++]; files.push({ status: st[0], path: out[i++], old }); }
    else files.push({ status: st[0], path: out[i++], old: null });
  }
  return files;
}

/** 分叉点 → head 的逐行差异：Map<新路径, { old, added: [{ line, text }], removed: [{ line, text }] }> */
export function lineDiff(ctx, paths = []) {
  const out = git(ctx.repo, ['diff', '--no-color', '--no-ext-diff', '-U0', '-M', '--src-prefix=a/', '--dst-prefix=b/', from(ctx), ctx.headSha, '--', ...paths]);
  const files = new Map();
  let cur = null;
  let oldNo = 0;
  let newNo = 0;
  for (const l of out.split('\n')) {
    if (l.startsWith('diff --git ')) { cur = null; continue; }
    if (l.startsWith('--- ')) { cur = { old: l === '--- /dev/null' ? null : l.slice(6), added: [], removed: [] }; continue; }
    if (l.startsWith('+++ ') && cur) {
      const p = l === '+++ /dev/null' ? cur.old : l.slice(6);
      files.set(p, cur);
      continue;
    }
    const h = /^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@/.exec(l);
    if (h) { oldNo = Number(h[1]); newNo = Number(h[2]); continue; }
    if (!cur) continue;
    if (l.startsWith('+')) cur.added.push({ line: newNo++, text: l.slice(1) });
    else if (l.startsWith('-')) cur.removed.push({ line: oldNo++, text: l.slice(1) });
  }
  return files;
}

const result = (id, name, status, details = [], reason = '') => ({ id, name, status, reason, details });

// ---------- 1 基线 ----------
export function checkBaseline(ctx) {
  const name = '基线（基于最新 base）';
  if (!ctx.mb) return result(1, name, FAIL, [`head 和 ${ctx.base} 没有共同祖先`], '基于旧 staging，先 rebase');
  if (ctx.mb === ctx.baseSha) return result(1, name, PASS, [`分叉点就是 ${ctx.base} 的最新提交 ${ctx.baseSha.slice(0, 7)}`]);
  const behind = Number(git(ctx.repo, ['rev-list', '--count', `${ctx.headSha}..${ctx.baseSha}`]).trim());
  const list = git(ctx.repo, ['log', '--format=%h %s', '-n', '10', `${ctx.headSha}..${ctx.baseSha}`]).trim().split('\n').filter(Boolean);
  return result(1, name, FAIL, [`分叉点 ${ctx.mb.slice(0, 7)}，${ctx.base} 最新 ${ctx.baseSha.slice(0, 7)}：落后 ${behind} 个提交`, ...list.map((x) => `  落后：${x}`), ...(behind > 10 ? [`  ……另 ${behind - 10} 个`] : [])], `基于旧 staging，先 rebase（落后 ${behind} 个提交）`);
}

// ---------- 2 已有检查全部重跑 ----------
/** base 上 scripts/ 下的 check-*.mjs（不含 .test.mjs），按名字排 */
export function existingChecks(ctx) {
  return lsTree(ctx.repo, ctx.baseSha, 'scripts').filter((p) => /^scripts\/check-[^/]+\.mjs$/.test(p) && !p.endsWith('.test.mjs')).sort();
}
/** 每个检查怎么调（照 .github/workflows/ci.yml basic 那几步的参数）：{ cmd, args, note } */
export function invocation(ctx, script) {
  const f = basename(script);
  if (f === 'check-migrations.mjs') return { cmd: process.execPath, args: [script, '--base-ref', ctx.baseSha], shown: `node ${script} --base-ref ${ctx.base}` };
  if (f === 'check-coverage.mjs' && show(ctx.repo, ctx.baseSha, 'scripts/ci-coverage.sh') !== null) {
    const note = ctx.base === 'origin/staging' ? '' : `（ci-coverage.sh 固定对 origin/staging 比，不是 ${ctx.base}）`;
    return { cmd: 'bash', args: ['scripts/ci-coverage.sh', '--static'], shown: `scripts/ci-coverage.sh --static${note}`, extra: ['scripts/ci-coverage.sh'] };
  }
  return { cmd: process.execPath, args: [script], shown: `node ${script}` };
}

export function checkExisting(ctx) {
  const name = '已有检查全部重跑';
  const scripts = existingChecks(ctx);
  if (!scripts.length) return result(2, name, SKIP, [], `${ctx.base} 上 scripts/ 下没有 check-*.mjs`);
  const tmp = mkdtempSync(join(tmpdir(), 'precheck-outsource-'));
  const wt = join(tmp, 'head');
  const details = [];
  let bad = 0;
  try {
    git(ctx.repo, ['worktree', 'add', '--detach', '-q', wt, ctx.headSha]);
    const nm = join(ctx.repo, 'scripts', 'node_modules');
    // 依赖：建真的 scripts/node_modules 目录，里面每个包链到本仓库已装好的（整个目录做成链接时 .gitignore 的 node_modules/ 认不出，check-project-index 会把它当新文件）
    if (existsSync(nm) && existsSync(join(wt, 'scripts')) && !existsSync(join(wt, 'scripts', 'node_modules'))) {
      mkdirSync(join(wt, 'scripts', 'node_modules'));
      for (const d of readdirSync(nm)) symlinkSync(join(nm, d), join(wt, 'scripts', 'node_modules', d));
    }
    for (const s of scripts) {
      const inv = invocation(ctx, s);
      // 外包改过的检查脚本（head 和分叉点不一样）按 base 上的版本跑：改检查放过自己不算数（改了本身由第 5 项报）；没改的照 head 的跑
      let missing = false;
      for (const p of [s, ...(inv.extra ?? [])]) {
        const want = show(ctx.repo, ctx.baseSha, p);
        const was = show(ctx.repo, from(ctx), p);
        const have = existsSync(join(wt, p)) ? readFileSync(join(wt, p), 'utf8') : null;
        if (have === null && was === null) { missing = true; continue; }
        if (want !== null && have !== was) {
          mkdirSync(dirname(join(wt, p)), { recursive: true });
          writeFileSync(join(wt, p), want);
          details.push(`  注意：head 改了 ${p}，按 ${ctx.base} 上的版本跑`);
        }
      }
      if (missing) {
        bad++;
        details.push(`${FAIL}：${inv.shown} → head 上还没有这个检查（${ctx.base} 上新加的，基线落后，先 rebase）`);
        continue;
      }
      const r = spawnSync(inv.cmd, inv.args, { cwd: wt, encoding: 'utf8', timeout: 10 * 60 * 1000, env: { ...process.env, RUNNER_TEMP: tmp }, maxBuffer: 64 * 1024 * 1024 });
      const ok = r.status === 0;
      if (!ok) bad++;
      details.push(`${ok ? PASS : FAIL}：${inv.shown}${r.error ? `（${r.error.message}）` : ` → 退出码 ${r.status}`}`);
      if (!ok) {
        const tail = `${r.stdout ?? ''}${r.stderr ?? ''}`.trim().split('\n').slice(-15);
        details.push(...tail.map((x) => `    | ${x}`));
      }
    }
  } finally {
    gitOk(ctx.repo, ['worktree', 'remove', '--force', wt]);
    rmSync(tmp, { recursive: true, force: true });
  }
  details.unshift(`调用的脚本（${scripts.length} 个，用 ${ctx.base} 上的版本，在 head 的临时 worktree 里跑）：${scripts.map((s) => basename(s)).join('、')}`);
  return result(2, name, bad ? FAIL : PASS, details, bad ? `${bad} 个检查没过` : '');
}

// ---------- 3 迁移编号 ----------
const VERSION = /^V(\d+(?:[._]\d+)*)__/;
export function checkMigrationNumbers(ctx) {
  const name = '迁移编号（紧接 base、不跳号不重号、已发布的不许改）';
  const list = (sha) => lsTree(ctx.repo, sha, MIGRATION_DIR).filter((p) => p.endsWith('.sql'));
  const baseFiles = list(ctx.baseSha);
  const headFiles = list(ctx.headSha);
  const mbFiles = new Set(list(from(ctx)));
  const baseNames = new Set(baseFiles);
  const problems = [];
  const intVersion = (p) => {
    const m = VERSION.exec(basename(p));
    return m && /^\d+$/.test(m[1]) ? Number(m[1]) : null;
  };
  const max = Math.max(0, ...baseFiles.map(intVersion).filter((v) => v !== null));
  const added = headFiles.filter((p) => !baseNames.has(p)).sort((a, b) => byVersion(basename(a), basename(b)));
  const seen = new Map();
  let expect = max + 1;
  for (const p of added) {
    const f = basename(p);
    const nameProblem = fileNameProblem(f);
    if (nameProblem) { problems.push(nameProblem); continue; }
    const v = intVersion(p);
    if (v === null) { problems.push(`${p}：新迁移只许整数版本号（V${max + 1}__…），不许 V${VERSION.exec(f)[1]}`); continue; }
    if (seen.has(v)) problems.push(`${p}：重号，V${v} 已经有 ${seen.get(v)}`);
    else if (v <= max) problems.push(`${p}：重号或倒退，${ctx.base} 上最大已经是 V${max}，新迁移从 V${max + 1} 起`);
    else if (v !== expect) problems.push(`${p}：跳号，应该是 V${expect}`);
    if (!seen.has(v)) seen.set(v, p);
    if (v === expect) expect++;
  }
  // 已发布：base 上有、分叉点上也有（外包开工时就在）——不许改、不许删；复用 check-migrations 的比较
  const top = (sha, names) => new Map(names.filter((p) => dirname(p) === MIGRATION_DIR).map((p) => [basename(p), show(ctx.repo, sha, p)]));
  const published = top(ctx.baseSha, baseFiles.filter((p) => mbFiles.has(p)));
  const now = top(ctx.headSha, headFiles);
  problems.push(...checkImmutable(published, now).map((x) => `${MIGRATION_DIR}/${x}`));
  for (const p of baseFiles) if (!mbFiles.has(p) && !headFiles.includes(p)) problems.push(`${p}：${ctx.base} 上新合入的迁移，head 上还没有（基线落后，先 rebase）`);
  // 子目录里已发布的（Flyway 也扫子目录）
  for (const p of baseFiles) if (dirname(p) !== MIGRATION_DIR && mbFiles.has(p) && show(ctx.repo, ctx.headSha, p) !== show(ctx.repo, ctx.baseSha, p)) problems.push(`${p}：已发布的迁移被改了或删了`);
  const info = `${ctx.base} 上最大 V${max}；新加 ${added.length} 个${added.length ? `：${added.map((p) => basename(p)).join('、')}` : ''}`;
  return result(3, name, problems.length ? FAIL : PASS, [info, ...problems], problems.length ? `${problems.length} 处` : '');
}

// ---------- 4 镜像钉死 ----------
export const IMAGE_FILE = (p) => basename(p) === 'Dockerfile' || /^deploy\/[^/]+\.ya?ml$/.test(p) || /^\.github\/workflows\/[^/]+\.ya?ml$/.test(p);
export function checkImages(ctx) {
  const name = '镜像钉死（版本和 sha 不许改）';
  const refsAt = (sha) => {
    const m = new Map();
    for (const p of lsTree(ctx.repo, sha).filter(IMAGE_FILE)) m.set(p, imageRefs(p, show(ctx.repo, sha, p) ?? '').map((r) => r.ref).sort());
    return m;
  };
  const a = refsAt(from(ctx));
  const b = refsAt(ctx.headSha);
  const problems = [];
  for (const p of new Set([...a.keys(), ...b.keys()])) {
    const x = a.get(p) ?? [];
    const y = b.get(p) ?? [];
    const gone = x.filter((r) => !y.includes(r));
    const added = y.filter((r) => !x.includes(r));
    if (gone.length || added.length || x.length !== y.length) problems.push(`${p}：${gone.map((r) => `去掉 ${r}`).concat(added.map((r) => `加了 ${r}`)).join('；') || '镜像个数变了'}`);
  }
  const count = [...a.values()].reduce((n, r) => n + r.length, 0);
  if (!problems.length) return result(4, name, PASS, [`${a.size} 个文件、${count} 处第三方镜像，分叉点 → head 没变`]);
  return result(4, name, FAIL, [...problems, '镜像版本变更必须单独提出（交我方研发 / 运维，不在外包交付里改）'], '镜像版本变更必须单独提出');
}

// ---------- 5 不许碰的路径 ----------
/** 清单：每行一个路径；# 起是注释；结尾 / 是整个目录；* 不跨 /，** 跨 / */
export function parseForbidden(text) {
  return text.split('\n').map((l) => l.replace(/#.*/, '').trim()).filter(Boolean);
}
export function matchForbidden(pattern, path) {
  if (pattern.endsWith('/')) return path.startsWith(pattern);
  const re = new RegExp('^' + pattern.split('**').map((s) => s.split('*').map((t) => t.replace(/[.+?^${}()|[\]\\]/g, '\\$&')).join('[^/]*')).join('.*') + '$');
  return re.test(path);
}
export function checkForbidden(ctx) {
  const name = '不许碰的路径';
  let text = show(ctx.repo, ctx.baseSha, FORBIDDEN_FILE);
  const notes = [];
  if (text === null) {
    const local = join(HERE, 'precheck-outsource.forbidden');
    if (!existsSync(local)) return result(5, name, FAIL, [], `${ctx.base} 上和本地都没有 ${FORBIDDEN_FILE}`);
    text = readFileSync(local, 'utf8');
    notes.push(`注意：${ctx.base} 上还没有 ${FORBIDDEN_FILE}，用的是本地这份`);
  }
  const patterns = parseForbidden(text);
  if (!patterns.length) return result(5, name, FAIL, notes, '清单是空的');
  const hits = [];
  for (const f of changedFiles(ctx)) {
    for (const p of [f.path, f.old].filter(Boolean)) {
      const pat = patterns.find((x) => matchForbidden(x, p));
      if (pat) { hits.push(`${f.status} ${f.old ? `${f.old} → ` : ''}${f.path}（清单：${pat}）`); break; }
    }
  }
  if (!hits.length) return result(5, name, PASS, [...notes, `清单 ${patterns.length} 条，没有改到`]);
  return result(5, name, FAIL, [...notes, ...hits], `改了 ${hits.length} 个不许外包改的文件`);
}

// ---------- 源码扫描工具（Java / JS / TS） ----------
/**
 * 把注释换成空格、字符串内容换成空格（引号留着），长度和位置不变。认 // 和块注释、"…"、'…'、`…`（整段当字符串）、Java 文本块 """…"""。
 * strings：[{ start, end, text }]（start 是开引号的位置）
 */
export function mask(src) {
  const out = src.split('');
  const strings = [];
  const n = src.length;
  const blank = (a, b) => { for (let k = a; k < b; k++) if (out[k] !== '\n') out[k] = ' '; };
  let i = 0;
  while (i < n) {
    const c = src[i];
    if (c === '/' && src[i + 1] === '/') { const e = src.indexOf('\n', i); const end = e < 0 ? n : e; blank(i, end); i = end; continue; }
    if (c === '/' && src[i + 1] === '*') { const e = src.indexOf('*/', i + 2); const end = e < 0 ? n : e + 2; blank(i, end); i = end; continue; }
    if (src.startsWith('"""', i)) {
      let j = i + 3;
      while (j < n && !src.startsWith('"""', j)) j += src[j] === '\\' ? 2 : 1;
      strings.push({ start: i, end: Math.min(j + 3, n), text: src.slice(i + 3, j) });
      blank(i + 3, j); i = Math.min(j + 3, n); continue;
    }
    if (c === '"' || c === "'" || c === '`') {
      let j = i + 1;
      let text = '';
      while (j < n && src[j] !== c && (c === '`' || src[j] !== '\n')) {
        if (src[j] === '\\') { text += src[j + 1] ?? ''; j += 2; continue; }
        text += src[j++];
      }
      strings.push({ start: i, end: Math.min(j + 1, n), text });
      blank(i + 1, j); i = Math.min(j + 1, n); continue;
    }
    i++;
  }
  return { code: out.join(''), strings };
}
const lineAt = (src, pos) => src.slice(0, pos).split('\n').length;

/** 按 ; { } 切语句（在 mask 后的代码上切）：[{ start, end, code, strings: [文字] }] */
export function statements(src) {
  const { code, strings } = mask(src);
  const stmts = [];
  let start = 0;
  let si = 0;
  const cut = (end) => {
    const ss = [];
    while (si < strings.length && strings[si].start < end) ss.push(strings[si++].text);
    let s = start;
    while (s < end && /\s/.test(code[s])) s++;
    if (s < end) stmts.push({ start: s, end, code: code.slice(s, end), strings: ss });
    start = end;
  };
  for (let i = 0; i < code.length; i++) if (code[i] === ';' || code[i] === '{' || code[i] === '}') cut(i + 1);
  cut(code.length);
  return stmts;
}

/** 从 pos（左括号）起配对到右括号，返回右括号位置（在 mask 后的代码上） */
function closeParen(code, pos, open = '(', close = ')') {
  let d = 0;
  for (let i = pos; i < code.length; i++) {
    if (code[i] === open) d++;
    else if (code[i] === close && --d === 0) return i;
  }
  return -1;
}
/** 顶层逗号切参数 */
function splitArgs(s) {
  const out = [];
  let d = 0;
  let cur = '';
  for (const c of s) {
    if ('([{<'.includes(c)) d++;
    else if (')]}>'.includes(c)) d--;
    if (c === ',' && d === 0) { out.push(cur.trim()); cur = ''; } else cur += c;
  }
  if (cur.trim()) out.push(cur.trim());
  return out;
}

const JAVA_TEST_ANN = new Set(['Test', 'ParameterizedTest', 'RepeatedTest', 'TestFactory', 'TestTemplate']);
const DISABLED = (a) => /^(?:Disabled\w*|Ignore)$/.test(a);
/**
 * Java 源码里的测试方法：[{ name, annotations, line, body }]，classAnnotations：类前面的注解名。
 * 只认注解名的最后一段（org.junit.jupiter.api.Test 也算 Test）。
 */
export function javaTests(src) {
  const { code } = mask(src);
  const tests = [];
  const annRe = /@([\w.]+)/g;
  let m;
  const classAnnotations = [];
  const classRe = /((?:@[\w.]+(?:\s*\([^)]*\))?\s*)*)(?:public\s+|final\s+|abstract\s+|static\s+)*class\s+\w+/g;
  while ((m = classRe.exec(code))) for (const a of m[1].matchAll(/@([\w.]+)/g)) classAnnotations.push(a[1].split('.').pop());
  while ((m = annRe.exec(code))) {
    if (!JAVA_TEST_ANN.has(m[1].split('.').pop())) continue;
    // 往前收同一组注解（到上一个 ; { } 为止），往后跳过别的注解，找方法名
    const prevBoundary = Math.max(code.lastIndexOf(';', m.index), code.lastIndexOf('{', m.index), code.lastIndexOf('}', m.index));
    const annotations = [...code.slice(prevBoundary + 1, m.index).matchAll(/@([\w.]+)/g)].map((a) => a[1].split('.').pop());
    let i = m.index;
    const after = [];
    for (;;) {
      const a = /^\s*@([\w.]+)\s*/.exec(code.slice(i));
      if (!a) break;
      after.push(a[1].split('.').pop());
      i += a[0].length;
      if (code[i] === '(') { const e = closeParen(code, i); if (e < 0) break; i = e + 1; }
    }
    const decl = /^[\s\w<>[\],.?]*?(\w+)\s*\(/.exec(code.slice(i));
    if (!decl) continue;
    const paren = i + decl[0].length - 1;
    const pe = closeParen(code, paren);
    const brace = pe < 0 ? -1 : code.indexOf('{', pe);
    const be = brace < 0 ? -1 : closeParen(code, brace, '{', '}');
    tests.push({ name: decl[1], annotations: [...annotations, ...after], line: lineAt(src, m.index), body: brace < 0 ? '' : src.slice(brace, be < 0 ? undefined : be + 1), bodyCode: brace < 0 ? '' : code.slice(brace, be < 0 ? undefined : be + 1) });
    annRe.lastIndex = Math.max(annRe.lastIndex, i);
  }
  return { tests, classAnnotations };
}

/** JS / TS 用例：[{ title, mods, line, head, bodyCode }]；fileMods：describe.skip / .only 之类 */
export function jsTests(src) {
  const { code, strings } = mask(src);
  const tests = [];
  const re = /(^|[^\w.$])(test|it)((?:\s*\.\s*\w+)*)\s*\(\s*(['"`])/g;
  let m;
  while ((m = re.exec(code))) {
    const mods = m[3].replace(/\s/g, '').split('.').filter(Boolean);
    if (mods.some((x) => ['describe', 'step', 'use', 'beforeEach', 'afterEach', 'beforeAll', 'afterAll', 'before', 'after', 'extend', 'info', 'setTimeout', 'slow', 'expect'].includes(x))) continue;
    const q = m.index + m[0].length - 1;
    const s = strings.find((x) => x.start === q);
    if (!s) continue;
    const open = code.indexOf('(', m.index + m[1].length);
    const close = closeParen(code, open);
    const all = code.slice(open, close < 0 ? undefined : close + 1);
    const arrow = all.search(/=>|function\b/);
    tests.push({ title: s.text, mods, line: lineAt(src, m.index + m[1].length), head: arrow < 0 ? all : all.slice(0, arrow), bodyCode: arrow < 0 ? '' : all.slice(arrow) });
  }
  const fileMods = [...code.matchAll(/\bdescribe((?:\s*\.\s*\w+)+)\s*\(/g)].map((x) => x[1].replace(/\s/g, '')).filter((x) => /\.(skip|only|fixme|todo)\b/.test(x));
  return { tests, fileMods };
}

export const isJava = (p) => p.endsWith('.java');
export const isJs = (p) => /\.(?:[cm]?js|tsx?|jsx)$/.test(p);
/** 测试文件：src/test 下、e2e/ 下、*.test.* / *.spec.* */
export const isTestFile = (p) => /(^|\/)src\/test\//.test(p) || /^e2e\//.test(p) || /\.(?:test|spec)\.[cm]?[jt]sx?$/.test(p);

// ---------- 6 完成表 ----------
/** 解析完成表：[{ row, refs: [引用] }]（只取"证明测试"那一列） */
export function parseCompletion(md) {
  const rows = [];
  const lines = md.split('\n');
  const cells = (l) => l.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map((c) => c.trim());
  for (let i = 0; i < lines.length; i++) {
    if (!/^\s*\|/.test(lines[i])) continue;
    const head = cells(lines[i]);
    const col = head.findIndex((c) => c.replace(/[`*]/g, '') === '证明测试');
    if (col < 0) continue;
    let j = i + 1;
    if (j < lines.length && /^\s*\|[\s:|-]+\|?\s*$/.test(lines[j])) j++;
    for (; j < lines.length && /^\s*\|/.test(lines[j]); j++) {
      const c = cells(lines[j]);
      const refs = [...(c[col] ?? '').matchAll(/`([^`]+)`/g)].map((x) => x[1].trim()).filter(Boolean);
      rows.push({ row: j + 1, text: c.slice(0, Math.min(col, 2)).join(' | ').slice(0, 60), refs });
    }
    i = j - 1;
  }
  return rows;
}

/** 在 head 上核对一个引用：返回 null（没问题）或问题文字 */
export function verifyRef(ctx, ref, files) {
  const js = /^(.+?)::(.+)$/.exec(ref);
  if (js) {
    const [, path, title] = js;
    const src = show(ctx.repo, ctx.headSha, path);
    if (src === null) return `head 上没有文件 ${path}`;
    const { tests, fileMods } = jsTests(src);
    if (fileMods.length) return `${path} 里有 describe${fileMods[0]}（整组被跳过或只跑一部分）`;
    const hit = tests.filter((t) => t.title === title);
    if (!hit.length) return `${path} 里找不到用例"${title}"`;
    for (const t of hit) {
      const bad = t.mods.find((x) => ['skip', 'only', 'todo', 'fixme', 'fail'].includes(x));
      if (bad) return `${path}::${title} 是 .${bad}`;
      if (/\b(?:skip|todo|only)\b/.test(t.head)) return `${path}::${title} 带了 skip / todo / only 选项`;
      if (/\.\s*(?:skip|fixme)\s*\(/.test(t.bodyCode)) return `${path}::${title} 用例体里有 test.skip( / test.fixme(`;
    }
    return null;
  }
  const j = /^(.+?)#(\w+)$/.exec(ref);
  if (!j) return `看不懂的引用（Java 写 类名#方法名，JS / TS 写 文件::用例名）`;
  const [, cls, method] = j;
  let path;
  if (cls.endsWith('.java')) path = cls;
  else {
    const simple = cls.split('.').pop();
    const suffix = cls.includes('.') ? `/${cls.split('.').join('/')}.java` : `/${simple}.java`;
    const cands = files.filter((p) => /(^|\/)src\/test\//.test(p) && p.endsWith(suffix));
    if (!cands.length) return `head 的 src/test 下找不到类 ${cls}`;
    if (cands.length > 1) return `类 ${cls} 有 ${cands.length} 个同名文件，写全路径：${cands.join('、')}`;
    path = cands[0];
  }
  const src = show(ctx.repo, ctx.headSha, path);
  if (src === null) return `head 上没有文件 ${path}`;
  const { tests, classAnnotations } = javaTests(src);
  const cd = classAnnotations.find(DISABLED);
  if (cd) return `${path} 的类上有 @${cd}`;
  const hit = tests.filter((t) => t.name === method);
  if (!hit.length) return `${path} 里找不到带 @Test 一类注解的方法 ${method}`;
  for (const t of hit) {
    const d = t.annotations.find(DISABLED);
    if (d) return `${path}#${method} 有 @${d}`;
    if (/\b(?:assume\w*|assumingThat|Assumptions)\b/.test(t.bodyCode)) return `${path}#${method} 方法体里有 assume（会被条件跳过）`;
  }
  return null;
}

export function checkCompletion(ctx, completionPath, { noCompletion = false } = {}) {
  const name = '完成表的证明测试真实存在';
  if (noCompletion) return result(6, name, SKIP, [], '已明确跳过（--no-completion，只限我方自己用；外包交付必须附完成表）');
  if (!completionPath) return result(6, name, FAIL, [], '外包交付必须附完成表（--completion <完成表.md>；我方自己用时可加 --no-completion 明确跳过）');
  if (!existsSync(completionPath)) return result(6, name, FAIL, [], `找不到完成表 ${completionPath}`);
  const rows = parseCompletion(readFileSync(completionPath, 'utf8'));
  if (!rows.length) return result(6, name, FAIL, [], '完成表里没有带"证明测试"列的表（格式见 scripts/precheck-outsource.mjs 文件头）');
  const files = lsTree(ctx.repo, ctx.headSha);
  const problems = [];
  let refs = 0;
  for (const r of rows) {
    if (!r.refs.length) { problems.push(`第 ${r.row} 行（${r.text}）：没有证明测试（没用例算没做）`); continue; }
    for (const ref of r.refs) {
      refs++;
      const p = verifyRef(ctx, ref, files);
      if (p) problems.push(`第 ${r.row} 行 \`${ref}\`：${p}`);
    }
  }
  const info = `${rows.length} 行、${refs} 个引用`;
  return result(6, name, problems.length ? FAIL : PASS, [info, ...problems], problems.length ? `${problems.length} 处` : '');
}

// ---------- 7 审计断言要带对象 ----------
const AUDIT_FROM = /\b(?:from|join)\s+[`"]?(?:\w+[`"]?\.[`"]?)?audit_log\b/i;
/** 一条语句里查审计但没同时按 object_type、object_id 过滤：返回问题文字或 null */
export function auditProblem(stmt) {
  const text = stmt.strings.join('');
  if (AUDIT_FROM.test(text)) {
    const at = text.search(AUDIT_FROM);
    const rest = text.slice(at);
    const w = rest.search(/\bwhere\b/i);
    if (w < 0) return '查 audit_log 没有 WHERE（整表计数会把别的用例写的审计算进来）';
    const where = rest.slice(w);
    const t = /\bobject_type\b/i.test(where);
    const o = /\bobject_id\b/i.test(where);
    if (!t || !o) return /\baction\b/i.test(where) ? `只按 action 查 audit_log，没按${!t ? ' object_type' : ''}${!t && !o ? ' 和' : ''}${!o ? ' object_id' : ''} 过滤` : `查 audit_log 没按${!t ? ' object_type' : ''}${!t && !o ? ' 和' : ''}${!o ? ' object_id' : ''} 过滤`;
  }
  const f = /\b(?:AuditQuery\s*\.\s*)?Filter\s*\(/.exec(stmt.code);
  if (f && (/AuditQuery\s*\.\s*Filter/.test(stmt.code) || /\bnew\s+Filter\s*\(/.test(stmt.code))) {
    const open = f.index + f[0].length - 1;
    const close = closeParen(stmt.code, open);
    if (close > 0) {
      const args = splitArgs(stmt.code.slice(open + 1, close));
      if (args.length >= 4 && (args[2] === 'null' || args[3] === 'null')) return 'AuditQuery.Filter 的 objectType / objectId 是 null（没按对象过滤）';
    }
  }
  for (const s of stmt.strings) {
    const m = /\/api\/admin\/audit\?([^\s"'`]*)/.exec(s);
    if (m && !(/(^|&)objectType=/.test(m[1]) && /(^|&)objectId=/.test(m[1]))) return '请求 /api/admin/audit 没同时带 objectType 和 objectId';
  }
  return null;
}
export function checkAuditFilters(ctx) {
  const name = '审计断言要带对象（object_type + object_id）';
  const diffs = lineDiff(ctx);
  const problems = [];
  let scanned = 0;
  for (const [path, d] of diffs) {
    if (!isTestFile(path) || !(isJava(path) || isJs(path)) || !d.added.length) continue;
    const src = show(ctx.repo, ctx.headSha, path);
    if (src === null) continue;
    scanned++;
    const addedLines = new Set(d.added.map((a) => a.line));
    for (const st of statements(src)) {
      const a = lineAt(src, st.start);
      const b = lineAt(src, st.end - 1);
      let touched = false;
      for (let l = a; l <= b && !touched; l++) touched = addedLines.has(l);
      if (!touched) continue;
      const p = auditProblem(st);
      if (p) {
        const first = src.slice(st.start, st.end).split('\n').find((x) => /audit|Filter\s*\(/i.test(x)) ?? '';
        problems.push(`${path}:${a}：${p}\n      ${first.trim().slice(0, 160)}`);
      }
    }
  }
  return result(7, name, problems.length ? FAIL : PASS, [`扫了 ${scanned} 个有新增 / 改动行的测试文件（启发式，查不到的写法见脚本文件头）`, ...problems], problems.length ? `${problems.length} 处` : '');
}

// ---------- 8 没有放宽测试 ----------
export const LOOSEN = [
  [/@Disabled\w*/, '@Disabled'],
  [/@Ignore\b/, '@Ignore'],
  [/\bassume(?:True|False|That)\s*\(|\bassumingThat\s*\(|\bAssumptions\s*\.\s*abort\b/, 'assume（条件跳过）'],
  [/\.\s*skip\b/, '.skip'],
  [/\.\s*only\b/, '.only'],
  [/\.\s*fixme\b/, '.fixme'],
  [/\.\s*todo\s*\(/, '.todo'],
  [/(?:^|[^\w.$])x(?:it|test|describe)\s*\(/, 'xit / xtest / xdescribe'],
  [/\b(?:skip|only|todo)\s*:\s*(?:true|['"`])/, 'skip / only / todo 选项'],
  [/--test-(?:skip|name)-pattern|--test-only|-Dtest=|-DskipTests|-Dmaven\.test\.skip|--grep(?:-invert)?\b/, '筛掉用例的命令行参数'],
];
export const TIMEOUT = /time-?out|\batMost\s*\(|\bThread\s*\.\s*sleep\s*\(|\bwaitFor\w*\s*\(|\bwaitForTimeout\b/i;
/** 超时要人工看的文件：测试、e2e、CI、pom.xml、测试资源 */
const TIMEOUT_SCOPE = (p) => isTestFile(p) || /^\.github\//.test(p) || /(^|\/)pom\.xml$/.test(p) || /(^|\/)src\/test\/resources\//.test(p) || /playwright[^/]*\.config\.[cm]?[jt]s$/.test(p);
const CODE_FILE = (p) => isJava(p) || isJs(p) || /\.(?:kt|ya?ml|xml|sh|json|properties)$/.test(p);

/** 一个版本上某文件里的测试名（Java：类名#方法名；JS / TS：路径::用例名） */
export function testNames(path, src) {
  if (src === null) return [];
  if (isJava(path)) return javaTests(src).tests.map((t) => `${basename(path, '.java')}#${t.name}`);
  if (isJs(path) && isTestFile(path)) return jsTests(src).tests.map((t) => `${path}::${t.title}`);
  return [];
}

export function checkLoosened(ctx) {
  const name = '没有放宽测试（底线 6）';
  const diffs = lineDiff(ctx);
  const fails = [];
  const manual = [];
  for (const [path, d] of diffs) {
    if (!CODE_FILE(path)) continue;
    for (const a of d.added) {
      for (const [re, what] of LOOSEN) if (re.test(a.text)) { fails.push(`${path}:${a.line} 新增 ${what}：${a.text.trim().slice(0, 140)}`); break; }
      if (TIMEOUT_SCOPE(path) && TIMEOUT.test(a.text) && /\d/.test(a.text)) manual.push(`${path}:${a.line} 超时 / 等待：${a.text.trim().slice(0, 140)}`);
    }
  }
  // 删掉的测试：分叉点上改动文件里的测试，head 上（同一批文件，含改名后的）找不到
  const before = new Set();
  const after = new Set();
  for (const f of changedFiles(ctx)) {
    const oldPath = f.old ?? f.path;
    if (f.status !== 'A') for (const n of testNames(oldPath, show(ctx.repo, from(ctx), oldPath))) before.add(n.replace(`${oldPath}::`, `${f.path}::`));
    if (f.status !== 'D') for (const n of testNames(f.path, show(ctx.repo, ctx.headSha, f.path))) after.add(n);
  }
  for (const n of before) if (!after.has(n)) fails.push(`删掉了测试 ${n}`);
  const status = fails.length ? FAIL : manual.length ? MANUAL : PASS;
  const reason = fails.length ? `${fails.length} 处放宽或删除测试` : manual.length ? `${manual.length} 处超时 / 等待改动，人工确认不是为了变绿调大` : '';
  return result(8, name, status, [...fails, ...manual], reason);
}

// ---------- 9 密钥 ----------
export function checkSecrets(ctx) {
  const name = '密钥扫描';
  const v = spawnSync('gitleaks', ['version'], { encoding: 'utf8' });
  if (v.error || v.status !== 0) return result(9, name, SKIP, [], '本机没有 gitleaks 命令，以 CI 的 gitleaks 为准（.github/workflows/ci.yml basic 的 gitleaks-action）；装好 gitleaks 后重跑本脚本会在本机扫');
  const range = ctx.mb && ctx.mb !== ctx.headSha ? `${ctx.mb}..${ctx.headSha}` : ctx.headSha;
  const r = spawnSync('gitleaks', ['detect', '--source', ctx.repo, `--log-opts=${range}`, '--redact', '--no-banner', '--exit-code', '1'], { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  const tail = `${r.stdout ?? ''}${r.stderr ?? ''}`.trim().split('\n').slice(-15);
  if (r.status === 0) return result(9, name, PASS, [`gitleaks ${v.stdout.trim()} detect --log-opts=${range}：没发现`]);
  if (r.status === 1) return result(9, name, FAIL, [`gitleaks detect --log-opts=${range}：发现疑似密钥（输出已 --redact）`, ...tail.map((x) => `    | ${x}`)], '发现疑似密钥');
  return result(9, name, FAIL, [`gitleaks 出错，退出码 ${r.status}`, ...tail.map((x) => `    | ${x}`)], 'gitleaks 没跑成');
}

// ---------- 10 提交信息 ----------
export const ALLOWED_EMAIL = [/^outsource@example\.invalid$/i, /^noreply@anthropic\.com$/i, /^(?:\d+\+)?[a-z0-9-]+(?:\[bot\])?@users\.noreply\.github\.com$/i, /^noreply@github\.com$/i];
export function checkCommits(ctx) {
  const name = '提交作者邮箱';
  const out = git(ctx.repo, ['log', '--format=%h%x09%ae', `${ctx.baseSha}..${ctx.headSha}`]).trim();
  const rows = out ? out.split('\n').map((l) => l.split('\t')) : [];
  const bad = rows.filter(([, e]) => !ALLOWED_EMAIL.some((re) => re.test(e)));
  if (!rows.length) return result(10, name, PASS, [`${ctx.base}..head 没有新提交`]);
  if (!bad.length) return result(10, name, PASS, [`${rows.length} 个提交，作者邮箱都是允许的占位 / noreply 地址`]);
  return result(10, name, MANUAL, bad.map(([h, e]) => `${h} 作者 ${e}`), `${bad.length} 个提交的作者邮箱不是占位或 noreply 地址（可能是真实个人邮箱，摘到审查分支时换掉）`);
}

// ---------- 汇总 ----------
export function runAll(ctx, { completion, noCompletion = false } = {}) {
  const steps = [
    () => checkBaseline(ctx), () => checkExisting(ctx), () => checkMigrationNumbers(ctx), () => checkImages(ctx), () => checkForbidden(ctx),
    () => checkCompletion(ctx, completion, { noCompletion }), () => checkAuditFilters(ctx), () => checkLoosened(ctx), () => checkSecrets(ctx), () => checkCommits(ctx),
  ];
  const names = ['基线', '已有检查全部重跑', '迁移编号', '镜像钉死', '不许碰的路径', '完成表的证明测试真实存在', '审计断言要带对象', '没有放宽测试', '密钥扫描', '提交作者邮箱'];
  return steps.map((f, i) => {
    try { return f(); } catch (e) { return result(i + 1, names[i], FAIL, [String(e.message ?? e)], '检查本身出错'); }
  });
}
export const exitCode = (results) => (results.some((r) => r.status === FAIL || r.status === MANUAL) ? 1 : 0);

export function report(ctx, results) {
  const count = (s) => results.filter((r) => r.status === s).length;
  const lines = [`外包交付预检：base ${ctx.base}（${ctx.baseSha.slice(0, 7)}）← head ${ctx.head}（${ctx.headSha.slice(0, 7)}），分叉点 ${ctx.mb ? ctx.mb.slice(0, 7) : '无'}`];
  for (const r of results) {
    lines.push(`[${r.id}] ${r.name}：${r.status}${r.reason ? `（${r.reason}）` : ''}`);
    for (const d of r.details) lines.push(`    ${d}`);
  }
  const code = exitCode(results);
  lines.push(`合计：通过 ${count(PASS)}，不通过 ${count(FAIL)}，需人工确认 ${count(MANUAL)}，跳过 ${count(SKIP)} → ${code ? '不通过，退回外包' : '预检通过，转主会话审查'}（退出码 ${code}）`);
  return lines.join('\n');
}

function parseArgs(argv) {
  const a = { json: false, noCompletion: false };
  for (let i = 0; i < argv.length; i++) {
    const k = argv[i];
    if (k === '--json') a.json = true;
    else if (k === '--no-completion') a.noCompletion = true;
    else if (k === '--base' || k === '--head' || k === '--completion') {
      if (i + 1 >= argv.length) throw new Error(`${k} 后面要跟值`);
      a[k.slice(2)] = argv[++i];
    } else throw new Error(`不认识的参数 ${k}`);
  }
  if (!a.base || !a.head) throw new Error('要 --base 和 --head');
  if (a.noCompletion && a.completion) throw new Error('--completion 和 --no-completion 只能二选一');
  return a;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  let args;
  let ctx;
  try {
    args = parseArgs(process.argv.slice(2));
    const repo = git(process.cwd(), ['rev-parse', '--show-toplevel']).trim();
    ctx = context(repo, args.base, args.head);
  } catch (e) {
    console.error(`用法：node scripts/precheck-outsource.mjs --base origin/staging --head <ref> (--completion <完成表.md> | --no-completion) [--json]\n${e.message}`);
    process.exit(2);
  }
  const results = runAll(ctx, { completion: args.completion ? resolve(args.completion) : null, noCompletion: args.noCompletion });
  const code = exitCode(results);
  if (args.json) console.log(JSON.stringify({ base: ctx.base, head: ctx.head, baseSha: ctx.baseSha, headSha: ctx.headSha, mergeBase: ctx.mb, ok: code === 0, exitCode: code, results }, null, 2));
  else console.log(report(ctx, results));
  process.exit(code);
}
