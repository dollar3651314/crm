// scripts/check-ui-codes.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { codesIn, problems, checkRepo } from './check-ui-codes.mjs';

test('仓库现状通过', () => {
  assert.deepEqual(checkRepo(), []);
});

test('测试经理回归的原样（🟡15）：IB 页"O2"、设置页"N13"、日报"FL-Q21 Amos 12-08"都报', () => {
  assert.deepEqual(codesIn('换上级在详情里发起，O2 在审批中心批准那一刻生效。'), ['O2']);
  assert.deepEqual(codesIn('安全提醒（N13）：单笔大额门槛'), ['N13']);
  assert.deepEqual(codesIn('日报不显示（FL-Q21 Amos 12-08）。'), ['FL-Q21', 'Amos']);
});

test('不算编号：权限点（ZJ-01、XT-05）、行业名词（MT5、TRC20）、客户号例子（C8M3 QZ7K D2X6、C000001）、{{变量}}、日期', () => {
  assert.deepEqual(codesIn('没有查看对账差异的权限（ZJ-09）；应急开关权限（XT-05）'), []);
  assert.deepEqual(codesIn('MT5 账号；TRC20（波场）；2FA'), []);
  assert.deepEqual(codesIn('例：C8M3 QZ7K D2XH 或 IB1A2B3C4D；例如 C000001'), []);
  assert.deepEqual(codesIn('已提交 {{no}}，{{N13}} 2026-12-08 12-08'), []);
});

test('改前的原文（staging 69762108 的 4 条）整份文件形状也报，key 写在报告里', () => {
  const zh = { ibtree: { sub: '所有 IB 的层级……换上级在详情里发起，O2 在审批中心批准那一刻生效。' }, param: { large: '安全提醒（N13）：单笔大额门槛' },
    report: { note: '入金按客户实付金额；手续费线下算账，日报不显示（FL-Q21 Amos 12-08）。' }, cust: { ibNoPh: '例：C8M3 QZ7K D2XH 或 IB1A2B3C4D' } };
  const p = problems({ 'web/admin/src/i18n/zh-CN.json': JSON.stringify(zh) });
  assert.equal(p.length, 3);
  assert.ok(p.some((x) => x.includes('ibtree.sub') && x.includes('O2')));
  assert.ok(p.some((x) => x.includes('param.large') && x.includes('N13')));
  assert.ok(p.some((x) => x.includes('report.note') && x.includes('FL-Q21、Amos')));
});

test('绕过：编号放在英文文案、带连字符和小写后缀、放在数组里、放在资金单说明的英文规则里，都报', () => {
  assert.equal(problems({ 'a.json': JSON.stringify({ x: { y: 'Approved by O2 (see B6-11a)' } }) }).length, 1);
  assert.equal(problems({ 'a.json': JSON.stringify({ list: ['ok', 'per AC-05-80 and R-11-12', 'S-Q32'] }) }).length, 2);
  assert.equal(problems({ 'a.json': JSON.stringify({ k: 'TG-1 前人工核对' }) }).length, 1);
  assert.equal(problems({ 'a.json': '{}' }, JSON.stringify({ rules: [{ zh: 'x', en: 'Refunded before TG-1' }] })).length, 1);
  assert.equal(problems({ 'a.json': JSON.stringify({ k: '交 Amos 确认' }) }).length, 1);
});
