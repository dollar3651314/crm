// scripts/check-audit-labels.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { check, stripComments, splitArgs, LABELS, AUDIT_JAVA } from './check-audit-labels.mjs';

const AUDIT = 'public final class Audit { public static final Set<String> SENSITIVE = Set.of("password", "totp"); }';
const L = {
  actions: { 释放: { zh: '释放', en: 'Release' }, 通过: { zh: '通过', en: 'Approve' }, 撤回: { zh: '撤回', en: 'Withdraw' } },
  objectTypes: { approval: { zh: '审批单', en: 'Approval' } },
  sensitive: ['totp', 'password'],
};
const IMP = 'package app.crm.x;\nimport app.crm.common.audit.Audit.Entry;\n';
const entry = (action, type = '"approval"') => `audit.write(new Entry(actor, "审批", ${type}, String.valueOf(id), ${action}, null, Map.of("a", "(,)"), null, ip, null, false));`;
const run = (files, labels = L) => check(files, labels, AUDIT);
const bad = (files, re, labels = L) => {
  const r = check(files, labels, AUDIT);
  assert.ok(r.problems.length > 0, `应该拦：${JSON.stringify(files)}`);
  if (re) assert.match(r.problems.join('\n'), re);
  return r;
};

test('字面量、本类常量、别的类的常量、每处赋值都算得出的变量、三目，都认；对象类型可以是 null', () => {
  const files = {
    'a/A.java': `${IMP}class A { static final String REL = "释放";
      void x() { ${entry('"通过"')} ${entry('REL')} ${entry('B.WD')} ${entry('ok ? "通过" : "撤回"')} ${entry('"通过"', 'null')}
        String action; if (k) { action = "释放"; } else { action = "通过"; } ${entry('action')} } }`,
    'b/B.java': 'package b; public class B { public static final String WD = "撤回"; }',
  };
  const r = run(files);
  assert.deepEqual(r.problems, []);
  assert.deepEqual(r.actions, ['撤回', '通过', '释放'].sort());
  assert.equal(r.calls, 6);
});

test('别的叫 Entry 的类不管；注释里的 new Entry( 不算', () => {
  const files = {
    'a/M.java': 'package a; import java.util.Map; class M { Object e = new Entry("k", "v"); Object f = new Map.Entry(1, 2); }',
    'a/A.java': `${IMP}class A { void x() { ${entry('"通过"')} /* ${entry('"没登记"')} */ // ${entry('"也没登记"')}\n } }`,
  };
  assert.deepEqual(run(files).problems, []);
});

test('字符串里的括号、逗号不搅乱参数切分；注释去掉、字符串留着', () => {
  const src = 'f(a, "x(,)y", g(1, 2), \'(\')';
  assert.deepEqual(splitArgs(src, 1), ['a', '"x(,)y"', 'g(1, 2)', "'('"]);
  assert.equal(stripComments('a // b\n"// c" /* d */'), 'a \n"// c"        ');
});

test('绕过：拼接、调方法、方法参数、变量有一处算不出、三目有一边没登记，都拦', () => {
  bad({ 'a/A.java': `${IMP}class A { void x(String why) { ${entry('"释放" + why')} } }` }, /拼接/);
  bad({ 'a/A.java': `${IMP}class A { void x() { ${entry('name(k)')} } }` }, /算不出/);
  bad({ 'a/A.java': `${IMP}class A { void x(String action) { ${entry('action')} } }` }, /找不到赋值/);
  bad({ 'a/A.java': `${IMP}class A { void x() { String action = "通过"; if (k) action = pick(); ${entry('action')} } }` }, /有一处赋值算不出/);
  bad({ 'a/A.java': `${IMP}class A { void x() { ${entry('ok ? "通过" : "作废"')} } }` }, /「作废」/);
});

test('绕过：别的类的常量没登记、新动作没登记、只登记了 zh、对象类型没登记，都拦', () => {
  bad({ 'a/A.java': `${IMP}class A { void x() { ${entry('B.NEW')} } }`, 'b/B.java': 'class B { static final String NEW = "调账"; }' }, /「调账」/);
  bad({ 'a/A.java': `${IMP}class A { void x() { ${entry('"新动作"')} } }` }, /「新动作」/);
  bad({ 'a/A.java': `${IMP}class A { void x() { ${entry('"释放"')} } }` }, /「释放」/, { ...L, actions: { 释放: { zh: '释放', en: ' ' } } });
  bad({ 'a/A.java': `${IMP}class A { void x() { ${entry('"释放"', '"withdrawal"')} } }` }, /对象类型「withdrawal」/);
  bad({ 'a/A.java': `${IMP}class A { void x() { ${entry('B.NEW')} } }`, 'b/B.java': 'class B { }' }, /没有常量 NEW/);
});

test('绕过：全限定名、Audit.Entry、通配 import 也算审计的 Entry', () => {
  bad({ 'a/A.java': `package a; class A { void x() { audit.write(new app.crm.common.audit.Audit.Entry(a, "c", null, null, "没登记1", null, null, null, null, null, false)); } }` }, /「没登记1」/);
  bad({ 'a/A.java': `package a; import app.crm.common.audit.Audit; class A { void x() { audit.write(new Audit.Entry(a, "c", null, null, "没登记2", null, null, null, null, null, false)); } }` }, /「没登记2」/);
  bad({ 'a/A.java': `package a; import app.crm.common.audit.Audit.*; class A { void x() { ${entry('"没登记3"')} } }` }, /「没登记3」/);
});

test('绕过：sensitive 和 Audit.SENSITIVE 不一致、一处 Entry 都找不到，都拦', () => {
  bad({ 'a/A.java': `${IMP}class A { void x() { ${entry('"通过"')} } }` }, /sensitive/, { ...L, sensitive: ['totp'] });
  bad({ 'a/A.java': 'package a; class A { }' }, /一处 new Audit\.Entry\( 都没找到/);
});

test('真的仓库：对照表文件读得到、sensitive 和 Audit.java 一致的那一行格式没变', () => {
  const labels = JSON.parse(readFileSync(LABELS, 'utf8'));
  assert.ok(Object.keys(labels.actions).length >= 20);
  assert.match(readFileSync(AUDIT_JAVA, 'utf8'), /SENSITIVE\s*=\s*Set\.of\(/);
});
