import type { TFunction } from 'i18next';

/** 后端回的错误：{code, message, ...extra, traceId}（crm-app ApiExceptionHandler） */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
    readonly extra: Record<string, unknown> = {},
  ) {
    super(message);
  }
  /** 这个请求发出之后员工点了退出（见 beginSignOut）：它回的 401 是退出造成的，不是会话过期 */
  afterSignOut = false;
}

/**
 * 会话代数（crm-portal-logout-race#1）：点退出时先 +1。退出前发出、退出后才回来的请求（换页时的 /me、待办、角标……）
 * 会因为会话已删回 401——这不是"会话过期"，不发 UNAUTHORIZED_EVENT、错误上标 afterSignOut，门禁不能据此改去"过期"的登录页。
 */
let sessionGen = 0;
export function beginSignOut(): void {
  sessionGen += 1;
}

/** 已登录的页面里任何接口回 401（会话失效、过期、空闲）时发这个事件，登录门禁据此带着原页地址去登录页 */
export const UNAUTHORIZED_EVENT = 'crm:unauthorized';

/**
 * 权限变了（R-14-08、技术方案 8.1）：超管改了我的角色或我角色的权限点后，下一次请求的响应头带 X-Perm-Changed: 1
 * （那次请求因新权限被拒时是 403 PERM_CHANGED）。看到就发这个事件，登录门禁重新拉 /api/admin/me（菜单跟着变）并提示"权限已变更"。只提示一次（后端只在第一次带）。
 */
export const PERM_CHANGED_EVENT = 'crm:perm-changed';

/**
 * 调后台接口：有 body 就 POST JSON；会话在 HttpOnly Cookie 里，页面拿不到令牌。
 * method 只用来发 PUT（B3-1 入金开关）和 DELETE（第 1 批 D4-c 删提醒邮箱），错误、401、权限已变更的处理和 GET / POST 一样。
 */
export async function api<T>(path: string, body?: unknown, method?: 'PUT' | 'DELETE', signal?: AbortSignal): Promise<T> {
  // signal（crm-simmail-click#1）：页面换了查询条件时取消上一次还没回来的请求（被取消时 fetch 抛 AbortError，调用方自己忽略）
  const gen = sessionGen;
  const res = await fetch(path, {
    signal,
    method: method ?? (body === undefined ? 'GET' : 'POST'),
    credentials: 'same-origin',
    headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  let permChanged = res.headers?.get('X-Perm-Changed') === '1';
  let data: unknown = null;
  try {
    data = await res.json();
  } catch {
    /* 没有正文 */
  }
  if (!res.ok) {
    const { code, message, ...extra } = (data ?? {}) as Record<string, unknown>;
    delete extra.traceId;
    const err = new ApiError(res.status, typeof code === 'string' ? code : `HTTP_${res.status}`, typeof message === 'string' ? message : '', extra);
    if (err.code === 'PERM_CHANGED') permChanged = true;
    if (permChanged) window.dispatchEvent(new CustomEvent(PERM_CHANGED_EVENT));
    err.afterSignOut = gen !== sessionGen;
    if (res.status === 401 && !err.afterSignOut && !path.startsWith('/api/admin/auth/'))
      window.dispatchEvent(new CustomEvent(UNAUTHORIZED_EVENT, { detail: err.code }));
    throw err;
  }
  if (permChanged) window.dispatchEvent(new CustomEvent(PERM_CHANGED_EVENT));
  return data as T;
}

/**
 * 错误提示：按错误码取翻译（带 minutes、ip 等参数），没有对应翻译就用后端给的中文。
 * scope（crm-batch-b#1，遗留 资金 B2）：页面自己的说法先取 `<scope>.err.<码>`——同一个码各处意思不同（STATE_CHANGED 全局那条说的是员工，
 * 资金页传 'funds' 说的是资金单），没有再落回全局。
 */
export function errorText(t: TFunction, e: unknown, scope?: string): string {
  if (e instanceof ApiError) {
    const variant = typeof e.extra.reason === 'string' ? `_${e.extra.reason}` : '';
    // 后端带人数 n 的（ROLE_IN_USE）：按 count 取单复数（英文 member / members）
    const count = typeof e.extra.n === 'number' ? { count: e.extra.n } : {};
    // serverText（crm-async-dispatch#3）：后端原话，原因每次不一样的码（WITHDRAW_REFUND_BLOCKED）中文键写 {{serverText}} 照显示，英文键写通用说法
    const scoped = scope ? [`${scope}.err.${e.code}${variant}`, `${scope}.err.${e.code}`] : [];
    return t([...scoped, `err.${e.code}${variant}`, `err.${e.code}`], { ...e.extra, ...count, serverText: e.message, defaultValue: e.message || t('err.generic') });
  }
  return t('err.network');
}
