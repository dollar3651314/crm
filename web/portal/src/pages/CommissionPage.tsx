import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { Alert, Button, Card, Input, Select, Skeleton, Space, Table, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api, errorText } from '../api';
import { LoadError } from './common';
import { CommissionWithdraw } from './CommissionWithdraw';
import { ListEmpty, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, type SpanValue } from './listSpan';
import { PageHead } from '../components/PageHead';

/**
 * 门户 › 佣金（第 5 批 B5-3；接口写死 GET /api/portal/ib/commission-summary）：待结算、佣金钱包余额、冻结、可提；
 * 下面是本人的佣金明细（每行只有自己那一层，AC-11-57），显示 MT5 成交号和交易账号（任务书 -3 Q9，Amos 12-20 定 A）。不是 IB 显示"你还不是 IB"。
 * 金额后端给两位小数的字符串，这里只加千分位，不经浮点；页面不显示自增 id（C162）。
 * crm-proto-gap-2 H3（原型 ibcomm）：明细上面加三张统计卡（成交笔数、计佣手数、我拿合计，后端按当前筛选的全部明细算，不只这一页）、
 * 筛选（成交号、状态、产品）和"按哪版规则"列；未配返佣的明细单独一类（"未配返佣·记 0"）。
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
  /** 按哪版规则（crm-proto-gap-2 H3）：方案名、方案版本号、链路额度版本号；未配返佣时三项为空、unconfigured = true */
  plan?: string | null;
  planVersion?: number | null;
  chainVersion?: number | null;
  unconfigured?: boolean;
  /** 前端自己编的行号（接口不给 id） */
  k?: number;
}

interface ItemPage {
  items: ItemRow[];
  total: number;
  next: string | null;
  stats?: { from?: string | null; to?: string; deals?: number; lots?: string; amount?: string; symbols?: string[] };
}

/** 明细筛选（crm-proto-gap-2 H3） */
interface ItemFilter {
  deal: string;
  status?: string;
  symbol?: string;
}

const STATUS_OPTS = ['PENDING', 'SETTLED', 'UNCONFIGURED'] as const;

/** 明细默认近 30 天（第 6 批 B6-9g LB-2 / AC-35-06 L18，按成交时间；"全部" = 最近 12 个月，后端上限） */
const FALLBACK = '30d' as const;

function itemsUrl(span: SpanValue, f: ItemFilter, after?: string) {
  const qs = new URLSearchParams();
  qs.set('size', '20');
  const sp = explicitSpanParams(span, FALLBACK);
  for (const k of ['span', 'from', 'to'] as const) {
    const v = sp[k];
    if (v) qs.set(k, v);
  }
  if (f.deal.trim()) qs.set('deal', f.deal.trim());
  if (f.status) qs.set('status', f.status);
  if (f.symbol) qs.set('symbol', f.symbol);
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
  const [filter, setFilter] = useState<ItemFilter>({ deal: '' });
  const [dealInput, setDealInput] = useState('');
  const [listStats, setListStats] = useState<ItemPage['stats'] | null>(null);
  const [badFilter, setBadFilter] = useState<string | null>(null);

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
  // 明细请求的序号（crm-flaky-e2e#1）：连着改筛选 / 时间段时前一个请求可能后回来，只认最后一次发出的，旧的回来了丢掉（不然统计、行停在旧筛选的结果）
  const itemsSeq = useRef(0);
  const loadItems = useCallback(async () => {
    const seq = ++itemsSeq.current;
    setListError(null);
    setBadFilter(null);
    // 自定义超过 12 个月：不发请求，不留上一次的行、统计和范围提示
    if (rangeTooLong(span)) {
      setRows([]); setRange(null); setNext(null); setListStats(null); setLoading(false);
      return;
    }
    setLoading(true);
    try {
      const p = await api<ItemPage>(itemsUrl(span, filter));
      if (seq !== itemsSeq.current) return;
      setRows(p.items.map((r, i) => ({ ...r, k: i })));
      setNext(p.next);
      setRange(p.stats?.to ? { from: p.stats.from ?? null, to: p.stats.to } : null);
      setListStats(p.stats ?? null);
    } catch (e) {
      if (seq !== itemsSeq.current) return;
      if (e instanceof ApiError && e.code === 'NOT_IB') { setNotIb(true); return; }
      // 出错不留上一次的行、统计和范围提示（不然看着像这个时间段 / 这个筛选的结果）
      setRows([]); setRange(null); setNext(null); setListStats(null);
      if (e instanceof ApiError && e.status === 400 && e.code === 'BAD_FILTER') setBadFilter(errorText(t, e));
      else setListError(e);
    } finally {
      if (seq === itemsSeq.current) setLoading(false);
    }
  }, [span, filter, t]);

  useEffect(() => { void load(); }, [load]);
  useEffect(() => { void loadItems(); }, [loadItems]);

  const more = async () => {
    if (!next) return;
    // 翻页期间换了筛选：下一页是旧筛选的，回来了不接到新结果后面
    const seq = itemsSeq.current;
    setLoading(true);
    try {
      const p = await api<ItemPage>(itemsUrl(span, filter, next));
      if (seq !== itemsSeq.current) return;
      setRows((old) => [...old, ...p.items.map((r, i) => ({ ...r, k: old.length + i }))]);
      setNext(p.next);
    } catch (e) {
      if (seq === itemsSeq.current) setListError(e);
    } finally {
      if (seq === itemsSeq.current) setLoading(false);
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

  const ruleText = (r: ItemRow) => {
    if (r.unconfigured) return t('commission.ruleUnconfigured');
    if (!r.plan || r.planVersion == null) return '—';
    return r.chainVersion == null ? t('commission.ruleNoChain', { plan: r.plan, pv: r.planVersion })
      : t('commission.ruleText', { plan: r.plan, pv: r.planVersion, cv: r.chainVersion });
  };
  const filtered = (!!span.span && span.span !== FALLBACK) || !!filter.deal.trim() || !!filter.status || !!filter.symbol;
  const clearAll = () => { setSpan({}); setDealInput(''); setFilter({ deal: '' }); };
  const statCard = (key: string, value: string, testId: string) => (
    <Card size="small" style={{ minWidth: 130 }}>
      <Typography.Text type="secondary">{t(`commission.${key}`)}</Typography.Text>
      <div className="num" style={{ fontSize: 18, fontWeight: 600 }} data-testid={testId}>{value}</div>
    </Card>
  );

  // 门户没有后台那条 .dl-nowrap 样式：要不换行、不被挤窄的格子用 Cell 包一层（不换行、至少 40px 宽 → 格子含内边距不窄于 56px）。
  // #264 e2e 第 1 次：规则一列不换行以后，1440 宽下手数被挤到 54px；390 宽成交时刻折成三行、手数 / 佣金 46～51px
  const cols = [
    { title: <Cell>{t('commission.time')}</Cell>, key: 'time', className: 'dl-nowrap', render: (_: unknown, r: ItemRow) => <Cell>{r.timeUtc.replace('T', ' ').slice(0, 19)}</Cell> },
    { title: <Cell>{t('commission.deal')}</Cell>, dataIndex: 'deal', key: 'deal', className: 'num dl-nowrap', render: (v: string) => <Cell>{v}</Cell> },
    { title: <Cell>{t('commission.login')}</Cell>, dataIndex: 'login', key: 'login', className: 'dl-nowrap', render: (v: string) => <Cell>{v}</Cell> },
    { title: <Cell>{t('commission.symbol')}</Cell>, dataIndex: 'symbol', key: 'symbol', render: (v: string) => <Cell>{v}</Cell> },
    { title: <Cell>{t('commission.lots')}</Cell>, dataIndex: 'lots', key: 'lots', className: 'num dl-nowrap', render: (v: string) => <Cell>{v}</Cell> },
    { title: <Cell>{t('commission.rule')}</Cell>, key: 'rule', className: 'dl-nowrap', render: (_: unknown, r: ItemRow) => <span data-testid="c-rule" style={{ whiteSpace: 'nowrap' }}>{ruleText(r)}</span> },
    { title: <Cell>{t('commission.amount')}</Cell>, key: 'amount', className: 'num dl-nowrap', render: (_: unknown, r: ItemRow) => <Cell>{money(r.amount)}</Cell> },
    { title: <Cell>{t('commission.status')}</Cell>, key: 'status', className: 'dl-nowrap', render: (_: unknown, r: ItemRow) => (
      r.unconfigured
        ? <Tag color="red">{t('commission.statuses.UNCONFIGURED')}</Tag>
        : <Tag color={r.status === 'PENDING' ? 'gold' : 'green'}>{t(`commission.statuses.${r.status}`, { defaultValue: r.status })}</Tag>
    ) },
    { title: <Cell>{t('commission.settleDay')}</Cell>, dataIndex: 'settleDay', key: 'settleDay', className: 'dl-nowrap', render: (v: string) => <Cell>{v}</Cell> },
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
        <Input.Search aria-label={t('commission.dealPh')} placeholder={t('commission.dealPh')} allowClear value={dealInput} style={{ width: 180 }}
          inputMode="numeric" maxLength={24} data-testid="c-deal"
          onChange={(e) => { setDealInput(e.target.value); if (!e.target.value) setFilter((f) => ({ ...f, deal: '' })); }}
          onSearch={(v) => setFilter((f) => ({ ...f, deal: v }))} />
        <Select aria-label={t('commission.statusLabel')} allowClear placeholder={t('commission.allStatuses')} value={filter.status} style={{ width: 150 }}
          data-testid="c-status" onChange={(v?: string) => setFilter((f) => ({ ...f, status: v }))}
          options={STATUS_OPTS.map((v) => ({ value: v, label: t(`commission.statuses.${v}`) }))} />
        <Select aria-label={t('commission.symbolLabel')} allowClear placeholder={t('commission.allSymbols')} value={filter.symbol} style={{ width: 150 }}
          data-testid="c-symbol" onChange={(v?: string) => setFilter((f) => ({ ...f, symbol: v }))}
          options={(listStats?.symbols ?? (filter.symbol ? [filter.symbol] : [])).map((v) => ({ value: v, label: v }))} />
      </Space>
      {range && <RangeHint {...range} />}
      {rangeTooLong(span) && <RangeTooLong />}
      {badFilter && <Alert type="error" showIcon message={badFilter} data-testid="c-bad-filter" />}
      {listError ? <LoadError error={listError} onRetry={() => void loadItems()} /> : null}
      {listStats && listStats.deals != null && (
        <>
          <Space wrap size={12} style={{ marginBottom: 4 }} data-testid="c-list-stats">
            {statCard('statDeals', String(listStats.deals), 'c-stat-deals')}
            {statCard('statLots', listStats.lots ?? '0.00', 'c-stat-lots')}
            {statCard('statAmount', money(listStats.amount ?? '0.00'), 'c-stat-amount')}
          </Space>
          <p className="muted">{t('commission.statsHint')}</p>
        </>
      )}
      <Table<ItemRow> rowKey="k" size="small" dataSource={rows} columns={cols} pagination={false} loading={loading} data-testid="c-items"
        scroll={{ x: true }} locale={{ emptyText: <ListEmpty filtered={filtered} title={t('commission.empty')} onClear={clearAll} /> }} />
      {rows.some((r) => r.unconfigured) && <p className="muted" data-testid="c-unconfigured-note">{t('commission.unconfiguredNote')}</p>}
      {next && <Button style={{ marginTop: 12 }} onClick={() => void more()} loading={loading} disabled={loading}>{t('commission.more')}</Button>}
    </>
  );
}

/** 佣金明细的格子：不换行、至少 40px 宽（门户没有 .dl-nowrap 样式） */
function Cell({ children }: { children: ReactNode }) {
  return <span style={{ whiteSpace: 'nowrap', display: 'inline-block', minWidth: 40 }}>{children}</span>;
}
