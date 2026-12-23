#!/usr/bin/env node
// 机器检查：数据库账号（研发案例《新账号没核不该能做什么》第 2 次，C165 ③；crm #166 复审 🔴1 备份账号 ALL 能删审计、🟡A 迁移账号加 SESSION_VARIABLES_ADMIN 能关 binlog 且密码在 crm-app 里）。
// 读 deploy/compose*.yml（yaml 解析器）里 configs.crm-mysql-accounts 的建账号脚本，和登记表 deploy/db-accounts.json 逐项核对：
//   ① 建的每个账号都登记了，登记的每个账号至少在一个 compose 里建了；建账号用的密码变量和登记的一致；
//   ② 每个账号的 GRANT 和登记的逐字一致（只把 \`$${MYSQL_DATABASE}\` 写成 `crm`、空白压成一个、关键字不分大小写）：多一条、少一条、改一项都报；
//   ③ 全局权限（ON *.*）的每一项都在登记表"全局权限"里写了用途（至少 10 个字）；登记了却没授的也报（防止名单越攒越大）；
//   ④ 密码给谁：每个 compose 的每个服务，定义里（环境变量、命令、健康检查……整段）出现了某个账号的密码变量名，这个服务就要在登记的"密码给谁"里；
//      登记了却哪个 compose 都没给的也报；
//   ⑤ 每个账号至少一条"拒绝用例"，登记的文件存在、文件里有登记的那段原文。
// 拦不了（靠审查）：拒绝用例挑的是不是这个账号最不该能做的事、那段原文所在的用例是不是真的断言了被拒；
//   compose 以外给容器传密码（deploy/crm 里 docker exec -e、脚本里 export 后起进程）；运行时 RuntimeGrants 给运行账号的按表授权（Java 里，有自己的启动核对）。
// 用法：node scripts/check-db-accounts.mjs（在仓库根目录）；有问题退出码 1。
import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import YAML from 'yaml';

/**
 * 建账号脚本（compose 里 configs.crm-mysql-accounts.content）→
 * { users: {名字: 密码变量}, hosts: {名字: 主机}, grants: {名字: [规范化的 GRANT（保留主机）]}, unknown: [认不出的语句], dup: [建了两次的名字] }
 * SQL 只认 heredoc（<<SQL … SQL）里的，每条只能是 CREATE USER '名字'@'主机' IDENTIFIED BY '$${变量}' 或 GRANT … ON … TO '名字'@'主机' [WITH GRANT OPTION]；
 * 别的一律进 unknown（ALTER USER、CREATE ROLE、SET DEFAULT ROLE、碰 mysql. 系统表……：#179 审查 🟡4）。heredoc 外出现 SQL 关键字的行也进 unknown。
 * 主机原样保留（#179 审查 🟡3：'crm_migrate'@'10.%' 和 '%' 是两个账号）。
 */
const Q = "['`\"]?";
const CREATE_RE = new RegExp(`^CREATE USER (?:IF NOT EXISTS )?(${Q})([\\w$]+)\\1@(${Q})([^'\`"\\s]+)\\3 IDENTIFIED BY '\\$\\$\\{(\\w+)\\}'$`, 'i');
const GRANT_RE = new RegExp(`^GRANT (.+?) ON (\\S+) TO (${Q})([\\w$]+)\\3@(${Q})([^'\`"\\s]+)\\5( WITH GRANT OPTION)?$`, 'i');
/** 系统库：mysql.xxx、`mysql`.xxx */
const SYS_RE = /(^|[^\w$`])`?mysql`?\s*\./i;
/** heredoc 外不该出现的 SQL（含 mysql -e "…" 这类） */
const OUTSIDE_RE = /\b(?:CREATE|ALTER|DROP|RENAME)\s+(?:USER|ROLE)\b|\bSET\s+(?:DEFAULT\s+)?ROLE\b|\bGRANT\b|\bREVOKE\b|\b(?:INSERT\s+INTO|UPDATE\s+\S+\s+SET|DELETE\s+FROM|REPLACE\s+INTO)\b|(^|[^\w$`])`?mysql`?\s*\./i;
const HEREDOC_RE = /<<-?[ \t]*(['"]?)(\w+)\1[^\n]*\n([\s\S]*?)\n[ \t]*\2[ \t]*(?=\n|$)/g;

export function parseAccounts(content) {
  const users = {};
  const hosts = {};
  const grants = {};
  const unknown = [];
  const dup = [];
  const bodies = [];
  const outside = String(content).replace(HEREDOC_RE, (_, q, tag, body) => {
    bodies.push(body);
    return '\n';
  });
  for (const line of outside.split('\n')) if (OUTSIDE_RE.test(line)) unknown.push(`（heredoc 外）${line.trim()}`);
  const stmts = bodies.join(';\n').replace(/\\`/g, '`').split(';').map((x) => x.replace(/\s+/g, ' ').trim()).filter(Boolean);
  for (const st of stmts) {
    if (SYS_RE.test(st)) {
      unknown.push(st);
      continue;
    }
    let m = CREATE_RE.exec(st);
    if (m) {
      if (m[2] in users) dup.push(m[2]);
      users[m[2]] = m[5];
      hosts[m[2]] = m[4];
      continue;
    }
    m = GRANT_RE.exec(st);
    if (m) {
      const target = m[2].replace(/`\$\$\{MYSQL_DATABASE\}`/g, '`crm`');
      const privs = m[1].split(',').map((x) => x.trim().toUpperCase().replace(/\s+/g, ' ')).join(', ');
      (grants[m[4]] ??= []).push(`GRANT ${privs} ON ${target} TO '${m[4]}'@'${m[6]}'${m[7] ? ' WITH GRANT OPTION' : ''}`);
      continue;
    }
    unknown.push(st);
  }
  return { users, hosts, grants, unknown, dup };
}

const norm = (g) => g.replace(/\s+/g, ' ').trim().replace(/^GRANT (.+?) ON/i, (_, p) => `GRANT ${p.split(',').map((x) => x.trim().toUpperCase()).join(', ')} ON`);
const globalPrivs = (g) => {
  const m = /^GRANT (.+?) ON \*\.\* /.exec(g);
  return m ? m[1].split(', ') : [];
};

/**
 * composes：[{ file, doc }]（doc = YAML 解析结果）；registry = db-accounts.json；exists / read：查拒绝用例文件（用例里换成假的）
 * 返回问题列表
 */
export function check(composes, registry, { exists = existsSync, read = (f) => readFileSync(f, 'utf8') } = {}) {
  const problems = [];
  const acc = registry.accounts ?? {};
  const created = new Set();
  const given = Object.fromEntries(Object.keys(acc).map((u) => [u, new Set()]));
  for (const { file, doc } of composes) {
    const content = doc?.configs?.['crm-mysql-accounts']?.content;
    const services = doc?.services ?? {};
    if (content !== undefined) {
      const { users, hosts, grants, unknown, dup } = parseAccounts(content);
      for (const st of unknown) {
        problems.push(`${file}：认不出的语句（建账号脚本只认 heredoc 里的 CREATE USER '名字'@'主机' IDENTIFIED BY '$\${变量}' 和 GRANT … TO '名字'@'主机'；ALTER USER、角色、系统表 mysql.* 一律不认）：${st}`);
      }
      for (const u of dup) problems.push(`${file}：账号 ${u} 建了两次（不同主机就是两个账号，各要登记）`);
      for (const [u, v] of Object.entries(users)) {
        created.add(u);
        if (!acc[u]) {
          problems.push(`${file}：账号 ${u} 没在 deploy/db-accounts.json 登记（用途、主机、密码给谁、授权、全局权限用途、拒绝用例）`);
          continue;
        }
        if (acc[u]['密码变量'] !== v) problems.push(`${file}：账号 ${u} 的密码变量是 ${v}，登记的是 ${acc[u]['密码变量']}`);
        if (acc[u]['主机'] !== hosts[u]) problems.push(`${file}：账号 ${u} 建在主机 '${hosts[u]}'，登记的是 '${acc[u]['主机']}'（'%' 和 '10.%' 是两个账号）`);
        const got = (grants[u] ?? []).map(norm);
        const want = (acc[u]['授权'] ?? []).map(norm);
        if (JSON.stringify([...got].sort()) !== JSON.stringify([...want].sort())) {
          problems.push(`${file}：账号 ${u} 的授权和登记的不一样——compose：${got.join('；') || '（无）'}；登记：${want.join('；') || '（无）'}`);
        }
      }
      for (const [u, gs] of Object.entries(grants)) {
        if (!(u in users)) problems.push(`${file}：给没在这里建的账号 ${u} 授权：${gs.join('；')}`);
      }
    }
    for (const [svc, def] of Object.entries(services)) {
      // env_file：.env 整个交给这个服务，看不出拿到了哪些密码，等于拿到全部账号（#179 审查 🟡1）
      if (def && Object.hasOwn(def, 'env_file')) problems.push(`${file}：服务 ${svc} 用了 env_file，看不出它拿到了哪些密码（.env 里全部账号的密码都给了它）；改成 environment 逐个写`);
      const text = JSON.stringify(def ?? {});
      for (const [u, a] of Object.entries(acc)) {
        const v = a['密码变量'];
        if (!v || !new RegExp(`(^|[^A-Za-z0-9_])${v}([^A-Za-z0-9_]|$)`).test(text)) continue;
        given[u].add(svc);
        if (!(a['密码给谁'] ?? []).includes(svc)) problems.push(`${file}：服务 ${svc} 的定义里有账号 ${u} 的密码变量 ${v}，登记的"密码给谁"没有它（拿到密码 = 拥有这个账号的全部权限）`);
      }
    }
  }
  for (const [u, a] of Object.entries(acc)) {
    if (!created.has(u)) problems.push(`登记表里的账号 ${u} 哪个 compose 都没建：删掉这一项`);
    for (const svc of a['密码给谁'] ?? []) if (!given[u].has(svc)) problems.push(`账号 ${u} 登记的"密码给谁"有 ${svc}，可哪个 compose 都没给它：删掉`);
    const glob = new Set((a['授权'] ?? []).map(norm).flatMap(globalPrivs));
    for (const p of glob) {
      const why = a['全局权限']?.[p];
      if (typeof why !== 'string' || [...why.trim()].length < 10) problems.push(`账号 ${u} 的全局权限 ${p} 没写用途（登记表"全局权限"里写用途和不加会怎样，至少 10 个字）`);
    }
    for (const p of Object.keys(a['全局权限'] ?? {})) if (!glob.has(p)) problems.push(`账号 ${u} 的"全局权限"登记了 ${p}，授权里却没有：删掉`);
    const deny = a['拒绝用例'] ?? [];
    if (!deny.length) problems.push(`账号 ${u} 没有登记拒绝用例（至少一条实跑"这个账号不能做什么"的用例）`);
    for (const d of deny) {
      if (!d?.['文件'] || !d?.['含'] || [...String(d['含']).trim()].length < 6) problems.push(`账号 ${u} 的拒绝用例要写文件和文件里的一段原文（至少 6 个字）`);
      else if (!exists(d['文件'])) problems.push(`账号 ${u} 的拒绝用例文件不存在：${d['文件']}`);
      else if (!read(d['文件']).includes(d['含'])) problems.push(`账号 ${u} 的拒绝用例：${d['文件']} 里没有"${d['含']}"`);
    }
  }
  return problems;
}

function main() {
  const root = join(fileURLToPath(new URL('.', import.meta.url)), '..');
  const composes = readdirSync(join(root, 'deploy'))
    .filter((f) => /^compose.*\.ya?ml$/.test(f))
    .sort()
    .map((f) => ({ file: `deploy/${f}`, doc: YAML.parse(readFileSync(join(root, 'deploy', f), 'utf8'), { merge: true }) }));
  const registry = JSON.parse(readFileSync(join(root, 'deploy/db-accounts.json'), 'utf8'));
  const p = check(composes, registry, { exists: (f) => existsSync(join(root, f)), read: (f) => readFileSync(join(root, f), 'utf8') });
  if (p.length) {
    console.error(`数据库账号检查没有通过（${p.length} 处）：\n- ${p.join('\n- ')}`);
    process.exit(1);
  }
  console.log(`数据库账号检查通过：${composes.length} 个 compose、${Object.keys(registry.accounts).length} 个账号（授权、全局权限用途、密码给谁、拒绝用例）`);
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) main();
