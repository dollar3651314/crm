import { MENU_ITEMS } from '../config/menu';

// 测试用：按网址给假的后端回应（fetch 换成 vi.fn）。每次调用都新建 Response（同一个 Response 的正文只能读一次）。
export type Handler = (init?: RequestInit) => Response | Promise<Response>;

export const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
export const apiError = (status: number, code: string, message = '', extra: Record<string, unknown> = {}) => json({ code, message, ...extra, traceId: 't' }, status);

/** 默认登录的员工：有 XT-01（员工与角色）、没有 XT-09（重置 2FA），像说明书 AC-14-64 里的"人事" */
export const ME = { staffId: 7, name: '刘洁', superAdmin: false, testAdmin: false, perms: ['XT-01'] };
/** 超管：权限点全部有（这里只列用到的） */
export const SA = { staffId: 1, name: 'SA1', superAdmin: true, testAdmin: false, perms: ['XT-01', 'XT-08', 'XT-09'] };

/** 菜单上每一页都能看的员工（还是刘洁，不是超管；外壳、菜单、占位页的用例用；第 1 批 D1 起菜单按权限点显示，AC-14-01） */
export const FULL = { ...ME, perms: [...new Set([...SA.perms, ...MENU_ITEMS.flatMap((m) => m.perms ?? [])])] };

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
export const loggedIn = (extra: Record<string, Handler> = {}, me: object = ME) =>
  stubApi({ '/api/admin/me': () => json(me), '/api/ping': () => json({ status: 'ok', serverOffsetHours: 2 }), ...extra });

/** 发到这个网址的请求体（只算带正文的 POST；同一网址的 GET 不算） */
export const bodyOf = (f: ReturnType<typeof stubApi>, url: string) =>
  f.mock.calls.filter(([u, init]) => u === url && (init as RequestInit | undefined)?.body !== undefined).map(([, init]) => JSON.parse(String((init as RequestInit).body)));

/**
 * 后发先至用（crm-latest-request#1）：这个网址的第一次请求压住，release() 之前不回；之后的请求照常回。
 * 用法：const g = gateFirst(() => json(旧的)); loggedIn({ [URL]: g.handler, [URL + '&筛选']: () => json(新的) });
 *   改筛选 → 等"只有新回应才会带来的变化"（新回应独有的行 / 数）→ g.release() → 再核页面还是新的。
 */
export function gateFirst(h: Handler) {
  let release: () => void = () => {};
  const gate = new Promise<void>((r) => { release = r; });
  let calls = 0;
  const handler: Handler = (init) => {
    calls += 1;
    return calls === 1 ? gate.then(() => h(init)) : h(init);
  };
  return { handler, release: () => release(), calls: () => calls };
}

/** 放行后给回应一点时间落到页面上（旧回应要是会写，这段时间里就写了） */
export const settle = () => new Promise((r) => setTimeout(r, 100));
