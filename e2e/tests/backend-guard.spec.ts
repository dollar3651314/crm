import { expect, test } from '../support/fixtures';
import { localStackRefusal, resetRateLimits, sql } from '../support/backend';

// D4-3 第 2 轮 🟢5：e2e 进容器改库前的保护。默认 compose 项目名 crm 和测试服一样，指到别的地址或没显式设项目名时，
// sql / ops / resetRateLimits 一律拒绝，连 docker 都不调（报的是保护的原因，不是 docker 的错）。不连浏览器、不改库。

const LOCAL = { CRM_E2E_COMPOSE_PROJECT: 'crm' };

test('改库保护：本机地址 + 显式项目名才放行；测试服地址、非法地址、没设项目名都拒绝', () => {
  expect(localStackRefusal({ ...LOCAL })).toBeNull();
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'http://127.0.0.1:8081' })).toBeNull();
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'http://localhost:18081' })).toBeNull();
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'http://[::1]:8081' })).toBeNull();
  // 测试服（域名、公网 IP）、长得像本机的域名
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'https://crm-staging.example.test' })).toMatch(/主机是 crm-staging\.example\.test/);
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'http://203.0.113.10:8081' })).toMatch(/主机是 203\.0\.113\.10/);
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'http://127.0.0.1.example.test' })).toMatch(/主机是 127\.0\.0\.1\.example\.test/);
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'not a url' })).toMatch(/不是合法地址/);
  // 没显式设项目名（空串也算没设），哪怕地址是本机
  expect(localStackRefusal({})).toMatch(/没有显式设 CRM_E2E_COMPOSE_PROJECT/);
  expect(localStackRefusal({ CRM_E2E_COMPOSE_PROJECT: '' })).toMatch(/没有显式设 CRM_E2E_COMPOSE_PROJECT/);
});

test('改库保护：拒绝时 sql、resetRateLimits 直接抛保护的原因，不调 docker', () => {
  const saved = { base: process.env.CRM_E2E_BASE_URL, project: process.env.CRM_E2E_COMPOSE_PROJECT };
  const restore = () => {
    for (const [k, v] of [['CRM_E2E_BASE_URL', saved.base], ['CRM_E2E_COMPOSE_PROJECT', saved.project]] as const) {
      if (v === undefined) delete process.env[k];
      else process.env[k] = v;
    }
  };
  try {
    process.env.CRM_E2E_BASE_URL = 'https://crm-staging.example.test';
    process.env.CRM_E2E_COMPOSE_PROJECT = 'crm';
    expect(() => sql('DELETE FROM alert_recipient;')).toThrow(/拒绝进容器改库：CRM_E2E_BASE_URL 的主机是 crm-staging\.example\.test/);
    expect(() => resetRateLimits()).toThrow(/拒绝进容器改库/);
    process.env.CRM_E2E_BASE_URL = 'http://127.0.0.1:8081';
    delete process.env.CRM_E2E_COMPOSE_PROJECT;
    expect(() => sql('DELETE FROM alert_recipient;')).toThrow(/没有显式设 CRM_E2E_COMPOSE_PROJECT/);
  } finally {
    restore();
  }
});
