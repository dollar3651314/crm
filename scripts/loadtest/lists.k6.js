// k6 压测脚本（第 8 批 B8-4，AC-35-08：20 并发、95% 请求 2 秒内）。由 run.mjs 起（grafana/k6 容器），不单独跑。
// 输入（环境变量，run.mjs 用 docker run -e 名字 传，值不进命令行）：CRM_LT_BASE、CRM_LT_COOKIE（压测管理员的会话 Cookie）、CRM_LT_HOSTS（生产机：域名 → web 地址）、
// CRM_LT_VUS、CRM_LT_DURATION、CRM_LT_ENDPOINTS（/lt/ 下填好编号的接口清单文件名）、CRM_LT_SHARD（第几个 k6 容器，汇总写 summary-<几>.json）
// 每个虚拟用户轮流打清单里的接口（不 sleep：20 个并发一直在请求），按接口打标签，各自记 P95；总的 P95 < 2 秒、错误率 < 1% 写成阈值。
import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';

const eps = JSON.parse(open(`/lt/${__ENV.CRM_LT_ENDPOINTS}`));
const thresholds = { http_req_duration: ['p(95)<2000'], http_req_failed: ['rate<0.01'] };
for (const e of eps) {
  thresholds[`http_req_duration{ep:${e.id}}`] = ['p(95)<2000'];
  thresholds[`http_req_failed{ep:${e.id}}`] = ['rate<0.01'];
}

export const options = {
  vus: Number(__ENV.CRM_LT_VUS || 20),
  duration: __ENV.CRM_LT_DURATION || '5m',
  thresholds,
  summaryTrendStats: ['avg', 'med', 'p(95)', 'max', 'count'],
  discardResponseBodies: true,
  // 生产机（crm-a-batch#4）：CRM_LT_BASE 是 https://<正式域名>，域名指到 web 容器的地址（SNI、Host 都是域名）；证书只信 SSL_CERT_FILE 那张（run.mjs 给）
  ...(__ENV.CRM_LT_HOSTS ? { hosts: JSON.parse(__ENV.CRM_LT_HOSTS) } : {}),
};

// 每个虚拟用户每个接口第一次不是 200 时打一行"接口 HTTP 状态码"（不打回应体），查错用
const told = new Set();
export default function () {
  const e = eps[exec.scenario.iterationInTest % eps.length];
  const res = http.get(`${__ENV.CRM_LT_BASE}${e.path}`, { headers: { Cookie: __ENV.CRM_LT_COOKIE }, tags: { ep: e.id, name: e.id } });
  if (!check(res, { 'HTTP 200': (r) => r.status === 200 }, { ep: e.id }) && !told.has(e.id)) {
    told.add(e.id);
    console.warn(`${e.id} HTTP ${res.status}`);
  }
}

export function handleSummary(data) {
  return { [`/lt/out/summary-${__ENV.CRM_LT_SHARD || 0}.json`]: JSON.stringify(data) };
}
