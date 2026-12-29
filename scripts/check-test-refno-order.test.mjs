// scripts/check-test-refno-order.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { checkFile, checkRepo, stringRefSorts } from './check-test-refno-order.mjs';

const NUM = "CAST(SUBSTRING_INDEX(ref_no, ':', 1) AS UNSIGNED), CAST(IF(LOCATE(':', ref_no) > 0, SUBSTRING_INDEX(ref_no, ':', -1), '0') AS UNSIGNED)";
/** 一段 Java 方法体 → 问题条数 */
const java = (body) => checkFile('X.java', `class X { void t() { ${body} } }`).length;
const sql = (s) => stringRefSorts(s).length;

test('#228 复审 🟡4 的原写法：DEAL_MISSING 那句 ORDER BY ref_no，拦下，提示文件、行号和按数字排的写法', () => {
  const src = 'class ReconMt5Test {\n  void t() {\n    jdbc.queryForList("SELECT CONCAT_WS(\' \', ref_no, IFNULL(ib_id, \'-\')) FROM recon_diff WHERE server_day = ? AND party = \'MT5\''
    + ' AND diff_type = \'DEAL_MISSING\' ORDER BY ref_no",\n        String.class, d);\n  }\n}';
  const p = checkFile('ReconMt5Test.java', src);
  assert.equal(p.length, 1);
  assert.match(p[0], /^ReconMt5Test\.java:3：ORDER BY 按字符串排关联号 ref_no/);
  assert.match(p[0], /CAST\(SUBSTRING_INDEX\(ref_no, ':', 1\) AS UNSIGNED\)/);
});

test('正例：按数字排（diffs() 的写法、+ 0）、ref_no 只在 WHERE / SELECT 里、按别的列排、注释和引号字面量里的 ORDER BY ref_no 都不报', () => {
  assert.equal(sql(`SELECT ref_no FROM recon_diff ORDER BY diff_type, ${NUM}`), 0);
  assert.equal(sql('SELECT ref_no FROM recon_diff ORDER BY ref_no + 0'), 0);
  assert.equal(sql("SELECT id FROM recon_diff WHERE ref_no = ? ORDER BY id"), 0);
  assert.equal(sql("SELECT ref_no FROM recon_diff ORDER BY id DESC LIMIT 1"), 0);
  assert.equal(sql("SELECT 'ORDER BY ref_no' FROM recon_diff -- ORDER BY ref_no\n ORDER BY id /* ORDER BY ref_no */"), 0);
  assert.equal(java('jdbc.query("SELECT ref_no FROM recon_diff ORDER BY id"); // ORDER BY ref_no'), 0);
});

test('反例：ORDER BY 里的几项只要有一项按字符串排 ref_no 就报；子句在 LIMIT / FOR UPDATE / 右括号处结束', () => {
  assert.equal(sql('SELECT * FROM recon_diff ORDER BY diff_type, ref_no'), 1);
  assert.equal(sql('SELECT * FROM recon_diff ORDER BY ref_no, id'), 1);
  assert.equal(sql('SELECT * FROM recon_diff ORDER BY id LIMIT 1 FOR UPDATE'), 0);
  // 子句到 LIMIT / SEPARATOR 就完了，后面再出现 ref_no 不算进排序项（只测边界）
  assert.equal(sql('SELECT ref_no FROM recon_diff ORDER BY id LIMIT 1 UNION ALL SELECT ref_no FROM recon_diff'), 0);
  assert.equal(sql("SELECT GROUP_CONCAT(id ORDER BY id SEPARATOR ref_no) FROM recon_diff"), 0);
  assert.equal(sql('SELECT * FROM (SELECT * FROM recon_diff ORDER BY id) x WHERE ref_no = ?'), 0);
});

test('绕过：大写、反引号、表别名、ASC / DESC、BINARY、COLLATE 都认得出', () => {
  for (const s of ['select * from recon_diff order by REF_NO', 'SELECT * FROM recon_diff ORDER BY `ref_no`', 'SELECT * FROM recon_diff r ORDER BY r.ref_no DESC',
    'SELECT * FROM recon_diff r ORDER BY r.`ref_no` ASC', 'SELECT * FROM recon_diff ORDER BY BINARY ref_no', 'SELECT * FROM recon_diff ORDER BY ref_no COLLATE utf8mb4_bin']) {
    assert.equal(sql(s), 1, s);
  }
});

test('绕过：只套字符串函数、不转成数字（SUBSTRING_INDEX、LOWER、CONCAT、LPAD）照样报', () => {
  for (const s of ["SELECT * FROM recon_diff ORDER BY SUBSTRING_INDEX(ref_no, ':', 1)", 'SELECT * FROM recon_diff ORDER BY LOWER(ref_no)',
    "SELECT * FROM recon_diff ORDER BY CONCAT(diff_type, ref_no)", "SELECT * FROM recon_diff ORDER BY LPAD(ref_no, 20, '0')"]) {
    assert.equal(sql(s), 1, s);
  }
});

test('绕过：子查询、GROUP_CONCAT(… ORDER BY ref_no)、UNION 后面的 ORDER BY 都查', () => {
  assert.equal(sql('SELECT * FROM (SELECT * FROM recon_diff ORDER BY ref_no LIMIT 3) x'), 1);
  assert.equal(sql("SELECT GROUP_CONCAT(ref_no ORDER BY ref_no SEPARATOR ',') FROM recon_diff"), 1);
  assert.equal(sql('SELECT ref_no FROM recon_diff WHERE party = ? UNION ALL SELECT ref_no FROM recon_diff WHERE party = ? ORDER BY ref_no'), 1);
});

test('绕过：拆在几段字面量、同文件常量、String.format 的 %s、文本块里，照样拦', () => {
  assert.equal(java('jdbc.query("SELECT * FROM recon_diff" + " ORDER BY " + "ref_no");'), 1);
  assert.equal(checkFile('X.java', 'class X { static final String ORD = " ORDER BY ref_no"; void t() { jdbc.query("SELECT * FROM recon_diff" + ORD); } }').length, 2, '常量定义那句（片段本身）和用到它的整句各报一次');
  assert.equal(java('jdbc.query(String.format("SELECT * FROM recon_diff ORDER BY %s", "ref_no"));'), 1);
  assert.equal(java('jdbc.query("""\n      SELECT * FROM recon_diff\n      ORDER BY ref_no\n      """);'), 1);
});

test('绕过：e2e 的模板字面量、+ 拼接里也查', () => {
  assert.equal(checkFile('e2e/a.spec.ts', 'const ord = "ORDER BY ref_no";\nsql(`SELECT ref_no FROM recon_diff WHERE party = ${q(p)} ${ord}`);').length, 2, '常量定义那句和用到它的整句各报一次');
  assert.equal(checkFile('e2e/a.spec.ts', 'sql("SELECT ref_no FROM recon_diff " + "ORDER BY ref_no");').length, 1);
  assert.equal(checkFile('e2e/a.spec.ts', `sql(\`SELECT ref_no FROM recon_diff ORDER BY ${NUM.replaceAll('`', '')}\`);`).length, 0);
});

test('绕过：整仓扫 crm-app/src/test 和 e2e（子目录、各种扩展名），跳过 node_modules；目录不在直接报', () => {
  const root = mkdtempSync(join(tmpdir(), 'refno-'));
  try {
    assert.deepEqual(checkRepo(root), ['找不到 crm-app/src/test/']);
    mkdirSync(join(root, 'crm-app/src/test/java/a/b'), { recursive: true });
    mkdirSync(join(root, 'e2e/tests'), { recursive: true });
    mkdirSync(join(root, 'e2e/node_modules/x'), { recursive: true });
    writeFileSync(join(root, 'crm-app/src/test/java/a/b/T.java'), 'class T { void t() { q("SELECT * FROM recon_diff ORDER BY ref_no"); } }');
    writeFileSync(join(root, 'e2e/tests/r.spec.mts'), 'sql(`SELECT * FROM recon_diff ORDER BY ref_no`);');
    writeFileSync(join(root, 'e2e/node_modules/x/i.js'), 'sql(`SELECT * FROM recon_diff ORDER BY ref_no`);');
    const p = checkRepo(root);
    assert.equal(p.length, 2, p.join('\n'));
    assert.ok(p[0].startsWith('crm-app/src/test/java/a/b/T.java:1：'), p[0]);
    assert.ok(p[1].startsWith('e2e/tests/r.spec.mts:1：'), p[1]);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('绕过：语句里有 ref_no 时按列的位置排（ORDER BY 2、2 DESC、几项里夹一个位置）也报（#237 审查 🟡1）', () => {
  assert.equal(sql('SELECT id, ref_no FROM recon_diff ORDER BY 2'), 1);
  assert.equal(sql('SELECT id, ref_no FROM recon_diff ORDER BY 2 DESC LIMIT 5'), 1);
  assert.equal(sql('SELECT id, ref_no FROM recon_diff ORDER BY id, 2 ASC'), 1);
  assert.equal(sql('SELECT id FROM recon_diff WHERE ref_no = ? ORDER BY 1'), 1);
  assert.equal(java('jdbc.query("SELECT diff_type, " + "ref_no FROM recon_diff ORDER BY 1, 2");'), 1);
});

test('按位置排的正例：语句里没有 ref_no 不管；写列名、引号里的数字、小数都不算纯位置', () => {
  assert.equal(sql('SELECT id, amount FROM ledger ORDER BY 2'), 0);
  assert.equal(sql(`SELECT id, ref_no FROM recon_diff ORDER BY ${NUM}, id`), 0);
  assert.equal(sql("SELECT id, ref_no FROM recon_diff ORDER BY '2'"), 0);
  assert.equal(sql('SELECT id, ref_no FROM recon_diff ORDER BY id DESC'), 0);
  assert.equal(sql('SELECT id, ref_no FROM recon_diff ORDER BY 2.5'), 0);
});

test('现在的仓库通过', () => {
  assert.deepEqual(checkRepo(), []);
});
