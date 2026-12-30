// scripts/check-sys-text.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { samplesOf, javaSamples, problems, translate, checkRepo } from './check-sys-text.mjs';

const RULES = [
  { zh: '^调账审批通过$', en: 'Adjustment approved' },
  { zh: '^调账驳回：(.*)$', en: 'Adjustment rejected: $1' },
];

test('取说明：字面量、拼接写 X、三元两种（比 + 优先级低）、括号里的三元', () => {
  assert.deepEqual(samplesOf('"调账驳回：" + reason'), ['调账驳回：X']);
  assert.deepEqual(samplesOf('manual == null ? "第一段明确拒绝" : "第一段财务标失败"'), ['第一段明确拒绝', '第一段财务标失败']);
  assert.deepEqual(samplesOf('"TopUP 付款完成" + (reason == null ? "" : "：" + reason)'), ['TopUP 付款完成', 'TopUP 付款完成：X']);
  assert.deepEqual(javaSamples(['funds.transition(id, S, a, "调账审批通过");\n x.reason(why);']), ['调账审批通过']);
});

test('仓库现状通过（crm-app 的资金单说明都有规则、规则都用得上）', () => {
  assert.deepEqual(checkRepo(), []);
});

test('翻译：员工写的原因原样保留；没规则回 null', () => {
  assert.equal(translate(RULES, '调账驳回：金额不对'), 'Adjustment rejected: 金额不对');
  assert.equal(translate(RULES, '别的'), null);
});

test('绕过：后端新加一句没规则的说明、规则英文写中文、规则不整句、extraSamples 源码里没有、用不上的规则，都报', () => {
  const src = ['funds.transition(id, S, a, "调账审批通过"); funds.transition(id, S, a, "新的系统说明");'];
  assert.equal(problems({ rules: RULES }, src).filter((p) => p.includes('新的系统说明')).length, 1);
  assert.ok(problems({ rules: [...RULES, { zh: '^新的系统说明$', en: '新的' }] }, src).some((p) => p.includes('英文里有中文')));
  assert.ok(problems({ rules: [{ zh: '调账审批通过', en: 'x' }] }, ['funds.transition(id, S, a, "调账审批通过");']).some((p) => p.includes('整句')));
  assert.ok(problems({ rules: RULES, extraSamples: ['不存在的句子'] }, src).some((p) => p.includes('找不到')));
  assert.ok(problems({ rules: [...RULES, { zh: '^新的系统说明$', en: 'New' }] }, ['funds.transition(id, S, a, "新的系统说明");']).some((p) => p.includes('一条说明都没匹配上')));
});

test('审批摘要规则：英文写中文、中文片段源码里没有，都报', () => {
  const src = ['x.create("KYC", id, "KYC 认证 v" + v + "（" + no + "）", p);'];
  assert.deepEqual(problems({ rules: [], summaryRules: [{ zh: '^KYC 认证 v(\\d+)（(.*)）$', en: 'KYC v$1 ($2)' }] }, src), []);
  assert.ok(problems({ rules: [], summaryRules: [{ zh: '^KYC 认证 v(\\d+)$', en: '认证' }] }, src).some((p) => p.includes('英文里有中文')));
  assert.ok(problems({ rules: [], summaryRules: [{ zh: '^不存在的摘要 (.*)$', en: 'x' }] }, src).some((p) => p.includes('找不到')));
});
