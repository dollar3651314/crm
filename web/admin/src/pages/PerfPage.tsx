import { useEffect, useState } from 'react';
import { Alert, DatePicker, Table } from 'antd';
import dayjs, { type Dayjs } from 'dayjs';
import { useTranslation } from 'react-i18next';
import { api } from '../api';
import { can, useMe } from '../auth/me';
import { NoPermission } from './StaffPage';
import { Kpis } from '../components/ListBits';
import { PageHead } from '../components/PageHead';

/** GET /api/admin/perf/board：一个服务器日的业绩（第 5 批 B5-9；XS-01） */
interface PerfRow {
  salesId: number | null;
  salesName: string | null;
  teams: string[];
  deposit: string;
  withdraw: string;
  netDeposit: string;
  lots: string;
  newAccounts: number;
  firstDeposits: number;
}
interface Totals {
  deposit: string;
  withdraw: string;
  netDeposit: string;
  lots: string;
  newAccounts: number;
  firstDeposits: number;
}
interface Board {
  day: string;
  today: boolean;
  asOf: string | null;
  snapshot: boolean;
  scope: 'ALL' | 'TEAM' | 'OWN';
  totals: Totals;
  rows: PerfRow[];
}

function money(v: string): string {
  const n = Number(v);
  return Number.isFinite(n) ? n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 }) : v;
}

/**
 * 后台「业绩」（原型流程 ⑫ 第 5、6 步；说明书 R-12-09～R-12-12）：按服务器日看净入金、手数、新开户数（首次入金人数作参考）。
 * 销售看自己，主管看本团队（每人一行），运营看全部。今天显示"截至此刻"；前一天服务器 01:00 后出。
 */
export function PerfPage() {
  const me = useMe();
  if (!can(me, 'XS-01')) return <NoPermission />;
  return <PerfBoard />;
}

function PerfBoard() {
  const { t } = useTranslation();
  const [day, setDay] = useState<string | null>(null);
  const [board, setBoard] = useState<Board | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    let live = true;
    setError('');
    api<Board>(`/api/admin/perf/board${day ? `?day=${encodeURIComponent(day)}` : ''}`)
      .then((b) => live && setBoard(b))
      .catch((e: Error) => live && setError(e.message));
    return () => {
      live = false;
    };
  }, [day]);
  const kpis = board
    ? [
        { k: t('perf.net'), v: money(board.totals.netDeposit), id: 'net' },
        { k: t('perf.lots'), v: money(board.totals.lots), id: 'lots' },
        { k: t('perf.newAccounts'), v: String(board.totals.newAccounts), id: 'accounts' },
        { k: t('perf.ftd'), v: String(board.totals.firstDeposits), id: 'ftd' },
      ]
    : [];
  return (
    <>
      <PageHead className="ph">
        <h1>{t('menu.perf')}</h1>
        <DatePicker
          aria-label={t('perf.day')}
          allowClear
          value={day ? dayjs(day) : null}
          disabledDate={(d: Dayjs) => d.isAfter(dayjs(), 'day')}
          onChange={(d: Dayjs | null) => setDay(d ? d.format('YYYY-MM-DD') : null)}
          data-testid="perf-day"
        />
      </PageHead>
      <p className="hint" data-testid="perf-sub">
        {board ? (board.today ? t('perf.subToday', { asOf: board.asOf }) : t('perf.subDay', { day: board.day })) : ''}
        {board ? ` ${t(`perf.scope.${board.scope}`)}` : ''}
      </p>
      {error && <Alert type="error" showIcon message={error} data-testid="perf-error" style={{ marginBottom: 12 }} />}
      {board && !board.snapshot && <Alert type="info" showIcon message={t('perf.notReady')} data-testid="perf-not-ready" style={{ marginBottom: 12 }} />}
      {board && <Kpis items={kpis} />}
      {board && (
        <Table<PerfRow>
          className="perf-table"
          size="small"
          rowKey={(r) => String(r.salesId ?? 'pool')}
          dataSource={board.rows}
          pagination={false}
          scroll={{ x: 'max-content' }}
          locale={{ emptyText: t('perf.empty') }}
          columns={[
            { title: t('perf.sales'), key: 'sales', render: (_: unknown, r) => (r.salesId === null ? t('perf.pool') : r.salesName ?? `#${r.salesId}`) },
            { title: t('perf.team'), key: 'team', render: (_: unknown, r) => (r.teams.length ? r.teams.join('、') : '—') },
            { title: t('perf.deposit'), key: 'deposit', align: 'right', render: (_: unknown, r) => money(r.deposit) },
            { title: t('perf.withdraw'), key: 'withdraw', align: 'right', render: (_: unknown, r) => money(r.withdraw) },
            { title: t('perf.net'), key: 'net', align: 'right', render: (_: unknown, r) => <b>{money(r.netDeposit)}</b> },
            { title: t('perf.lots'), key: 'lots', align: 'right', render: (_: unknown, r) => money(r.lots) },
            { title: t('perf.newAccounts'), key: 'accounts', align: 'right', dataIndex: 'newAccounts' },
            { title: t('perf.ftd'), key: 'ftd', align: 'right', dataIndex: 'firstDeposits' },
          ]}
          summary={() =>
            board.rows.length > 1 ? (
              <Table.Summary.Row data-testid="perf-total">
                <Table.Summary.Cell index={0} colSpan={2}><b>{t('perf.total')}</b></Table.Summary.Cell>
                <Table.Summary.Cell index={2} align="right">{money(board.totals.deposit)}</Table.Summary.Cell>
                <Table.Summary.Cell index={3} align="right">{money(board.totals.withdraw)}</Table.Summary.Cell>
                <Table.Summary.Cell index={4} align="right"><b>{money(board.totals.netDeposit)}</b></Table.Summary.Cell>
                <Table.Summary.Cell index={5} align="right">{money(board.totals.lots)}</Table.Summary.Cell>
                <Table.Summary.Cell index={6} align="right">{board.totals.newAccounts}</Table.Summary.Cell>
                <Table.Summary.Cell index={7} align="right">{board.totals.firstDeposits}</Table.Summary.Cell>
              </Table.Summary.Row>
            ) : null
          }
        />
      )}
    </>
  );
}
