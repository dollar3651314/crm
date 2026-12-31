import type { TFunction } from 'i18next';
import { PASSWORD_MIN } from './config/limits';

/** 后端回的错误：{code, message, ...extra, traceId}（crm-app ApiExceptionHandler；Nginx 的 401 / 503 也是这个形状） */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
    readonly extra: Record<string, unknown> = {},
    readonly traceId: string | null = null,
  ) {
    super(message);
  }
  /** 这个请求发出之后客户点了退出（见 beginSignOut）：它回的 401 是退出造成的，不是会话过期 */
  afterSignOut = false;
}

/**
 * 会话代数（crm-portal-logout-race#1）：点退出时先 +1。退出前发出、退出后才回来的请求（换页时的未读数、KYC 状态……）
 * 会因为会话已删回 401——这不是"会话过期"，不发 UNAUTHORIZED_EVENT，免得把"已退出"盖成"登录已过期"。
 */
let sessionGen = 0;
export function beginSignOut(): void {
  sessionGen += 1;
}
/** 当前会话代数：不经 api() 发的请求（证件上传用 XHR）发出时记下，回 401 时比一比 */
export function sessionGeneration(): number {
  return sessionGen;
}

/** 已登录页面里接口回 401（会话过期、被踢）时发这个事件；外壳据此带着原页去登录页（方案 3 通用规则） */
export const UNAUTHORIZED_EVENT = 'crm-portal:unauthorized';

/** 调门户接口：有 body 就 POST JSON；会话在 HttpOnly Cookie 里，页面拿不到令牌 */
export async function api<T>(path: string, body?: unknown, init?: RequestInit): Promise<T> {
  const gen = sessionGen;
  const res = await fetch(path, {
    ...init,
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
    const { code, message, traceId, ...extra } = (data ?? {}) as Record<string, unknown>;
    const err = new ApiError(
      res.status,
      typeof code === 'string' ? code : `HTTP_${res.status}`,
      typeof message === 'string' ? message : '',
      extra,
      typeof traceId === 'string' ? traceId : null,
    );
    // 登录、注册、找回这些接口本身回 401 是"密码不对"，不是会话过期；/me 由守卫自己判断
    err.afterSignOut = gen !== sessionGen;
    if (res.status === 401 && !err.afterSignOut && !path.startsWith('/api/portal/auth/')) window.dispatchEvent(new CustomEvent(UNAUTHORIZED_EVENT));
    throw err;
  }
  return data as T;
}

/**
 * 发码被 429 拦时还要等几秒（retryAfter，向上取整；不是 429 或没给返回 0）。四个发码页面用它让"发送验证码"按钮进入同样的倒计时、置灰
 * （crm-regression-fix-a#1：冷却期内点发码只提示"操作太频繁"、按钮不显示倒计时）。
 */
export function cooldownSeconds(e: unknown): number {
  if (!(e instanceof ApiError) || e.status !== 429) return 0;
  const s = Number(e.extra.retryAfter);
  return Number.isFinite(s) && s > 0 ? Math.ceil(s) : 0;
}

/**
 * 发码按钮倒计时超过 120 秒时改按分钟显示（Amos 12-30 定：120 秒以内按秒倒计时，超过显示"约 N 分钟后可重发"，向上取整；
 * crm-regression-fix-a#1 #263 审查遗留）。返回 0 表示按秒显示
 */
export function waitMinutes(seconds: number): number {
  return seconds > 120 ? Math.ceil(seconds / 60) : 0;
}

/** 429 的"x 分钟"：retryAfter 秒向上取整成分钟（方案 3 通用规则：前端分不出是哪种限流，一律通用） */
export function retryMinutes(e: ApiError): number {
  const s = Number(e.extra.retryAfter);
  return Number.isFinite(s) && s > 0 ? Math.ceil(s / 60) : 1;
}

/**
 * 错误提示：按"接口场景 + 错误码"取翻译。scene 用来区分 503 LIMITER_UNAVAILABLE 在发码 / 提交时的两句话；
 * CODE_INVALID 按 reason 分三句。没有对应翻译就用通用句，不直接显示后端的中文（英文界面也要对）。
 */
export function errorText(t: TFunction, e: unknown, scene: 'code' | 'submit' | 'other' = 'other'): string {
  if (!(e instanceof ApiError)) return t('err.network');
  // #263 审查 🟡2：出金提交限次要讲清每分钟几次、被拒的也算
  if (e.code === 'WITHDRAW_RATE_LIMITED') return t('err.WITHDRAW_RATE_LIMITED', { limit: e.extra.limit ?? 3, minutes: retryMinutes(e) });
  // crm-a-batch#1#6：注册按来源地址限数，讲清是"这个网络注册太多"；一天的窗口超过 2 小时按小时说
  if (e.code === 'REGISTER_IP_LIMITED') {
    const m = retryMinutes(e);
    return m > 120 ? t('err.REGISTER_IP_LIMITED_hours', { hours: Math.ceil(m / 60) }) : t('err.REGISTER_IP_LIMITED', { minutes: m });
  }
  if (e.status === 429) return t('err.TOO_FREQUENT', { minutes: retryMinutes(e) });
  if (e.code === 'LIMITER_UNAVAILABLE') return t(scene === 'code' ? 'err.LIMITER_code' : 'err.LIMITER_submit');
  if (e.code === 'BUSY') return t('err.BUSY');
  if (e.status === 413) return t('err.REQUEST_TOO_LARGE');
  if (e.status >= 500) return t('err.server', { traceId: e.traceId ?? '—' });
  const variant = typeof e.extra.reason === 'string' ? `_${e.extra.reason}` : '';
  return t([`err.${e.code}${variant}`, `err.${e.code}`, 'err.generic'], { min: PASSWORD_MIN, ...e.extra });
}
