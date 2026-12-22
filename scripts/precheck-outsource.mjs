#!/usr/bin/env node
// 外包交付预检（做法 06 第 2 条；《外包交付只在旧基线上自测》同类第 4 次 → C165 ③ 改成机器检查）。
// 外包交来的分支或 bundle 先跑这个脚本：不过就直接退回，不进人工审查；外包自己交付前也要跑，并把输出附在交付说明里。
// 通过以后转主会话审查（项目索引"外包交付怎么验收"）。CI 不对 PR 跑这个预检（外包分支不走我们的 PR），只跑它自己的测试。
//
// **只能在没有密钥、不联网的一次性环境里跑**（PR #30 第 2 轮 🔴1）：外包的代码是不可信的。本脚本不执行 head 里的任何脚本或依赖
//   （第 2 项只跑 base 上的检查脚本、链接我方装的依赖、子进程只给最少的环境变量），但检查脚本要解析外包的文件，解析器本身的漏洞、
//   本脚本没想到的执行途径都只能靠隔离兜底。项目索引第 11 节给了 docker run --rm --network none、只读挂载仓库的命令。
//   运行环境里有像密钥的环境变量（名字含 TOKEN / SECRET / KEY / PASSWORD）时，输出第一行会提醒（只列名字）。
//
// 用法（在 staging 的检出里，scripts/node_modules 已按 staging 的锁文件装好：npm ci --prefix scripts --ignore-scripts）：
//   git fetch origin staging:refs/remotes/origin/staging
//   node scripts/precheck-outsource.mjs --base origin/staging --head <ref> (--completion <完成表.md> | --no-completion) [--json]
//   bundle：先 git fetch <文件.bundle> <分支>:refs/precheck/<名字>，再 --head refs/precheck/<名字>
//   外包交付必须带 --completion（没传判不通过）；--no-completion 只给我方自己用，第 6 项写"已明确跳过"。两个都传是参数错。
//   输出中文，每项"通过 / 不通过 / 需人工确认 / 跳过（写原因）"。退出码：没有"不通过""需人工确认"才是 0（跳过不算失败，但原因照列；
//   只有两种跳过：--no-completion、本机没有 gitleaks——后者以 CI basic 的 gitleaks 为准）；
//   有"不通过"或"需人工确认"是 1；参数错、取不到 ref 是 2。--json 时只输出一个 JSON（结构见 report()）。
//
// "外包这次改了什么"一律按 分叉点（merge-base(head, base)）→ head 的净差异算（中间加了又撤回的不算），基线是不是最新单独由第 1 项查。
// 检查项：
//   1 基线：merge-base(head, base) 必须等于 base 的最新提交；否则"基于旧 staging，先 rebase"，列落后的提交数。
//   2 已有检查全部重跑：先查 head（git ls-tree -r）：有任何符号链接（模式 120000）、任何路径里有 node_modules、分叉点 → head 改到了 scripts/，
//     就直接不通过、不跑（写明原因）。否则在 head 的临时 worktree 里把 scripts/ 整个换成 base 的版本，scripts/node_modules 每次都链接到
//     运行预检的检出里我方装好的依赖，跑 base 上每一个 scripts/check-*.mjs。参数直接读 base 上 .github/workflows/ci.yml 的 basic 那几步
//     （ciBasicSteps；参数里的 origin/staging 换成 base 的提交，check-coverage 照 CI 走 scripts/ci-coverage.sh --static，它固定对 origin/staging 比；
//     预检只额外给 check-migrations 加 --outsource）；basic 里没有的检查不带参数跑、输出里注明。以前参数是这里另抄的一份，
//     check-leak-baseline、check-admin-entries 漏了 --base-ref，每次固定"不通过"（《待统一修复清单》B1）。子进程只给 PATH、临时 HOME、RUNNER_TEMP、LANG 这几个环境变量。
//     不复制它们的逻辑，只看退出码。
//   3 迁移（不通过 / 需人工确认）：
//     a. crm-app/src/main/resources/db/migration（含子目录）里新加的 V 文件编号紧接 base 上最大的编号、只许整数、不跳号、不重号；
//        已发布（base 上有、分叉点也有）的不许改、不许删——复用 check-migrations 的 checkImmutable、fileNameProblem、byVersion。
//     b. 全仓库新加 / 改名进来的 V<n>__*、R__*、U<n>__* 文件（任何扩展名、任何大小写）只许是上面目录里的 V<n>__*.sql；
//        任何路径里有 db/migration 的新文件只许是上面目录里的 V<n>__*.sql（挡 .SQL、afterMigrate.sql 之类回调、db/migration 包下的 Java 迁移）。
//     c. 非测试代码里新加 / 改动的 Java / Kotlin 文件：package 是 db.migration、或出现 JavaMigration / BaseJavaMigration / org.flywaydb → 不通过；
//        Java / Kotlin 去掉注释后的新增行里出现 flyway：业务代码不通过；测试代码里是 spring.flyway… 或 Flyway 类才判需人工确认
//        （flyway_schema_history 这种表名不算）。文档、注释里提到不算（PR #30 第 3 轮 🟡3 a）。
//     d. Spring 会读的配置文件（src/main、src/test 的 resources 下任何 .yml / .yaml / .properties，任何目录的 application* / bootstrap*，
//        任何 config/ 目录下的）里，键名先转小写、去掉 - 和 _（Spring 宽松绑定：fly-way、FLY_WAY、flyWay 都算；properties 的 \uXXXX 先解码）
//        再看含不含 flyway、sql.init、ddlauto、hbm2ddl、schemageneration、initsql(s)、connectioninitsql、config.import / location /
//        additionallocation / name、application.json，这些配置分叉点 → head 有变化 → 不通过（YAML 用 yaml 解析，多文档、锚点也认）。
//        新加的 schema*.sql / data*.sql（Spring 启动时会执行）→ 不通过。
//     e. 非测试 Java / Kotlin 新增行里的 DDL（DROP / CREATE TRIGGER、DROP / ALTER TABLE、TRUNCATE）→ 需人工确认。
//     append-only.json 删一张表：那张表的"拦改删"触发器会被 check-migrations 判成"只许给只增的表加触发器"（第 2 项挡住，实跑核对过）；
//     加表是正常需要，所以它不进不许碰清单。
//   4 镜像钉死：Dockerfile 一类文件、deploy/ 和 .github/workflows/ 下的 yml、任何 compose*.yml / docker-compose*.yml 里的第三方镜像
//     （复用 check-images 的 imageRefs，认 FROM、image:、# syntax=、COPY --from=、RUN --mount=…from=）分叉点 → head 一处都不许变 → 不通过；
//     新增行里的 Testcontainers 写法（DockerImageName.parse、new …Container("…")）→ 需人工确认。
//   5 不许碰的路径：清单 scripts/precheck-outsource.forbidden（读 base 上的那份；base 上还没有时读本地的并注明），改到就列文件（改名的新旧路径都查）；
//     head 里新出现的符号链接也在这里列，一律不通过。清单里 ? 开头的行（common/、Perms.java：外包正常交付也会改）改到判"需人工确认"。
//   6 完成表的证明测试真实存在（--completion；没传判不通过，--no-completion 明确跳过）：格式见下面"完成表"。
//   7 审计断言要带对象（启发式）：分叉点 → head 新增 / 改过的测试行所在的语句里，查 audit_log 的 SQL 要在 WHERE 里同时有 object_type 和 object_id；
//     AuditQuery.Filter(…) 第 3、4 个参数（objectType、objectId）不许是 null；请求 /api/admin/audit?… 要同时带 objectType= 和 objectId=。
//   8 没有放宽测试（底线 6）：
//     不通过：新增行里的 @Disabled*、@Ignore、assumeTrue / assumeFalse / assumingThat、.skip、.only、fixme、.todo(、xit / xdescribe、skip: / only: 选项、
//       --test-skip-pattern / -DskipTests 之类；分叉点上有、head 上没了的测试（Java 只算 src/test/java 下、类名符合 surefire 默认规则
//       Test* / *Test / *Tests / *TestCase 的、类不是 abstract、方法不是 private / static、@Test 返回 void（@TestFactory 有返回值）的，
//       键是 类名#方法名，挪目录不算删、挪进不会跑的类或 resources 算删，提示写"删掉了测试（或改了名）"；JS / TS：文件::用例名）；
//       例外——能认定是同一个用例改名、没有放宽的，降为需人工确认并写明"改名"（renameKeepsAsserts：同一文件里旧名没了、新名新出现、一一对应；
//       旧用例至少一条断言，每条断言在新用例里原样还在且括号层数一样，或只是不带 not 的"等于"断言换了字面量期望值（列出来）；
//       修饰 / 选项 / 注解不变；放宽写法和不在回调里的 return / throw 没变多；断言不在短路 / 条件 / 没调用的箭头函数里，
//       没有重新定义 expect 或被测函数、没有 mock，文件没被 describe.skip / 类上 @Disabled）。输出写"断言原文都在，但没核实会不会执行"
//       并附新旧用例体 diff。判不了的照旧不通过；
//       JS / TS 新增 test.fail( / it.fails(（assert.fail、expect.fail 不算）；测试代码被 git 当成二进制（比如注释里放 NUL）。
//     这些放宽写法只在测试、e2e、CI、pom、测试资源、Playwright 配置、package.json 里查，业务代码里的 f.skip() 之类不算（第 3 轮 🟡3 b）。
//     diff 用 --text、按 @@ 头的行数收内容（内容以 "-- " 开头的行不会被当成文件头）。
//     需人工确认：新增行里的 @Enabled*、@Tag(、ExecutionCondition、@ExtendWith(、@RegisterExtension；任何 pom.xml 的改动（输出列出 diff 里带
//       surefire、failsafe、exclude、skip、testFailureIgnore 的行）；测试、e2e、CI、pom.xml 里新增的超时 / 等待写法（timeout、atMost、Thread.sleep、
//       waitFor…带数字；不认单独的 Duration.ofXxx(…)，测试里拨时钟常用，误报太多）。
//     新加的测试类和 main 下某个类全限定名相同（影子类，测试时顶替业务代码）→ 需人工确认。
//     junit-platform.properties、src/test/resources/META-INF/services/、.mvn/ 在第 5 项挡。
//   9 密钥：仓库的密钥扫描是 CI basic 的 gitleaks（gitleaks-action，没有 allowlist 文件）。本机有 gitleaks 命令就对 分叉点..head 跑
//     gitleaks detect --log-opts（不带 --config，不加 allowlist）；没有就跳过并写原因（以 CI 的 gitleaks 为准）。
//  11 完成表贴了全量测试输出（--completion；--no-completion 明确跳过；B127：外包 B3-7、B4-1 三轮、B4-2、B4-3 都没在本机跑完前端全量，
//     CI 才发现 en.json 格式之类的问题）：完成表全文（不限位置）里要有——
//     a. 后端 mvn verify 的汇总：一行 "Tests run: N, Failures: 0, Errors: 0"（N > 0）和一行 "BUILD SUCCESS"；
//     b. 门户、后台两套 vitest 全量的汇总：各一行 "Test Files  N passed (N)"，括号里的总数 = head 上 web/portal、web/admin 下
//        测试文件（*.test.* / *.spec.*）的个数（跑一半、只跑定向的对不上），这一行不许有 failed / skipped；
//     缺哪样列哪样，判不通过。只防"没跑 / 跑一半就交"，不防伪造（伪造靠 CI 对照）。输出里的颜色控制符先去掉再认。
//  10 提交信息：base..head 每个提交的作者邮箱只许 outsource@example.invalid、GitHub noreply（…@users.noreply.github.com、noreply@github.com）、
//     noreply@anthropic.com；别的判"需人工确认"，输出只显示邮箱的域名（这份输出要退回外包，不能带出我方人员的邮箱）。
//
// 完成表（--completion 传的 Markdown）：任意位置一张表，表头有一列叫"证明测试"；这一列每格写一个或多个用反引号包起来的引用（用、或 , 隔开）：
//   Java：`类名#方法名`、`包名.类名#方法名` 或 `crm-app/src/test/java/…/类名.java#方法名`（只在 src/test/java 下找，同名多个要写全路径；方法名可以是中文）；
//   JS / TS：`文件路径::用例名`（用例名是 test( / it( 的第一个字符串参数，一字不差；文件要是测试文件，不能在 e2e/support/ 下）。
//   例：| 🔴1 验证码错误次数不随回滚 | crm-app/src/main/java/…/Reset2faService.java:120 | `Reset2faTest#wrongCodeSurvivesRollback` |
//   不通过：空格子、写"无"、没有反引号引用；引用找不到；Java 方法或类带 @Disabled* / @Ignore、方法体里有 assume* / Assumptions；
//     Java 用例不会跑（类是 abstract、方法是 private / static、返回值不合规）；
//     JS / TS 用例是 .skip / .only / .todo / .fixme、带 skip / todo / only 选项、用例体里有 test.skip( / test.fixme(、文件里有 describe.skip / describe.only。
//   需人工确认：用例体是空的、或没有 assert / verify / expect / fail 一类调用（断言可能在辅助方法里）；用例在分叉点 → head 之间没有改动
//     （拿旧用例充数）；Java 类名不符合 surefire 默认规则；方法或类带 @Tag / @Enabled*（可能被分组或条件排除）。
//
// **挡不住的（靠人工审查）**：
//   - 锁顺序、事务边界、权限点是否合理（LockOrderTest 等机器检查在第 2 项之外的 backend CI 里跑，预检不跑 Java 测试）；
//   - 恒真断言（assertThat(true).isTrue()、assert x == x）、断言改弱（isEqualTo → isNotNull）、删断言不删用例、用例里提前 return；
//   - 名字拼出来的绕法：表名 / 配置键 / 注解靠字符串拼接、反射、unicode 转义（"spring.fly" + "way"、"audit" + "_log"）；
//   - 非 static 的内部类里写 @Test 却没标 @Nested（不会跑）；用 @Tag 配合 base 上已有的 surefire 分组（base 现在没配分组）；
//   - 外包在业务代码里运行时执行任意 SQL（运行账号对只增表只有 SELECT / INSERT，库权限兜底）；
//   - 本脚本或检查脚本用到的解析器自身的漏洞（只能靠隔离环境）；
//   - 用 application*.yml 的普通配置项（不含 flyway / sql.init / ddl-auto / config.import）改掉禁区代码的行为，或在业务包里另写一个
//     替代 common/ 或权限检查的类：只要不改禁区文件就不报；
//   - 测试镜像不写在代码里：Testcontainers 无参构造用依赖自带的默认镜像（new MySQLContainer<>()）、镜像名放在 testcontainers.properties
//     或常量里（加 Testcontainers 依赖本身会因为改 pom 判需人工确认）；
//   - flyway 配置还挡不住的：配置键或值靠字符串拼接、反射拼出来；运行时的环境变量（SPRING_FLYWAY_* 写在 e2e 或不在禁区的脚本里）、
//     命令行参数（--spring.flyway.…）；Spring 读的、但不叫 application* / bootstrap*、不在 resources 或 config/ 下的配置文件（@PropertySource 指过去的）；
//   - git-lfs：外包加 .lfsconfig 把 LFS 地址指到自己的服务器，审查机装了 git-lfs 时，第 2 项建 worktree 会去那里下载（泄露 IP、拿到可控内容）。
//     照项目索引第 11 节在不联网的隔离容器里跑就没有这个问题（容器里连不出去）。
// **第 7 项查不到的写法**（启发式，只挡"不小心"，故意绕过靠审查）：表名放在常量 / 变量 / String.format / 拼接里（TableNames.AUDIT、"audit" + "_log"）、
//   unicode 转义；SQL 分几条语句拼（StringBuilder.append、先赋值后追加）；WHERE 条件放在变量里（这种会误报）；object_type / object_id 只是出现在
//   WHERE 里但不是等值过滤（IS NOT NULL、OR、在子查询里）；查询写在没改动的辅助方法里（只看改动行所在的语句）；通过别的仓储类或视图读审计；
//   请求地址拼出来的（"/api/admin/audit" + query）；同一语句里别的字符串（断言说明）碰巧含 object_type 会被当成过滤条件；
//   JS 里含引号的正则字面量、模板字符串里嵌套反引号会让切语句出错。变异清单在 PR 说明里。
// **第 8 项查不到的**：上面"挡不住的"里和测试有关的几条；调大超时但写法不带数字（常量）；改 Playwright 的筛选配置在第 5 项挡（e2e 配置在清单里）。
import { execFileSync, spawnSync } from 'node:child_process';
import { existsSync, mkdtempSync, mkdirSync, readFileSync, readdirSync, rmSync, symlinkSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve, basename } from 'node:path';
import { fileURLToPath } from 'node:url';
import YAML from 'yaml';
import { checkImmutable, fileNameProblem, byVersion } from './check-migrations.mjs';
import { imageRefs, DOCKERFILE } from './check-images.mjs';

export const PASS = '通过';
export const FAIL = '不通过';
export const MANUAL = '需人工确认';
export const SKIP = '跳过';

export const MIGRATION_DIR = 'crm-app/src/main/resources/db/migration';
export const FORBIDDEN_FILE = 'scripts/precheck-outsource.forbidden';
const HERE = dirname(fileURLToPath(import.meta.url));
/** 标识符（含中文）：PR #30 第 2 轮 🔴2，\w 不认中文方法名 */
const ID = '[\\p{L}\\p{N}_$]';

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
/** 某个提交上所有条目（含模式）：[{ mode, path }] */
export function lsTreeModes(repo, sha) {
  const out = gitOk(repo, ['ls-tree', '-r', '-z', sha]);
  return out ? out.split('\0').filter(Boolean).map((l) => { const tab = l.indexOf('\t'); return { mode: l.slice(0, 6), path: l.slice(tab + 1) }; }) : [];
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
  // --text：注释里放 NUL 的测试文件不会被当成二进制而看不见改动（PR #30 第 3 轮 🟡1 ①）
  const out = git(ctx.repo, ['diff', '--text', '--no-color', '--no-ext-diff', '--no-textconv', '-U0', '-M', '--src-prefix=a/', '--dst-prefix=b/', from(ctx), ctx.headSha, '--', ...paths]);
  const files = new Map();
  let cur = null;
  let oldNo = 0;
  let newNo = 0;
  let remOld = 0;
  let remNew = 0;
  for (const l of out.split('\n')) {
    // hunk 里按 @@ 头给的行数收内容，内容以 "--- " "+++ " "diff --git " 开头也不会被当成文件头（第 3 轮 🟢）
    if (cur && (remOld > 0 || remNew > 0)) {
      if (l.startsWith('+')) { cur.added.push({ line: newNo++, text: l.slice(1) }); remNew--; }
      else if (l.startsWith('-')) { cur.removed.push({ line: oldNo++, text: l.slice(1) }); remOld--; }
      else if (l.startsWith(' ')) { oldNo++; newNo++; remOld--; remNew--; }
      continue;
    }
    if (l.startsWith('\\')) continue;
    if (l.startsWith('diff --git ')) { cur = null; continue; }
    if (l.startsWith('--- ')) { cur = { old: l === '--- /dev/null' ? null : l.slice(6), added: [], removed: [] }; continue; }
    if (l.startsWith('+++ ') && cur) {
      const p = l === '+++ /dev/null' ? cur.old : l.slice(6);
      files.set(p, cur);
      continue;
    }
    const h = /^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@/.exec(l);
    if (h && cur) { oldNo = Number(h[1]); remOld = h[2] === undefined ? 1 : Number(h[2]); newNo = Number(h[3]); remNew = h[4] === undefined ? 1 : Number(h[4]); }
  }
  return files;
}
/** git 当成二进制的改动文件（不带 --text 时 numstat 是 "-\t-"） */
export function binaryFiles(ctx) {
  const out = git(ctx.repo, ['diff', '--numstat', '--no-renames', from(ctx), ctx.headSha]);
  return out.split('\n').filter((l) => l.startsWith('-\t-\t')).map((l) => l.slice(4));
}

const result = (id, name, status, details = [], reason = '') => ({ id, name, status, reason, details });
export const isJava = (p) => /\.(?:java|kt)$/.test(p);
export const isJs = (p) => /\.(?:[cm]?js|tsx?|jsx)$/.test(p);
/** 测试文件：src/test 下、e2e/ 下、*.test.* / *.spec.* */
export const isTestFile = (p) => /(^|\/)src\/test\//.test(p) || /^e2e\//.test(p) || /\.(?:test|spec)\.[cm]?[jt]sx?$/.test(p);
/** surefire 默认会跑的类名 */
export const SUREFIRE_CLASS = (p) => /^(?:Test.*|.*Test|.*Tests|.*TestCase)\.java$/.test(basename(p));

/** head 里的符号链接、带 node_modules 的路径 */
export function unsafeEntries(ctx) {
  const entries = lsTreeModes(ctx.repo, ctx.headSha);
  return {
    links: entries.filter((e) => e.mode === '120000').map((e) => e.path),
    nodeModules: entries.filter((e) => e.path.split('/').includes('node_modules')).map((e) => e.path),
  };
}

/** head 新增的符号链接（分叉点上原有的不算，PR #30 第 3 轮 🟢） */
export function newLinks(ctx) {
  const before = new Set(lsTreeModes(ctx.repo, from(ctx)).filter((e) => e.mode === '120000').map((e) => e.path));
  return unsafeEntries(ctx).links.filter((p) => !before.has(p));
}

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
export const CI_FILE = '.github/workflows/ci.yml';
/** ci.yml basic 里"和目标分支比"的写法（step 的 env 给 BASE_REF） */
export const BASE_TOKEN = 'origin/$BASE_REF';
/**
 * CI basic 里每个检查是怎么调的（B1：以前预检自己抄参数，check-leak-baseline、check-admin-entries 漏了 --base-ref，固定误报"不通过"）。
 * 读 ci.yml（预检读 base 上的那份），只认 jobs.basic.steps[].run 里整行是 `node scripts/check-X.mjs 参数…` 或
 * `scripts/ci-coverage.sh 参数…`（算 check-coverage.mjs 的）的行，参数只许字母数字和 ./=-（外加整段 `origin/$BASE_REF`），别的写法不认（当没写）。
 * 返回 Map<检查文件名, { cmd: 'node' | 'bash', file, args }>；ci.yml 没有、解析不了、没有 basic 返回空 Map。
 */
export function ciBasicSteps(ciText) {
  const map = new Map();
  if (!ciText) return map;
  let doc;
  try { doc = YAML.parse(ciText); } catch { return map; }
  const steps = doc?.jobs?.basic?.steps;
  if (!Array.isArray(steps)) return map;
  for (const st of steps) {
    if (typeof st?.run !== 'string') continue;
    for (const line of st.run.split('\n').map((x) => x.trim())) {
      const m = /^(node|bash)?\s*(scripts\/(?:check-[\w-]+\.mjs|ci-coverage\.sh))((?:\s+(?:[\w./=-]+|origin\/\$BASE_REF))*)$/.exec(line);
      if (!m) continue;
      const file = m[2];
      const isCov = file === 'scripts/ci-coverage.sh';
      if (!isCov && m[1] !== 'node') continue;
      if (isCov && m[1] === 'node') continue;
      const key = isCov ? 'check-coverage.mjs' : basename(file);
      if (!map.has(key)) map.set(key, { cmd: isCov ? 'bash' : 'node', file, args: m[3].trim() ? m[3].trim().split(/\s+/) : [] });
    }
  }
  return map;
}
/**
 * 每个检查怎么调：{ cmd, args, shown }。参数一律从 base 上 ci.yml basic 那几步读（ciBasicSteps），不在这里另抄一份；
 * 参数里的 origin/staging 换成 base 的提交（显示时写 --base）。预检只额外给 check-migrations 加 --outsource。
 * ci.yml basic 里没有的检查按不带参数跑，并在显示里注明。
 */
export function invocation(ctx, script) {
  const f = basename(script);
  if (!ctx.ciBasic) ctx.ciBasic = ciBasicSteps(show(ctx.repo, ctx.baseSha, CI_FILE));
  const ci = ctx.ciBasic.get(f);
  // --outsource：预检只给外包交付用，预留迁移号不按"我方分支"拦（PR #44 审查 🔴2：子进程没有 GITHUB_HEAD_REF、临时 worktree 是分离 HEAD）
  const extra = f === 'check-migrations.mjs' ? ['--outsource'] : [];
  if (!ci) {
    return { cmd: process.execPath, args: [script, ...extra], shown: `node ${[script, ...extra].join(' ')}（${CI_FILE} basic 里没有这一步，按不带参数跑）` };
  }
  // CI 里的基准写成 origin/staging，或 origin/$BASE_REF（= PR 目标分支，push 时 staging；热修进 main 那次改的）：都换成预检的 base 提交
  const isBase = (a) => a === 'origin/staging' || a === BASE_TOKEN;
  const args = ci.args.map((a) => (isBase(a) ? ctx.baseSha : a));
  // 显示：origin/staging 写成 --base；origin/$BASE_REF 照 ci.yml 原样写（和 ci.yml 那一行一字不差，实际传的是 base 提交）
  const shownArgs = ci.args.map((a) => (a === 'origin/staging' ? ctx.base : a));
  if (ci.cmd === 'bash') {
    const note = ctx.base === 'origin/staging' ? '' : `（ci-coverage.sh 固定对 origin/staging 比，不是 ${ctx.base}）`;
    return { cmd: 'bash', args: [ci.file, ...args], shown: `${[ci.file, ...shownArgs].join(' ')}${note}` };
  }
  return { cmd: process.execPath, args: [script, ...args, ...extra], shown: `node ${[script, ...shownArgs, ...extra].join(' ')}` };
}
/** 子进程的环境变量：只给这几个（PR #30 第 2 轮 🔴1 ③：不把运行环境的令牌带进去） */
export function childEnv(home, runnerTemp) {
  return { PATH: process.env.PATH ?? '/usr/bin:/bin', HOME: home, RUNNER_TEMP: runnerTemp, LANG: 'C.UTF-8', GIT_CONFIG_NOSYSTEM: '1' };
}

export function checkExisting(ctx) {
  const name = '已有检查全部重跑';
  const scripts = existingChecks(ctx);
  if (!scripts.length) return result(2, name, SKIP, [], `${ctx.base} 上 scripts/ 下没有 check-*.mjs`);
  // ① 进 worktree 之前：符号链接、node_modules、改到 scripts/ → 不跑
  const { nodeModules } = unsafeEntries(ctx);
  const links = newLinks(ctx);
  const touched = changedFiles(ctx).filter((f) => [f.path, f.old].some((p) => p && p.startsWith('scripts/'))).map((f) => `${f.status} ${f.old ? `${f.old} → ` : ''}${f.path}`);
  const unsafe = [...links.map((p) => `符号链接：${p}`), ...nodeModules.slice(0, 20).map((p) => `node_modules：${p}`), ...touched.map((p) => `改到 scripts/：${p}`)];
  if (unsafe.length) return result(2, name, FAIL, unsafe, 'head 里有符号链接、node_modules 或改到了 scripts/，为了不在审查机上执行外包的代码，这一项没跑');
  const tmp = mkdtempSync(join(tmpdir(), 'precheck-outsource-'));
  const wt = join(tmp, 'head');
  const home = join(tmp, 'home');
  mkdirSync(home);
  const details = [];
  let bad = 0;
  try {
    git(ctx.repo, ['worktree', 'add', '--detach', '-q', wt, ctx.headSha]);
    // ② scripts/ 整个换成 base 的版本（head 带来的一律不留），依赖每次都链接我方装好的
    gitOk(wt, ['rm', '-r', '-q', '-f', '--ignore-unmatch', 'scripts']);
    rmSync(join(wt, 'scripts'), { recursive: true, force: true });
    git(wt, ['checkout', ctx.baseSha, '--', 'scripts']);
    const nm = join(ctx.repo, 'scripts', 'node_modules');
    if (existsSync(nm)) {
      mkdirSync(join(wt, 'scripts', 'node_modules'));
      for (const d of readdirSync(nm)) symlinkSync(join(nm, d), join(wt, 'scripts', 'node_modules', d));
    } else details.push(`  注意：${nm} 不存在（先 npm ci --prefix scripts --ignore-scripts），要依赖的检查会失败`);
    if (gitOk(ctx.repo, ['diff', '--quiet', ctx.baseSha, '--', 'scripts']) === null) details.push(`  注意：运行预检的检出里 scripts/ 和 ${ctx.base} 不一样，链接的依赖以这份检出为准；验收时要在 ${ctx.base} 的检出里跑`);
    for (const s of scripts) {
      const inv = invocation(ctx, s);
      // ③ 只给最少的环境变量
      const r = spawnSync(inv.cmd, inv.args, { cwd: wt, encoding: 'utf8', timeout: 10 * 60 * 1000, env: childEnv(home, tmp), maxBuffer: 64 * 1024 * 1024 });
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
  details.unshift(`调用的脚本（${scripts.length} 个，scripts/ 整个用 ${ctx.base} 的版本，在 head 的临时 worktree 里跑，子进程只给 PATH / HOME / RUNNER_TEMP / LANG）：${scripts.map((s) => basename(s)).join('、')}`);
  return result(2, name, bad ? FAIL : PASS, details, bad ? `${bad} 个检查没过` : '');
}

// ---------- 3 迁移 ----------
const VERSION = /^V(\d+(?:[._]\d+)*)__/;
const MIGRATION_NAME = /^(?:v\d+(?:[._]\d+)*|r|u\d+(?:[._]\d+)*)__/i;
const STRICT_MIGRATION = (p) => p.startsWith(`${MIGRATION_DIR}/`) && /^V\d+(?:[._]\d+)*__[^/]+\.sql$/.test(basename(p));
/** 比对前先把键统一：转小写、去掉 - 和 _（Spring 的宽松绑定：fly-way、FLY_WAY、flyWay 都是 flyway；PR #30 第 3 轮 🟡2） */
export const normalizeKey = (k) => k.toLowerCase().replace(/[-_]/g, '');
export const SENSITIVE_KEY = /flyway|sql\.init|ddlauto|hbm2ddl|schemageneration|initsqls?|connectioninitsql|config\.(?:import|location|additionallocation|name)|application\.json/;
const isSensitive = (k) => SENSITIVE_KEY.test(normalizeKey(k));
/** Spring 会读的配置文件：src/main|test/resources 下的 yml / properties，任何目录的 application* / bootstrap*，任何 config/ 目录下的 */
const CONFIG_FILE = (p) => /(^|\/)src\/(?:main|test)\/resources\/.*\.(?:ya?ml|properties)$/.test(p) || /(^|\/)(?:application|bootstrap)[^/]*\.(?:ya?ml|properties)$/i.test(p) || /(^|\/)config\/[^/]*\.(?:ya?ml|properties)$/.test(p);
/** properties 的键：\uXXXX 解码、去掉反斜杠转义（java.util.Properties 的读法） */
const propKey = (k) => k.replace(/\\u([0-9a-fA-F]{4})/g, (_, h) => String.fromCharCode(parseInt(h, 16))).replace(/\\(.)/g, '$1');

/** 配置文件里敏感键的 "键=值" 列表（YAML 拉平成点分键；properties 按行） */
export function sensitiveConfig(path, text) {
  if (text === null) return [];
  const out = [];
  if (/\.properties$/.test(path)) {
    for (const l of text.split('\n')) {
      const t = l.trim();
      if (!t || t.startsWith('#') || t.startsWith('!')) continue;
      const m = /^((?:\\.|[^=:\s\\])+)\s*[=:\s]\s*(.*)$/.exec(t);
      if (m && isSensitive(propKey(m[1]))) out.push(`${m[1]}=${m[2]}`);
    }
    return out;
  }
  let docs;
  try { docs = YAML.parseAllDocuments(text).map((d) => d.toJS()); } catch (e) { return [`（YAML 解析不了：${e.message}）`]; }
  const walk = (v, key) => {
    if (v && typeof v === 'object' && !Array.isArray(v)) { for (const [k, x] of Object.entries(v)) walk(x, key ? `${key}.${k}` : k); return; }
    if (isSensitive(key)) out.push(`${key}=${JSON.stringify(v)}`);
  };
  docs.forEach((d, i) => walk(d, docs.length > 1 ? `[${i}]` : ''));
  return out;
}

export function checkMigrationNumbers(ctx) {
  const name = '迁移（编号紧接、已发布的不改、不许绕开迁移目录）';
  const list = (sha) => lsTree(ctx.repo, sha, MIGRATION_DIR).filter((p) => p.endsWith('.sql'));
  const baseFiles = list(ctx.baseSha);
  const headFiles = list(ctx.headSha);
  const mbFiles = new Set(list(from(ctx)));
  const baseNames = new Set(baseFiles);
  const problems = [];
  const manual = [];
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
  for (const p of baseFiles) if (dirname(p) !== MIGRATION_DIR && mbFiles.has(p) && show(ctx.repo, ctx.headSha, p) !== show(ctx.repo, ctx.baseSha, p)) problems.push(`${p}：已发布的迁移被改了或删了`);

  const changed = changedFiles(ctx);
  const diffs = lineDiff(ctx);
  for (const f of changed) {
    if (f.status === 'D') continue;
    const p = f.path;
    const b = basename(p);
    // b. 迁移文件只许放在迁移目录、只许 V<n>__*.sql
    if ((MIGRATION_NAME.test(b) || /(^|\/)db\/migration\//i.test(p)) && !STRICT_MIGRATION(p)) problems.push(`${p}：迁移只许放在 ${MIGRATION_DIR}/、写成 V<n>__<说明>.sql（R__ / U__、别的扩展名或大小写、别的目录、Java 迁移、Flyway 回调都不许）`);
    if (/(^|\/)src\/main\/resources\/(?:.*\/)?(?:schema|data)(?:-[^/]*)?\.sql$/i.test(p)) problems.push(`${p}：Spring 启动时会执行的 schema / data 脚本，不许加`);
    const test = isTestFile(p);
    // c. Java 迁移、Flyway 代码
    if (isJava(p) && !test) {
      const src = show(ctx.repo, ctx.headSha, p) ?? '';
      const { code } = mask(src);
      if (/\bpackage\s+[\p{L}\p{N}_$.]*\bdb\s*\.\s*migration\b/u.test(code) || /\b(?:BaseJavaMigration|JavaMigration)\b|\borg\s*\.\s*flywaydb\b/.test(code)) problems.push(`${p}：Java 迁移或 Flyway 代码（db.migration 包、JavaMigration、org.flywaydb）`);
    }
    // 只看 Java / Kotlin 去掉注释后的新增行；文档、注释里提到 flyway 不算（PR #30 第 3 轮 🟡3 a）
    if (isJava(p)) {
      const lines = withoutComments(show(ctx.repo, ctx.headSha, p) ?? '').split('\n');
      for (const a of diffs.get(p)?.added ?? []) {
        const code = lines[a.line - 1] ?? '';
        // 测试代码只看改 Flyway 配置的写法（spring.flyway.…、Flyway 类）；表名 flyway_schema_history 之类不算（65aeed9 实跑发现的误报）
        if (test ? TEST_FLYWAY.test(code) : /flyway/i.test(code)) (test ? manual : problems).push(`${p}:${a.line}：${test ? '测试代码' : ''}新增行里有 flyway：${code.trim().slice(0, 120)}`);
        else if (!test && /\b(?:DROP\s+(?:TRIGGER|TABLE)|CREATE\s+TRIGGER|ALTER\s+TABLE|TRUNCATE)\b/i.test(code)) manual.push(`${p}:${a.line}：业务代码里出现 DDL：${code.trim().slice(0, 120)}`);
      }
    }
  }
  // d. 配置里的 flyway / sql.init / ddl-auto / config.import
  for (const p of new Set(changed.flatMap((f) => [f.path, f.old]).filter((p) => p && CONFIG_FILE(p)))) {
    const a = sensitiveConfig(p, show(ctx.repo, from(ctx), p));
    const b = sensitiveConfig(p, show(ctx.repo, ctx.headSha, p));
    const gone = a.filter((x) => !b.includes(x));
    const add = b.filter((x) => !a.includes(x));
    if (gone.length || add.length) problems.push(`${p}：迁移 / 建表相关配置变了（${[...gone.map((x) => `去掉 ${x}`), ...add.map((x) => `加了 ${x}`)].join('；').slice(0, 300)}）`);
  }
  const info = `${ctx.base} 上最大 V${max}；新加 ${added.length} 个${added.length ? `：${added.map((p) => basename(p)).join('、')}` : ''}`;
  const status = problems.length ? FAIL : manual.length ? MANUAL : PASS;
  return result(3, name, status, [info, ...problems, ...manual], problems.length ? `${problems.length} 处` : manual.length ? `${manual.length} 处要人工看` : '');
}

// ---------- 4 镜像钉死 ----------
export const IMAGE_FILE = (p) => DOCKERFILE.test(p) || /^deploy\/.*\.ya?ml$/.test(p) || /^\.github\/workflows\/.*\.ya?ml$/.test(p) || /(^|\/)(?:docker-)?compose[^/]*\.ya?ml$/i.test(p);
const TESTCONTAINERS = /\bDockerImageName\s*\.\s*parse\s*\(|\bnew\s+\w*Container\w*\s*(?:<[^>]*>)?\s*\(\s*"|\bGenericContainer\b/;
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
  const manual = [];
  for (const [p, d] of lineDiff(ctx)) {
    if (!(isJava(p) || isJs(p))) continue;
    for (const l of d.added) if (TESTCONTAINERS.test(l.text)) manual.push(`${p}:${l.line} Testcontainers 镜像：${l.text.trim().slice(0, 120)}`);
  }
  const count = [...a.values()].reduce((n, r) => n + r.length, 0);
  if (problems.length) return result(4, name, FAIL, [...problems, ...manual, '镜像版本变更必须单独提出（交我方研发 / 运维，不在外包交付里改）'], '镜像版本变更必须单独提出');
  if (manual.length) return result(4, name, MANUAL, manual, '测试里新写了容器镜像，人工确认版本和 CI 一致');
  return result(4, name, PASS, [`${a.size} 个文件、${count} 处第三方镜像，分叉点 → head 没变`]);
}

// ---------- 5 不许碰的路径 ----------
/** 清单：每行一个路径；# 起是注释；结尾 / 是整个目录；* 不跨 /，** 跨 /，**\/ 可以是零层目录 */
export function parseForbidden(text) {
  return text.split('\n').map((l) => l.replace(/#.*/, '').trim()).filter((l) => l && !l.startsWith('?'));
}
/** 清单里 ? 开头的行：改了判"需人工确认"（外包正常交付也会改，但要我方看过；PR #30 第 3 轮 🟡3 c） */
export function parseManualPaths(text) {
  return text.split('\n').map((l) => l.replace(/#.*/, '').trim()).filter((l) => l.startsWith('?')).map((l) => l.slice(1).trim()).filter(Boolean);
}
export function globRegex(pattern) {
  let re = '';
  for (let i = 0; i < pattern.length; i++) {
    if (pattern.startsWith('**/', i)) { re += '(?:.*/)?'; i += 2; }
    else if (pattern.startsWith('**', i)) { re += '.*'; i += 1; }
    else if (pattern[i] === '*') re += '[^/]*';
    else re += pattern[i].replace(/[.+?^${}()|[\]\\]/g, '\\$&');
  }
  return new RegExp('^' + re + (pattern.endsWith('/') ? '.*' : '') + '$');
}
export function matchForbidden(pattern, path) {
  return globRegex(pattern).test(path);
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
  const manualPatterns = parseManualPaths(text);
  const hits = [];
  const manual = [];
  for (const f of changedFiles(ctx)) {
    const paths = [f.path, f.old].filter(Boolean);
    const shown = `${f.status} ${f.old ? `${f.old} → ` : ''}${f.path}`;
    const pat = paths.map((p) => patterns.find((x) => matchForbidden(x, p))).find(Boolean);
    if (pat) { hits.push(`${shown}（清单：${pat}）`); continue; }
    const mp = paths.map((p) => manualPatterns.find((x) => matchForbidden(x, p))).find(Boolean);
    if (mp) manual.push(`${MANUAL}：${shown}（清单 ? ${mp}，我方要看过）`);
  }
  for (const p of newLinks(ctx)) hits.push(`符号链接 ${p}（一律不许）`);
  if (hits.length) return result(5, name, FAIL, [...notes, ...hits, ...manual], `改了 ${hits.length} 个不许外包改的文件`);
  if (manual.length) return result(5, name, MANUAL, [...notes, ...manual], `改了 ${manual.length} 个要我方看过的文件（通用组件、权限点）`);
  return result(5, name, PASS, [...notes, `清单 ${patterns.length} 条，没有改到；没有新的符号链接`]);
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
const TEST_FLYWAY = /spring\s*\.\s*fly-?way|\bFlyway\b/i;
/** 去掉注释、保留字符串的源码（长度和行号不变） */
export function withoutComments(src) {
  const { code, strings } = mask(src);
  const out = code.split('');
  for (const x of strings) for (let k = x.start; k < x.end; k++) out[k] = src[k];
  return out.join('');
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
const DISABLED = (a) => /^(?:Disabled[\p{L}\p{N}_$]*|Ignore)$/u.test(a);
const CONDITIONAL = (a) => /^(?:Enabled[\p{L}\p{N}_$]*|Tag|Tags)$/u.test(a);
const ANN = new RegExp(`@(${ID}+(?:\\.${ID}+)*)`, 'gu');
/**
 * Java 源码里的测试方法：[{ name, annotations, line, body, bodyCode }]，classAnnotations：类前面的注解名。
 * 只认注解名的最后一段（org.junit.jupiter.api.Test 也算 Test）；方法名可以是中文（PR #30 第 2 轮 🔴2）。
 */
export function javaTests(src) {
  const { code } = mask(src);
  const tests = [];
  const annRe = new RegExp(ANN.source, 'gu');
  let m;
  const classAnnotations = [];
  const classes = [];
  const classRe = new RegExp(`((?:@${ID}+(?:\\.${ID}+)*(?:\\s*\\([^)]*\\))?\\s*)*)((?:(?:public|protected|private|final|abstract|static|sealed|non-sealed|strictfp)\\s+)*)class\\s+(${ID}+)`, 'gu');
  while ((m = classRe.exec(code))) {
    for (const a of m[1].matchAll(new RegExp(ANN.source, 'gu'))) classAnnotations.push(a[1].split('.').pop());
    classes.push({ name: m[3], abstract: /\babstract\b/.test(m[2]) });
  }
  const declRe = new RegExp(`^[\\s\\p{L}\\p{N}_$<>[\\],.?]*?(${ID}+)\\s*\\(`, 'u');
  const nextAnn = new RegExp(`^\\s*@(${ID}+(?:\\.${ID}+)*)\\s*`, 'u');
  while ((m = annRe.exec(code))) {
    if (!JAVA_TEST_ANN.has(m[1].split('.').pop())) continue;
    // 往前收同一组注解（到上一个 ; { } 为止），往后跳过别的注解，找方法名
    const prevBoundary = Math.max(code.lastIndexOf(';', m.index), code.lastIndexOf('{', m.index), code.lastIndexOf('}', m.index));
    const annotations = [...code.slice(prevBoundary + 1, m.index).matchAll(new RegExp(ANN.source, 'gu'))].map((a) => a[1].split('.').pop());
    let i = m.index;
    const after = [];
    for (;;) {
      const a = nextAnn.exec(code.slice(i));
      if (!a) break;
      after.push(a[1].split('.').pop());
      i += a[0].length;
      if (code[i] === '(') { const e = closeParen(code, i); if (e < 0) break; i = e + 1; }
    }
    const decl = declRe.exec(code.slice(i));
    if (!decl) continue;
    const paren = i + decl[0].length - 1;
    const pe = closeParen(code, paren);
    const brace = pe < 0 ? -1 : code.indexOf('{', pe);
    const be = brace < 0 ? -1 : closeParen(code, brace, '{', '}');
    // 会不会跑：JUnit 5 不跑 private / static 的测试方法；@Test 等要返回 void，@TestFactory 要有返回值（PR #30 第 3 轮 🟡1 ③）
    const prefix = decl[0].slice(0, decl[0].length - 1).replace(new RegExp(`${decl[1]}\\s*$`, 'u'), '').trim();
    const isVoid = /(?:^|\s)void$/.test(prefix);
    const why = [/\bprivate\b/.test(prefix) && 'private', /\bstatic\b/.test(prefix) && 'static',
      (m[1].split('.').pop() === 'TestFactory' ? isVoid && '返回 void' : !isVoid && '返回值不是 void')].filter(Boolean);
    tests.push({ name: decl[1], runnable: !why.length, why: why.join('、'), annotations: [...annotations, ...after], line: lineAt(src, m.index), body: brace < 0 ? '' : src.slice(brace, be < 0 ? undefined : be + 1), bodyCode: brace < 0 ? '' : code.slice(brace, be < 0 ? undefined : be + 1) });
    annRe.lastIndex = Math.max(annRe.lastIndex, i);
  }
  return { tests, classAnnotations, classes };
}

/** JS / TS 用例：[{ title, mods, line, head, bodyCode, all }]；fileMods：describe.skip / .only 之类 */
export function jsTests(src) {
  const { code, strings } = mask(src);
  const tests = [];
  const re = new RegExp(`(^|[^\\p{L}\\p{N}_$.])(test|it)((?:\\s*\\.\\s*${ID}+)*)\\s*\\(\\s*(['"\`])`, 'gu');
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
    tests.push({ title: s.text, mods, line: lineAt(src, m.index + m[1].length), head: arrow < 0 ? all : all.slice(0, arrow), bodyCode: arrow < 0 ? '' : all.slice(arrow), all: src.slice(open, close < 0 ? undefined : close + 1) });
  }
  const fileMods = [...code.matchAll(new RegExp(`\\bdescribe((?:\\s*\\.\\s*${ID}+)+)\\s*\\(`, 'gu'))].map((x) => x[1].replace(/\s/g, '')).filter((x) => /\.(skip|only|fixme|todo)\b/.test(x));
  return { tests, fileMods };
}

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

const ASSERTION = /\b(?:assert\w*|verify\w*|expect\w*|fail|andExpect)\s*[(.]/;
/** 在 head 上核对一个引用：返回 [{ level: FAIL | MANUAL, msg }]，空数组是没问题 */
export function verifyRef(ctx, ref, files) {
  const out = [];
  const fail = (msg) => [{ level: FAIL, msg }];
  const js = /^(.+?)::(.+)$/.exec(ref);
  if (js) {
    const [, path, title] = js;
    if (!isTestFile(path) || path.startsWith('e2e/support/')) return fail(`${path} 不是测试文件`);
    const src = show(ctx.repo, ctx.headSha, path);
    if (src === null) return fail(`head 上没有文件 ${path}`);
    const { tests, fileMods } = jsTests(src);
    if (fileMods.length) return fail(`${path} 里有 describe${fileMods[0]}（整组被跳过或只跑一部分）`);
    const hit = tests.filter((t) => t.title === title);
    if (!hit.length) return fail(`${path} 里找不到用例"${title}"`);
    for (const t of hit) {
      const bad = t.mods.find((x) => ['skip', 'only', 'todo', 'fixme', 'fail'].includes(x));
      if (bad) return fail(`${path}::${title} 是 .${bad}`);
      if (/\b(?:skip|todo|only)\b/.test(t.head)) return fail(`${path}::${title} 带了 skip / todo / only 选项`);
      if (/\.\s*(?:skip|fixme)\s*\(/.test(t.bodyCode)) return fail(`${path}::${title} 用例体里有 test.skip( / test.fixme(`);
      if (!ASSERTION.test(t.bodyCode)) out.push({ level: MANUAL, msg: `${path}::${title} 用例体里没有 expect / assert（空用例或断言在辅助函数里）` });
      const old = show(ctx.repo, from(ctx), path);
      if (old !== null && jsTests(old).tests.some((o) => o.title === title && o.all === t.all)) out.push({ level: MANUAL, msg: `${path}::${title} 这次交付没改动（拿旧用例充数？）` });
    }
    return out;
  }
  const j = new RegExp(`^(.+?)#(${ID}+)$`, 'u').exec(ref);
  if (!j) return fail('看不懂的引用（Java 写 类名#方法名，JS / TS 写 文件::用例名）');
  const [, cls, method] = j;
  let path;
  if (cls.endsWith('.java')) path = cls;
  else {
    const simple = cls.split('.').pop();
    const suffix = cls.includes('.') ? `/${cls.split('.').join('/')}.java` : `/${simple}.java`;
    const cands = files.filter((p) => /(^|\/)src\/test\/java\//.test(p) && p.endsWith(suffix));
    if (!cands.length) return fail(`head 的 src/test/java 下找不到类 ${cls}`);
    if (cands.length > 1) return fail(`类 ${cls} 有 ${cands.length} 个同名文件，写全路径：${cands.join('、')}`);
    path = cands[0];
  }
  if (!/(^|\/)src\/test\/java\//.test(path)) return fail(`${path} 不在 src/test/java 下（不会被编译成测试）`);
  const src = show(ctx.repo, ctx.headSha, path);
  if (src === null) return fail(`head 上没有文件 ${path}`);
  const { tests, classAnnotations, classes } = javaTests(src);
  if (classes.some((c) => c.name === basename(path, '.java') && c.abstract)) return fail(`${path} 的类是 abstract（不会跑）`);
  const cd = classAnnotations.find(DISABLED);
  if (cd) return fail(`${path} 的类上有 @${cd}`);
  const hit = tests.filter((t) => t.name === method);
  if (!hit.length) return fail(`${path} 里找不到带 @Test 一类注解的方法 ${method}`);
  if (!SUREFIRE_CLASS(path)) out.push({ level: MANUAL, msg: `${basename(path)} 的类名不符合 surefire 默认规则（Test* / *Test / *Tests / *TestCase），可能不会跑` });
  const cc = classAnnotations.find(CONDITIONAL);
  if (cc) out.push({ level: MANUAL, msg: `${path} 的类上有 @${cc}（可能被分组或条件排除）` });
  for (const t of hit) {
    const d = t.annotations.find(DISABLED);
    if (d) return fail(`${path}#${method} 有 @${d}`);
    if (!t.runnable) return fail(`${path}#${method} 不会跑（${t.why}）`);
    if (/\b(?:assume\w*|assumingThat|Assumptions)\b/.test(t.bodyCode)) return fail(`${path}#${method} 方法体里有 assume（会被条件跳过）`);
    const c = t.annotations.find(CONDITIONAL);
    if (c) out.push({ level: MANUAL, msg: `${path}#${method} 有 @${c}（可能被分组或条件排除）` });
    if (!/\S/.test(t.bodyCode.slice(1, -1))) out.push({ level: MANUAL, msg: `${path}#${method} 是空用例` });
    else if (!ASSERTION.test(t.bodyCode)) out.push({ level: MANUAL, msg: `${path}#${method} 方法体里没有 assert / verify / expect / fail（断言可能在辅助方法里）` });
    const old = show(ctx.repo, from(ctx), path);
    if (old !== null && javaTests(old).tests.some((o) => o.name === method && o.body === t.body)) out.push({ level: MANUAL, msg: `${path}#${method} 这次交付没改动（拿旧用例充数？）` });
  }
  return out;
}

export function checkCompletion(ctx, completionPath, { noCompletion = false } = {}) {
  const name = '完成表的证明测试真实存在';
  if (noCompletion) return result(6, name, SKIP, [], '已明确跳过（--no-completion，只限我方自己用；外包交付必须附完成表）');
  if (!completionPath) return result(6, name, FAIL, [], '外包交付必须附完成表（--completion <完成表.md>；我方自己用时可加 --no-completion 明确跳过）');
  if (!existsSync(completionPath)) return result(6, name, FAIL, [], `找不到完成表 ${completionPath}`);
  const rows = parseCompletion(readFileSync(completionPath, 'utf8'));
  if (!rows.length) return result(6, name, FAIL, [], '完成表里没有带"证明测试"列的表（格式见 scripts/precheck-outsource.mjs 文件头）');
  const files = lsTree(ctx.repo, ctx.headSha);
  const fails = [];
  const manual = [];
  let refs = 0;
  for (const r of rows) {
    if (!r.refs.length) { fails.push(`第 ${r.row} 行（${r.text}）：没有证明测试（没用例算没做）`); continue; }
    for (const ref of r.refs) {
      refs++;
      for (const p of verifyRef(ctx, ref, files)) (p.level === FAIL ? fails : manual).push(`第 ${r.row} 行 \`${ref}\`：${p.msg}`);
    }
  }
  const info = `${rows.length} 行、${refs} 个引用`;
  const status = fails.length ? FAIL : manual.length ? MANUAL : PASS;
  return result(6, name, status, [info, ...fails, ...manual.map((x) => `${MANUAL}：${x}`)], fails.length ? `${fails.length} 处` : manual.length ? `${manual.length} 处要人工看` : '');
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
  [/(?<!\b(?:assert|expect|Assertions|Assert|chai))\.\s*fails?\b/, '.fail（期望失败）', isJs],
  [/--test-(?:skip|name)-pattern|--test-only|-Dtest=|-DskipTests|-Dmaven\.test\.skip|-Dsurefire\.|--grep(?:-invert)?\b/, '筛掉用例的命令行参数'],
];
/** 命中判"需人工确认"：条件执行、分组、扩展（PR #30 第 2 轮 🔴3） */
export const LOOSEN_MANUAL = [
  [/@Enabled\w*/, '@Enabled*（条件执行）'],
  [/@Tags?\s*\(/, '@Tag（可能被分组排除）'],
  [/\bExecutionCondition\b/, 'ExecutionCondition（扩展决定跑不跑）'],
  [/@ExtendWith\s*\(|@RegisterExtension\b/, '注册 JUnit 扩展'],
];
export const POM_LINE = /surefire|failsafe|exclude|skip|testFailureIgnore/i;
export const TIMEOUT = /time-?out|\batMost\s*\(|\bThread\s*\.\s*sleep\s*\(|\bwaitFor\w*\s*\(|\bwaitForTimeout\b/i;
/** 超时要人工看的文件：测试、e2e、CI、pom.xml、测试资源 */
// 关掉类型 / lint 检查的注释：@ts-nocheck / ignore / expect-error、eslint-disable、eslint 行内配置（/* eslint 规则: off */）（PR #44 复核 🔴）
const WEB_SUPPRESS = /@ts-(?:nocheck|ignore|expect-error)\b|eslint-disable|\/\*\s*eslint\s+[^*]*:/;
const WEB_CODE = (p) => /^web\/.*\.(?:[cm]?[jt]sx?|[cm]ts)$/.test(p);
// web/ 下只许写 .ts / .tsx：.js / .jsx / .mjs / .cjs / .mts / .cts 不过 tsc 或 eslint，.d.ts 能 declare module 把它们接进来
const WEB_UNCHECKED = (p) => /^web\/.*(?:\.[cm]?jsx?|\.[cm]ts|\.d\.ts)$/.test(p);
const TIMEOUT_SCOPE = (p) => isTestFile(p) || /^\.github\//.test(p) || /(^|\/)pom\.xml$/.test(p) || /(^|\/)src\/test\/resources\//.test(p) || /playwright[^/]*\.config\.[cm]?[jt]s$/.test(p);
const CODE_FILE = (p) => isJava(p) || isJs(p) || /\.(?:ya?ml|xml|sh|json|properties)$/.test(p);
/** 放宽写法只在测试、e2e、CI、pom、测试资源、Playwright 配置、package.json 里查；业务代码里的 f.skip() 之类不算（PR #30 第 3 轮 🟡3 b） */
const LOOSEN_SCOPE = (p) => TIMEOUT_SCOPE(p) || /(^|\/)package\.json$/.test(p);

/** 一个版本上某文件里会跑的测试名（Java：src/test/java 下、surefire 认的类名，类名#方法名；JS / TS：路径::用例名） */
export function testNames(path, src) {
  if (src === null) return [];
  if (/\.java$/.test(path)) {
    if (!(/(^|\/)src\/test\/java\//.test(path) && SUREFIRE_CLASS(path))) return [];
    const { tests, classes } = javaTests(src);
    // 只算会跑的：类不是 abstract、方法不是 private / static、返回值合规（PR #30 第 3 轮 🟡1 ②③）
    if (classes.some((c) => c.name === basename(path, '.java') && c.abstract)) return [];
    return tests.filter((t) => t.runnable).map((t) => `${basename(path, '.java')}#${t.name}`);
  }
  if (isJs(path) && isTestFile(path)) return jsTests(src).tests.map((t) => `${path}::${t.title}`);
  return [];
}

// ---------- 8 的改名判定（B1 同批：改名被当成"删掉了测试"，固定误报） ----------
/**
 * 用例里的断言调用：从 expect / assert* / verify* 起，连同后面的 .xxx(…) 链取到整条表达式（在 mask 后的代码上配括号，原文取字）。
 * 返回 [{ text（空白压成一个空格）, segs: [{ name, args }] }]；segs[0] 是开头那个调用。断言在辅助方法里、靠 getBy… 抛错的隐式断言不算。
 */
export function assertionCalls(src) {
  const { code, strings } = mask(src);
  const depth = nesting(code);
  const fd = fnDepth(code);
  const out = [];
  const re = new RegExp(`(^|[^\\p{L}\\p{N}_$.])(expect|assert${ID}*|verify${ID}*)\\s*(?=[(.])`, 'gu');
  let m;
  while ((m = re.exec(code))) {
    const start = m.index + m[1].length;
    let i = start + m[2].length;
    const segs = [{ name: m[2], args: null }];
    for (;;) {
      let j = i;
      while (/\s/.test(code[j] ?? '')) j++;
      if (code[j] === '(') {
        const e = closeParen(code, j);
        if (e < 0) break;
        segs[segs.length - 1].args = { start: j + 1, end: e };
        i = e + 1;
        continue;
      }
      const dot = new RegExp(`^\\.\\s*(${ID}+)`, 'u').exec(code.slice(j));
      if (!dot) break;
      segs.push({ name: dot[1], args: null });
      i = j + dot[0].length;
    }
    const norm = (a, b) => src.slice(a, b).replace(/\s+/g, ' ').trim();
    out.push({
      start,
      end: i,
      depth: depth[start],
      fn: fd[start],
      text: norm(start, i),
      segs: segs.map((x) => ({ name: x.name, args: x.args ? norm(x.args.start, x.args.end) : null, literal: x.args ? literalOnly(code, strings, x.args.start, x.args.end) : false })),
    });
  }
  return out;
}
/** 每个位置前面还没配上的 ( [ { 个数（在 mask 后的代码上数） */
function nesting(code) {
  const d = new Array(code.length + 1);
  let n = 0;
  for (let i = 0; i < code.length; i++) {
    d[i] = n;
    if ('([{'.includes(code[i])) n++;
    else if (')]}'.includes(code[i])) n--;
  }
  d[code.length] = n;
  return d;
}
/**
 * 每个位置套在几层"函数体"里：{ 前面是 => / -> / function …(…) 的算函数体（回调、mock 处理函数）。
 * 用来区分"测试自己提前 return"（让后面的断言不跑）和"回调里的 return"（正常写法）。
 */
function fnDepth(code) {
  const d = new Array(code.length + 1);
  const stack = [];
  let n = 0;
  for (let i = 0; i < code.length; i++) {
    d[i] = n;
    const c = code[i];
    if (c === '{') {
      const before = code.slice(Math.max(0, i - 400), i).trimEnd();
      const fn = /(?:=>|->)$/.test(before) || /\bfunction\b[^{};]*\)$/.test(before);
      stack.push(fn);
      if (fn) n++;
    } else if (c === '}') { if (stack.pop()) n--; }
  }
  d[code.length] = n;
  return d;
}
/** 用例体里和断言同在一层函数里的 return / throw / break / continue 个数（在嵌套回调里的不算；baseFn 是断言所在的最外层函数层数） */
function exitsOutsideCallbacks(src, baseFn) {
  const { code } = mask(src);
  const fd = fnDepth(code);
  let n = 0;
  for (const x of code.matchAll(/(^|[^\p{L}\p{N}_$.])(return|throw|break|continue)(?![\p{L}\p{N}_$])/gu)) if (fd[x.index + x[1].length] <= baseFn) n++;
  return n;
}
/** code[a, b) 是不是只有字面量（字符串、数字、true / false / null / undefined、由它们组成的数组和对象，对象键可以是标识符）；模板字符串里有 ${…} 不算 */
function literalOnly(code, strings, a, b) {
  if (strings.some((x) => x.start >= a && x.start < b && code[x.start] === '`' && x.text.includes('${'))) return false;
  const t = code.slice(a, b)
    .replace(/(['"`])\s*\1/g, ' ')
    .replace(new RegExp(`(${ID}+)\\s*:`, 'gu'), ' ')
    .replace(/\b(?:true|false|null|undefined)\b/g, ' ')
    .replace(/-?\b\d[\d_]*(?:\.\d+)?\b/g, ' ');
  return /^[\s[\]{},]*$/.test(t);
}
/** 只换了期望值的"等于"断言（期望值前后都是字面量，同样严格）；带 not 的不算 */
const EXACT = new Set(['toBe', 'toEqual', 'toStrictEqual', 'toHaveLength', 'isEqualTo', 'hasSize', 'containsExactly']);
function sameButExpected(o, n) {
  if (o.segs.length !== n.segs.length) return false;
  const last = o.segs.length - 1;
  if (!EXACT.has(o.segs[last].name) || o.segs.some((x) => x.name === 'not' || /^isNot/.test(x.name))) return false;
  for (let k = 0; k < last; k++) if (o.segs[k].name !== n.segs[k].name || o.segs[k].args !== n.segs[k].args) return false;
  const [a, b] = [o.segs[last], n.segs[last]];
  return a.name === b.name && a.literal && b.literal && a.args !== b.args;
}
/** 会执行回调的调用：断言写在传给它们的箭头函数 / lambda 里才算会跑（同名函数被用例体重新定义时另由 shadowed 拦） */
const RUNS_CALLBACK = new Set(['waitFor', 'act', 'step', 'untilAsserted', 'assertThrows', 'assertDoesNotThrow', 'assertAll', 'assertTimeout', 'assertTimeoutPreemptively']);
const ASSERT_NAME = new RegExp(`^(?:expect|assert${ID}*|verify${ID}*)$`, 'u');
/** 每个位置所在的最内层未配对开括号（( [ {）的位置，-1 是最外层；closer → 对应开括号的位置 */
function brackets(code) {
  const parent = new Array(code.length);
  const openOf = new Map();
  const stack = [];
  for (let i = 0; i < code.length; i++) {
    parent[i] = stack.length ? stack[stack.length - 1] : -1;
    if ('([{'.includes(code[i])) stack.push(i);
    else if (')]}'.includes(code[i])) { const o = stack.pop(); if (o !== undefined) openOf.set(i, o); }
  }
  return { parent, openOf };
}
const before = (code, i) => code.slice(Math.max(0, i - 400), i).trimEnd();
/** { 是不是代码块（函数体、if / for / try 的块），不是对象字面量 */
function isBlock(code, i) {
  const b = before(code, i);
  return b === '' || /(?:=>|->|[){};]|\b(?:else|try|finally|do))$/.test(b);
}
/**
 * 断言在 pos 处会不会"写着但不一定执行"：从断言往外一层层看它所在的语句，直到用例体（stop 是用例体 { 或 JS 用例 test( 的 ( 的位置）。
 * 命中返回原因：语句里有短路 / 条件（&& || ?? ?:）、if / else / while / for / switch / case / catch 引出的、
 * 在箭头函数 / lambda 里且不是直接传给 waitFor / act / step / assertThrows 之类会执行回调的调用。
 */
function notSurelyRun(code, pos, stop, java) {
  const { parent, openOf } = brackets(code);
  let p = pos;
  for (let guard = 0; guard < 200; guard++) {
    const open = parent[p];
    const low = open < 0 ? 0 : open + 1;
    let arrow = false;
    for (let i = p - 1; i >= low; i--) {
      const c = code[i];
      if (')]'.includes(c)) { i = openOf.get(i) ?? i; continue; }
      if (c === '}') { const o = openOf.get(i) ?? i; if (isBlock(code, o)) break; i = o; continue; }
      if (c === ';') break;
      const two = code.slice(i - 1, i + 1);
      if (two === '&&' || two === '||' || two === '??') return `语句里有 ${two}（短路，断言可能不执行）`;
      if (two === '=>' || two === '->') { arrow = true; i--; continue; }
      if (c === '?' && code[i + 1] !== '.' && code[i + 1] !== '?' && code[i - 1] !== '?') {
        const prev = code.slice(0, i).trimEnd().slice(-1);
        const next = code.slice(i + 1).trimStart();
        if (!(java && (prev === '<' || /^(?:[>,]|extends\b|super\b)/.test(next)))) return '语句里有 ?:（条件，断言可能不执行）';
      }
      const kw = /(?:^|[^\p{L}\p{N}_$.])(if|else|while|for|switch|case|catch)$/u.exec(code.slice(Math.max(0, i - 8), i + 1));
      if (kw && !/[\p{L}\p{N}_$]/u.test(code[i + 1] ?? '')) return `写在 ${kw[1]} 里（条件执行）`;
    }
    if (open < 0 || open === stop) {
      // JS 表达式体的用例（test('x', () => expect…)）：那个 => 是用例自己的；Java 方法体里直接写的 () -> 断言 是没调用的 lambda
      return arrow && java ? '写在 lambda 里（定义了不一定调用）' : null;
    }
    const name = /([\p{L}\p{N}_$]+)\s*$/u.exec(code.slice(Math.max(0, open - 80), open))?.[1];
    if (arrow && !(code[open] === '(' && RUNS_CALLBACK.has(name))) return '写在箭头函数 / lambda 里（定义了不一定调用）';
    if (code[open] === '{' && isBlock(code, open) && /(?:=>|->)$/.test(before(code, open))) {
      // 块体的箭头函数 / lambda：它要直接传给会执行回调的调用
      const call = parent[open];
      if (call === stop && code[stop] === '(') return null; // JS 用例函数自己的函数体
      const cname = call < 0 ? null : /([\p{L}\p{N}_$]+)\s*$/u.exec(code.slice(Math.max(0, call - 80), call))?.[1];
      if (!(code[call] === '(' && RUNS_CALLBACK.has(cname))) return '写在箭头函数 / lambda 里（定义了不一定调用）';
      p = open;
      continue;
    }
    if (code[open] === '{' && isBlock(code, open) && /\bfunction\b[^{};]*\)$/.test(before(code, open))) return '写在函数里（定义了不一定调用）';
    p = open;
  }
  return '嵌套太深，判不了';
}
/** 用例体里声明的名字（const / let / var / function / class、箭头函数参数、Java 局部变量 / lambda 参数） */
function declaredNames(code) {
  const out = new Set();
  const I = `[\\p{L}\\p{N}_$]+`;
  for (const m of code.matchAll(new RegExp(`\\b(?:const|let|var|function|class)\\s+(${I})`, 'gu'))) out.add(m[1]);
  for (const m of code.matchAll(/\b(?:const|let|var)\s*[{[]([^=]*)[}\]]\s*=/gu)) for (const x of m[1].matchAll(new RegExp(I, 'gu'))) out.add(x[0]);
  for (const m of code.matchAll(/\(([^()]*)\)\s*(?:=>|->)/gu)) for (const x of m[1].matchAll(new RegExp(I, 'gu'))) out.add(x[0]);
  for (const m of code.matchAll(new RegExp(`(${I})\\s*(?:=>|->)`, 'gu'))) out.add(m[1]);
  for (const m of code.matchAll(new RegExp(`\\b[\\p{Lu}][\\p{L}\\p{N}_$.]*(?:<[^;=(){}]*>)?(?:\\[\\])*\\s+(${I})\\s*[=;:]`, 'gu'))) out.add(m[1]);
  return out;
}
const MOCKING = /\bspyOn\b|\bmock(?:[A-Z][\p{L}\p{N}_$]*)?\s*\(|\.\s*mock\w*\s*\(|\bwhen\s*\(|\.\s*then(?:Return|Answer|Throw)\b|\bdo(?:Return|Answer|Nothing|Throw)\b|\bstub\w*\s*\(/u;
/**
 * 新用例体（nb）里有没有让断言"写着但不一定执行 / 不再测原来的东西"的写法；kept 是和旧用例对上的那几条断言。
 * 命中返回原因（照旧不通过），没有返回 null。
 */
function unsafeRenamed(ob, nb, na, kept, java) {
  const { code } = mask(nb);
  const oldCode = mask(ob).code;
  // 用例体的边界在 0：Java 是方法体的 {；JS 是 test( 的 (，用例函数体是它下面那层
  for (const a of na) {
    const why = notSurelyRun(code, a.start, 0, java);
    if (why) return `${a.text.slice(0, 100)}：${why}`;
  }
  const oldNames = declaredNames(oldCode);
  const mention = new Set(kept.flatMap((a) => [...code.slice(a.start, a.end).matchAll(new RegExp(`[\\p{L}\\p{N}_$]+`, 'gu'))].map((x) => x[0])));
  for (const n of declaredNames(code)) {
    if (oldNames.has(n)) continue;
    if (ASSERT_NAME.test(n) || RUNS_CALLBACK.has(n) || ['test', 'it', 'describe', 'vi', 'jest', 'screen', 'within'].includes(n)) return `用例体里重新定义了 ${n}`;
    if (mention.has(n)) return `用例体里新定义了 ${n}，原来的断言用到了它（可能遮掉被测函数）`;
  }
  if (MOCKING.test(code)) return '用例体里有 spyOn / mock / when(…).thenReturn 之类（可能把被测的东西换掉）';
  return null;
}
/**
 * 旧用例 old 是不是被改名成了 nu（同一文件里）、而且没有放宽。都要满足才算：
 *   ① 旧用例至少有一条断言；旧用例的每条断言在新用例里都原样还在、套的括号层数一样（按条数一一对上；挪进 if / 回调里层数会变），
 *      或者只是"等于"类断言（toBe / toEqual / toStrictEqual / toHaveLength / isEqualTo / hasSize / containsExactly，不带 not）
 *      换了期望值、新旧期望值都是纯字面量（照样是精确比较；列出来给人看）；
 *   ② JS：test / it 后面的修饰（.skip / .only / .fail …）一样，用例名以外的头部（选项）一样；Java：注解一样；
 *   ③ 新用例体里每种放宽写法（LOOSEN）的个数不比旧的多；不在回调里的 return / throw / break / continue 没有变多；新用例会跑（Java runnable）；
 *   ④（PR #49 审查 🔴）unsafeRenamed：新用例体里任何断言所在的语句没有 && / || / ?? / ?:、不在 if / else / while / for / switch / case / catch 里、
 *      不在箭头函数 / lambda 里（直接传给 waitFor / act / step / untilAsserted / assertThrows / assertDoesNotThrow / assertAll / assertTimeout* 的除外）；
 *      用例体没有新定义 expect / assert* / verify* / 上面那些调用名 / test / describe 等，也没有新定义原断言里用到的名字（同名遮掉被测函数）；
 *      用例体里没有 spyOn / mock… / when(…).thenReturn / doReturn / stub…。
 *   文件被 describe.skip / .only / .fixme 包住、类上 @Disabled / @Ignore 的不认改名（调用方判）。
 * 满足了也只说"断言原文都在"，不说"会执行"：降为需人工确认，输出附新旧用例体 diff（bodyDiff）给审查人看。
 * 查不到的（靠审查看 diff）：断言前面插一句会抛错的语句；用别的名字间接 mock（模块级 vi.mock 写在用例外、改了 beforeEach、测试替身注入）；
 *   遮蔽写在用例体外（文件顶部新定义同名函数、改 import）；短路 / 条件藏在辅助函数里（cond() && run()，run 里才是断言）；
 *   回调传给不执行的同名调用但调用名在用例外被重新定义；改辅助方法里的断言；getBy… 之类隐式断言改弱。
 *   **不改名、直接在原用例里这样放宽，第 8 项本来就查不出（老漏洞，项目索引问题索引有记录）。**
 * 返回 null（不算改名）或 { changed: ['旧 → 新'], diff: [行] }。
 */
export function renameKeepsAsserts(old, nu, java) {
  if (java) {
    if (!nu.runnable || [...old.annotations].sort().join() !== [...nu.annotations].sort().join()) return null;
  } else if (old.mods.join('.') !== nu.mods.join('.') || headWithoutTitle(old) !== headWithoutTitle(nu)) return null;
  const ob = java ? old.body : old.all;
  const nb = java ? nu.body : nu.all;
  for (const [re] of LOOSEN) {
    const cnt = (t) => t.split('\n').filter((l) => re.test(l)).length;
    if (cnt(nb) > cnt(ob)) return null;
  }
  const oa = assertionCalls(ob);
  const na = assertionCalls(nb);
  if (!oa.length) return null;
  // 和断言同在一层函数里（不在回调里）不许多出 return / throw / break / continue（提前退出让后面的断言不跑）
  const baseO = Math.min(...oa.map((x) => x.fn));
  const baseN = na.length ? Math.min(...na.map((x) => x.fn)) : baseO;
  if (exitsOutsideCallbacks(nb, baseN) > exitsOutsideCallbacks(ob, baseO)) return null;
  const left = [...na];
  const pending = [];
  const kept = [];
  for (const o of oa) {
    const k = left.findIndex((n) => n.text === o.text && n.depth === o.depth);
    if (k >= 0) kept.push(...left.splice(k, 1)); else pending.push(o);
  }
  const changed = [];
  for (const o of pending) {
    const k = left.findIndex((n) => n.depth === o.depth && sameButExpected(o, n));
    if (k < 0) return null;
    changed.push(`${o.text.slice(0, 160)} → ${left[k].text.slice(0, 160)}`);
    kept.push(...left.splice(k, 1));
  }
  // 断言原文都在也不等于会执行：短路 / 条件 / 没调用的箭头函数、重新定义 expect 或被测函数、mock 掉被测的东西 → 照旧不通过（PR #49 审查 🔴）
  if (unsafeRenamed(ob, nb, na, kept, java)) return null;
  return { changed, diff: bodyDiff(ob, nb) };
}
/** 新旧用例体的逐行 diff（最长公共子序列），给审查人看：['- 旧行', '+ 新行']，最多 80 行 */
export function bodyDiff(a, b) {
  const x = a.split('\n');
  const y = b.split('\n');
  const n = x.length;
  const m = y.length;
  const L = Array.from({ length: n + 1 }, () => new Array(m + 1).fill(0));
  for (let i = n - 1; i >= 0; i--) for (let j = m - 1; j >= 0; j--) L[i][j] = x[i] === y[j] ? L[i + 1][j + 1] + 1 : Math.max(L[i + 1][j], L[i][j + 1]);
  const out = [];
  let i = 0;
  let j = 0;
  while (i < n || j < m) {
    if (i < n && j < m && x[i] === y[j]) { i++; j++; }
    else if (i < n && (j >= m || L[i + 1][j] >= L[i][j + 1])) out.push(`- ${x[i++]}`);
    else out.push(`+ ${y[j++]}`);
  }
  return out.length > 80 ? [...out.slice(0, 80), `…（还有 ${out.length - 80} 行）`] : out;
}
/** JS 用例 test( 到箭头之间去掉用例名后的原文（选项里的字符串照比），空白去掉 */
function headWithoutTitle(t) {
  const q1 = t.head.search(/['"`]/);
  const q2 = q1 < 0 ? -1 : t.head.indexOf(t.head[q1], q1 + 1);
  const raw = t.all.slice(0, t.head.length);
  return (q2 < 0 ? raw : raw.slice(0, q1) + raw.slice(q2 + 1)).replace(/\s+/g, '');
}
/** 某文件某版本上的用例对象：Map<测试名, 用例>（名字和 testNames 一样） */
function testObjects(path, src) {
  const map = new Map();
  if (src === null) return map;
  const names = new Set(testNames(path, src));
  if (/\.java$/.test(path)) {
    for (const t of javaTests(src).tests) { const k = `${basename(path, '.java')}#${t.name}`; if (names.has(k) && !map.has(k)) map.set(k, t); }
  } else for (const t of jsTests(src).tests) { const k = `${path}::${t.title}`; if (names.has(k) && !map.has(k)) map.set(k, t); }
  return map;
}

export function checkLoosened(ctx) {
  const name = '没有放宽测试（底线 6）';
  const diffs = lineDiff(ctx);
  const fails = [];
  const manual = [];
  for (const [path, d] of diffs) {
    // 前端代码（v3 起外包能改页面）：新增 @ts-nocheck / @ts-ignore / @ts-expect-error / eslint-disable 会让整段不做类型或 lint 检查（PR #44 审查 🔴1）
    if (WEB_CODE(path)) {
      for (const a of d.added) if (WEB_SUPPRESS.test(a.text)) fails.push(`${path}:${a.line} 新增关掉类型 / lint 检查的注释：${a.text.trim().slice(0, 140)}`);
    }
    if (/(^|\/)pom\.xml$/.test(path)) {
      const lines = [...d.removed.map((x) => `-${x.line}: ${x.text.trim()}`), ...d.added.map((x) => `+${x.line}: ${x.text.trim()}`)];
      const hot = lines.filter((x) => POM_LINE.test(x));
      manual.push(`${path} 改了 ${lines.length} 行（pom 的改动一律人工看）${hot.length ? '，其中和跑测试有关的：' : ''}`, ...hot.slice(0, 20).map((x) => `    ${x.slice(0, 160)}`));
      continue;
    }
    if (!CODE_FILE(path) || !LOOSEN_SCOPE(path)) continue;
    for (const a of d.added) {
      const hit = LOOSEN.find(([re, , only]) => (!only || only(path)) && re.test(a.text));
      if (hit) fails.push(`${path}:${a.line} 新增 ${hit[1]}：${a.text.trim().slice(0, 140)}`);
      else {
        const m = LOOSEN_MANUAL.find(([re]) => re.test(a.text));
        if (m) manual.push(`${path}:${a.line} 新增 ${m[1]}：${a.text.trim().slice(0, 140)}`);
      }
      if (TIMEOUT_SCOPE(path) && TIMEOUT.test(a.text) && /\d/.test(a.text)) manual.push(`${path}:${a.line} 超时 / 等待：${a.text.trim().slice(0, 140)}`);
    }
  }
  for (const f of changedFiles(ctx)) {
    if (f.status === 'D' || !WEB_UNCHECKED(f.path)) continue;
    if (f.status === 'A' || f.status?.startsWith('R') || f.status?.startsWith('C')) fails.push(`${f.path}：web/ 下新文件只许 .ts / .tsx（.js / .jsx / .mts / .cts 不做类型或 lint 检查，.d.ts 能把它们接进来）`);
    else manual.push(`${f.path} 改了（声明文件或非 ts 文件，看是不是在绕开类型检查）`);
  }
  // 删掉的测试：分叉点上改动文件里会跑的测试，head 上（全部改动文件，含改名后的）找不到；Java 挪目录不算删，挪进不会跑的地方算删
  const before = new Set();
  const after = new Set();
  const byFile = [];
  for (const f of changedFiles(ctx)) {
    const oldPath = f.old ?? f.path;
    const oldSrc = f.status === 'A' ? null : show(ctx.repo, from(ctx), oldPath);
    const newSrc = f.status === 'D' ? null : show(ctx.repo, ctx.headSha, f.path);
    const rename = (n) => n.replace(`${oldPath}::`, `${f.path}::`);
    const o = new Map([...testObjects(oldPath, oldSrc)].map(([k, v]) => [rename(k), v]));
    const nu = testObjects(f.path, newSrc);
    for (const n of testNames(oldPath, oldSrc)) before.add(rename(n));
    for (const n of testNames(f.path, newSrc)) after.add(n);
    // 整个文件被 describe.skip / .only / .fixme 包住、类上 @Disabled / @Ignore：不认改名（PR #49 审查 🔴 ③）
    const fileSkipped = newSrc !== null && (/\.java$/.test(f.path) ? javaTests(newSrc).classAnnotations.some((x) => DISABLED(x)) : jsTests(newSrc).fileMods.length > 0);
    byFile.push({ path: f.path, o, nu, fileSkipped });
  }
  // 改名：同一文件里旧名没了、新名是新出现的，且 renameKeepsAsserts 认定断言一条没少 → 需人工确认（写清楚是改名）；判不了的照旧不通过
  const used = new Set();
  for (const n of before) {
    if (after.has(n)) continue;
    const file = byFile.find((x) => x.o.has(n));
    const java = /#/.test(n) && !n.includes('::');
    let hit = null;
    if (file && !file.fileSkipped) {
      for (const [k, t] of file.nu) {
        if (before.has(k) || used.has(k)) continue;
        const r = renameKeepsAsserts(file.o.get(n), t, java);
        if (r) { hit = { k, r }; break; }
      }
    }
    if (!hit) { fails.push(`删掉了测试（或改了名） ${n}`); continue; }
    used.add(hit.k);
    manual.push(`改名：${n} → ${hit.k.slice(hit.k.indexOf(java ? '#' : '::') + (java ? 1 : 2))}。断言原文都在，但没核实会不会执行，审查要看下面的用例体 diff`);
    for (const c of hit.r.changed) manual.push(`    期望值改了（"等于"类断言，前后都是字面量）：${c}`);
    manual.push('    用例体 diff（- 旧 / + 新）：', ...hit.r.diff.map((x) => `      ${x.slice(0, 200)}`));
  }
  // 测试代码被 git 当成二进制（比如注释里放 NUL）：一律不通过（PR #30 第 3 轮 🟡1 ①）
  for (const p of binaryFiles(ctx)) if (isTestFile(p) && (isJava(p) || isJs(p)) && show(ctx.repo, ctx.headSha, p) !== null) fails.push(`${p} 被 git 当成二进制文件（测试代码不许有 NUL 之类的字节）`);
  // 影子类：新加的测试类和 main 下某个类全限定名相同，测试时会顶替业务代码（第 3 轮 🟢）
  const headFiles = lsTree(ctx.repo, ctx.headSha);
  for (const f of changedFiles(ctx)) {
    if (f.status === 'D' || !/(^|\/)src\/test\/java\/.*\.java$/.test(f.path) || show(ctx.repo, from(ctx), f.path) !== null) continue;
    const pkg = /^\s*package\s+([\p{L}\p{N}_$.\s]+?)\s*;/mu.exec(mask(show(ctx.repo, ctx.headSha, f.path) ?? '').code)?.[1].replace(/\s/g, '') ?? '';
    const rel = `src/main/java/${pkg ? `${pkg.split('.').join('/')}/` : ''}${basename(f.path)}`;
    const shadow = headFiles.filter((x) => x === rel || x.endsWith(`/${rel}`));
    if (shadow.length) manual.push(`${f.path}：和业务代码 ${shadow.join('、')} 全限定名相同（影子类，测试时会顶替它）`);
  }
  const status = fails.length ? FAIL : manual.length ? MANUAL : PASS;
  const reason = fails.length ? `${fails.length} 处放宽或删除测试` : manual.length ? '有改动要人工确认不是为了让测试不跑或变绿' : '';
  return result(8, name, status, [...fails, ...manual.map((x) => (x.startsWith('    ') ? x : `${MANUAL}：${x}`))], reason);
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
  // 只显示域名：这份输出要退回外包，不能带出我方人员的邮箱
  return result(10, name, MANUAL, bad.map(([h, e]) => `${h} 作者邮箱的域名是 @${e.includes('@') ? e.split('@').pop() : '（不像邮箱）'}`), `${bad.length} 个提交的作者邮箱不是占位或 noreply 地址（摘到审查分支时换掉）`);
}

// ---------- 11 完成表贴了全量测试输出 ----------
export const WEB_APPS = [['门户', 'web/portal/'], ['后台', 'web/admin/']];
const WEB_TEST_FILE = /\.(?:test|spec)\.[cm]?[jt]sx?$/;
/** head 上某个前端应用的测试文件个数（vitest 默认 include，和 CI 的 Test Files 总数一致：B4-1 门户 15 / 后台 26，B4-3 后台 27 核对过） */
export function webTestFiles(files, prefix) {
  return files.filter((p) => p.startsWith(prefix) && !p.includes('node_modules/') && WEB_TEST_FILE.test(p)).length;
}
const stripAnsi = (s) => s.replace(/\u001b\[[0-9;]*m/g, '').replace(/\[(?:[0-9;]+)m/g, '');
/** 从完成表全文里找全量测试的证据；返回缺的项（空数组 = 齐了） */
export function fullRunProblems(md, counts) {
  const text = stripAnsi(md);
  const missing = [];
  const mvn = [...text.matchAll(/Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+)/g)];
  if (!mvn.some((m) => Number(m[1]) > 0 && m[2] === '0' && m[3] === '0')) missing.push('后端 mvn verify 的汇总行（"Tests run: N, Failures: 0, Errors: 0"）');
  if (!/\bBUILD SUCCESS\b/.test(text)) missing.push('后端 mvn verify 的 "BUILD SUCCESS"');
  const lines = text.split('\n').filter((l) => /Test Files/.test(l));
  for (const [label, prefix] of WEB_APPS) {
    const n = counts[prefix];
    const ok = lines.some((l) => {
      if (/failed|skipped/i.test(l)) return false;
      const m = l.match(/Test Files\s+(\d+)\s+passed\s*\((\d+)\)/);
      return m && Number(m[1]) === n && Number(m[2]) === n;
    });
    if (!ok) missing.push(`${label} vitest 全量汇总行（"Test Files  ${n} passed (${n})"，${n} = head 上 ${prefix} 的测试文件数）`);
  }
  return missing;
}
export function checkFullRuns(ctx, completionPath, { noCompletion = false } = {}) {
  const name = '完成表贴了全量测试输出';
  if (noCompletion) return result(11, name, SKIP, [], '已明确跳过（--no-completion，只限我方自己用）');
  if (!completionPath || !existsSync(completionPath)) return result(11, name, FAIL, [], '没有完成表（见第 6 项）');
  const files = lsTree(ctx.repo, ctx.headSha);
  const counts = Object.fromEntries(WEB_APPS.map(([, p]) => [p, webTestFiles(files, p)]));
  const missing = fullRunProblems(readFileSync(completionPath, 'utf8'), counts);
  const info = `head 上测试文件：门户 ${counts['web/portal/']} 个、后台 ${counts['web/admin/']} 个`;
  if (!missing.length) return result(11, name, PASS, [info]);
  return result(11, name, FAIL, [info, ...missing.map((x) => `缺：${x}`), '本机跑全量、原样贴输出尾部再交（任务书交付要求；本机跑不完先修环境）'], `缺 ${missing.length} 项`);
}

// ---------- 汇总 ----------
export function runAll(ctx, { completion, noCompletion = false } = {}) {
  const steps = [
    () => checkBaseline(ctx), () => checkExisting(ctx), () => checkMigrationNumbers(ctx), () => checkImages(ctx), () => checkForbidden(ctx),
    () => checkCompletion(ctx, completion, { noCompletion }), () => checkAuditFilters(ctx), () => checkLoosened(ctx), () => checkSecrets(ctx), () => checkCommits(ctx),
    () => checkFullRuns(ctx, completion, { noCompletion }),
  ];
  const names = ['基线', '已有检查全部重跑', '迁移', '镜像钉死', '不许碰的路径', '完成表的证明测试真实存在', '审计断言要带对象', '没有放宽测试', '密钥扫描', '提交作者邮箱', '完成表贴了全量测试输出'];
  return steps.map((f, i) => {
    try { return f(); } catch (e) { return result(i + 1, names[i], FAIL, [String(e.message ?? e)], '检查本身出错'); }
  });
}
export const exitCode = (results) => (results.some((r) => r.status === FAIL || r.status === MANUAL) ? 1 : 0);
/** 运行环境里像密钥的环境变量名（只列名字，提醒应在隔离环境里跑） */
export const secretLikeEnv = (env = process.env) => Object.keys(env).filter((k) => /TOKEN|SECRET|PASSWORD|PASSWD|API_?KEY|PRIVATE_KEY|CREDENTIAL/i.test(k)).sort();

export function report(ctx, results) {
  const count = (s) => results.filter((r) => r.status === s).length;
  const lines = [];
  const env = secretLikeEnv();
  if (env.length) lines.push(`注意：当前环境里有 ${env.length} 个像密钥的环境变量（${env.slice(0, 8).join('、')}${env.length > 8 ? '……' : ''}）；预检应在没有密钥、不联网的一次性环境里跑（项目索引第 11 节）`);
  lines.push(`外包交付预检：base ${ctx.base}（${ctx.baseSha.slice(0, 7)}）← head ${ctx.head}（${ctx.headSha.slice(0, 7)}），分叉点 ${ctx.mb ? ctx.mb.slice(0, 7) : '无'}`);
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
  if (args.json) console.log(JSON.stringify({ base: ctx.base, head: ctx.head, baseSha: ctx.baseSha, headSha: ctx.headSha, mergeBase: ctx.mb, ok: code === 0, exitCode: code, secretLikeEnv: secretLikeEnv(), results }, null, 2));
  else console.log(report(ctx, results));
  process.exit(code);
}
