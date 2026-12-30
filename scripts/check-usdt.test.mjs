// scripts/check-usdt.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { hasBareUsd, sourceProblems, jsonProblems, problems, checkRepo } from './check-usdt.mjs';

test('判断单独的 USD：USD、100.00USD、（USD）、USD / 手算；USDT、EURUSD、XAUUSD、USD1 不算', () => {
  for (const s of ['USD', '100.00 USD', '100.00USD', '（USD）', 'USD / 手', 'Total USD {{v}}']) assert.equal(hasBareUsd(s), true, s);
  for (const s of ['USDT', '100.00 USDT', 'EURUSD', 'XAUUSD、GBPUSD', 'USD1', 'USD_X', 'usd', '']) assert.equal(hasBareUsd(s), false, s);
});

test('正例：USDT、交易品种名、注释里的 USD 都不报', () => {
  const src = `// 注释里的 USD 不给人看\n/** USD */\nexport const a = '金额 USDT'; const s = 'EURUSD'; const el = <span title="USDT">{a} XAUUSD</span>;`;
  assert.deepEqual(sourceProblems(src, 'x.tsx'), []);
  assert.deepEqual(jsonProblems('{"a":"金额 USDT","b":{"c":"EURUSD"}}'), []);
});

test('仓库现状通过（前端、i18n 都写 USDT）', () => {
  assert.deepEqual(checkRepo(), []);
});

test('绕过：普通字符串、模板字符串固定段、JSX 文字、JSX 属性、数字紧跟、全角括号，都报', () => {
  const src = [
    "const a = '金额 USD';",
    'const b = `合计 ${n} USD`;',
    'const c = `${n}USD`;',
    'const d = <span>入金 USD</span>;',
    'const e = <Col title="入金（USD）" />;',
    "const f = { amount: 'Deposits (USD)' };",
  ].join('\n');
  assert.deepEqual(sourceProblems(src, 'x.tsx').map((p) => p.line), [1, 2, 3, 4, 5, 6]);
});

test('绕过：i18n 嵌套的值、数组里的值，都报', () => {
  assert.deepEqual(jsonProblems('{"a":{"b":{"c":"佣金 USD"}},"d":["x","Total USD"]}'), ['a.b.c', 'd.1']);
});

test('绕过：ALLOW 理由太短、登记了用不上、文件不在，都报', () => {
  const files = { 'web/a.ts': "const x = 'USD';", 'web/b.ts': "const y = 'USDT';" };
  assert.deepEqual(problems(files, { 'web/a.ts': '短' }), ['web/a.ts：ALLOW 理由至少 10 个字']);
  assert.match(problems(files, { 'web/b.ts': 'MT5 用户组币种原样显示，不是金额单位' })[1], /已经没有单独的 USD/);
  assert.match(problems(files, { 'web/c.ts': 'MT5 用户组币种原样显示，不是金额单位' }).at(-1), /文件不在了/);
  assert.deepEqual(problems(files, {}), ['web/a.ts:1：金额单位写 USDT，不写 USD（USD）']);
});
