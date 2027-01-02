import { useEffect, useState } from 'react';
import { Button } from 'antd';
import { useTranslation } from 'react-i18next';
import { api } from '../api';

/**
 * 门户 IB 首页概览（界面改版 PR2，《改版需求说明-后端展示项》第 3 节，原型 B）：GET /api/portal/ib/overview 一次给
 * 近 14 天每日佣金（折线 + 合计）、名下交易账号、本月入金（净入金，一个客户只算一次）、本月手数（较上月同期）、本月佣金（已结算 + 待结算）。
 * 数都是后端按服务器日算好的；不是 IB 后端回 404（这页只有 IB 进得来）。取不到写"—"和"加载失败，点刷新重试"。
 */
export interface IbOverview {
  monthCommission: string;
  daily: { serverDay: string; amount: string }[];
  sum14: string;
  monthDeposit: string;
  depositCustomers: number;
  lots: string;
  lotsPrev: string;
  lotsChangePct: string | null;
  accountCount: number;
  snapshotAt: string;
}

export function fmt(v: string | null | undefined): string {
  if (v === null || v === undefined || v === '') return '—';
  const n = Number(v);
  return Number.isFinite(n) ? n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 }) : v;
}

/** 14 天折线的路径（0～100 × 0～40）：全 0 时画在底线上 */
export function linePath(vals: number[]): string {
  if (vals.length < 2) return '';
  const hi = Math.max(0, ...vals) || 1;
  return vals.map((v, i) => `${i ? 'L' : 'M'}${((100 * i) / (vals.length - 1)).toFixed(2)},${(38 - (34 * Math.max(0, v)) / hi).toFixed(2)}`).join('');
}

export function IbOverviewCards() {
  const { t } = useTranslation();
  const [d, setD] = useState<IbOverview | null>(null);
  const [failed, setFailed] = useState(false);
  const [n, setN] = useState(0);
  useEffect(() => {
    let alive = true;
    setFailed(false);
    api<IbOverview>('/api/portal/ib/overview').then(
      (x) => alive && setD(x),
      () => {
        if (!alive) return;
        setD(null);
        setFailed(true);
      },
    );
    return () => {
      alive = false;
    };
  }, [n]);
  const v = (x: string | undefined) => (d ? fmt(x) : '—');
  const pct = d?.lotsChangePct;
  const pn = pct === null || pct === undefined ? NaN : Number(pct);
  const chg = !Number.isFinite(pn) ? '—' : `${pn > 0 ? '▲' : pn < 0 ? '▼' : ''} ${Math.abs(pn).toFixed(1)}%`.trim();
  return (
    <section className="ib-ov" data-testid="ib-overview">
      <div className="ib-ov-h">
        <span className="muted">
          {failed ? t('ibOv.failed') : d ? t('ibOv.asOf', { at: d.snapshotAt.slice(0, 5) }) : '…'}
        </span>
        <Button size="small" onClick={() => setN((x) => x + 1)} data-testid="ib-ov-refresh">{t('ibOv.refresh')}</Button>
      </div>
      <div className="ib-ov-trend" data-testid="ib-ov-trend">
        <div className="muted">{t('ibOv.daily')}</div>
        {d && d.daily.length >= 2 ? (
          <svg viewBox="0 0 100 40" preserveAspectRatio="none" role="img" aria-label={t('ibOv.dailyAria', { v: fmt(d.sum14) })}>
            <path d={linePath(d.daily.map((x) => Number(x.amount) || 0))} />
          </svg>
        ) : (
          <div className="ib-ov-empty">—</div>
        )}
        <div className="ib-ov-trend-f">
          <span className="muted">{d ? `${d.daily[0]?.serverDay.slice(5) ?? ''} ~ ${d.daily[d.daily.length - 1]?.serverDay.slice(5) ?? ''}` : ''}</span>
          <span>{t('ibOv.sum14', { v: v(d?.sum14) })}</span>
        </div>
      </div>
      <div className="ib-ov-grid">
        <div className="ib-ov-card" data-testid="ib-ov-accounts">
          <div className="muted">{t('ibOv.accounts')}</div>
          <b>{d ? d.accountCount : '—'}</b>
          <small className="muted">{t('ibOv.accountsNote')}</small>
        </div>
        <div className="ib-ov-card" data-testid="ib-ov-deposit">
          <div className="muted">{t('ibOv.deposit')}</div>
          <b className={d && Number(d.monthDeposit) < 0 ? 'neg' : ''}>{v(d?.monthDeposit)}</b>
          <small className="muted">{d ? t('ibOv.depositNote', { n: d.depositCustomers }) : 'USDT'}</small>
        </div>
        <div className="ib-ov-card" data-testid="ib-ov-lots">
          <div className="muted">{t('ibOv.lots')}</div>
          <b>{v(d?.lots)}</b>
          <small className="muted">
            {t('ibOv.vsLastMonth')} <span className={!Number.isFinite(pn) || pn === 0 ? '' : pn > 0 ? 'pos' : 'neg'} data-testid="ib-ov-lots-chg">{d ? chg : '—'}</span>
          </small>
        </div>
        <div className="ib-ov-card" data-testid="ib-ov-commission">
          <div className="muted">{t('ibOv.commission')}</div>
          <b>{v(d?.monthCommission)}</b>
          <small className="muted">{t('ibOv.commissionNote')}</small>
        </div>
      </div>
    </section>
  );
}
