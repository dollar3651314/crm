import { roleLabel, PRESET_EN, PRESET_ZH } from './roleName';

test('crm-regression-fix-b#1 第 17 项：预置角色名英文界面显示英文；改过名的、自建的、中文界面原样', () => {
  expect(roleLabel('sa', '超管', 'en')).toBe('Super admin');
  expect(roleLabel('slm', '销售主管', 'en')).toBe('Sales manager');
  expect(roleLabel('fn', '财务部', 'en')).toBe('财务部');
  expect(roleLabel('', '自建角色', 'en')).toBe('自建角色');
  expect(roleLabel('sa', '超管', 'zh-CN')).toBe('超管');
});

// #266 审查 🟡4：英文角色名只认迁移里插的原名，迁移改了名字（或加了预置角色）这里要跟着改。读全部迁移，把 role 表最后的预置名算出来和 PRESET_ZH 对
const MIGRATIONS = import.meta.glob('../../../../crm-app/src/main/resources/db/migration/*.sql', { query: '?raw', import: 'default', eager: true }) as Record<string, string>;
const version = (f: string) => Number(/\/V(\d+)__/.exec(f)?.[1] ?? -1);

/** 一份迁移里对预置角色名的写入：INSERT INTO role (code, name, …) VALUES ('sa', '超管', …)、UPDATE role SET name = '…' WHERE code = '…' */
export function roleNameWrites(sql: string): [string, string][] {
  const out: [string, string][] = [];
  const s = sql.replace(/--[^\n]*/g, '');
  for (const m of s.matchAll(/INSERT\s+INTO\s+role\s*\(\s*code\s*,\s*name\b[^)]*\)\s*VALUES([\s\S]*?);/gi))
    for (const r of m[1].matchAll(/\(\s*'([^']+)'\s*,\s*'([^']+)'/g)) out.push([r[1], r[2]]);
  for (const m of s.matchAll(/UPDATE\s+role\s+SET\s+([\s\S]*?)\s+WHERE\s+code\s*=\s*'([^']+)'/gi)) {
    const n = /\bname\s*=\s*'([^']+)'/i.exec(m[1]);
    if (n) out.push([m[2], n[1]]);
  }
  return out;
}

test('#266 审查 🟡4：roleName.ts 的预置角色中文名 = 迁移里预置角色最后的名字；每个预置角色都有英文', () => {
  const files = Object.keys(MIGRATIONS).sort((a, b) => version(a) - version(b));
  expect(files.length).toBeGreaterThan(50);
  const last: Record<string, string> = {};
  for (const f of files) for (const [code, name] of roleNameWrites(MIGRATIONS[f])) last[code] = name;
  expect(last).toEqual(PRESET_ZH);
  expect(Object.keys(PRESET_EN).sort()).toEqual(Object.keys(PRESET_ZH).sort());
});

test('绕过：迁移里改预置角色名（UPDATE … SET name）、多加一个预置角色，都能读出来', () => {
  expect(roleNameWrites("UPDATE role SET name = '财务部', updated_at = NOW() WHERE code = 'fn';")).toEqual([['fn', '财务部']]);
  expect(roleNameWrites("INSERT INTO role (code, name, data_scope) VALUES\n  ('au', '审计', 'ALL'), -- 新预置\n  ('x', 'y', 'OWN');")).toEqual([['au', '审计'], ['x', 'y']]);
  expect(roleNameWrites("UPDATE role SET status = 'DISABLED' WHERE code = 'sl';")).toEqual([]);
});
