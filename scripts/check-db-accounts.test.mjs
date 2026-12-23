// scripts/check-db-accounts.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync, existsSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import YAML from 'yaml';
import { check, parseAccounts } from './check-db-accounts.mjs';

const ROOT = join(fileURLToPath(new URL('.', import.meta.url)), '..');
const SCRIPT = (extra = '') => `for v in A B; do :; done
docker_process_sql --database=mysql <<SQL
CREATE USER 'crm_migrate'@'%' IDENTIFIED BY '$\${CRM_DB_MIGRATE_PASSWORD}';
GRANT ALL PRIVILEGES ON \\\`$\${MYSQL_DATABASE}\\\`.* TO 'crm_migrate'@'%' WITH GRANT OPTION;
CREATE USER 'crm_bk'@'%' IDENTIFIED BY '$\${CRM_DB_BK_PASSWORD}';
GRANT SELECT ON \\\`$\${MYSQL_DATABASE}\\\`.* TO 'crm_bk'@'%';
GRANT RELOAD ON *.* TO 'crm_bk'@'%';
${extra}SQL
`;
const compose = ({ extra = '', services } = {}) => ({
  file: 'deploy/compose.x.yml',
  doc: {
    services: services ?? {
      mysql: { environment: { CRM_DB_MIGRATE_PASSWORD: '${CRM_DB_MIGRATE_PASSWORD}', CRM_DB_BK_PASSWORD: '${CRM_DB_BK_PASSWORD}' } },
      'crm-app': { environment: { CRM_DB_MIGRATE_PASSWORD: '${CRM_DB_MIGRATE_PASSWORD:?填}' } },
      web: { environment: { X: '1' } },
    },
    configs: { 'crm-mysql-accounts': { content: SCRIPT(extra) } },
  },
});
const reg = () => ({
  accounts: {
    crm_migrate: {
      主机: '%', 密码变量: 'CRM_DB_MIGRATE_PASSWORD', 密码给谁: ['mysql', 'crm-app'],
      授权: ["GRANT ALL PRIVILEGES ON `crm`.* TO 'crm_migrate'@'%' WITH GRANT OPTION"], 全局权限: {},
      拒绝用例: [{ 文件: 'T.java', 含: '迁移账号改删也被拦' }],
    },
    crm_bk: {
      主机: '%', 密码变量: 'CRM_DB_BK_PASSWORD', 密码给谁: ['mysql'],
      授权: ["GRANT SELECT ON `crm`.* TO 'crm_bk'@'%'", "GRANT RELOAD ON *.* TO 'crm_bk'@'%'"], 全局权限: { RELOAD: '切 binlog 要它（FLUSH BINARY LOGS）' },
      拒绝用例: [{ 文件: 'm.sh', 含: 'DELETE 被拒 1142' }],
    },
  },
});
const FILES = { 'T.java': '// 迁移账号改删也被拦', 'm.sh': 'echo DELETE 被拒 1142' };
const io = { exists: (f) => f in FILES, read: (f) => FILES[f] };
const run = (c = compose(), r = reg()) => check([c], r, io);

test('登记一致：通过', () => {
  assert.deepEqual(run(), []);
  const { users, hosts, grants, unknown } = parseAccounts(SCRIPT());
  assert.deepEqual(users, { crm_migrate: 'CRM_DB_MIGRATE_PASSWORD', crm_bk: 'CRM_DB_BK_PASSWORD' });
  assert.deepEqual(hosts, { crm_migrate: '%', crm_bk: '%' });
  assert.deepEqual(unknown, []);
  assert.deepEqual(grants.crm_bk, ["GRANT SELECT ON `crm`.* TO 'crm_bk'@'%'", "GRANT RELOAD ON *.* TO 'crm_bk'@'%'"]);
});

test('绕过：新建账号不登记、多授一条、改一项权限、换密码变量都拦（#166 🔴1：备份账号 ALL）', () => {
  assert.match(run(compose({ extra: "CREATE USER 'crm_x'@'%' IDENTIFIED BY '$${CRM_X_PW}';\n" })).join(), /crm_x 没在 deploy\/db-accounts\.json 登记/);
  assert.match(run(compose({ extra: "GRANT DELETE ON \\`$${MYSQL_DATABASE}\\`.* TO 'crm_bk'@'%';\n" })).join(), /crm_bk 的授权和登记的不一样/);
  const r = reg();
  r.accounts.crm_bk['授权'][0] = "GRANT ALL PRIVILEGES ON `crm`.* TO 'crm_bk'@'%'";
  assert.match(run(compose(), r).join(), /crm_bk 的授权和登记的不一样/);
  const r2 = reg();
  r2.accounts.crm_bk['密码变量'] = 'CRM_DB_OTHER';
  assert.match(run(compose(), r2).join(), /密码变量是 CRM_DB_BK_PASSWORD/);
});

test('绕过：小写关键字、多余空格、不带引号的账号名、拆成两行、给没建的账号授权、认不出的写法都不放过', () => {
  assert.match(run(compose({ extra: "grant   delete\n  on *.* to crm_bk@'%';\n" })).join(), /crm_bk 的授权和登记的不一样/);
  assert.match(run(compose({ extra: "GRANT SELECT ON *.* TO 'ghost'@'%';\n" })).join(), /给没在这里建的账号 ghost 授权/);
  assert.match(run(compose({ extra: "CREATE USER IF NOT EXISTS 'y'@'%' IDENTIFIED WITH caching_sha2_password BY 'x';\n" })).join(), /认不出的语句/);
  assert.match(run(compose({ extra: "GRANT PROXY ON ''@'' TO 'crm_bk'@'%';\n" })).join(), /认不出的授权语句|授权和登记的不一样/);
});

test('绕过：全局权限没写用途、用途太短都拦；登记了没授的也报（#166 🟡A：SESSION_VARIABLES_ADMIN）', () => {
  const r = reg();
  r.accounts.crm_migrate['授权'].push("GRANT SESSION_VARIABLES_ADMIN ON *.* TO 'crm_migrate'@'%'");
  assert.match(run(compose({ extra: "GRANT SESSION_VARIABLES_ADMIN ON *.* TO 'crm_migrate'@'%';\n" }), r).join(), /crm_migrate 的全局权限 SESSION_VARIABLES_ADMIN 没写用途/);
  const r2 = reg();
  r2.accounts.crm_bk['全局权限'].RELOAD = '要';
  assert.match(run(compose(), r2).join(), /RELOAD 没写用途/);
  const r3 = reg();
  r3.accounts.crm_bk['全局权限'].SUPER = '以后可能要用到的权限先登记上';
  assert.match(run(compose(), r3).join(), /登记了 SUPER，授权里却没有/);
});

test('绕过：密码变量换个键名、写进列表式环境变量、写进命令或健康检查，交给没登记的服务都拦（#166 🟡A：迁移账号密码在 crm-app）', () => {
  const base = compose().doc.services;
  for (const def of [
    { environment: { DB_PW: '${CRM_DB_BK_PASSWORD}' } },
    { environment: ['A=1', 'P=${CRM_DB_BK_PASSWORD-x}'] },
    { command: ['sh', '-c', 'mysql -p"$$CRM_DB_BK_PASSWORD"'] },
    { healthcheck: { test: ['CMD-SHELL', 'echo $CRM_DB_BK_PASSWORD'] } },
  ]) {
    assert.match(run(compose({ services: { ...base, 'crm-app': { ...base['crm-app'], ...def } } })).join(), /服务 crm-app 的定义里有账号 crm_bk 的密码变量/, JSON.stringify(def));
  }
  // 名字只是前缀相同的变量不算
  assert.deepEqual(run(compose({ services: { ...base, web: { environment: { CRM_DB_BK_PASSWORD_FILE_HINT: 'x' } } } })), []);
});

test('绕过：登记的"密码给谁"比实际多（以后悄悄加进去不报）也报', () => {
  const r = reg();
  r.accounts.crm_bk['密码给谁'].push('crm-app');
  assert.match(run(compose(), r).join(), /登记的"密码给谁"有 crm-app，可哪个 compose 都没给它/);
});

test('绕过：拒绝用例没登记、文件不存在、原文对不上、原文太短都拦', () => {
  const mk = (d) => {
    const r = reg();
    r.accounts.crm_bk['拒绝用例'] = d;
    return run(compose(), r).join();
  };
  assert.match(mk([]), /crm_bk 没有登记拒绝用例/);
  assert.match(mk([{ 文件: 'nope.sh', 含: 'DELETE 被拒 1142' }]), /拒绝用例文件不存在/);
  assert.match(mk([{ 文件: 'm.sh', 含: 'UPDATE 被拒 1142' }]), /m\.sh 里没有/);
  assert.match(mk([{ 文件: 'm.sh', 含: 'DEL' }]), /至少 6 个字/);
});

test('绕过：登记了却哪个 compose 都没建的账号要删', () => {
  const r = reg();
  r.accounts.old = { ...r.accounts.crm_bk, 密码变量: 'OLD_PW', 密码给谁: [] };
  assert.match(run(compose(), r).join(), /账号 old 哪个 compose 都没建/);
});

test('真仓库：deploy/compose*.yml 和 deploy/db-accounts.json 一致', () => {
  const composes = readdirSync(join(ROOT, 'deploy')).filter((f) => /^compose.*\.ya?ml$/.test(f))
    .map((f) => ({ file: f, doc: YAML.parse(readFileSync(join(ROOT, 'deploy', f), 'utf8'), { merge: true }) }));
  assert.ok(composes.some((c) => c.doc?.configs?.['crm-mysql-accounts']), '至少一个 compose 建账号');
  const r = JSON.parse(readFileSync(join(ROOT, 'deploy/db-accounts.json'), 'utf8'));
  assert.deepEqual(check(composes, r, { exists: (f) => existsSync(join(ROOT, f)), read: (f) => readFileSync(join(ROOT, f), 'utf8') }), []);
});

test('绕过：compose 少授一条、登记表多写一条都报（不是"compose 的是登记的子集就行"，#179 审查 🟡2）', () => {
  // compose 少授：登记了 RELOAD，compose 里删掉这一条
  const less = compose();
  less.doc.configs['crm-mysql-accounts'].content = SCRIPT().replace("GRANT RELOAD ON *.* TO 'crm_bk'@'%';\n", '');
  assert.match(run(less).join(), /crm_bk 的授权和登记的不一样/);
  // 登记表多写：compose 没授 DELETE，登记表多一条
  const r = reg();
  r.accounts.crm_bk['授权'].push("GRANT DELETE ON `crm`.* TO 'crm_bk'@'%'");
  assert.match(run(compose(), r).join(), /crm_bk 的授权和登记的不一样/);
});

test('绕过：主机名保留比对，\'10.%\' 不等于 \'%\'（建账号、授权都看，#179 审查 🟡3）', () => {
  const host = compose();
  host.doc.configs['crm-mysql-accounts'].content = SCRIPT().replace("CREATE USER 'crm_bk'@'%'", "CREATE USER 'crm_bk'@'10.%'");
  assert.match(run(host).join(), /crm_bk 建在主机 '10\.%'，登记的是 '%'/);
  const g = compose();
  g.doc.configs['crm-mysql-accounts'].content = SCRIPT().replace("GRANT SELECT ON \\`$${MYSQL_DATABASE}\\`.* TO 'crm_bk'@'%'", () => "GRANT SELECT ON \\`$${MYSQL_DATABASE}\\`.* TO 'crm_bk'@'10.%'");
  assert.equal(g.doc.configs['crm-mysql-accounts'].content, SCRIPT().replace("'crm_bk'@'%';\nGRANT RELOAD", () => "'crm_bk'@'10.%';\nGRANT RELOAD"), '只改了主机（替换串里的 $$ 用函数，不被当成 $）');
  assert.match(run(g).join(), /crm_bk 的授权和登记的不一样/);
  assert.match(run(compose({ extra: "CREATE USER 'crm_bk'@'localhost' IDENTIFIED BY '$${CRM_DB_BK_PASSWORD}';\n" })).join(), /crm_bk 建了两次/);
});

test('绕过：系统表、ALTER USER、角色、heredoc 外的 SQL 一律报认不出的语句（#179 审查 🟡4）', () => {
  for (const extra of [
    "INSERT INTO mysql.user (Host, User) VALUES ('%', 'x');\n",
    "UPDATE \\`mysql\\`.db SET Delete_priv = 'Y';\n",
    "GRANT SELECT ON mysql.* TO 'crm_bk'@'%';\n",
    "ALTER USER 'crm_bk'@'%' IDENTIFIED BY 'x';\n",
    "CREATE ROLE 'r_all';\n",
    "GRANT 'r_all' TO 'crm_bk'@'%';\n",
    "SET DEFAULT ROLE ALL TO 'crm_bk'@'%';\n",
    "FLUSH PRIVILEGES;\n",
  ]) {
    assert.match(run(compose({ extra })).join(), /认不出的语句/, extra);
  }
  const out = compose();
  out.doc.configs['crm-mysql-accounts'].content = SCRIPT() + `mysql -uroot -e "GRANT ALL ON *.* TO 'crm_bk'@'%'"\n`;
  assert.match(run(out).join(), /认不出的语句（[^）]*）：（heredoc 外）mysql -uroot -e/);
});

test('绕过：服务用 env_file 直接报（.env 里全部密码都给了它，#179 审查 🟡1）', () => {
  const base = compose().doc.services;
  for (const env_file of [['.env'], '.env', [{ path: '.env', required: false }]]) {
    assert.match(run(compose({ services: { ...base, web: { ...base.web, env_file } } })).join(), /服务 web 用了 env_file/, JSON.stringify(env_file));
  }
});
