// 测试用：按网址给假的后端回应（fetch 换成 vi.fn）。每次调用都新建 Response（同一个 Response 的正文只能读一次）。
export type Handler = (init?: RequestInit) => Response | Promise<Response>;

export const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
export const apiError = (status: number, code: string, message = '', extra: Record<string, unknown> = {}) => json({ code, message, ...extra, traceId: 't' }, status);

export const ME = { staffId: 7, name: '刘洁', superAdmin: false, testAdmin: false };

/** routes：网址 → 回应；没写的网址按"连不上"处理 */
export function stubApi(routes: Record<string, Handler>) {
  const f = vi.fn((url: string, init?: RequestInit) => {
    const h = routes[url];
    if (!h) return Promise.reject(new TypeError(`no route ${url}`));
    return Promise.resolve(h(init));
  });
  vi.stubGlobal('fetch', f);
  return f;
}

/** 已登录：/api/admin/me 回 ME，/api/ping 回 GMT+2 */
export const loggedIn = (extra: Record<string, Handler> = {}) =>
  stubApi({ '/api/admin/me': () => json(ME), '/api/ping': () => json({ status: 'ok', serverOffsetHours: 2 }), ...extra });

export const bodyOf = (f: ReturnType<typeof stubApi>, url: string) =>
  f.mock.calls.filter(([u]) => u === url).map(([, init]) => JSON.parse(String((init as RequestInit).body)));
