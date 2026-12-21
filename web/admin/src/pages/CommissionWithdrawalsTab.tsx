import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Input, Select, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { money } from './CommissionPage';

/**
 * 后台「佣金与日结 › 提佣单」（第 5 批 B5-4，SP-07；接口写死 GET /api/admin/commission/withdrawals）。
 * 每笔提佣都走审批中心（类型 CWD），这里只列单、按状态和 IB 客户号筛；核对和通过 / 驳回在审批单详情里做。按建单时间倒序、"加载更多"。
 */
interface Row { id: number; txNo: string; ibNo: string; ibName: string | null; status: string; amount: string; createdAt: string; updatedAt: string }
interface Page { items: Row[]; total: number; size: number; next: string | null }
interface Filter { ibNo: string; status: string }
const EMPTY: Filter = { ibNo: '', status: '' };
const COLOR: Record<string, string> = { PENDING: 'gold', DONE: 'green', REJECTED: 'red', WITHDRAWN: 'default' };

export function CommissionWithdrawalsTab() {
  const { t } = useTranslation();
  const me = useMe();
  const [draft, setDraft] = useState<Filter>(EMPTY);
  const [filter, setFilter] = useState<Filter>(EMPTY);
  const [rows, setRows] = useState<Row[]>([]);
  const [total, setTotal] = useState(0);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const canView = can(me, 'SP-07');

  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      if (after) qs.set('after', after);
      if (filter.ibNo.trim()) qs.set('ibNo', filter.ibNo.trim());
      if (filter.status) qs.set('status', filter.status);
      const p = await api<Page>(`/api/admin/commission/withdrawals?${qs.toString()}`);
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setTotal(p.total);
      setNext(p.next);
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setLoading(false);
    }
  }, [canView, filter, t]);

  useEffect(() => { void load(); }, [load]);

  if (!canView) return <Alert type="error" showIcon message={t('err.FORBIDDEN')} />;

  const cols = [
    { title: t('cwd.txNo'), dataIndex: 'txNo', key: 'txNo', className: 'dl-nowrap' },
    { title: t('comm.ib'), key: 'ib', render: (_: unknown, r: Row) => `${r.ibNo}${r.ibName ? ` · ${r.ibName}` : ''}` },
    { title: t('comm.amount'), key: 'amount', className: 'num dl-nowrap', render: (_: unknown, r: Row) => money(r.amount) },
    { title: t('comm.status'), key: 'status', className: 'dl-nowrap',
      render: (_: unknown, r: Row) => <Tag color={COLOR[r.status]}>{t(`cwd.st.${r.status}`, { defaultValue: r.status })}</Tag> },
    { title: t('cwd.at'), key: 'at', className: 'dl-nowrap', render: (_: unknown, r: Row) => r.createdAt.replace('T', ' ').slice(0, 19) },
  ];

  return (
    <>
      <h1>{t('cwd.listTitle')}</h1>
      <p className="muted">{t('cwd.listSub')}</p>
      {error && <Alert type="error" showIcon message={error} />}
      <Space style={{ marginBottom: 12 }} wrap>
        <Input aria-label={t('comm.ibNo')} placeholder={t('comm.ibNo')} style={{ width: 150 }} value={draft.ibNo}
          onChange={(e) => setDraft({ ...draft, ibNo: e.target.value })} onPressEnter={() => setFilter(draft)} />
        <Select aria-label={t('comm.status')} style={{ width: 130 }} value={draft.status} onChange={(v) => setDraft({ ...draft, status: v })}
          options={[{ value: '', label: t('settle.allStatus') }, ...['PENDING', 'DONE', 'REJECTED', 'WITHDRAWN'].map((s) => ({ value: s, label: t(`cwd.st.${s}`) }))]} />
        <Button type="primary" onClick={() => setFilter(draft)}>{t('comm.search')}</Button>
        <Button onClick={() => { setDraft(EMPTY); setFilter(EMPTY); }}>{t('comm.reset')}</Button>
      </Space>
      <Table<Row> rowKey="id" size="small" loading={loading} dataSource={rows} columns={cols} pagination={false} scroll={{ x: true }}
        locale={{ emptyText: t('cwd.none') }} />
      <div className="dl-foot">
        <span>{t('comm.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading}>{t('comm.more')}</Button>}
      </div>
    </>
  );
}
