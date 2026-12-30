// scripts/check-button-busy.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { fileProblems, checkRepo } from './check-button-busy.mjs';

const IMP = "import { Button } from 'antd';\n";
const n = (src, imp = IMP) => fileProblems(imp + src).length;

test('正例：disabled 里有同一个表达式（单独写、|| 原条件、括号、换行空白不同）；loading 是字面量不查；不是 antd 的 Button 不查', () => {
  assert.equal(n('const a = <Button loading={busy} disabled={busy}>x</Button>;'), 0);
  assert.equal(n('const a = <Button loading={busy} disabled={busy || (!selected || paused)} />;'), 0);
  assert.equal(n('const a = <Button loading={busy && !sent} disabled={(busy &&  !sent) || left > 0} />;'), 0);
  assert.equal(n('const a = <Button loading disabled={x} />; const b = <Button loading={true} />;'), 0);
  assert.equal(n('const a = <Button loading={busy} />;', "import { Button } from './MyButton';\n"), 0);
});

test('仓库现状通过（门户 20 处、后台 41 处按钮，后台 10 处弹窗确定按钮已补 disabled）', () => {
  assert.deepEqual(checkRepo(), []);
});

test('测试经理回归的原样：门户划转 loading={busy}、disabled 只看选没选账号，报出来', () => {
  assert.equal(n('const a = <Button type="primary" loading={busy} disabled={!selected || accounts.view.paused} onClick={submit} />;'), 1);
});

test('绕过：没写 disabled、disabled 用别的变量、disabled 写成字面量、antd Button 改名引进来，都报', () => {
  assert.equal(n('const a = <Button loading={busy}>x</Button>;'), 1);
  assert.equal(n('const a = <Button loading={sending} disabled={busy} />;'), 1);
  assert.equal(n('const a = <Button loading={busy} disabled />;'), 1);
  assert.equal(n('const a = <B loading={busy} />;', "import { Button as B } from 'antd';\n"), 1);
});

test('弹窗 okButtonProps：loading: busy 要配 disabled: busy（含简写 { loading }）；没写、写别的变量都报', () => {
  assert.equal(n('const a = <Modal okButtonProps={{ danger: true, loading: busy, disabled: busy }} />;'), 0);
  assert.equal(n('const a = <Modal okButtonProps={{ loading, disabled: loading || bad }} />;'), 0);
  assert.equal(n('const a = <Modal okButtonProps={{ loading: true }} />;'), 0);
  assert.equal(n('const a = <Modal okButtonProps={{ danger: true, loading: busy }} />;'), 1);
  assert.equal(n('const a = <Modal okButtonProps={{ loading: saving, disabled: busy }} />;'), 1);
});

test('绕过（#266 审查 🟡2）：disabled 文字里包含 loading 但不是同一个表达式、整包 import * as antd、没 import antd Button 的文件里的 okButtonProps，都报', () => {
  assert.equal(n('const a = <Button loading={busy} disabled={!busy} />;'), 1);
  assert.equal(n('const a = <Button loading={busy} disabled={busyOther} />;'), 1);
  assert.equal(n('const a = <Button loading={busy} disabled={busy && false} />;'), 1);
  assert.equal(n('const a = <Button loading={busy} disabled={notbusy || x} />;'), 1);
  assert.equal(n('const a = <Button loading={busy} disabled={(x || (busy))} />;'), 0);
  assert.equal(fileProblems("import * as antd from 'antd';\nconst a = <antd.Button loading={busy} />;").length, 1);
  assert.equal(fileProblems("import * as antd from 'antd';\nconst a = <antd.Button loading={busy} disabled={busy} />;").length, 0);
  assert.equal(fileProblems("import { Modal } from 'antd';\nconst a = <Modal okButtonProps={{ loading: busy }} />;").length, 1);
  assert.equal(fileProblems('const a = <Modal okButtonProps={{ loading: busy, disabled: !busy }} />;').length, 1);
});
