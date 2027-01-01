// 单测用的假后端：按 "方法 路径" 回预设的 JSON；记下每次请求（路径 + body）供断言
export type Reply = { status?: number; body?: unknown } | ((body: unknown) => { status?: number; body?: unknown });

export interface Call {
  method: string;
  path: string;
  body: unknown;
}

export function mockApi(routes: Record<string, Reply>): Call[] {
  const calls: Call[] = [];
  const fn = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
    const path = url.split('?')[0];
    const method = init?.method ?? 'GET';
    const body = init?.body ? JSON.parse(String(init.body)) : undefined;
    calls.push({ method, path: url, body });
    const r = routes[`${method} ${url}`] ?? routes[`${method} ${path}`];
    if (!r) return new Response(JSON.stringify({ code: 'NOT_MOCKED' }), { status: 404 });
    const { status = 200, body: out = {} } = typeof r === 'function' ? r(body) : r;
    return new Response(JSON.stringify(out), { status, headers: { 'Content-Type': 'application/json' } });
  });
  vi.stubGlobal('fetch', fn);
  return calls;
}

export const ME = {
  customerNo: 'C8M3QZ7KD2X6',
  email: 'demo@example.invalid',
  country: 'SG',
  status: 'ACTIVE',
  kycLocked: false,
  mainBalance: '0.00',
  name: null,
  referrer: null,
  accountManager: null,
  lang: 'zh',
};

export const ANON = { status: 401, body: { code: 'NOT_SIGNED_IN' } };
/** 和后端 /api/portal/auth/config 同样的字段：注册开着时 registerPausedReason 是空串（e2e 抓到过把空串当成"关了"） */
export const CONFIG = { body: { excludedCountries: ['KP'], codeExpireMinutes: 5, resendSeconds: 60, registerPausedReason: '' } };

/**
 * crm-latest-request#2：压住第一个网址满足 match 的请求（造"先发的后回来"），要在 mockApi 之后调（包在它外面）。
 * release() 放行；sent() 是满足 match 的请求发了几次。
 */
export function gateFirstFetch(match: (url: string) => boolean) {
  const inner = globalThis.fetch;
  let release!: () => void;
  const gate = new Promise<void>((r) => { release = r; });
  let sent = 0;
  vi.stubGlobal('fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
    if (match(url)) {
      sent += 1;
      if (sent === 1) await gate;
    }
    return inner(input, init);
  });
  return { release: () => release(), sent: () => sent };
}
