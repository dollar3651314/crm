// @vitest-environment node
// 示例页只进开发、测试构建（第 1 批 D4-2，任务书 D4-a2）：真的跑一次 vite 生产构建，读产物里每个文件，示例页的记号、路由、示例文字都不许出现；
// 反例：同一份源码按 test 模式构建，这些都在（证明检查不是空转——例如记号改了名、或示例页根本没被打包时，反例先红）。
import { build } from 'vite';
import { mkdtempSync, readFileSync, readdirSync, rmSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';

/** 示例页模块里的记号（ListExamplePage.tsx 的 EXAMPLE_MARKER）、路由、示例页自己的一句中文 */
const MARKS = ['crm-examples-datalist', '/_examples/list', '列表组件示例'];

function texts(dir: string, out: string[] = []): string[] {
  for (const n of readdirSync(dir)) {
    const p = join(dir, n);
    if (statSync(p).isDirectory()) texts(p, out);
    else out.push(readFileSync(p, 'utf8'));
  }
  return out;
}

async function bundle(mode: string): Promise<string> {
  const out = mkdtempSync(join(tmpdir(), `crm-admin-${mode}-`));
  try {
    await build({ root: process.cwd(), mode, logLevel: 'silent', build: { outDir: out, emptyOutDir: true } });
    return texts(out).join('\n');
  } finally {
    rmSync(out, { recursive: true, force: true });
  }
}

test('生产构建（vite build，MODE = production）的包里没有示例页：记号、路由、示例文字都没有', async () => {
  const prod = await bundle('production');
  expect(prod).toContain('/api/admin/audit');
  for (const m of MARKS) expect(prod.includes(m), `生产构建里出现了 ${m}`).toBe(false);
}, 120_000);

test('别的构建模式（staging）的包里也没有示例页：条件是白名单（只有 development、test），不是"不是 production"（PR #27 联合审查 🟢2）', async () => {
  const stg = await bundle('staging');
  expect(stg).toContain('/api/admin/audit');
  for (const m of MARKS) expect(stg.includes(m), `staging 构建里出现了 ${m}`).toBe(false);
}, 120_000);

test('反例：test 模式构建的包里有示例页（记号、路由、示例文字都在），检查不是空转', async () => {
  const t = await bundle('test');
  for (const m of MARKS) expect(t.includes(m), `test 构建里没有 ${m}`).toBe(true);
}, 120_000);
