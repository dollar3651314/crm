// scripts/check-coverage.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { check } from './check-coverage.mjs';

const files = { 'a.test': 'AC-01-01 主路径用例', 'b.test': '别的东西' };
const read = (p) => (p in files ? files[p] : null);
const base = () => ({
  delivered: [],
  readyForAcceptance: [],
  acs: [
    { id: 'AC-01-01', batch: 2, priority: 'P0', tests: [] },
    { id: 'AC-01-02', batch: 2, priority: 'P1', tests: [] },
    { id: 'AC-05-51', batch: null, priority: '—', void: '作废', tests: [] },
  ],
  paths: [
    { id: 'W①-1', type: '主路径', ac: 'AC-01-01' },
    { id: 'W①-2', type: '分支', ac: 'AC-01-02' },
  ],
});

test('AC-39-02 CI 输出 AC 覆盖统计和 P0 未覆盖清单', () => {
  const t = base();
  t.delivered = [2];
  t.acs[0].tests = ['a.test'];
  const { problems, report } = check(t, read);
  assert.deepEqual(problems, []);
  assert.ok(report.includes('已自动化 1 / 2（走查路径）'));
  assert.ok(report.some((r) => r.startsWith('AC 覆盖：1 / 2（另有作废 1 条）；P0 1 / 1')));
  assert.ok(report.some((r) => r.startsWith('第 2 批（已交付）：自动化 1 / 2；P0 未覆盖 0 条')));
});

test('门禁①：批次没交付时只统计不拦，交付后主路径没有用例就失败', () => {
  const t = base();
  assert.deepEqual(check(t, read).problems, []);
  t.delivered = [2];
  assert.match(check(t, read).problems.join('\n'), /门禁①.*W①-1/);
});

test('用例文件不存在或文件里没有这个编号，不算存在的用例', () => {
  const t = base();
  t.acs[0].tests = ['missing.test'];
  assert.match(check(t, read).problems.join('\n'), /不存在：missing.test/);
  t.acs[0].tests = ['b.test'];
  assert.match(check(t, read).problems.join('\n'), /没有这个编号：b.test/);
});

test('门禁②：交验收的批次每条 AC 都要有归属，人工要写原因', () => {
  const t = base();
  t.readyForAcceptance = [2];
  t.acs[0].tests = ['a.test'];
  assert.match(check(t, read).problems.join('\n'), /门禁②.*AC-01-02/);
  t.acs[1].manual = '人工：';
  assert.match(check(t, read).problems.join('\n'), /门禁②.*AC-01-02/);
  t.acs[1].manual = '人工：要看真实邮件';
  assert.deepEqual(check(t, read).problems, []);
});

test('格式：重复编号、作废没写原因、路径指向不存在的 AC', () => {
  const t = base();
  t.acs.push({ id: 'AC-01-01', batch: 2, priority: 'P0', tests: [] });
  t.acs.push({ id: 'AC-02-01', batch: null, priority: 'P0', tests: [] });
  t.paths.push({ id: 'W②-9', type: '主路径', ac: 'AC-02-09' });
  const p = check(t, read).problems.join('\n');
  assert.match(p, /AC 编号重复：AC-01-01/);
  assert.match(p, /AC-02-01 没有归批/);
  assert.match(p, /W②-9 指向的 AC 不存在/);
});

test('依赖推断实现接口的 AC 单列', () => {
  const t = base();
  t.acs[1].dependsOnInferred = true;
  assert.ok(check(t, read).report.some((r) => r.includes('单列') && r.includes('AC-01-02')));
});
