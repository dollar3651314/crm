import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs';
import { join, resolve } from 'node:path';
import catalog from './config/listCatalog.json';
import params from './config/adminQueryParams.json';

/**
 * AC-35-06（B6-8 口径总核）：23 个列表逐个核"没有导出按钮；有时间字段的默认近 30 天"（35 LB-2、LB-10，流程 20 第 3 节）。
 * 读页面源码判断（单元测试，不起页面）：
 * - 时间：catalog 里标 30d 的页面要有 span 时间筛选、不能把默认改成别的；标 explicit 的（B6-9 前端显式发）还要用 explicitSpanParams、登记在 explicitSpan；标 gap 的（说明书有时间字段、页面还没有时间筛选）断言"确实还没有"，
 *   哪天补上了这条就红，提醒把 catalog 改成 30d（名单只许变短）；标 none 的（L20、L22 没有时间字段）不许有时间筛选。
 * - 导出：后台、门户所有页面源码（不含测试、注释）里没有"导出"字样、download / csv / xlsx；文案里没有以"导出 / Export"开头的、键名不含 export。
 */
const ROOT = resolve(process.cwd(), '../..');
type Entry = { id: string; name: string; files: string[]; time: string | null; timeDefault: '30d' | 'explicit' | 'all' | 'none' | 'gap'; untimed?: { endpoints: string[]; reason: string }; components?: string[] };
/** 文件里某个顶层函数组件的源码（到下一个顶层 function 为止）：同一个页面文件里几个列表分开核（B6-9g：L19 和 L20 同一个 IbTreePage.tsx） */
function component(s: string, name: string): string {
  const i = s.search(new RegExp(`^(export )?function ${name}\\b`, 'm'));
  expect(i, `组件 ${name}`).toBeGreaterThanOrEqual(0);
  const rest = s.slice(i + 1);
  const j = rest.search(/^(export )?function /m);
  return j < 0 ? s.slice(i) : s.slice(i, i + 1 + j);
}
const lists = catalog.lists as Entry[];
const src = (f: string) => readFileSync(join(ROOT, f), 'utf8');
const hasSpan = (s: string) => /kind: 'span'/.test(s) || /<SpanFilter\b/.test(s);
/** 去掉注释：块注释和整行 // 注释（文案里可能写"第一期没有导出"） */
const code = (s: string) => s.replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '');

function walk(dir: string, out: string[] = []): string[] {
  for (const n of readdirSync(dir)) {
    const p = join(dir, n);
    if (statSync(p).isDirectory()) walk(p, out);
    else if (/\.tsx?$/.test(n) && !/\.test\.tsx?$/.test(n) && !n.endsWith('.d.ts')) out.push(p);
  }
  return out;
}

test('AC-35-06 名单是 L1～L23 一个不少，时间字段为空的只有 L20、L22（LB-2）且都是 none，标 none 却有时间字段的写了延后理由，页面文件都存在', () => {
  expect(lists.map((l) => l.id)).toEqual(Array.from({ length: 23 }, (_, i) => `L${i + 1}`));
  expect(lists.filter((l) => l.time === null).map((l) => l.id)).toEqual(['L20', 'L22']);
  for (const l of lists) {
    // 没有时间字段的一定是 none；none 但说明书有时间字段的（L13：下次提醒时间字段还没做，主会话 12-22 定）要写明延后理由
    if (l.time === null) expect(l.timeDefault, l.id).toBe('none');
    else if (l.timeDefault === 'none') expect((l as Entry & { note?: string }).note ?? '', `${l.id} 说明书按"${l.time}"筛却标 none，要写延后理由`).toMatch(/还没有.+字段.*延后/);
    for (const f of l.files) expect(existsSync(join(ROOT, f)), `${l.id} ${f}`).toBe(true);
  }
});

test('AC-35-06 LB-2：DataList 的时间筛选没写 fallback 时默认近 30 天', () => {
  // B6-9 起默认值收成常量 DEFAULT_SPAN（ListFilters.tsx），DataList 没写 fallback 时用它
  expect(src('web/admin/src/components/DataList.tsx')).toMatch(/fallback=\{d\.fallback \?\? DEFAULT_SPAN\}/);
  expect(src('web/admin/src/components/ListFilters.tsx')).toMatch(/export const DEFAULT_SPAN: Span = '30d';/);
});

test.each(lists.filter((l) => l.timeDefault === '30d'))('AC-35-06 LB-2 $id $name：有时间筛选、默认近 30 天', (l) => {
  const s = l.files.map(src).join('\n');
  expect(hasSpan(s)).toBe(true);
  // 写了 fallback 的只能是 '30d'
  for (const m of s.matchAll(/fallback: '([a-z0-9]+)'/g)) expect(m[1]).toBe('30d');
});

test.each(lists.filter((l) => l.timeDefault === 'explicit'))('AC-35-06 LB-2 $id $name：前端显式发（B6-9）——有时间筛选、用 explicitSpanParams 发、登记在 explicitSpan', (l) => {
  const s = l.files.map(src).join('\n');
  expect(hasSpan(s)).toBe(true);
  expect(s).toMatch(/explicitSpanParams\(/);
  for (const m of s.matchAll(/fallback: '([a-z0-9]+)'/g)) expect(m[1]).toBe('30d');
  if (l.files.every((f) => f.startsWith('web/portal/'))) {
    // B6-9g 门户页（L18）：门户不在管理后台的接口参数清单 / M8 里；核用的是门户 pages/listSpan 的 explicitSpanParams，同名测试文件里有"接口 + span=30d"的字面网址
    for (const f of l.files) {
      expect(src(f), f).toMatch(/import \{[^}]*\bexplicitSpanParams\b[^}]*\} from '\.\/listSpan'/);
      expect(src(f.replace(/\.tsx$/, '.test.tsx')), `${f} 的测试首次请求带 span=30d`).toMatch(/\/api\/portal\/[^'"`\s]*\?[^'"`\s]*span=30d/);
    }
    return;
  }
  const keys = Object.keys((params as unknown as { explicitSpan: Record<string, unknown> }).explicitSpan).filter((k) => k === l.id || k.startsWith(`${l.id}-`));
  expect(keys.length, `${l.id} 在 adminQueryParams.json 的 explicitSpan 里`).toBeGreaterThan(0);
});

test.each(lists.filter((l) => l.untimed))('AC-35-06 $id $name：同一编号里不按时间筛的部分（目录类）写了理由，接口参数清单里没有 span / from / to', (l) => {
  const u = l.untimed!;
  expect(u.reason.length, `${l.id} 的理由`).toBeGreaterThan(10);
  expect(u.endpoints.length).toBeGreaterThan(0);
  const eps = (params as unknown as { endpoints: Record<string, string[] | undefined> }).endpoints;
  for (const ep of u.endpoints) {
    const ps = eps[ep];
    expect(Array.isArray(ps), `${ep} 在 adminQueryParams.json 里`).toBe(true);
    for (const k of ['span', 'from', 'to']) expect(ps as string[], `${ep} 不按时间筛`).not.toContain(k);
  }
});

test.each(lists.filter((l) => l.timeDefault === 'all'))('AC-35-06 $id $name：默认"全部"（代码写的 LB-2 例外，口径差异已记录）', (l) => {
  // DataList 的筛选定义写 fallback: 'all'；B6-9f 员工页不是 DataList，直接用 <SpanFilter fallback="all" />
  const s = l.files.map(src).join('\n');
  expect(hasSpan(s)).toBe(true);
  expect(s).toMatch(/fallback: 'all'|<SpanFilter\b[^>]*\bfallback="all"/);
  expect(s, '默认全部不能再写成别的默认').not.toMatch(/fallback: '(?!all')[a-z0-9]+'|fallback="(?!all")[a-z0-9]+"/);
  expect((l as Entry & { note?: string }).note ?? '', `${l.id} 写了例外理由`).toMatch(/LB-2 例外.*Amos 12-22 确认/);
});

test.each(lists.filter((l) => l.timeDefault === 'none'))('AC-35-06 LB-2 $id $name：没有时间字段，不显示时间筛选', (l) => {
  // L20 和 L19 同一个页面文件（B6-9g 起 L19 有时间筛选）：写了 components 的只核这几个组件里没有；L22 和员工不同文件
  for (const f of l.files) {
    if (l.components) for (const c of l.components) expect(hasSpan(component(src(f), c)), `${f} ${c}`).toBe(false);
    else expect(hasSpan(src(f)), f).toBe(false);
  }
});

test.each(lists.filter((l) => l.timeDefault === 'gap'))('AC-35-06 缺口（待统一修复）$id $name：说明书按"$time"筛、页面还没有时间筛选；补上后把 catalog 改成 30d', (l) => {
  for (const f of l.files) expect(hasSpan(src(f)), f).toBe(false);
});

test('AC-35-06 LB-10：后台、门户页面里没有导出按钮（"导出"字样、download、csv、xlsx），文案没有导出', () => {
  const files = [...walk(join(ROOT, 'web/admin/src')), ...walk(join(ROOT, 'web/portal/src'))];
  expect(files.length).toBeGreaterThan(50);
  const hits = files.filter((f) => /导出|\bdownload\b|\.csv\b|xlsx|text\/csv/i.test(code(readFileSync(f, 'utf8'))));
  expect(hits).toEqual([]);
  for (const f of ['web/admin/src/i18n/zh-CN.json', 'web/admin/src/i18n/en.json', 'web/portal/src/i18n/zh-CN.json', 'web/portal/src/i18n/en.json']) {
    const flat: string[] = [];
    const visit = (o: unknown, k: string) => {
      if (typeof o === 'string') flat.push(`${k}=${o}`);
      else if (o && typeof o === 'object') for (const [kk, v] of Object.entries(o)) visit(v, `${k}.${kk}`);
    };
    visit(JSON.parse(src(f)), '');
    expect(flat.filter((x) => /export[^=]*=|=\s*(导出|export)/i.test(x)), f).toEqual([]);
  }
});
