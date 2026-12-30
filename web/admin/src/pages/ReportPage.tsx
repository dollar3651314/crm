import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { DataList, type DataListColumn, type FilterDef, type ListState } from '../components/DataList';
import { spanParams } from '../components/ListFilters';
import type { Page } from './listPaging';
import { can, useMe } from '../auth/me';
import { NoPermission } from './StaffPage';
import { PageHead } from '../components/PageHead';

interface ReportRow {
  serverDay: string;
  today: boolean;
  registrations: number;
  kycApproved: number;
  firstDeposits: number;
  depositTotal: string;
  withdrawTotal: string | null;
  netDeposit: string;
  lots: string | null;
  commission: string | null;
}

interface Stats {
  registrations: number;
  depositTotal: string;
  withdrawTotal: string | null;
  netDeposit: string;
  asOf: string;
}

type Filters = ListState;

const DEFAULTS: Filters = { sort: 'desc', size: 10 };
const CLEARED: Partial<Filters> = { span: undefined, from: undefined, to: undefined };

/** 金额千分位两位小数；null 是“还没有这一项”（出金、手数、佣金这一批）。 */
function money(v: string | null | undefined): string {
  if (v === null || v === undefined) return '—';
  const n = Number(v);
  if (!Number.isFinite(n)) return v;
  return n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

/** 后台「日报」（第 3 批 B3-7；L15 / FN-10）：服务器日一行，统计卡随列表一起返回，只有时间范围。 */
export function ReportPage() {
  const me = useMe();
  if (!can(me, 'ZJ-02')) return <NoPermission />;
  return <ReportList />;
}

function ReportList() {
  const { t } = useTranslation();
  const [asOf, setAsOf] = useState('');

  const url = (f: Filters, after: string | null) => {
    const qs = new URLSearchParams();
    qs.set('size', String(f.size));
    const sp = spanParams(f);
    for (const k of ['span', 'from', 'to'] as const) {
      const v = sp[k];
      if (v) qs.set(k, v);
    }
    if (after) qs.set('after', after);
    return `/api/admin/reports/daily?${qs.toString()}`;
  };

  const filters: FilterDef<Filters>[] = [{ kind: 'span', fallback: '30d' }];
  const columns: DataListColumn<ReportRow>[] = [
    { title: t('report.col.serverDay'), dataIndex: 'serverDay', key: 'serverDay', render: (_: unknown, r: ReportRow) => (
      <span>{r.serverDay}{r.today && <span className="subtle"> {t('report.today')}</span>}</span>
    ) },
    { title: t('report.col.registrations'), dataIndex: 'registrations', key: 'registrations' },
    { title: t('report.col.kycApproved'), dataIndex: 'kycApproved', key: 'kycApproved' },
    { title: t('report.col.firstDeposits'), dataIndex: 'firstDeposits', key: 'firstDeposits' },
    { title: t('report.col.depositTotal'), dataIndex: 'depositTotal', key: 'depositTotal', render: (_: unknown, r: ReportRow) => money(r.depositTotal) },
    { title: t('report.col.withdrawTotal'), dataIndex: 'withdrawTotal', key: 'withdrawTotal', render: (_: unknown, r: ReportRow) => money(r.withdrawTotal) },
    { title: t('report.col.netDeposit'), dataIndex: 'netDeposit', key: 'netDeposit', render: (_: unknown, r: ReportRow) => money(r.netDeposit) },
    { title: t('report.col.lots'), dataIndex: 'lots', key: 'lots', render: (_: unknown, r: ReportRow) => money(r.lots) },
    { title: t('report.col.commission'), dataIndex: 'commission', key: 'commission', render: (_: unknown, r: ReportRow) => money(r.commission) },
  ];

  return (
    <>
      <PageHead><h1>{t('report.title')}</h1></PageHead>
      <p className="hint" data-testid="report-asof">{t('report.sub', { asOf: asOf || '--:--:--' })}</p>
      <DataList<ReportRow, Stats, Filters>
        id="report"
        url={url}
        defaults={DEFAULTS}
        cleared={CLEARED}
        filters={filters}
        columns={columns}
        rowKey={(r) => r.serverDay}
        scoped
        onData={(d: Page<ReportRow, Stats>) => setAsOf(d.stats?.asOf ?? '')}
        kpis={(s) => [
          { id: 'registrations', k: t('report.kpi.registrations'), v: s.registrations },
          { id: 'depositTotal', k: t('report.kpi.depositTotal'), v: money(s.depositTotal) },
          { id: 'withdrawTotal', k: t('report.kpi.withdrawTotal'), v: money(s.withdrawTotal) },
          { id: 'netDeposit', k: t('report.kpi.netDeposit'), v: money(s.netDeposit) },
        ]}
        empty={{ title: t('report.empty'), desc: t('report.emptyDesc') }}
        tableClassName="report-table"
        card={{
          className: 'report-card',
          testId: 'report-card',
          listClassName: 'report-cards',
          listTestId: 'report-cards',
          render: (r) => (
            <>
              <div><b>{r.serverDay}</b>{r.today && <span className="subtle"> {t('report.today')}</span>}</div>
              <div className="subtle">{t('report.col.registrations')} {r.registrations} · {t('report.col.firstDeposits')} {r.firstDeposits}</div>
              <div>{t('report.col.depositTotal')} {money(r.depositTotal)} · {t('report.col.netDeposit')} {money(r.netDeposit)}</div>
            </>
          ),
        }}
      />
      <p className="hint" data-testid="report-note">{t('report.note')}</p>
    </>
  );
}
