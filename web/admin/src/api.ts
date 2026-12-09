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
}

/** 已登录的页面里任何接口回 401（会话失效、过期、空闲）时发这个事件，登录门禁据此带着原页地址去登录页 */
export const UNAUTHORIZED_EVENT = 'crm:unauthorized';

/** 调后台接口：有 body 就 POST JSON；会话在 HttpOnly Cookie 里，页面拿不到令牌 */
export async function api<T>(path: string, body?: unknown): Promise<T> {
  const res = await fetch(path, {
    method: body === undefined ? 'GET' : 'POST',
    credentials: 'same-origin',
    headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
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
    if (res.status === 401 && !path.startsWith('/api/admin/auth/')) window.dispatchEvent(new CustomEvent(UNAUTHORIZED_EVENT, { detail: err.code }));
    throw err;
  }
  return data as T;
}

/** 错误提示：按错误码取翻译（带 minutes、ip 等参数），没有对应翻译就用后端给的中文 */
export function errorText(t: TFunction, e: unknown): string {
  if (e instanceof ApiError) {
    const variant = typeof e.extra.reason === 'string' ? `_${e.extra.reason}` : '';
    return t([`err.${e.code}${variant}`, `err.${e.code}`], { ...e.extra, defaultValue: e.message || t('err.generic') });
  }
  return t('err.network');
}
