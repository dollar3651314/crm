import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Card, Skeleton, Space, Table, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api } from '../api';
import { LoadError } from './common';
import { CommissionWithdraw } from './CommissionWithdraw';
import { ListEmpty, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, type SpanValue } from './listSpan';
import { PageHead } from '../components/PageHead';

/**
 * 门户 › 佣金（第 5 批 B5-3；接口写死 GET /api/portal/ib/commission-summary）：待结算、佣金钱包余额、冻结、可提；
 * 下面是本人的佣金明细（每行只有自己那一层，AC-11-57），显示 MT5 成交号和交易账号（任务书 -3 Q9，Amos 12-20 定 A）。不是 IB 显示"你还不是 IB"。
 * 金额后端给两位小数的字符串，这里只加千分位，不经浮点；页面不显示自增 id（C162）。
 */
interface Summary {
  pending: string;
  balance: string;
  frozen: string;
  debt: string;
  available: string;
  commissionFrozen: boolean;
  frozenSettlements: string;
}

interface ItemRow {
  timeUtc: string;
  serverDay: string;
  settleDay: string;
  deal: string;
  login: string;
  symbol: string;
  lots: string;
  rate: string;
  amount: string;
  status: string;
  /** 前端自己编的行号（接口不给 id） */
  k?: number;
}

interface ItemPage {
  items: ItemRow[];
  total: number;
  next: string | null;
  stats?: { from?: string | null; to?: string };
}

/** 明细默认近 30 天（第 6 批 B6-9g LB-2 / AC-35-06 L18，按成交时间；"全部" = 最近 12 个月，后端上限） */
const FALLBACK = '30d' as const;

function itemsUrl(span: SpanValue, after?: string) {
  const qs = new URLSearchParams();
  qs.set('size', '20');
  const sp = explicitSpanParams(span, FALLBACK);
  for (const k of ['span', 'from', 'to'] as const) {
    const v = sp[k];
    if (v) qs.set(k, v);
  }
  if (after) qs.set('after', after);
  return `/api/portal/ib/commissions?${qs.toString()}`;
}

/** "1234567.5" → "1,234,567.50"（按字符串处理） */
export function money(v: string | null | undefined): string {
  if (v == null || v === '') return '—';
  const neg = v.startsWith('-');
  const [int, frac = ''] = (neg ? v.slice(1) : v).split('.');
  return `${neg ? '-' : ''}${int.replace(/\B(?=(\d{3})+(?!\d))/g, ',')}.${(frac + '00').slice(0, 2)}`;
}

export function CommissionPage() {
  const { t } = useTranslation();
  const [summary, setSummary] = useState<Summary | null>(null);
  const [notIb, setNotIb] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [rows, setRows] = useState<ItemRow[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [span, setSpan] = useState<SpanValue>({});
  const [range, setRange] = useState<{ from: string | null; to: string } | null>(null);
  const [listError, setListError] = useState<unknown>(null);

  const load = useCallback(async () => {
    setError(null);
    try {
      setSummary(await api<Summary>('/api/portal/ib/commission-summary'));
    } catch (e) {
      if (e instanceof ApiError && e.code === 'NOT_IB') setNotIb(true);
      else setError(e);
    }
  }, []);

  // 明细单独加载：换时间段只重拉明细，不重拉上面的汇总卡片
  const loadItems = useCallback(async () => {
    setListError(null);
    // 自定义超过 12 个月：不发请求，不留上一次的行和范围提示
    if (rangeTooLong(span)) {
      setRows([]); setRange(null); setNext(null);
      return;
    }
    setLoading(true);
    try {
      const p = await api<ItemPage>(itemsUrl(span));
      setRows(p.items.map((r, i) => ({ ...r, k: i })));
      setNext(p.next);
      setRange(p.stats?.to ? { from: p.stats.from ?? null, to: p.stats.to } : null);
    } catch (e) {
      if (e instanceof ApiError && e.code === 'NOT_IB') { setNotIb(true); return; }
      // 出错不留上一次的行和范围提示（不然看着像这个时间段的结果）
      setRows([]); setRange(null); setNext(null);
      setListError(e);
    } finally {
      setLoading(false);
    }
  }, [span]);

  useEffect(() => { void load(); }, [load]);
  useEffect(() => { void loadItems(); }, [loadItems]);

  const more = async () => {
    if (!next) return;
    setLoading(true);
    try {
      const p = await api<ItemPage>(itemsUrl(span, next));
      setRows((old) => [...old, ...p.items.map((r, i) => ({ ...r, k: old.length + i }))]);
      setNext(p.next);
    } catch (e) {
      setListError(e);
    } finally {
      setLoading(false);
    }
  };

  if (notIb) return <Alert type="info" showIcon message={t('commission.notIb')} />;
  if (error) return <LoadError error={error} onRetry={() => void load()} />;
  if (!summary) return <Skeleton active />;

  const card = (key: string, value: string, testId: string) => (
    <Card size="small" style={{ minWidth: 150 }}>
      <Typography.Text type="secondary">{t(`commission.${key}`)}</Typography.Text>
      <div className="num" style={{ fontSize: 20, fontWeight: 600 }} data-testid={testId}>{money(value)}</div>
    </Card>
  );

  const cols = [
    { title: t('commission.time'), key: 'time', className: 'dl-nowrap', render: (_: unknown, r: ItemRow) => r.timeUtc.replace('T', ' ').slice(0, 19) },
    { title: t('commission.deal'), dataIndex: 'deal', key: 'deal', className: 'num dl-nowrap' },
    { title: t('commission.login'), dataIndex: 'login', key: 'login', className: 'dl-nowrap' },
    { title: t('commission.symbol'), dataIndex: 'symbol', key: 'symbol' },
    { title: t('commission.lots'), dataIndex: 'lots', key: 'lots', className: 'num dl-nowrap' },
    { title: t('commission.amount'), key: 'amount', className: 'num dl-nowrap', render: (_: unknown, r: ItemRow) => money(r.amount) },
    { title: t('commission.status'), key: 'status', className: 'dl-nowrap', render: (_: unknown, r: ItemRow) => (
      <Tag color={r.status === 'PENDING' ? 'gold' : 'green'}>{t(`commission.statuses.${r.status}`, { defaultValue: r.status })}</Tag>
    ) },
    { title: t('commission.settleDay'), dataIndex: 'settleDay', key: 'settleDay', className: 'dl-nowrap' },
  ];

  return (
    <>
      <PageHead><h1>{t('commission.title')}</h1></PageHead>
      {summary.commissionFrozen && <Alert type="warning" showIcon style={{ marginBottom: 12 }} message={t('commission.frozenNote', { amount: money(summary.frozenSettlements) })} />}
      <Space wrap size={12} style={{ marginBottom: 16 }}>
        {card('pending', summary.pending, 'c-pending')}
        {card('balance', summary.balance, 'c-balance')}
        {card('frozen', summary.frozen, 'c-frozen')}
        {card('available', summary.available, 'c-available')}
      </Space>
      <CommissionWithdraw available={summary.available} frozenByRisk={summary.commissionFrozen} onChanged={() => { void load(); void loadItems(); }} />
      <p className="muted">{t('commission.note')}</p>
      <Space wrap style={{ marginBottom: 8 }}>
        <SpanFilter value={span} fallback={FALLBACK} allLabel={t('list.spanAll12')} onChange={setSpan} />
      </Space>
      {range && <RangeHint {...range} />}
      {rangeTooLong(span) && <RangeTooLong />}
      {listError ? <LoadError error={listError} onRetry={() => void loadItems()} /> : null}
      <Table<ItemRow> rowKey="k" size="small" dataSource={rows} columns={cols} pagination={false} loading={loading}
        scroll={{ x: true }} locale={{ emptyText: <ListEmpty filtered={!!span.span && span.span !== FALLBACK} title={t('commission.empty')} onClear={() => setSpan({})} /> }} />
      {next && <Button style={{ marginTop: 12 }} onClick={() => void more()} loading={loading} disabled={loading}>{t('commission.more')}</Button>}
    </>
  );
}
