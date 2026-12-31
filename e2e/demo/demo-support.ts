import { expect, type Page } from '../support/fixtures';
import { totp } from '../support/backend';
import { execFileSync, spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

// e2e/demo 两份用例共用（crm-demo-env#4 从 demo-seed.spec.ts 挪出来）：CI 的 scripts/demo-seed-ci.sh 另存的演示账号、像服务器上一样执行装好的 crm 命令、门户 / 后台登录。

export type Creds = {
  adminEmail: string;
  adminPassword: string;
  adminTotpKey: string;
  customerPassword: string;
  customers: { email: string; name: string; customerNo: string; state: string }[];
  crmHome: string;
};
export const CREDS: Creds = JSON.parse(readFileSync(process.env.CRM_DEMO_CREDS ?? '', 'utf8'));
const CRM = join(dirname(fileURLToPath(import.meta.url)), '..', '..', 'deploy', 'crm');
export const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;

export function base32(s: string): Buffer {
  const a = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
  const out: number[] = [];
  let buf = 0;
  let bits = 0;
  for (const ch of s.toUpperCase().replace(/=+$/, '')) {
    const v = a.indexOf(ch);
    if (v < 0) throw new Error('2FA 密钥不是 Base32');
    buf = (buf << 5) | v;
    bits += 5;
    if (bits >= 8) {
      out.push((buf >> (bits - 8)) & 0xff);
      bits -= 8;
    }
  }
  return Buffer.from(out);
}

export function customer(key: string) {
  const c = CREDS.customers.find((x) => x.email === `${key}@demo.example.test`);
  if (!c) throw new Error(`演示客户里没有 ${key}`);
  return c;
}

/** 和服务器上一样执行装好的 crm 命令（要 root：CI 的虚拟机免密 sudo） */
// 同步调用都设上限（crm-a-batch#1#3）：execFileSync / spawnSync 会挡住整个测试进程，Playwright 自己的用例超时这时不起作用——
// #289 同步 staging 后 CI 的 demo-persist 卡在这类调用里 21 分钟、没有任何输出，直到作业被取消。超过上限就当场失败（或 status 为 null），看得出卡在哪一条命令
const CRM_CALL_MS = 180_000;
export function crm(...args: string[]): string {
  return execFileSync('sudo', ['-n', 'bash', '-c', 'source "$1"; CRM_HOME="$2"; shift 2; main "$@"', '_', CRM, CREDS.crmHome, ...args], { encoding: 'utf8', timeout: CRM_CALL_MS });
}

export async function portalLogin(page: Page, email: string) {
  await page.goto('/login');
  await page.getByLabel('邮箱', { exact: true }).fill(email);
  await page.getByLabel('密码', { exact: true }).fill(CREDS.customerPassword);
  await page.getByRole('button', { name: '登录', exact: true }).click();
  await expect(page).toHaveURL(/\/$/);
}

/** 执行 crm 命令、不管退出码（拒绝类用例要核对退出码和提示） */
export function crmStatus(...args: string[]): { status: number | null; stdout: string } {
  const r = spawnSync('sudo', ['-n', 'bash', '-c', 'source "$1"; CRM_HOME="$2"; shift 2; main "$@"', '_', CRM, CREDS.crmHome, ...args], { encoding: 'utf8', timeout: CRM_CALL_MS });
  return { status: r.status, stdout: r.stdout };
}

/**
 * 同 crmStatus，但执行人核对按 CI 放行（和 scripts/demo-seed-ci.sh 同一个写法：CI 的虚拟机没有登录会话，`identify` 取不到登录身份、
 * SUDO_USER=runner 对不上会被拒；真核对见 deploy/crm.test.mjs）。只给要 --operator 的命令（demo-seed）用
 */
export function crmStatusCi(...args: string[]): { status: number | null; stdout: string } {
  const r = spawnSync('sudo', ['-n', 'bash', '-c',
    'source "$1"; CRM_HOME="$2"; check_operator() { identify; say "（CI：执行人核对放行，登录身份 $id_path；真核对见 deploy/crm.test.mjs）"; }; shift 2; main "$@"',
    '_', CRM, CREDS.crmHome, ...args], { encoding: 'utf8', timeout: 900_000 });
  return { status: r.status, stdout: r.stdout };
}

/** 用打印出来的演示管理员登录后台（密码 + 2FA）。同一个 30 秒里用过的码 crm 拒绝重放：先等到下一个 30 秒再取 */
export async function adminLogin(page: Page) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱', { exact: true }).fill(CREDS.adminEmail);
  await page.getByLabel('密码', { exact: true }).fill(CREDS.adminPassword);
  await page.getByRole('button', { name: '下一步', exact: true }).click();
  await expect(page.getByLabel('6 位码', { exact: true })).toBeVisible();
  const used = Math.floor(Date.now() / 30_000);
  await expect.poll(() => Math.floor(Date.now() / 30_000), { timeout: 35_000 }).toBeGreaterThan(used);
  await page.getByLabel('6 位码', { exact: true }).fill(totp(base32(CREDS.adminTotpKey)));
  await page.getByRole('button', { name: '登录', exact: true }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}
