import { api } from './api';

/**
 * 门户资金记录（L16，crm-funds-list#1）：GET /api/portal/fund-records（PortalFundRecordsController）。
 * 资金记录页和入金页"最近入金"共用。接口不给单号、自增 id（C162），金额是两位小数的字符串（出金、钱包 → MT5 为负）。
 */
export type FundKind = 'DEPOSIT' | 'WITHDRAW' | 'TRANSFER' | 'ADJUSTMENT';
export const FUND_KINDS: FundKind[] = ['DEPOSIT', 'WITHDRAW', 'TRANSFER', 'ADJUSTMENT'];
export type FundState = 'DONE' | 'IN_PROGRESS' | 'PARTIAL' | 'FAILED' | 'REJECTED' | 'PAY_FAILED' | 'CANCELLED' | 'REVERSED';
export const FUND_STATES: FundState[] = ['DONE', 'IN_PROGRESS', 'PARTIAL', 'FAILED', 'REJECTED', 'PAY_FAILED', 'CANCELLED', 'REVERSED'];

export interface FundRecord {
  kind: FundKind;
  type: string;
  status: string;
  state: FundState;
  amount: string;
  login: number | null;
  toLogin: number | null;
  chain: string | null;
  note: string | null;
  createdAt: string;
  /** 入金：TopUP 给的原始金额（实付，和入金邮件、站内信同一个数）；和入账一样时后端不给（crm-usdt-wording#1） */
  paidAmount?: string | null;
  /** 入金、出金的链上交易哈希（crm-proto-gap-2 H1；入金是 TopUP 回调的 txid，出金是付款的哈希）；没有时后端不给 */
  txHash?: string | null;
  /** 互转父单"处理中"、第二段财务标失败钱还冻着等日对账时为 true（资金第 14 条，和划转页同一个 checking）；不是时后端不给 */
  checking?: boolean;
}

export interface FundRecordsPage {
  items: FundRecord[];
  total: number;
  truncated: boolean;
  stats: { count: number; depositSum: string; depositCount: number; withdrawSum: string; withdrawCount: number; net: string; from?: string | null; to?: string };
}

export function fundRecordsUrl(p: { span?: string; from?: string; to?: string; kind?: string; state?: string; q?: string }): string {
  const qs = new URLSearchParams();
  for (const k of ['span', 'from', 'to', 'kind', 'state', 'q'] as const) {
    const v = p[k];
    if (v) qs.set(k, v);
  }
  const s = qs.toString();
  return `/api/portal/fund-records${s ? `?${s}` : ''}`;
}

export const loadFundRecords = (p: Parameters<typeof fundRecordsUrl>[0]) => api<FundRecordsPage>(fundRecordsUrl(p));

/** 金额加千分位，保留后端给的两位小数（不经浮点）；正数带 + */
export function signedMoney(v: string): string {
  const neg = v.startsWith('-');
  const body = neg ? v.slice(1) : v;
  const [int, dec = '00'] = body.split('.');
  const grouped = int.replace(/\B(?=(\d{3})+(?!\d))/g, ',');
  return `${neg ? '-' : Number(body) === 0 ? '' : '+'}${grouped}.${dec}`;
}

/** 时间到秒（接口给的是服务器写的 UTC 时刻，和划转、出金记录同一种写法） */
export function atSecond(v: string | null | undefined): string {
  if (!v) return '—';
  return v.replace('T', ' ').replace(/\.\d+$/, '').slice(0, 19);
}
