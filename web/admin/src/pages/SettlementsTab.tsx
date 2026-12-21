import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Input, Select, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { money } from './CommissionPage';

/**
 * 后台「佣金与日结 › 日结单」（第 5 批 B5-3，FY-05；接口写死 GET /api/admin/commission/settlements）。
 * 每个 IB 每个服务器日一张：服务器 00:20 起结前一天；已冻结的不动钱（解冻入账在 B5-8）。按日结时刻倒序、"加载更多"；统计卡 = 当前筛选合计。
 */
interface Row {
  id: number;
  serverDay: string;
  ibId: number;
  ibNo: string;
  ibName: string | null;
  status: string;
  items: number;
  deals: number;
  lots: string;
  amount: string;
  lateDeals: number;
  repaid: string;
  fundTxNo: string | null;
  settledAtUtc: string;
}

interface Page {
  items: Row[];
  total: number;
  size: number;
  next: string | null;
  stats: { settlements: number; amount: string; frozen: number };
}

interface Filter {
  from: string;
  to: string;
  ibNo: string;
  status: string;
}

const EMPTY: Filter = { from: '', to: '', ibNo: '', status: '' };

export function SettlementsTab() {
  const { t } = useTranslation();
  const me = useMe();
  const [draft, setDraft] = useState<Filter>(EMPTY);
  const [filter, setFilter] = useState<Filter>(EMPTY);
  const [rows, setRows] = useState<Row[]>([]);
  const [total, setTotal] = useState(0);
  const [stats, setStats] = useState<Page['stats'] | null>(null);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const canView = can(me, 'FY-05');

  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      if (after) qs.set('after', after);
      if (filter.from) qs.set('from', filter.from);
      if (filter.to) qs.set('to', filter.to);
      if (filter.ibNo.trim()) qs.set('ibNo', filter.ibNo.trim());
      if (filter.status) qs.set('status', filter.status);
      const p = await api<Page>(`/api/admin/commission/settlements?${qs.toString()}`);
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setTotal(p.total);
      setStats(p.stats);
      setNext(p.next);
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setLoading(false);
    }
  }, [canView, filter, t]);

  useEffect(() => { void load(); }, [load]);

  if (!canView) return <Alert type="error" showIcon message={t('err.FORBIDDEN')} />;

  const field = (k: 'from' | 'to' | 'ibNo', label: string, placeholder?: string) => (
    <Input aria-label={label} placeholder={placeholder ?? label} style={{ width: 150 }} value={draft[k]}
      onChange={(e) => setDraft({ ...draft, [k]: e.target.value })} onPressEnter={() => setFilter(draft)} />
  );

  const cols = [
    { title: t('comm.serverDay'), dataIndex: 'serverDay', key: 'serverDay', className: 'dl-nowrap' },
    { title: t('comm.ib'), key: 'ib', render: (_: unknown, r: Row) => `${r.ibNo}${r.ibName ? ` · ${r.ibName}` : ''}` },
    { title: t('settle.deals'), dataIndex: 'deals', key: 'deals', className: 'num dl-nowrap' },
    { title: t('comm.lots'), dataIndex: 'lots', key: 'lots', className: 'num dl-nowrap' },
    { title: t('comm.amount'), key: 'amount', className: 'num dl-nowrap', render: (_: unknown, r: Row) => money(r.amount) },
    { title: t('comm.status'), key: 'status', className: 'dl-nowrap', render: (_: unknown, r: Row) => (
      <Space size={4}>
        <Tag color={r.status === 'FROZEN' ? 'red' : 'green'}>{t(`settle.statuses.${r.status}`, { defaultValue: r.status })}</Tag>
        {r.lateDeals > 0 && <Tag color="orange">{t('settle.late', { n: r.lateDeals })}</Tag>}
      </Space>
    ) },
    { title: t('settle.repaid'), key: 'repaid', className: 'num dl-nowrap', render: (_: unknown, r: Row) => (r.repaid === '0.00' ? '—' : money(r.repaid)) },
    { title: t('settle.fundTx'), key: 'fundTx', className: 'dl-nowrap', render: (_: unknown, r: Row) => r.fundTxNo ?? '—' },
    { title: t('settle.settledAt'), key: 'settledAt', className: 'dl-nowrap', render: (_: unknown, r: Row) => r.settledAtUtc.replace('T', ' ') },
  ];

  return (
    <>
      <h1>{t('settle.title')}</h1>
      <p className="muted">{t('settle.sub')}</p>
      {error && <Alert type="error" showIcon message={error} />}
      <Space style={{ marginBottom: 12 }} wrap>
        {field('from', t('comm.from'), 'YYYY-MM-DD')}
        {field('to', t('comm.to'), 'YYYY-MM-DD')}
        {field('ibNo', t('comm.ibNo'))}
        <Select aria-label={t('comm.status')} style={{ width: 130 }} value={draft.status} onChange={(v) => setDraft({ ...draft, status: v })}
          options={[{ value: '', label: t('settle.allStatus') }, { value: 'CREDITED', label: t('settle.statuses.CREDITED') },
            { value: 'FROZEN', label: t('settle.statuses.FROZEN') }]} />
        <Button type="primary" onClick={() => setFilter(draft)}>{t('comm.search')}</Button>
        <Button onClick={() => { setDraft(EMPTY); setFilter(EMPTY); }}>{t('comm.reset')}</Button>
      </Space>
      <Space style={{ marginBottom: 12 }} wrap size={24} data-testid="settle-stats">
        <span>{t('settle.statCount')}：<b>{stats ? stats.settlements.toLocaleString('en-US') : '—'}</b></span>
        <span>{t('settle.statAmount')}：<b>{stats ? money(stats.amount) : '—'}</b></span>
        <span>{t('settle.statFrozen')}：<b>{stats ? stats.frozen.toLocaleString('en-US') : '—'}</b></span>
      </Space>
      <Table<Row> rowKey="id" size="small" loading={loading} dataSource={rows} columns={cols} pagination={false} scroll={{ x: true }}
        locale={{ emptyText: t('settle.empty') }} />
      <div className="dl-foot">
        <span>{t('comm.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading}>{t('comm.more')}</Button>}
      </div>
    </>
  );
}
