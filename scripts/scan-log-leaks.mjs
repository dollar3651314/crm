#!/usr/bin/env node
// 日志里搜不到密钥和证件号（第 8 批 B8-5，07 页第 4 节第 5 条）：CI 跑完后端全量用例、e2e 整套之后，把日志交给它扫。
// 不叫 check-*.mjs：它扫的是 backend、e2e 跑出来的日志，不是仓库本身，不能放进 CI basic（check-*.mjs 的约定是都在 basic 跑、外包预检照着跑）；测试照样在 basic 跑。
// 用法：node scripts/scan-log-leaks.mjs --env 名字1,名字2 [--doc 名称=正则]… 日志文件…
//   --env：这次运行用的密钥所在的环境变量名。值只从环境变量读，不进命令行、不打印；名字给了但值为空、短于 12 个字符 → 报错（不静默放过）。
//          值里有逗号分隔的多把（CRM_DOC_KEYS=v1:xxx,v2:yyy）逐把搜，带"版本号:"前缀的去掉前缀。
//          每把除了原样，还搜去掉结尾 = 的、URL 编码后的写法（Base64 的 + / = 进网址会被编码）。
//   --doc：这次运行里用例交过的证件号的样子（不分大小写）；--doc-case 同上但分大小写——只给会和小写十六进制串（UUID 最后一段、容器短 id）撞的样子用。e2e 的证件号是随机的、前缀固定，后端用例的是固定的几个和 KycSamples 的 E + 8 位数字。
//   日志文件：至少一个，每个都要存在、不能是空的（日志没收上来不能算"没泄露"）。
// 命中只打印"文件:行号 命中了什么（名字）"，不打印命中的值和那一行的内容。退出码：没问题 0，有命中或用法错 1。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：值为空 / 太短 / 名字没给值；日志文件不存在 / 是空的；没给日志；Base64 去掉结尾 =、URL 编码；证件号大小写；多把密钥只写了第一把。
//   拦不了（只能靠审查）：日志里拆成两段、加了别的编码（十六进制、再 Base64 一次）、截掉一部分；没收进日志文件的输出（只打到别的流）；
//     --doc 的正则写得太窄（换了证件号生成规则没同步；后端 PortalKycB2Test 的 E + 36 进制时间戳和 UUID 段长得一样，没扫）；--doc-case 的证件号被转成小写后打进日志；扫的不是这次运行的日志。
import { readFileSync, existsSync, statSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

export const MIN_SECRET = 12;

/** 一个环境变量的值 → 要搜的若干写法（{label, text}）；值有问题抛错。 */
export function secretForms(name, value) {
  if (value == null || value === '') throw new Error(`环境变量 ${name} 没有值（给了名字就要有值，不然等于没扫）`);
  const parts = value.split(',').map((p) => p.trim()).filter(Boolean).map((p) => p.replace(/^v\d+:/, ''));
  const out = [];
  for (const [i, p] of parts.entries()) {
    if (p.length < MIN_SECRET) throw new Error(`环境变量 ${name} 第 ${i + 1} 把只有 ${p.length} 个字符，短于 ${MIN_SECRET}，没法可靠地搜`);
    const label = parts.length > 1 ? `${name} 第 ${i + 1} 把` : name;
    const forms = new Set([p, p.replace(/=+$/, ''), encodeURIComponent(p), encodeURIComponent(p.replace(/=+$/, ''))]);
    for (const f of forms) out.push({ label, text: f });
  }
  return out;
}

/** 扫一段日志文本：返回 [{line, what}]。 */
export function scanText(text, secrets, docs) {
  const hits = [];
  const lines = text.split('\n');
  for (const [i, line] of lines.entries()) {
    const seen = new Set();
    for (const s of secrets) if (!seen.has(s.label) && line.includes(s.text)) { seen.add(s.label); hits.push({ line: i + 1, what: `密钥 ${s.label}` }); }
    for (const d of docs) {
      d.re.lastIndex = 0;
      if (d.re.test(line)) hits.push({ line: i + 1, what: `证件号 ${d.name}` });
    }
  }
  return hits;
}

export function parseArgs(argv) {
  const envNames = [], docs = [], files = [];
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--env') envNames.push(...String(argv[++i] ?? '').split(',').map((s) => s.trim()).filter(Boolean));
    else if (a === '--doc' || a === '--doc-case') {
      const v = String(argv[++i] ?? ''), k = v.indexOf('=');
      if (k <= 0 || k === v.length - 1) throw new Error(`${a} 要写成 名称=正则：${v}`);
      docs.push({ name: v.slice(0, k), re: new RegExp(v.slice(k + 1), a === '--doc' ? 'i' : '') });
    } else if (a.startsWith('--')) throw new Error(`不认识的参数 ${a}`);
    else files.push(a);
  }
  if (!envNames.length && !docs.length) throw new Error('--env、--doc 至少给一个');
  if (!files.length) throw new Error('没给日志文件');
  return { envNames, docs, files };
}

/** 整个检查：返回要打印的问题行（空 = 通过）。env 默认 process.env。 */
export function run(argv, env = process.env) {
  const { envNames, docs, files } = parseArgs(argv);
  const secrets = envNames.flatMap((n) => secretForms(n, env[n]));
  const problems = [];
  for (const f of files) {
    if (!existsSync(f)) { problems.push(`${f}：日志文件不存在`); continue; }
    if (statSync(f).size === 0) { problems.push(`${f}：日志文件是空的`); continue; }
    for (const h of scanText(readFileSync(f, 'utf8'), secrets, docs)) problems.push(`${f}:${h.line} 出现了${h.what}`);
  }
  return problems;
}

// 入口判断用 fileURLToPath（#175 审查：原来拿 import.meta.url 和 file:// 拼路径比，路径带空格时 URL 里是 %20、对不上，脚本什么都不做、退出码 0）
if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  try {
    const problems = run(process.argv.slice(2));
    if (problems.length) {
      for (const p of problems) console.log(`✗ ${p}`);
      console.log(`日志里有 ${problems.length} 处密钥或证件号（只列位置，不打印值）`);
      process.exitCode = 1;
    } else console.log('日志里没有搜到这次运行的密钥和证件号');
  } catch (e) {
    console.log(`✗ ${e.message}`);
    process.exitCode = 1;
  }
}
