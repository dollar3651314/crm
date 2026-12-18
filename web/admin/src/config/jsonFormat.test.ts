import labelsRaw from './auditLabels.json?raw';
import paramsRaw from './adminQueryParams.json?raw';
import enRaw from '../i18n/en.json?raw';
import zhRaw from '../i18n/zh-CN.json?raw';

/**
 * JSON 文件保持手写格式（《项目索引》问题索引"整个重写 JSON"第 3 次升成机器检查；PR #20 审查 🟢6 改成逐字节比较）：
 * 按原来的键顺序读出来、照规定格式重新写一遍，必须和文件一字不差。以前只用正则查几种写法，冒号前多空格、压成一行、值折到下一行、
 * 整个用 ensure_ascii 重写、看不见的字符原样写进去都查不出来；逐字节比较这些都会红。
 * 只换键的顺序、格式不变的重写（例如 JS 的 JSON.parse 把数字键挪到前面）查不出来，靠看 diff。
 *
 * 规定格式：两格缩进、"键": 值、最后有一个换行；看不见的空白和控制字符（{@link INVISIBLE}）写成小写 \u 转义，别的字符（中文、标点）原样写。
 * auditLabels.json、adminQueryParams.json 另有两条：中英对（有 zh 或 en 键、值都是字符串，不管顺序和键数）写在一行里，字符串数组写在一行里。
 * 另外核对 en.json 里至少 2 处不换行空格写成转义（PR #11 修过的"2FA reset · waiting to re-bind"这类）。
 */

interface Obj {
  obj: true;
  e: [string, V][];
}
type V = string | number | boolean | null | V[] | Obj;

/** 看不见的字符：C1 控制、不换行空格、软连字符、各种宽度的空格和方向控制（不含组合表情用的 U+200D）、行 / 段分隔符、BOM（用码点写，源码里不出现这些字符本身） */
const INVISIBLE: [number, number][] = [[0x80, 0x9f], [0xa0, 0xa0], [0xad, 0xad], [0x2000, 0x200c], [0x200e, 0x200f], [0x2028, 0x202f], [0x205f, 0x206f], [0xfeff, 0xfeff]];
const invisible = (c: number) => INVISIBLE.some(([a, b]) => c >= a && c <= b);

/** 按原来的键顺序解析（JSON.parse 会把"1440""180"这类数字键挪到前面，不能用） */
export function parseOrdered(src: string): V {
  let i = 0;
  const ws = () => {
    while (i < src.length && ' \t\n\r'.includes(src[i])) i++;
  };
  const fail = (m: string): never => {
    throw new Error(`${m} @${i}`);
  };
  const str = (): string => {
    const start = i;
    i++;
    while (src[i] !== '"') {
      if (i >= src.length) fail('字符串没结束');
      i += src[i] === '\\' ? 2 : 1;
    }
    i++;
    return JSON.parse(src.slice(start, i)) as string;
  };
  const val = (): V => {
    ws();
    const c = src[i];
    if (c === '{') {
      i++;
      const o: Obj = { obj: true, e: [] };
      ws();
      if (src[i] === '}') {
        i++;
        return o;
      }
      for (;;) {
        ws();
        if (src[i] !== '"') fail('要键');
        const k = str();
        ws();
        if (src[i++] !== ':') fail('要冒号');
        o.e.push([k, val()]);
        ws();
        if (src[i] === ',') i++;
        else if (src[i] === '}') {
          i++;
          return o;
        } else fail('要逗号或 }');
      }
    }
    if (c === '[') {
      i++;
      const a: V[] = [];
      ws();
      if (src[i] === ']') {
        i++;
        return a;
      }
      for (;;) {
        a.push(val());
        ws();
        if (src[i] === ',') i++;
        else if (src[i] === ']') {
          i++;
          return a;
        } else fail('要逗号或 ]');
      }
    }
    if (c === '"') return str();
    const m = /^(-?\d+(\.\d+)?([eE][+-]?\d+)?|true|false|null)/.exec(src.slice(i));
    if (!m) return fail('不认识的值');
    i += m[0].length;
    return JSON.parse(m[0]) as V;
  };
  const v = val();
  ws();
  if (i !== src.length) fail('后面还有东西');
  return v;
}

const q = (s: string) =>
  Array.from(JSON.stringify(s))
    .map((ch) => {
      const c = ch.codePointAt(0) as number;
      return invisible(c) ? '\\u' + c.toString(16).padStart(4, '0') : ch;
    })
    .join('');

const isObj = (v: V): v is Obj => typeof v === 'object' && v !== null && !Array.isArray(v);

/** 标准格式：两格缩进 */
export function formatPlain(v: V, ind = 0): string {
  const pad = '  '.repeat(ind);
  if (isObj(v)) {
    if (!v.e.length) return '{}';
    return '{\n' + v.e.map(([k, x]) => `${pad}  ${q(k)}: ${formatPlain(x, ind + 1)}`).join(',\n') + `\n${pad}}`;
  }
  if (Array.isArray(v)) {
    if (!v.length) return '[]';
    return '[\n' + v.map((x) => `${pad}  ${formatPlain(x, ind + 1)}`).join(',\n') + `\n${pad}]`;
  }
  return typeof v === 'string' ? q(v) : JSON.stringify(v);
}

/** auditLabels.json：每对中英写一行、字符串数组写一行，别的同标准格式 */
export function formatLabels(v: V, ind = 0): string {
  const pad = '  '.repeat(ind);
  if (Array.isArray(v) && v.every((x) => typeof x === 'string')) return '[' + v.map((x) => q(x as string)).join(', ') + ']';
  if (isObj(v)) {
    if (!v.e.length) return '{}';
    // 中英对：只要有 zh 或 en 键、值都是字符串，就写一行（不管顺序和键数；PR #20 复审 🟡1：旧检查有这条，换写法时丢了）
    if (ind > 0 && v.e.some(([k]) => k === 'zh' || k === 'en') && v.e.every(([, x]) => typeof x === 'string'))
      return '{ ' + v.e.map(([k, x]) => `${q(k)}: ${q(x as string)}`).join(', ') + ' }';
    return '{\n' + v.e.map(([k, x]) => `${pad}  ${q(k)}: ${formatLabels(x, ind + 1)}`).join(',\n') + `\n${pad}}`;
  }
  return formatPlain(v, ind);
}

const canon = (raw: string, f: (v: V) => string) => f(parseOrdered(raw)) + '\n';

/** en.json 里"2FA reset · waiting to re-bind"这类的不换行空格（PR #11 修过）：至少 2 处，而且写成转义（旧检查的内容，PR #20 复审 🟡1 加回） */
export const enNbspKept = (raw: string) => raw.split('\\u00a0').length - 1 >= 2 && !raw.includes(String.fromCharCode(0xa0));

test.each([
  ['config/auditLabels.json', labelsRaw, formatLabels],
  ['config/adminQueryParams.json', paramsRaw, formatLabels],
  ['i18n/en.json', enRaw, formatPlain],
  ['i18n/zh-CN.json', zhRaw, formatPlain],
] as const)('机器检查：%s 照原来的键顺序按规定格式重写一遍，和文件逐字节相同', (_name, raw, f) => {
  expect(canon(raw, f)).toBe(raw);
});

test('机器检查的反例（每条只试一种写法）：冒号前多空格、压成一行、值折到下一行、中英拆成多行、整个转义成 \\u、看不见的字符原样写都红', () => {
  const nbsp = String.fromCharCode(0xa0);
  const nnbsp = String.fromCharCode(0x202f);
  const good = '{\n  "a": {\n    "180": "x\\u00a0y",\n    "1440": "中"\n  }\n}\n';
  expect(canon(good, formatPlain)).toBe(good);
  const bad = [
    good.replace('"a":', '"a" :'),
    JSON.stringify(JSON.parse(good)) + '\n',
    good.replace('"1440": "中"', '"1440":\n      "中"'),
    good.replace('"中"', '"\\u4e2d"'),
    good.replace('\\u00a0', nbsp),
    good.replace('y"', nnbsp + 'y"'),
  ];
  for (const b of bad) expect(canon(b, formatPlain)).not.toBe(b);
  const labels = '{\n  "actions": {\n    "新建": { "zh": "新建", "en": "Create" }\n  },\n  "list": ["a", "b"]\n}\n';
  expect(canon(labels, formatLabels)).toBe(labels);
  const split = labels.replace('{ "zh": "新建", "en": "Create" }', '{\n      "zh": "新建",\n      "en": "Create"\n    }');
  expect(canon(split, formatLabels)).not.toBe(split);
  // 中英对写成多行、en 在前也一样（复审 🟡1）；只有一个键的也要一行
  const enFirst = labels.replace('{ "zh": "新建", "en": "Create" }', '{\n      "en": "Create",\n      "zh": "新建"\n    }');
  expect(canon(enFirst, formatLabels)).not.toBe(enFirst);
  const zhOnly = labels.replace('{ "zh": "新建", "en": "Create" }', '{\n      "zh": "新建"\n    }');
  expect(canon(zhOnly, formatLabels)).not.toBe(zhOnly);
  const arr = labels.replace('["a", "b"]', '[\n    "a",\n    "b"\n  ]');
  expect(canon(arr, formatLabels)).not.toBe(arr);
});

test('en.json 的不换行空格还在、写成转义（旧检查第 2 项，复审 🟡1）；反例：换成普通空格、写成原字符都红', () => {
  expect(enNbspKept(enRaw)).toBe(true);
  expect(enRaw).toContain('"2FA reset\\u00a0· waiting to re-bind"');
  expect(enNbspKept(enRaw.split('\\u00a0').join(' '))).toBe(false);
  expect(enNbspKept(enRaw.split('\\u00a0').join(String.fromCharCode(0xa0)))).toBe(false);
});
