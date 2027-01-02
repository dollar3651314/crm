import { useCallback, useEffect, useState } from 'react';
import { api } from './api';
import { useLatestRequest } from './useLatestRequest';
import { MT5_ACCOUNT_LIMIT_DEFAULT, MT5_PASSWORD_MAX, MT5_PASSWORD_MIN } from './config/limits';

// 门户交易账号页的数据（第 2 批 B2-3 / B2-4 / CU-08 的门户接口，后端 tradeacct.web.PortalAccountsController、PortalLeverageController）。
// 字段照后端原样：门户回应里没有 MT5 组名、开户单号、改杠杆单号、自增 id（编号泄露契约测试管着），前端也不拼这些。

/** GET /api/portal/accounts/types 的一项：我方账号类型码、中英文名、可选杠杆档位（没有 MT5 组） */
export interface AccountType {
  code: string;
  nameZh: string;
  nameEn: string;
  tiers: number[];
}

/** GET /api/portal/accounts 的 accounts 一项（mt_account 快照） */
export interface Account {
  login: number;
  type: string | null;
  typeNameZh: string | null;
  typeNameEn: string | null;
  leverage: number | null;
  balance: number | string | null;
  credit: number | string | null;
  /** crm-mt5-sync-guard#1：同步时在 MT5 找不到这个账号 → true，balance、credit 为 null，页面显示"未同步 / 取不到"（不把旧快照当真）；老后端没有这个字段 */
  unsynced?: boolean;
  /** ACTIVE 正常；别的值都按"已停用"显示 */
  status: string | null;
  /** 开户时间（UTC，按服务器时区显示）；老账号可能没有 */
  openedAt: string | null;
  /** 净值、持仓笔数：打开页面时从 MT5 取（后端缓存 10 秒）；交易服务器连不上时都是 null（显示"—"），AC-15-03 */
  equity?: number | string | null;
  positions?: number | null;
  /** 界面改版 PR2 浮动盈亏 = 净值 − 余额 − 信用（同一次从 MT5 取的；取不到、未同步 → null，页面"—"）；老后端没有这个字段 */
  floatingPl?: number | string | null;
  /** 上面两个数取到的时刻（UTC） */
  liveAt?: string | null;
}

/** 开户单状态：SENDING 发送中、UNKNOWN 状态不明、MANUAL 待人工、DONE 已开户、REFUSED 未成功（MT5 拒绝 / 人工作废） */
export type OpenStatus = 'SENDING' | 'UNKNOWN' | 'MANUAL' | 'DONE' | 'REFUSED';

/** GET /api/portal/accounts 的 orders 一项（客户自己的开户单，最近 20 张；message 是后端的中文说明，前端按 status 自己翻） */
export interface OpenOrder {
  type: string | null;
  typeNameZh: string | null;
  typeNameEn: string | null;
  status: OpenStatus | string;
  login: number | null;
  createdAt: string | null;
  /** 没成功的原因分类（只有 REFUSED 有）：MT5_REFUSED 交易服务器拒绝、GATEWAY 连不上、VOID 客服核对后作废 */
  failReason?: 'MT5_REFUSED' | 'GATEWAY' | 'VOID' | string | null;
}

export interface AccountsView {
  accounts: Account[];
  orders: OpenOrder[];
  /** 开户暂停：人工开关，或交易服务器连不上（AC-03-06） */
  paused: boolean;
  /** MT5 服务器名（配置项）；没配是 null，页面不显示这一行 */
  serverName: string | null;
  /** 每人最多几个交易账号（后台系统参数，crm-proto-gap#1 第 4 项）；老回应没有时按默认 5 */
  accountLimit?: number;
}

/** 改杠杆单状态：PENDING 待审、APPROVED 已通过待发、SENDING 发送中、UNKNOWN 不明、MANUAL 待人工、DONE、REFUSED、REJECTED、WITHDRAWN */
export interface LeverageOrder {
  login: number;
  from: number;
  to: number;
  status: string;
  createdAt: string | null;
  finishedAt: string | null;
  /** 没改成的原因分类（只有 REFUSED 有，AC-15-06）：MT5_REFUSED 交易服务器拒绝、MANUAL 客服核对后标失败 */
  failReason?: 'MT5_REFUSED' | 'MANUAL' | string | null;
  /** 客服驳回时写的原因（只有 REJECTED 有，AC-15-04 b） */
  rejectReason?: string | null;
  /** 待审且还没人领取：可以撤回（AC-15-53 a） */
  withdrawable?: boolean;
  /** 待审但客服已领取：撤回按钮灰、写"客服已在处理"（AC-15-53 b） */
  reviewing?: boolean;
}

/** POST /api/portal/accounts 的回应 */
export interface OpenResult {
  status: 'DONE' | 'UNKNOWN' | 'REFUSED' | string;
  login: number | null;
}

/** POST /api/portal/leverage 的回应：档内 PROCESSING（直接改），档外 PENDING（等审核） */
export interface LeverageResult {
  from: number;
  to: number;
  status: 'PROCESSING' | 'PENDING' | string;
}

/** 还没结论的开户单（占名额、页面上显示"处理中"） */
export const OPEN_IN_PROGRESS: readonly string[] = ['SENDING', 'UNKNOWN', 'MANUAL'];
/** 还没结束的改杠杆单（同一账号同时只能有一张，后端 LEVERAGE_PENDING） */
export const LEVERAGE_IN_PROGRESS: readonly string[] = ['PENDING', 'APPROVED', 'SENDING', 'UNKNOWN', 'MANUAL'];
/** 有处理中的单时多久自动刷新一次（毫秒）；也有"刷新"按钮 */
export const AUTO_REFRESH_MS = 30_000;

/** 名额：正常账号 + 还没结论的开户单（和后端 MtOpenService.accountsInUse 同一口径；已停用的不算） */
export function slotsInUse(v: AccountsView): number {
  return v.accounts.filter((a) => a.status === 'ACTIVE').length + v.orders.filter((o) => OPEN_IN_PROGRESS.includes(o.status)).length;
}

/** 当前的账号上限（接口回的；没有按默认） */
export function limitOf(v: AccountsView): number {
  return typeof v.accountLimit === 'number' && v.accountLimit > 0 ? v.accountLimit : MT5_ACCOUNT_LIMIT_DEFAULT;
}

export function atLimit(v: AccountsView): boolean {
  return slotsInUse(v) >= limitOf(v);
}

/**
 * "开 MT5 账号"按钮灰不灰：暂停或名额满。开户单还在处理（发送中 / 不明 / 待人工）时照样能再开——
 * 需求 03 第 3.7 节"状态不明时客户再开一个：允许；状态不明的单占一个名额"（推断，S-Q17），后端也允许；处理中的单已经算进名额。
 */
export function openBlocked(v: AccountsView): boolean {
  return v.paused || atLimit(v);
}

/**
 * 改杠杆要不要先弹"保证金会变化"确认框（R-15-03、AC-15-03）：有持仓要；持仓数没取到（交易服务器连不上）也要——
 * 取不到时按"可能有持仓"处理（最保守）。确定没有持仓（0）才直接提交。
 */
export function needsMarginConfirm(a: Pick<Account, 'positions'>): boolean {
  return a.positions === null || a.positions === undefined || a.positions > 0;
}

/** 每个登录号还没结束的那张改杠杆单（最新的在前，取第一张） */
export function pendingLeverage(orders: LeverageOrder[]): Map<number, LeverageOrder> {
  const m = new Map<number, LeverageOrder>();
  for (const o of orders) if (LEVERAGE_IN_PROGRESS.includes(o.status) && !m.has(o.login)) m.set(o.login, o);
  return m;
}

/** 档内 = 这个账号类型的档位里有它（后端 MtLeverageService.withinTier）；类型看不到（隐藏或没有类型）时返回 null = 不知道 */
export function withinTier(types: AccountType[], typeCode: string | null, to: number): boolean | null {
  const t = typeCode ? types.find((x) => x.code === typeCode) : undefined;
  if (!t) return null;
  return t.tiers.includes(to);
}

/**
 * MT5 密码前端先拦（R-03-12、AC-03-09）：和后端 MtOpenService.passwordOk 一样——8～16 位、只许看得见的 ASCII（不含空格）、
 * 至少 1 个字母和 1 位数字。返回问题键（null = 没问题）。
 */
export function mt5PasswordProblem(p: string): 'length' | 'chars' | 'mix' | null {
  if (p.length < MT5_PASSWORD_MIN || p.length > MT5_PASSWORD_MAX) return 'length';
  for (let i = 0; i < p.length; i++) {
    const c = p.charCodeAt(i);
    if (c <= 0x20 || c >= 0x7f) return 'chars';
  }
  if (!/[A-Za-z]/.test(p) || !/[0-9]/.test(p)) return 'mix';
  return null;
}

/** 类型名按界面语言；没有就用类型码（英文界面先用类型码、最后才用中文名，crm-regression-fix-b#1 第 17 项）；都没有写"—" */
export function typeName(o: { type: string | null; typeNameZh: string | null; typeNameEn: string | null }, zh: boolean): string {
  return (zh ? o.typeNameZh || o.typeNameEn || o.type : o.typeNameEn || o.type || o.typeNameZh) || '—';
}

/** 金额显示两位小数（后端是 BigDecimal，JSON 里可能是数字或字符串）；没有写"—" */
export function money(v: number | string | null | undefined): string {
  if (v === null || v === undefined || v === '') return '—';
  const n = Number(v);
  if (!Number.isFinite(n)) return String(v);
  return n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

/** 读交易账号页要的三份数据：账号 + 开户单 + 暂停开关 + 服务器名、可选账号类型、改杠杆单。有处理中的单时每 30 秒自动重读 */
export function useAccounts() {
  const [view, setView] = useState<AccountsView | null>(null);
  const [types, setTypes] = useState<AccountType[]>([]);
  const [lev, setLev] = useState<LeverageOrder[]>([]);
  const [error, setError] = useState<unknown>(null);
  const [loading, setLoading] = useState(false);
  const latest = useLatestRequest();
  // 只认最后一次（每 30 秒自动重读、手动重读、进页那次可能同时在途；卸载后 hook 自己作废）——crm-latest-request#3 审查 #45 🟡B①，原来只有卸载标志
  const load = useCallback(async () => {
    const live = latest.begin();
    setLoading(true);
    try {
      const [v, t, l] = await Promise.all([
        api<AccountsView>('/api/portal/accounts'),
        api<{ items: AccountType[] }>('/api/portal/accounts/types'),
        api<{ orders: LeverageOrder[] }>('/api/portal/leverage'),
      ]);
      if (!live()) return;
      setView({ accounts: v.accounts ?? [], orders: v.orders ?? [], paused: Boolean(v.paused), serverName: v.serverName || null, accountLimit: typeof v.accountLimit === 'number' ? v.accountLimit : undefined });
      setTypes(t.items ?? []);
      setLev(l.orders ?? []);
      setError(null);
    } catch (e) {
      if (live()) setError(e);
    } finally {
      if (live()) setLoading(false);
    }
  }, [latest]);
  useEffect(() => {
    void load();
  }, [load]);
  const busy = Boolean(view && (view.orders.some((o) => OPEN_IN_PROGRESS.includes(o.status)) || lev.some((o) => LEVERAGE_IN_PROGRESS.includes(o.status))));
  useEffect(() => {
    if (!busy) return;
    const timer = setInterval(() => void load(), AUTO_REFRESH_MS);
    return () => clearInterval(timer);
  }, [busy, load]);
  return { view, types, lev, error, loading, reload: load };
}
