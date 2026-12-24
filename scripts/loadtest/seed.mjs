#!/usr/bin/env node
// 压测造数（第 8 批 B8-4，AC-35-08"预造 12 个月数据"）：只造假数据、同样的参数 + 种子 + 截止日 + 起始编号 → 逐字节相同的 SQL、规模按参数放大缩小。
//
// 量级（scale = 1，按需求说明书 00 第 5 节、技术方案 03-4 的 3.15）：客户 2 万、IB 2,000、MT5 账号 4 万、每天成交 20 万笔（平仓约一半，
// 每笔平仓按上级链每层一条佣金明细）；资金单每天 2,000、审计每天 5,000、站内信每天 300 是【推断】（00 第 5 节没给，3.15 只写"几千～几万"），
// 参数可改。--scale 0.001 = 各项乘 0.001（至少 1），月数不缩。
//
// 造什么（主流程，列表最重的几张表）：员工（1 个压测管理员 + 销售）、客户、主钱包、IB 树、MT5 账号、成交副本、佣金明细、资金单（入金、出金、
// 钱包 ↔ MT5）、审计、站内信。别的表（对账差异、审批、日结、汇总表……）见《项目索引》第 9 节 B8-4。
// 所有行都带"压测"记号：邮箱 @loadtest.invalid、单号 LT 开头、客户号 CZZ 开头；这些表大多只增不删（触发器），造了就删不掉——清掉 = 重装（B8-7）。
//
// 用法（本机 / CI 用 docker compose -p <项目> -f deploy/compose.yml -f deploy/compose.build.yml 起的整套）：
//   CRM_LOADTEST_PROJECT=crm node scripts/loadtest/seed.mjs [--scale 0.001] [--months 12] [--seed 20261223] [--end-day 2026-12-22] [--sql-only]
//   生产机（未上线时，Q3）：CRM_LOADTEST_PROJECT=<生产项目名> node scripts/loadtest/seed.mjs --pre-launch …——已上线（有上线标记或库里有压测以外的客户 / 资金单）一律拒，见 target
//   --sql-only：不连库、不查编号，按起始编号 1 把 SQL 打到标准输出（看生成了什么、核对可重复）
import { execFileSync, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync, readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { containerRefusal, envRefusal } from './guard.mjs';

export const FULL = { customers: 20000, ibs: 2000, accountsPerCustomer: 2, dealsPerDay: 200000, fundsPerDay: 2000, auditPerDay: 5000, noticesPerDay: 300, sales: 20 };
export const MARK_DOMAIN = 'loadtest.invalid';
const BATCH = 500;
const DAY_MS = 86_400_000;

/**
 * 客户号：和 crm-app 的 CustomerNo 同一格式（C + 10 位 + 校验字符，字母表去掉 I L O U），否则后台按客户号查（IB 详情等）一律 404。
 * 压测客户的 10 位 = "ZZ" + 序号的 8 位 32 进制（真客户是随机的，以 ZZ 开头又撞上的概率可忽略；撞了唯一键会让造数失败、不会覆盖）
 */
export const NO_ALPHABET = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';
export function checkChar(body) {
  const N = NO_ALPHABET.length;
  let factor = 2;
  let sum = 0;
  for (let i = body.length - 1; i >= 0; i--) {
    const addend = factor * NO_ALPHABET.indexOf(body[i]);
    factor = factor === 2 ? 1 : 2;
    sum += Math.floor(addend / N) + (addend % N);
  }
  return NO_ALPHABET[(N - (sum % N)) % N];
}
export function customerNo(i) {
  let x = i;
  let t = '';
  for (let k = 0; k < 8; k++) {
    t = NO_ALPHABET[x % 32] + t;
    x = Math.floor(x / 32);
  }
  const body = `ZZ${t}`;
  return `C${body}${checkChar(body)}`;
}

/** 可重复的伪随机（mulberry32） */
export function rng(seed) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/** 参数 → 各项数量（scale 乘到数量上，至少 1；IB 不超过客户数） */
export function plan(o = {}) {
  const scale = o.scale ?? 1;
  if (!(scale > 0 && scale <= 1)) throw new Error(`--scale 要在 (0, 1] 之间（实际 ${scale}）`);
  const months = o.months ?? 12;
  if (!Number.isInteger(months) || months < 1 || months > 24) throw new Error(`--months 要是 1～24 的整数（实际 ${months}）`);
  const n = (k) => Math.max(1, Math.round((o[k] ?? FULL[k]) * scale));
  const customers = n('customers');
  const endDay = o.endDay ?? new Date(Date.now() - DAY_MS).toISOString().slice(0, 10);
  if (!/^\d{4}-\d{2}-\d{2}$/.test(endDay) || Number.isNaN(Date.parse(`${endDay}T00:00:00Z`))) throw new Error(`--end-day 要是 YYYY-MM-DD（实际 ${endDay}）`);
  const end = Date.parse(`${endDay}T00:00:00Z`);
  const start = new Date(end);
  start.setUTCMonth(start.getUTCMonth() - months);
  const days = Math.round((end - start.getTime()) / DAY_MS) + 1;
  return {
    scale, months, seed: o.seed ?? 20261223, endDay, startMs: start.getTime(), days,
    customers, ibs: Math.min(customers, n('ibs')), accountsPerCustomer: o.accountsPerCustomer ?? FULL.accountsPerCustomer,
    dealsPerDay: n('dealsPerDay'), fundsPerDay: n('fundsPerDay'), auditPerDay: n('auditPerDay'), noticesPerDay: n('noticesPerDay'), sales: n('sales'),
  };
}

const q = (s) => (s === null || s === undefined ? 'NULL' : `'${String(s).replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`);
const ts = (ms) => new Date(ms).toISOString().replace('T', ' ').replace('Z', '');
const day = (ms) => new Date(ms).toISOString().slice(0, 10);
const ymd = (ms) => day(ms).replace(/-/g, '');
const money = (x) => x.toFixed(2);
export const DISABLED_BCRYPT = '$2a$10$loadtest.disabled.password.hash.never.matches.xxxxxxxxx';

/** 一张表按批写多行 INSERT */
class Table {
  constructor(out, name, cols) {
    Object.assign(this, { out, name, cols, rows: [], count: 0 });
  }
  add(vals) {
    this.rows.push(`(${vals.join(',')})`);
    this.count++;
    if (this.rows.length >= BATCH) this.flush();
  }
  flush() {
    if (!this.rows.length) return;
    this.out(`INSERT INTO ${this.name} (${this.cols}) VALUES\n${this.rows.join(',\n')};\n`);
    this.rows = [];
  }
}

/**
 * 生成 SQL（同样的 p + bases → 同样的输出）。是生成器：边生成边交出一段段 SQL（全量约 1.8 亿行，不能先攒在内存里）；
 * bases 是各表的起始编号（库里现有最大值 + 1）。生成器的返回值是各表行数。每天一个事务（全量一个事务撑不住）。
 */
export function* generate(p, bases) {
  const queue = [];
  const out = (s) => queue.push(s);
  const r = rng(p.seed);
  const pick = (n) => Math.floor(r() * n);
  const counts = {};
  const t = (name, cols) => (counts[name] = new Table(out, name, cols));
  out(`-- 压测造数（B8-4）：scale=${p.scale} months=${p.months} seed=${p.seed} end-day=${p.endDay}；只增，删不掉（清掉 = 重装，B8-7）\nSET NAMES utf8mb4;\nSET time_zone = '+00:00';\nSTART TRANSACTION;\n`);
  const endMs = p.startMs + p.days * DAY_MS;
  const span = (lo) => lo + Math.floor(r() * (endMs - lo));

  // 员工：压测管理员（超管，造出来是停用的；run.mjs 压测时才启用、设密码和 2FA，压完停用，见 ADMIN_OFF_SQL）+ 销售
  // 停用的原因（crm-prod-loadtest-flow#1）：生产机上压测在建首位超管之前，在职的压测超管会挡住 crm admin-init（"已经有在职超管"）
  const staff = t('staff', 'id, email, email_lc, name, role_id, status, password_hash, created_at');
  const adminId = bases.staff;
  const role = (code) => `(SELECT id FROM role WHERE code = ${q(code)})`;
  staff.add([adminId, q(`lt-admin@${MARK_DOMAIN}`), q(`lt-admin@${MARK_DOMAIN}`), q('压测管理员'), role('sa'), q('DISABLED'), q(DISABLED_BCRYPT), q(ts(p.startMs))]);
  const salesIds = [];
  for (let i = 0; i < p.sales; i++) {
    const id = adminId + 1 + i;
    salesIds.push(id);
    staff.add([id, q(`lt-sales-${i}@${MARK_DOMAIN}`), q(`lt-sales-${i}@${MARK_DOMAIN}`), q(`压测销售 ${i}`), role('sl'), q('ACTIVE'), q(DISABLED_BCRYPT), q(ts(p.startMs))]);
  }
  staff.flush();

  // 客户（注册时间按序号均匀铺满 12 个月）、主钱包；前 ibs 个是 IB
  const cust = t('customer', 'id, customer_no, email, email_lc, name, password_hash, country_code, status, parent_ib_id, sales_id, ref_source, created_at, updated_at, kyc_verified_at');
  const wallet = t('wallet', 'id, customer_id, kind, balance, frozen, debt, created_at, updated_at');
  const ibNode = t('ib_node', 'id, customer_id, parent_ib_id, level, status, became_ib_at_utc, created_at');
  const created = [];
  const ibOf = []; // 客户序号 → ib_node 序号（不是 IB 为 -1）
  const ibParent = []; // ib 序号 → 上级 ib 序号（-1 = 顶级）
  const ibLevel = [];
  const ibCust = [];
  const custParentIb = []; // 客户序号 → 上级 IB 的 ib 序号（-1 = 没有）
  for (let i = 0; i < p.customers; i++) {
    const at = p.startMs + Math.floor((i / p.customers) * (endMs - p.startMs - DAY_MS));
    created.push(at);
    const isIb = i < p.ibs;
    let parent = -1;
    if (isIb) {
      if (i > 0 && r() < 0.9) {
        parent = pick(i);
        if (ibLevel[parent] >= 5) parent = -1;
      }
      ibOf.push(ibParent.length);
      ibParent.push(parent);
      ibLevel.push(parent < 0 ? 1 : ibLevel[parent] + 1);
      ibCust.push(i);
    } else {
      ibOf.push(-1);
      parent = r() < 0.8 ? pick(p.ibs) : -1;
    }
    custParentIb.push(parent);
    const id = bases.customer + i;
    const email = `lt-c${i}@${MARK_DOMAIN}`;
    cust.add([id, q(customerNo(i)), q(email), q(email), q(`压测客户 ${i}`), q(DISABLED_BCRYPT), q('TH'), q(r() < 0.97 ? 'ACTIVE' : 'DISABLED'),
      parent < 0 ? 'NULL' : bases.customer + ibCust[parent], salesIds[pick(salesIds.length)], q(parent < 0 ? 'ORGANIC' : 'IB_LINK'), q(ts(at)), q(ts(at)), r() < 0.7 ? q(ts(at + DAY_MS / 2)) : 'NULL']);
    wallet.add([bases.wallet + i, id, q('MAIN'), money(r() * 5000), '0.00', '0.00', q(ts(at)), q(ts(at))]);
  }
  cust.flush();
  wallet.flush();
  for (let k = 0; k < ibParent.length; k++) {
    const at = created[ibCust[k]];
    ibNode.add([bases.ib_node + k, bases.customer + ibCust[k], ibParent[k] < 0 ? 'NULL' : bases.ib_node + ibParent[k], ibLevel[k], q('ACTIVE'), q(ts(at)), q(ts(at))]);
  }
  ibNode.flush();

  // MT5 账号（开户 = 注册时）
  const acct = t('mt_account', 'login, customer_id, account_type_code, group_name, leverage, balance, credit, status, opened_at, synced_at');
  const nAcct = p.customers * p.accountsPerCustomer;
  for (let a = 0; a < nAcct; a++) {
    const c = Math.floor(a / p.accountsPerCustomer);
    acct.add([bases.login + a, bases.customer + c, q('STD'), q(`real\\lt\\std${a % 4}`), 100, money(r() * 20000), '0.00', q('ACTIVE'), q(ts(created[c])), q(ts(endMs))]);
  }
  acct.flush();
  out('COMMIT;\n');
  yield* queue.splice(0);

  // 每天：成交（平仓的按上级链出佣金明细）、资金单、审计、站内信。只挑当天已注册客户的账号
  const deal = t('deal_copy', 'deal, login, position_id, symbol, action, entry, volume_raw, volume_closed_raw, time_server, time_utc, server_offset, server_day, symbol_group, seen_after_mt5_utc, raw_json');
  const comm = t('commission_item', 'deal, ib_id, layer, login, group_name, symbol_group, symbol, volume_raw, rate_per_lot, amount, status, server_day, settle_day, time_utc');
  const fund = t('fund_tx', 'tx_no, type, status, customer_id, login, amount, wallet_kind, submitter_kind, submitter_id, to_chain, to_address, server_day, created_at, updated_at');
  const audit = t('audit_log', 'actor_type, actor_id, actor_name, at_utc, category, object_type, object_id, action, ip, high_risk');
  const notice = t('staff_notice', 'recipient_staff_id, type, event_code, params_json, object_type, object_id, source_key, created_at');
  const SYMBOLS = ['EURUSD', 'GBPUSD', 'XAUUSD', 'USDJPY', 'US30', 'BTCUSD'];
  const FUND_TYPES = [['DEPOSIT', 0.4], ['WITHDRAW', 0.2], ['WALLET_TO_MT5', 0.2], ['MT5_TO_WALLET', 0.2]];
  const CATS = ['登录', '客户', '资金', '员工', '设置', '返佣'];
  let dealNo = bases.deal;
  let fundNo = 0;
  let noticeNo = 0;
  for (let d = 0; d < p.days; d++) {
    const d0 = p.startMs + d * DAY_MS;
    let live = 0; // 当天已注册的客户数（created 递增）
    while (live < p.customers && created[live] < d0 + DAY_MS) live++;
    if (live === 0) continue;
    out('START TRANSACTION;\n');
    const sd = day(d0);
    for (let k = 0; k < p.dealsPerDay; k++) {
      const c = pick(live);
      const login = bases.login + c * p.accountsPerCustomer + pick(p.accountsPerCustomer);
      const at = d0 + pick(DAY_MS);
      const vol = (1 + pick(200)) * 100;
      const sym = SYMBOLS[pick(SYMBOLS.length)];
      const close = r() < 0.5;
      const no = dealNo++;
      deal.add([no, login, no - (close ? 1 : 0), q(sym), pick(2), close ? 1 : 0, vol, close ? vol : 0, q(ts(at + 2 * 3_600_000).slice(0, 19)), q(ts(at).slice(0, 19)), 2, q(sd), q('Forex\\Majors'), q(ts(at + 60_000).slice(0, 19)),
        q(JSON.stringify({ Deal: no, Login: login, Symbol: sym, Volume: vol, Price: 1.08, Profit: 0, Comment: 'loadtest' }))]);
      if (close) {
        const chain = [];
        for (let ib = custParentIb[c]; ib >= 0; ib = ibParent[ib]) chain.unshift(ib);
        chain.forEach((ib, layer) => {
          const rate = 2 + layer;
          comm.add([no, bases.ib_node + ib, layer + 1, login, q(`real\\lt\\std${login % 4}`), q('Forex\\Majors'), q(sym), vol, money(rate), money((vol / 10000) * rate), q(d < p.days - 1 ? 'SETTLED' : 'PENDING'), q(sd), q(sd), q(ts(at))]);
        });
      }
      if (queue.length > 16) yield* queue.splice(0);
    }
    for (let k = 0; k < p.fundsPerDay; k++) {
      const c = pick(live);
      let x = r();
      let type = 'DEPOSIT';
      for (const [ty, w] of FUND_TYPES) {
        if (x < w) { type = ty; break; }
        x -= w;
      }
      const at = d0 + pick(DAY_MS);
      const wd = type === 'WITHDRAW';
      fund.add([q(`LT${type.slice(0, 3)}${ymd(at)}${String(fundNo++).padStart(9, '0')}`), q(type), q(d < p.days - 1 || r() < 0.7 ? 'DONE' : wd ? 'PENDING' : 'PROCESSING'), bases.customer + c,
        type === 'DEPOSIT' || wd ? 'NULL' : bases.login + c * p.accountsPerCustomer, money(10 + r() * 2000), q('MAIN'), q('CUSTOMER'), bases.customer + c, wd ? q('TRC20') : 'NULL',
        wd ? q(`TLt${createHash('sha256').update(String(c)).digest('hex').slice(0, 31)}`) : 'NULL', q(day(at)), q(ts(at)), q(ts(at))]);
    }
    for (let k = 0; k < p.auditPerDay; k++) {
      const at = d0 + pick(DAY_MS);
      const s = salesIds[pick(salesIds.length)];
      audit.add([q('STAFF'), s, q(`压测销售 ${s - adminId - 1}`), q(ts(at)), q(CATS[pick(CATS.length)]), q('customer'), q(String(bases.customer + pick(live))), q('查看'), q('10.0.0.1'), r() < 0.02 ? 1 : 0]);
    }
    for (let k = 0; k < p.noticesPerDay; k++) {
      const at = d0 + pick(DAY_MS);
      const n = noticeNo++;
      notice.add([adminId, q('CUSTOMER'), q('E-01'), q(JSON.stringify({ no: `LT-${n}` })), q('customer'), q(String(bases.customer + pick(live))), q(`LT:${n}`), q(ts(at))]);
    }
    for (const tb of [deal, comm, fund, audit, notice]) tb.flush();
    out('COMMIT;\n');
    yield* queue.splice(0);
  }
  return Object.fromEntries(Object.entries(counts).map(([k, v]) => [k, v.count]));
}

/** 整段 SQL 和各表行数（用例、--sql-only 用；小规模才这样用） */
export function generateAll(p, bases) {
  const it = generate(p, bases);
  let sql = '';
  for (;;) {
    const x = it.next();
    if (x.done) return { sql, counts: x.value };
    sql += x.value;
  }
}

/** 各表起始编号：库里现有最大值 + 1（login 至少从 990000000 起，不和模拟器发的号段挨着） */
export const BASES_SQL = `SELECT
  (SELECT COALESCE(MAX(id), 0) + 1 FROM staff), (SELECT COALESCE(MAX(id), 0) + 1 FROM customer), (SELECT COALESCE(MAX(id), 0) + 1 FROM wallet),
  (SELECT COALESCE(MAX(id), 0) + 1 FROM ib_node), (SELECT GREATEST(COALESCE(MAX(login), 0) + 1, 990000000) FROM mt_account),
  (SELECT COALESCE(MAX(deal), 0) + 1 FROM deal_copy), (SELECT COUNT(*) FROM customer WHERE email_lc LIKE '%@${MARK_DOMAIN}');`;
export function parseBases(line) {
  const [staff, customer, wallet, ib_node, login, deal, already] = line.trim().split('\t').map(Number);
  return { bases: { staff, customer, wallet, ib_node, login, deal }, already };
}

export function parseArgs(argv) {
  const o = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const v = () => {
      if (i + 1 >= argv.length) throw new Error(`${a} 后面要跟值`);
      return argv[++i];
    };
    if (a === '--scale') o.scale = Number(v());
    else if (a === '--months') o.months = Number(v());
    else if (a === '--seed') o.seed = Number(v());
    else if (a === '--end-day') o.endDay = v();
    else if (a === '--sql-only') o.sqlOnly = true;
    else if (a === '--pre-launch') o.preLaunch = true;
    else throw new Error(`不认识的参数：${a}`);
  }
  return o;
}

/** docker 的那一半：找 crm-app 和 mysql 容器、按 guard 判能不能造（d 可替换成假的，用例用） */
export function docker(args, input) {
  return execFileSync('docker', args, { encoding: 'utf8', input, stdio: ['pipe', 'pipe', 'pipe'] });
}
export function containerOf(project, service, run = docker) {
  return run(['ps', '-q', '--filter', `label=com.docker.compose.project=${project}`, '--filter', `label=com.docker.compose.service=${service}`]).trim().split('\n')[0] || null;
}
/**
 * 能不能对这套造数 / 压测：返回 { refusal } 或 { app, mysql }（生产机放行时多一个 prod: true）。
 * 生产机（prod-blockers② / Q3）只有"未上线"且显式带 --pre-launch 才放行，已上线一律拒。认生产机（任一条）：
 *   crm-app 带 prod profile；编排文件叫 compose.prod.yml；安装目录（第一个编排文件所在目录，生产机上是 /opt/crm，
 *   crm install --production 把 compose.prod.yml 复制成那里的 compose.yml）的 .env 里有 CRM_DEPLOY=production。
 * 已上线（任一条）：① 安装目录里有上线标记文件 LAUNCHED（清场后 crm install --production --after-clear 最后一步自动写）；
 *   ② 库里有压测以外的客户、资金单、员工，或后台 IP 白名单有压测以外的行（客户 / 员工邮箱不是 @loadtest.invalid、资金单号不是 LT 开头、
 *   白名单备注不是 loadtest 开头）——真实的、测试阶段的都算（偏保守；#195 审查 🟡A：上线后到第一位客户之间的空窗，首位超管、白名单第一行就算上线）；
 *   查不出也按已上线。压测要登录后台，生产机白名单空表拒登：压测前用 crm admin-ip add <k6 所在网段> --note loadtest 加一行，压完删掉。
 * 测试服（crm install 的 compose.yml、staging）、本机构建的整套：和以前一样；--pre-launch 只给生产机用，别处带了也拒。
 */
export function target(env, run = docker, { preLaunch = false, exists = existsSync, readFile = readEnvFile } = {}) {
  const e = envRefusal(env);
  if (e) return { refusal: e };
  const project = env.CRM_LOADTEST_PROJECT;
  const app = containerOf(project, 'crm-app', run);
  const inspect = app ? JSON.parse(run(['inspect', app]))[0] : null;
  const files = inspect?.Config?.Labels?.['com.docker.compose.project.config_files'] ?? '';
  const prod = inspect ? prodReason(inspect, files, readFile) : null;
  if (prod) return prodTarget(project, app, prod, files, run, preLaunch, exists);
  if (preLaunch) return { refusal: `--pre-launch 只用于生产机；项目 ${project} 不是生产机（${files || '没找到 crm-app'}）` };
  const c = containerRefusal(inspect);
  if (c) return { refusal: c };
  if (!/compose\.build\.yml/.test(files)) return { refusal: `项目 ${project} 不是用 deploy/compose.build.yml 在本机构建起的整套（${files}）：测试服、生产机都不造数（造了删不掉）` };
  const mysql = containerOf(project, 'mysql', run);
  if (!mysql) return { refusal: `项目 ${project} 没有 mysql 容器` };
  return { app, mysql };
}

/** 安装目录：第一个编排文件所在目录 */
export function installDir(files) {
  const first = files.split(',').map((f) => f.trim()).filter(Boolean)[0];
  return first ? dirname(first) : null;
}

function readEnvFile(path) {
  try {
    return readFileSync(path, 'utf8');
  } catch {
    return null;
  }
}

/** 是不是生产机：返回认出来的理由（null = 不是） */
export function prodReason(inspect, files, readFile = readEnvFile) {
  const envs = Object.fromEntries((inspect.Config?.Env ?? []).map((x) => [x.slice(0, x.indexOf('=')), x.slice(x.indexOf('=') + 1)]));
  if (String(envs.SPRING_PROFILES_ACTIVE ?? '').split(',').map((x) => x.trim()).includes('prod')) return `crm-app 带了 prod profile（${envs.SPRING_PROFILES_ACTIVE}）`;
  if (/(^|\/)compose\.prod\.yml(,|$)/.test(files)) return `crm-app 是用生产编排起的（${files}）`;
  const dir = installDir(files);
  const dotenv = dir ? readFile(join(dir, '.env')) : null;
  if (dotenv && /^CRM_DEPLOY=production\s*$/m.test(dotenv)) return `安装目录 ${dir} 的 .env 里有 CRM_DEPLOY=production（crm install --production 装的生产机）`;
  return null;
}

/** 上线标记文件名（放在安装目录，和 compose.prod.yml 同一目录） */
export const LAUNCHED_FILE = 'LAUNCHED';
/** 后台 IP 白名单里给压测加的行：备注以它开头（crm admin-ip add … --note loadtest） */
export const LOADTEST_IP_NOTE = 'loadtest';
/** 库里压测以外的客户数、资金单数、员工数、白名单行数（一行四列） */
export const LAUNCHED_SQL = `SELECT (SELECT COUNT(*) FROM customer WHERE email_lc NOT LIKE '%@${MARK_DOMAIN}'), (SELECT COUNT(*) FROM fund_tx WHERE tx_no NOT LIKE 'LT%'),`
  + ` (SELECT COUNT(*) FROM staff WHERE email_lc NOT LIKE '%@${MARK_DOMAIN}'), (SELECT COUNT(*) FROM admin_ip_allow WHERE note NOT LIKE '${LOADTEST_IP_NOTE}%');\n`;

function prodTarget(project, app, why, files, run, preLaunch, exists) {
  if (!preLaunch) return { refusal: `生产机：${why}。生产机只在"未上线"时、显式带 --pre-launch 才造数 / 压测（Q3）` };
  const dir = installDir(files);
  if (!dir) return { refusal: '生产机：找不到安装目录（crm-app 没有编排文件标签），查不了上线标记：按已上线对待' };
  const marker = join(dir, LAUNCHED_FILE);
  if (exists(marker)) return { refusal: `生产机已上线（有上线标记 ${marker}，清场后写的）：一律不造数、不压测` };
  const mysql = containerOf(project, 'mysql', run);
  if (!mysql) return { refusal: `项目 ${project} 没有 mysql 容器` };
  const out = run(['exec', '-i', mysql, ...MYSQL], LAUNCHED_SQL).trim();
  const m = /^(\d+)\s+(\d+)\s+(\d+)\s+(\d+)$/.exec(out);
  if (!m) return { refusal: `查不出库里有没有真实客户（输出：${out.slice(0, 80)}）：按已上线对待，不造数、不压测` };
  const [customers, funds, staff, ips] = m.slice(1, 5).map(Number);
  if (customers > 0 || funds > 0 || staff > 0 || ips > 0) {
    return { refusal: `生产机按已上线对待：库里有 ${customers} 个压测以外的客户、${funds} 笔压测以外的资金单、${staff} 个压测以外的员工、后台 IP 白名单 ${ips} 行压测以外的（真实的、测试阶段的都算）：一律不造数、不压测` };
  }
  return { app, mysql, prod: true };
}
export const SQL_ONLY_BASES = { staff: 1, customer: 1, wallet: 1, ib_node: 1, login: 990000000, deal: 1 };
const MYSQL = ['sh', '-c', 'MYSQL_PWD="$CRM_DB_PASSWORD" exec mysql --default-character-set=utf8mb4 -ucrm crm -N -B'];

async function main() {
  const o = parseArgs(process.argv.slice(2));
  const p = plan(o);
  if (o.sqlOnly) {
    const it = generate(p, SQL_ONLY_BASES);
    for (let x = it.next(); !x.done; x = it.next()) if (!process.stdout.write(x.value)) await new Promise((res) => process.stdout.once('drain', res));
    return 0;
  }
  const tg = target(process.env, docker, { preLaunch: !!o.preLaunch });
  if (tg.refusal) {
    console.error(`不造数：${tg.refusal}`);
    return 2;
  }
  const { bases, already } = parseBases(docker(['exec', '-i', tg.mysql, ...MYSQL], BASES_SQL));
  if (already > 0) {
    console.error(`不造数：库里已有 ${already} 个压测客户（@${MARK_DOMAIN}）；造的数据删不掉，要重来就重建整套`);
    return 2;
  }
  console.log(`造数：scale=${p.scale}、${p.months} 个月（${day(p.startMs)} ～ ${p.endDay}，${p.days} 天）、种子 ${p.seed}；客户 ${p.customers}、IB ${p.ibs}、每天成交 ${p.dealsPerDay}、资金单 ${p.fundsPerDay}、审计 ${p.auditPerDay}、站内信 ${p.noticesPerDay}`);
  const t0 = Date.now();
  const child = spawn('docker', ['exec', '-i', tg.mysql, ...MYSQL], { stdio: ['pipe', 'inherit', 'inherit'] });
  const done = new Promise((res) => child.on('close', res));
  const it = generate(p, bases);
  let x;
  for (x = it.next(); !x.done; x = it.next()) if (!child.stdin.write(x.value)) await new Promise((res) => child.stdin.once('drain', res));
  const counts = x.value;
  child.stdin.end();
  const code = await done;
  if (code !== 0) {
    console.error(`造数失败（mysql 退出码 ${code}）：每天一个事务，失败那天没写进去、之前的天已写入（删不掉）；要重来就重建整套`);
    return 1;
  }
  console.log(`造数完成（${Math.round((Date.now() - t0) / 1000)} 秒）：${Object.entries(counts).map(([k, v]) => `${k} ${v}`).join('、')}`);
  return 0;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
  main().then((c) => process.exit(c), (e) => {
    console.error(e.message);
    process.exit(2);
  });
}
