// scripts/check-page-head.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { fileProblems, problems, checkRepo } from './check-page-head.mjs';

const IMP = "import { Tabs, Segmented } from 'antd';\nimport { PageHead, SubNav, subNavTabBar } from '../components/PageHead';\n";
const kinds = (src) => fileProblems(IMP + src).map((p) => p.kind);

test('正例：h1 在 PageHead 里（含套一层 div）、Tabs 带 subNavTabBar、Segmented / tablist 在 SubNav 里（含组件里包、map 出来的标签）', () => {
  const src = `
    export function P() {
      return (<>
        <PageHead className="ph ph-row"><div><h1>t</h1><p/></div></PageHead>
        <SubNav><Segmented options={[]} /></SubNav>
        <SubNav><div className="tabs" role="tablist">{xs.map((x) => <a key={x} role="tab">{x}</a>)}</div></SubNav>
        <Tabs renderTabBar={subNavTabBar} items={[]} />
      </>);
    }`;
  assert.deepEqual(kinds(src), []);
});

test('仓库现状通过（佣金与日结、员工 / 角色、设置、MT5、资金、审批、方案、IB 树都走公共组件）', () => {
  assert.deepEqual(checkRepo(), []);
});

test('Amos 2026-12-30 的原样：佣金与日结的 Segmented 二级菜单直接放在页面里，报出来', () => {
  const src = `export function C() { return (<><Segmented value={tab} options={[]} /><Items /></>); }`;
  assert.deepEqual(kinds(src), ['Segmented']);
});

test('绕过：h1 直接放在页面里、包在别的元素里、写在 PageHead 的属性里、放在 PageHead 里传进去的回调里，都报', () => {
  const src = `
    export function P() {
      return (<>
        <h1>a</h1>
        <div className="ph"><h1>b</h1></div>
        <PageHead extra={<h1>c</h1>} />
        <PageHead>{render(() => <h1>d</h1>)}</PageHead>
      </>);
    }`;
  assert.deepEqual(kinds(src), ['h1', 'h1', 'h1', 'h1']);
});

test('绕过：自己文件里另定义同名的 PageHead / SubNav / subNavTabBar（没从 components/PageHead 引），不算', () => {
  const src = `
    import { Tabs, Segmented } from 'antd';
    const PageHead = (p) => <div>{p.children}</div>;
    const SubNav = (p) => <div>{p.children}</div>;
    const subNavTabBar = undefined;
    export function P() { return (<><PageHead><h1>t</h1></PageHead><SubNav><Segmented /></SubNav><Tabs renderTabBar={subNavTabBar} /></>); }`;
  assert.deepEqual(fileProblems(src).map((p) => p.kind), ['h1', 'Segmented', 'Tabs']);
});

test('绕过：antd 的 Tabs 改名引进来、renderTabBar 写别的函数或不写、tablist 没包 SubNav，都报', () => {
  const src = `
    import { Tabs as T } from 'antd';
    import { subNavTabBar } from '../components/PageHead';
    const other = subNavTabBar;
    export function P() { return (<><T items={[]} /><T renderTabBar={other} /><T renderTabBar={(p, D) => <D {...p} />} /><div role="tablist" /></>); }`;
  assert.deepEqual(fileProblems(src).map((p) => p.kind), ['Tabs', 'Tabs', 'Tabs', 'tablist']);
});

test('绕过：ALLOW 理由太短、种类不认识、登记了但用不上（文件已合规或文件不在），都报', () => {
  const files = { 'a.tsx': IMP + 'export const A = () => <PageHead><h1>x</h1></PageHead>;', 'b.tsx': IMP + 'export const B = () => <h1>y</h1>;' };
  const ps = problems(files, { 'a.tsx': { h1: '登录页没有顶栏和侧栏，标题在卡片里' }, 'b.tsx': { h1: '太短', foo: '这是一个不认识的种类的理由' }, 'gone.tsx': { h1: '文件已经删了但名单还留着' } });
  assert.ok(ps.some((p) => p.startsWith('a.tsx：ALLOW 登记了 h1')), ps.join('\n'));
  assert.ok(ps.some((p) => p.startsWith('b.tsx：ALLOW 的 h1 理由至少')), ps.join('\n'));
  assert.ok(ps.some((p) => p.startsWith('b.tsx：ALLOW 里的种类 foo')), ps.join('\n'));
  assert.ok(ps.some((p) => p.startsWith('gone.tsx：登记在 ALLOW 里')), ps.join('\n'));
});

test('登记了的例外（登录页的 h1、表单里的 Segmented）不报', () => {
  const files = { 'l.tsx': IMP + 'export const L = () => <div className="auth-card"><h1>登录</h1><Segmented /></div>;' };
  assert.deepEqual(problems(files, { 'l.tsx': { h1: '登录页没有顶栏和侧栏，标题在卡片里', Segmented: '表单里选链的选项，不是页面二级菜单' } }), []);
});
