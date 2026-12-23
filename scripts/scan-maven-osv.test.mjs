// scripts/scan-maven-osv.mjs 的测试（node --test scripts/）。不连网：OSV 换成假的 fetch。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { run, parseDeps } from './scan-maven-osv.mjs';

const LIST = [
  '',
  'The following files have been resolved:',
  '   org.springframework.boot:spring-boot:jar:4.1.3:compile -- module spring.boot [auto]',
  '   org.apache.tomcat.embed:tomcat-embed-core:jar:11.0.27:compile -- module org.apache.tomcat.embed.core',
  '   io.netty:netty-transport-native-epoll:jar:linux-x86_64:4.2.1.Final:runtime -- module io.netty.transport.epoll',
  '   app.crm:crm-mt5-sim:jar:0.1.0-SNAPSHOT:compile',
  '',
].join('\n');

/** 假 OSV：vulnsOf(name, version) → 漏洞号数组；sev[id] → 等级（undefined = 没有等级）。calls 记下问过什么 */
function fakeOsv({ vulnsOf = () => [], sev = {}, status = 200, dropOne = false, page = false } = {}) {
  const calls = [];
  const fetchFn = async (url, opt) => {
    calls.push(url);
    if (status !== 200) return { status, json: async () => ({}) };
    if (url.endsWith('/v1/querybatch')) {
      const q = JSON.parse(opt.body).queries;
      const results = q.map((x) => ({ vulns: vulnsOf(x.package.name, x.version).map((id) => ({ id })), ...(page ? { next_page_token: 't' } : {}) }));
      if (dropOne) results.pop();
      return { status: 200, json: async () => ({ results }) };
    }
    const id = decodeURIComponent(url.split('/').pop());
    return { status: 200, json: async () => ({ id, database_specific: sev[id] === undefined ? {} : { severity: sev[id] } }) };
  };
  return { fetchFn, calls };
}

async function withList(content, fn) {
  const dir = mkdtempSync(join(tmpdir(), 'osv-'));
  try {
    const f = join(dir, 'deps-runtime.txt');
    writeFileSync(f, content);
    return await fn(f, dir);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test('读清单：带 classifier 的也读、本仓库模块（app.crm）不查、去重', () => {
  const d = parseDeps(LIST + LIST);
  assert.deepEqual(d.map((x) => `${x.name}@${x.version}`), [
    'org.springframework.boot:spring-boot@4.1.3',
    'org.apache.tomcat.embed:tomcat-embed-core@11.0.27',
    'io.netty:netty-transport-native-epoll@4.2.1.Final',
  ]);
});

test('正例：没有漏洞、只有 MODERATE / LOW → 通过；问的是 Maven 生态', async () => {
  const { fetchFn, calls } = fakeOsv({ vulnsOf: (n) => (n.includes('spring') ? ['GHSA-low', 'GHSA-mod'] : []), sev: { 'GHSA-low': 'LOW', 'GHSA-mod': 'MODERATE' } });
  await withList(LIST, async (f) => {
    const r = await run([f], fetchFn);
    assert.equal(r.count, 3);
    assert.deepEqual(r.hits, []);
  });
  assert.ok(calls.some((u) => u.endsWith('/v1/querybatch')));
});

test('绕过：HIGH、CRITICAL、没有等级的都报；同一漏洞多个依赖各报一次、详情只查一次', async () => {
  const { fetchFn, calls } = fakeOsv({
    vulnsOf: (n) => (n.includes('tomcat') ? ['GHSA-crit', 'GHSA-none'] : n.includes('netty') ? ['GHSA-high', 'GHSA-crit'] : []),
    sev: { 'GHSA-crit': 'CRITICAL', 'GHSA-high': 'high' },
  });
  await withList(LIST, async (f) => {
    const { hits } = await run([f], fetchFn);
    assert.deepEqual(hits.map((h) => `${h.dep.name}:${h.id}:${h.severity}`), [
      'org.apache.tomcat.embed:tomcat-embed-core:GHSA-crit:CRITICAL',
      'org.apache.tomcat.embed:tomcat-embed-core:GHSA-none:没有等级',
      'io.netty:netty-transport-native-epoll:GHSA-high:HIGH',
      'io.netty:netty-transport-native-epoll:GHSA-crit:CRITICAL',
    ]);
  });
  assert.equal(calls.filter((u) => u.endsWith('/v1/vulns/GHSA-crit')).length, 1);
});

test('绕过：OSV 出错一律红，不当"没有漏洞"——HTTP 500、网络错、回包少一条、要翻页', async () => {
  await withList(LIST, async (f) => {
    await assert.rejects(run([f], fakeOsv({ status: 500 }).fetchFn), /HTTP 500/);
    await assert.rejects(run([f], async () => { throw new Error('getaddrinfo ENOTFOUND api.osv.dev'); }), /ENOTFOUND/);
    await assert.rejects(run([f], fakeOsv({ dropOne: true }).fetchFn), /回包条数不对/);
    await assert.rejects(run([f], fakeOsv({ page: true }).fetchFn), /要翻页/);
  });
});

test('绕过：清单不存在、是空的、读不出依赖、没给清单 → 报错', async () => {
  const { fetchFn } = fakeOsv();
  await assert.rejects(run([], fetchFn), /没给依赖清单/);
  await assert.rejects(run(['/nonexistent/deps.txt'], fetchFn), /不存在/);
  await withList('', (f) => assert.rejects(run([f], fetchFn), /是空的/));
  await withList('[ERROR] Failed to execute goal\n', (f) => assert.rejects(run([f], fetchFn), /一条依赖都没读出来/));
  await withList('The following files have been resolved:\n   none\n', (f) => assert.rejects(run([f], fetchFn), /所有清单里都没有依赖/));
});

test('直接执行（路径带空格也认得出是入口）：清单不存在 → 退出码 1、不连网', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'osv 带 空格-'));
  try {
    const script = join(dir, 'scan-maven-osv.mjs');
    writeFileSync(script, (await import('node:fs')).readFileSync(fileURLToPath(new URL('./scan-maven-osv.mjs', import.meta.url))));
    const r = spawnSync(process.execPath, [script, join(dir, 'nope.txt')], { encoding: 'utf8' });
    assert.equal(r.status, 1);
    assert.match(r.stdout, /依赖清单不存在/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
