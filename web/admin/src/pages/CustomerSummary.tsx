import { useEffect, useState } from 'react';
import { Button } from 'antd';
import { useTranslation } from 'react-i18next';
import { api } from '../api';
import { Bidi } from '../safeText';
import { money } from './CommissionPage';

/**
 * 客户档案的新增展示项（界面改版 PR2，《改版需求说明-后端展示项》第 2 节）：累计出金、MT5 净值、风险与限制。
 * 单独一个接口 GET /api/admin/customers/{id}/summary（MT5 取数慢，不拖档案主体）；权限、数据范围同档案（KH-01，别人名下的 404），MT5 净值要 KH-15（没有就不回）。
 */

export interface RiskItem {
  kind: 'RESTRICTION' | 'DEBT' | 'WITHDRAW_PENDING';
  type?: string;
  reason?: string | null;
  since?: string;
  amount?: string;
  count?: number;
}

export interface CustomerSummary {
  withdrawTotal: string;
  mt5?: { count: number; missing: number; equity: string | null };
  risks: RiskItem[];
}

export type SummaryState = { data: CustomerSummary | null; failed: boolean; reload: () => void };

/** 档案取到以后才取（dep 是档案本身，null 时不取）；档案每次重取（dep 变了）都跟着重取；取不到时 failed（页面写"—"、风险卡写"加载失败，点刷新重试"） */
export function useCustomerSummary(id: number | string | undefined, dep: unknown): SummaryState {
  const [data, setData] = useState<CustomerSummary | null>(null);
  const [failed, setFailed] = useState(false);
  const [n, setN] = useState(0);
  useEffect(() => {
    if (id === undefined || dep === null || dep === undefined) return;
    let live = true;
    setFailed(false);
    api<CustomerSummary>(`/api/admin/customers/${id}/summary`)
      .then((x) => live && setData(x))
      .catch(() => {
        if (!live) return;
        setData(null);
        setFailed(true);
      });
    return () => {
      live = false;
    };
  }, [id, dep, n]);
  return { data, failed, reload: () => setN((x) => x + 1) };
}

/** 一排关键数字里新加的两格：累计出金、MT5 净值（有 KH-15 才有） */
export function summaryStats(t: (k: string, o?: Record<string, unknown>) => string, s: SummaryState): { id: string; k: string; v: string; d?: string }[] {
  const out: { id: string; k: string; v: string; d?: string }[] = [
    { id: 'withdraw-total', k: t('cust.sum.withdrawTotal'), v: s.data ? money(s.data.withdrawTotal) : '—', d: s.failed ? t('cust.sum.failed') : undefined },
  ];
  const m = s.data?.mt5;
  if (m) {
    out.push({
      id: 'mt5-equity',
      k: t('cust.sum.equity'),
      v: m.equity === null ? '—' : money(m.equity),
      d: m.missing > 0 ? t('cust.sum.missing', { n: m.missing }) : m.count > 0 ? t('cust.sum.live') : t('cust.sum.noAccount'),
    });
  }
  return out;
}

/** 风险与限制卡（右栏）：生效中的限制（类型、原因、从什么时候）、欠款、出金审批中；没有写"没有风险或限制" */
export function RiskCard({ s }: { s: SummaryState }) {
  const { t } = useTranslation();
  const line = (r: RiskItem) => {
    if (r.kind === 'RESTRICTION') return t('cust.sum.restriction', { type: t(`risk.types.${r.type}`, { defaultValue: r.type ?? '' }), since: r.since ?? '—' });
    if (r.kind === 'DEBT') return t('cust.sum.debt', { v: money(r.amount ?? '0') });
    return t('cust.sum.pending', { n: r.count ?? 0, v: money(r.amount ?? '0') });
  };
  return (
    <div className="card" data-testid="cust-risk">
      <h2>{t('cust.sum.riskTitle')}</h2>
      {s.failed ? (
        <p className="subtle">
          {t('cust.sum.failed')} <Button size="small" onClick={s.reload} data-testid="cust-risk-retry">{t('home.refresh')}</Button>
        </p>
      ) : !s.data ? (
        <p className="subtle">…</p>
      ) : s.data.risks.length === 0 ? (
        <p className="subtle" data-testid="cust-risk-none">{t('cust.sum.noRisk')}</p>
      ) : (
        <ul className="cust-risk">
          {s.data.risks.map((r, i) => (
            <li key={`${r.kind}-${r.type ?? ''}-${i}`} className={r.kind === 'RESTRICTION' ? 'bad' : 'warn'} data-testid="risk-item">
              <div>{line(r)}</div>
              {r.reason && <div className="subtle"><Bidi text={r.reason} /></div>}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
