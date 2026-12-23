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

/** 建账号脚本（compose 里 configs.crm-mysql-accounts.content）→ { users: {名字: 密码变量}, grants: {名字: [规范化的 GRANT]} } */
export function parseAccounts(content) {
  const users = {};
  const grants = {};
  const stmts = String(content).replace(/\\`/g, '`').split(';').map((s) => s.replace(/\s+/g, ' ').trim());
  for (const s0 of stmts) {
    const s = s0.replace(/^.*?\b(CREATE USER|GRANT)\b/i, '$1');
    let m = /^CREATE USER (?:IF NOT EXISTS )?['`"]?([\w$]+)['`"]?@\S+ IDENTIFIED BY '\$\$\{(\w+)\}'/i.exec(s);
    if (m) {
      users[m[1]] = m[2];
      continue;
    }
    if (/^CREATE USER\b/i.test(s)) {
      users[`?${s}`] = null;
      continue;
    }
    m = /^GRANT (.+?) ON (\S+) TO ['`"]?([\w$]+)['`"]?@\S+?( WITH GRANT OPTION)?$/i.exec(s);
    if (m) {
      const target = m[2].replace(/`\$\$\{MYSQL_DATABASE\}`/g, '`crm`');
      const privs = m[1].split(',').map((p) => p.trim().toUpperCase().replace(/\s+/g, ' ')).join(', ');
      (grants[m[3]] ??= []).push(`GRANT ${privs} ON ${target} TO '${m[3]}'@'%'${m[4] ? ' WITH GRANT OPTION' : ''}`);
    } else if (/^GRANT\b/i.test(s)) (grants['?'] ??= []).push(s);
  }
  return { users, grants };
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
      const { users, grants } = parseAccounts(content);
      for (const [u, v] of Object.entries(users)) {
        if (v === null) {
          problems.push(`${file}：认不出的建账号语句（只认 CREATE USER '名字'@'%' IDENTIFIED BY '$\${变量}'）：${u.slice(1)}`);
          continue;
        }
        created.add(u);
        if (!acc[u]) {
          problems.push(`${file}：账号 ${u} 没在 deploy/db-accounts.json 登记（用途、密码给谁、授权、全局权限用途、拒绝用例）`);
          continue;
        }
        if (acc[u]['密码变量'] !== v) problems.push(`${file}：账号 ${u} 的密码变量是 ${v}，登记的是 ${acc[u]['密码变量']}`);
        const got = (grants[u] ?? []).map(norm);
        const want = (acc[u]['授权'] ?? []).map(norm);
        if (JSON.stringify([...got].sort()) !== JSON.stringify([...want].sort())) {
          problems.push(`${file}：账号 ${u} 的授权和登记的不一样——compose：${got.join('；') || '（无）'}；登记：${want.join('；') || '（无）'}`);
        }
      }
      for (const [u, gs] of Object.entries(grants)) {
        if (u === '?') for (const g of gs) problems.push(`${file}：认不出的授权语句：${g}`);
        else if (!(u in users)) problems.push(`${file}：给没在这里建的账号 ${u} 授权：${gs.join('；')}`);
      }
    }
    for (const [svc, def] of Object.entries(services)) {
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
