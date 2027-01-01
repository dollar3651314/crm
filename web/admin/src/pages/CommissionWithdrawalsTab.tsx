import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Input, Select, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { money } from './CommissionPage';
import { DEFAULT_SPAN, ListEmpty, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, spanFiltered, useSpanState } from '../components/ListFilters';
import { PageHead } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 后台「佣金与日结 › 提佣单」（第 5 批 B5-4，SP-07；接口写死 GET /api/admin/commission/withdrawals）。
 * 每笔提佣都走审批中心（类型 CWD），这里只列单、按状态和 IB 客户号筛；核对和通过 / 驳回在审批单详情里做。按建单时间倒序、"加载更多"。
 */
interface Row { id: number; txNo: string; ibNo: string; ibName: string | null; status: string; amount: string; createdAt: string; updatedAt: string }
interface Page { items: Row[]; total: number; size: number; next: string | null; stats?: { from?: string | null; to?: string } }
interface Filter { ibNo: string; status: string }
const EMPTY: Filter = { ibNo: '', status: '' };
// APPROVED_WAITING：第 7 批 B7-2 ④（crm-batch-b#5）审批通过、恢复数据待确认，确认后自动执行
const COLOR: Record<string, string> = { PENDING: 'gold', APPROVED_WAITING: 'blue', DONE: 'green', REJECTED: 'red', WITHDRAWN: 'default' };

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
  const [range, setRange] = useState<{ from: string | null; to: string } | null>(null);
  // 第 6 批 B6-9d LB-2（AC-35-06 L7）：按申请时间，默认近 30 天、前端显式发（后端不带时间参数不筛）；记 sessionStorage（LB-6）
  const [span, setSpan] = useSpanState('commission.withdrawals');
  const tooLong = rangeTooLong(span);
  const canView = can(me, 'SP-07');
  const clearRows = () => { setRows([]); setTotal(0); setNext(null); setRange(null); };

  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    const live = after ? latest.join() : latest.begin();
    // 自定义超过 12 个月：前端拦，不发请求，不留上一次的行
    if (tooLong) {
      clearRows();
      setLoading(false); // 在途的旧请求作废了，它的 finally 不再清 loading，这里清
      return;
    }
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      if (after) qs.set('after', after);
      const sp = explicitSpanParams(span);
      for (const k of ['span', 'from', 'to'] as const) {
        const v = sp[k];
        if (v) qs.set(k, v);
      }
      if (filter.ibNo.trim()) qs.set('ibNo', filter.ibNo.trim());
      if (filter.status) qs.set('status', filter.status);
      const p = await api<Page>(`/api/admin/commission/withdrawals?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setTotal(p.total);
      setNext(p.next);
      setRange(p.stats?.to ? { from: p.stats.from ?? null, to: p.stats.to } : null);
    } catch (e) {
      // 第一页出错不留上一次的行和范围提示；"加载更多"出错保留已经显示的
      if (!live()) return;
      if (!after) clearRows();
      setError(errorText(t, e));
    } finally {
      if (live()) setLoading(false);
    }
    // span 是对象，按里面的值比
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [canView, filter, t, span.span, span.from, span.to, tooLong, latest]);

  useEffect(() => { void load(); }, [load]);

  if (!canView) return <Alert type="error" showIcon message={t('err.FORBIDDEN')} />;

  // 清除筛选 / 重置：输入框、状态和时间段一起回默认
  const clearFilters = () => { setDraft(EMPTY); setFilter(EMPTY); setSpan({}); };
  const filtered = !!(filter.ibNo.trim() || filter.status) || spanFiltered(span);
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
      <PageHead><h1>{t('cwd.listTitle')}</h1></PageHead>
      <p className="muted">{t('cwd.listSub')}</p>
      {error && <Alert type="error" showIcon message={error} />}
      <Space style={{ marginBottom: 12 }} wrap>
        <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />
        <Input aria-label={t('comm.ibNo')} placeholder={t('comm.ibNo')} style={{ width: 150 }} value={draft.ibNo}
          onChange={(e) => setDraft({ ...draft, ibNo: e.target.value })} onPressEnter={() => setFilter(draft)} />
        <Select aria-label={t('comm.status')} style={{ width: 130 }} value={draft.status} onChange={(v) => setDraft({ ...draft, status: v })}
          options={[{ value: '', label: t('settle.allStatus') }, ...['PENDING', 'APPROVED_WAITING', 'DONE', 'REJECTED', 'WITHDRAWN'].map((s) => ({ value: s, label: t(`cwd.st.${s}`) }))]} />
        <Button type="primary" onClick={() => setFilter(draft)}>{t('comm.search')}</Button>
        <Button onClick={clearFilters}>{t('comm.reset')}</Button>
      </Space>
      {tooLong && <RangeTooLong />}
      {range && !tooLong && <RangeHint {...range} />}
      <Table<Row> rowKey="id" size="small" loading={loading} dataSource={rows} columns={cols} pagination={false} scroll={{ x: true }}
        locale={{ emptyText: <ListEmpty filtered={filtered} title={t('cwd.listEmpty')} desc="" onClear={clearFilters} timed /> }} />
      <div className="dl-foot">
        <span>{t('comm.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('comm.more')}</Button>}
      </div>
    </>
  );
}
