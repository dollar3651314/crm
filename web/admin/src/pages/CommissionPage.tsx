import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Input, Segmented, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { useSearchParams } from 'react-router-dom';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { SettlementsTab } from './SettlementsTab';
import { SkippedTab } from './SkippedTab';
import { CommissionWithdrawalsTab } from './CommissionWithdrawalsTab';
import { DEFAULT_SPAN, ListEmpty, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, spanFiltered, useSpanState } from '../components/ListFilters';
import { PageHead, SubNav } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 后台「佣金与日结」：五个标签——佣金明细（第 5 批 B5-2）、未配返佣（crm-proto-gap-2 H10，原型 commission › 未配返佣：只列成交时用户组 / 产品还没配返佣、记 0 的明细）、
 * 跳过（B5-5 跳过·数据不完整的成交，{@link SkippedTab}；和"未配返佣"不是一回事，原型没有这一页，保留）、日结单（B5-3，{@link SettlementsTab}），
 * 都要 FY-05；提佣单（B5-4，{@link CommissionWithdrawalsTab}，SP-07）；地址带 ?tab=norule / ?tab=skipped / ?tab=settlements / ?tab=withdrawals 打开对应标签。
 */
export function CommissionPage() {
  const { t } = useTranslation();
  const [params, setParams] = useSearchParams();
  const p = params.get('tab');
  const tab = p === 'settlements' || p === 'skipped' || p === 'withdrawals' || p === 'norule' ? p : 'items';
  return (
    <>
      <SubNav>
        <Segmented value={tab} onChange={(v) => setParams(v === 'items' ? {} : { tab: String(v) })}
          options={[{ label: t('comm.tabItems'), value: 'items' }, { label: t('comm.tabNoRule'), value: 'norule' }, { label: t('skip.tab'), value: 'skipped' },
            { label: t('settle.tab'), value: 'settlements' }, { label: t('cwd.tab'), value: 'withdrawals' }]} />
      </SubNav>
      {tab === 'items' ? <ItemsTab key="items" /> : tab === 'norule' ? <ItemsTab key="norule" noRule /> : tab === 'skipped' ? <SkippedTab /> : tab === 'settlements' ? <SettlementsTab /> : <CommissionWithdrawalsTab />}
    </>
  );
}

/**
 * 「佣金与日结 › 佣金明细」（第 5 批 B5-2，FY-05）。按成交时刻倒序、游标翻页（"加载更多"）；
 * 统计卡 = 当前筛选的合计（AC-34-55）；金额后端给两位小数的字符串，这里只加千分位，不经浮点。
 */
interface Row {
  deal: number;
  login: number;
  timeUtc: string;
  /** 夏令时结束那一小时的成交才有（T-12）：服务器时间、GMT 偏移 */
  dstServerTime?: string | null;
  dstGmt?: number | null;
  serverDay: string;
  ibId: number;
  ibNo: string;
  ibName: string | null;
  layer: number;
  group: string;
  symbolGroup: string;
  symbol: string;
  lots: string;
  rate: string;
  amount: string;
  reason: string | null;
  status: string;
}

interface Page {
  items: Row[];
  total: number;
  size: number;
  next: string | null;
  /** lots：手数合计（一笔成交只算一次）；unconfigured：未配返佣的成交笔数（crm-proto-gap-2 H10） */
  stats: { items: number; deals: number; amount: string; lots?: string; unconfigured?: number; from?: string | null; to?: string };
}

interface Filter {
  login: string;
  deal: string;
  ibNo: string;
}

const EMPTY: Filter = { login: '', deal: '', ibNo: '' };

/** "1234567.5" → "1,234,567.50"（按字符串处理，不经浮点） */
export function money(v: string | null | undefined): string {
  if (v === null || v === undefined || v === '') return '—';
  const neg = v.startsWith('-');
  const [int, frac = ''] = (neg ? v.slice(1) : v).split('.');
  const grouped = int.replace(/\B(?=(\d{3})+(?!\d))/g, ',');
  return `${neg ? '-' : ''}${grouped}.${(frac + '00').slice(0, 2)}`;
}

/** noRule：「未配返佣」标签（H10）——同一张列表只列未配返佣的明细（后端 unconfigured=true） */
function ItemsTab({ noRule = false }: { noRule?: boolean }) {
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
  // 第 6 批 B6-9c LB-2（AC-35-06 L5）：按成交时间，默认近 30 天、前端显式发（后端不带时间参数不筛）；记 sessionStorage（LB-6）；原来的"从 / 到"两个输入框换成时间下拉
  const [span, setSpan] = useSpanState(noRule ? 'commission.norule' : 'commission.items');
  const tooLong = rangeTooLong(span);
  const canView = can(me, 'FY-05');

  const clearRows = () => { setRows([]); setTotal(0); setStats(null); setNext(null); };
  // 只认最后一次请求的回应：一进页面的那次（不带筛选）比按成交号查的那次回来得晚时，不能把筛选结果盖掉
  // （#270 CI commission.spec：按成交号查到 3 条，又被晚到的第一页 8 条盖掉）；crm-latest-request#1 换成共用的 useLatestRequest，"加载更多"接在当前这一轮后面
  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    const live = after ? latest.join() : latest.begin();
    // 自定义超过 12 个月：前端拦，不发请求，不留上一次的行；在途的旧请求作废了、它的 finally 不再清 loading，这里清（#322 审查 🟢1）
    if (tooLong) {
      clearRows();
      setLoading(false);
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
      if (filter.login.trim()) qs.set('login', filter.login.trim());
      if (filter.deal.trim()) qs.set('deal', filter.deal.trim());
      if (filter.ibNo.trim()) qs.set('ibNo', filter.ibNo.trim());
      if (noRule) qs.set('unconfigured', 'true');
      const p = await api<Page>(`/api/admin/commission/items?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setTotal(p.total);
      setStats(p.stats);
      setNext(p.next);
    } catch (e) {
      if (!live()) return;
      // 第一页出错不留上一次的行和范围提示；"加载更多"出错保留已经显示的
      if (!after) clearRows();
      setError(errorText(t, e));
    } finally {
      if (live()) setLoading(false);
    }
    // span 是对象，按里面的值比
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [canView, filter, t, span.span, span.from, span.to, tooLong, noRule, latest]);

  useEffect(() => { void load(); }, [load]);

  if (!canView) return <Alert type="error" showIcon message={t('err.FORBIDDEN')} />;

  // 清除筛选 / 重置：输入框和时间段一起回默认
  const clearFilters = () => { setDraft(EMPTY); setFilter(EMPTY); setSpan({}); };
  const filtered = !!(filter.login.trim() || filter.deal.trim() || filter.ibNo.trim()) || spanFiltered(span);

  const field = (k: keyof Filter, label: string, width = 150, placeholder?: string) => (
    <Input aria-label={label} placeholder={placeholder ?? label} style={{ width }} value={draft[k]}
      onChange={(e) => setDraft({ ...draft, [k]: e.target.value })} onPressEnter={() => setFilter(draft)} />
  );

  // 手机宽度（< 768）只显示成交时刻、IB、佣金、状态，别的列宽屏才显示（crm-regression-fix-b 🟡16：390 宽下只露出前几列，金额、状态在屏外）
  const cols = [
    { title: t('comm.time'), key: 'time', render: (_: unknown, r: Row) => (
      <span>
        {/* 只到秒：后端带毫秒（.486），列宽吃紧时把层、手数挤窄（#268 CI e2e） */}
        {r.timeUtc.replace('T', ' ').slice(0, 19)}
        {r.dstGmt && r.dstServerTime && <Tag style={{ marginLeft: 4 }}>{t('comm.dstGmt', { time: r.dstServerTime.replace('T', ' '), gmt: r.dstGmt })}</Tag>}
      </span>
    ) },
    { title: t('comm.deal'), dataIndex: 'deal', key: 'deal', className: 'dl-nowrap', responsive: ['md' as const] },
    { title: t('comm.login'), dataIndex: 'login', key: 'login', className: 'dl-nowrap', responsive: ['md' as const] },
    { title: t('comm.ib'), key: 'ib', className: 'wrap-any', render: (_: unknown, r: Row) => `${r.ibNo}${r.ibName ? ` · ${r.ibName}` : ''}` },
    // 层、手数内容短，列多时被挤到 30～47px（#268 CI e2e 1440 宽）：格子里包一层最小宽的块撑住；产品 / 产品组表头不折
    { title: <span className="comm-min">{t('comm.layer')}</span>, dataIndex: 'layer', key: 'layer', className: 'num dl-nowrap', render: (v: number) => <span className="comm-min">{v}</span>, responsive: ['md' as const] },
    { title: t('comm.group'), dataIndex: 'group', key: 'group', responsive: ['md' as const] },
    { title: t('comm.symbol'), key: 'symbol', className: 'dl-nowrap', render: (_: unknown, r: Row) => r.symbol || r.symbolGroup || '—', responsive: ['md' as const] },
    { title: <span className="comm-min">{t('comm.lots')}</span>, dataIndex: 'lots', key: 'lots', className: 'num dl-nowrap', render: (v: string) => <span className="comm-min">{v}</span>, responsive: ['md' as const] },
    { title: t('comm.rate'), key: 'rate', className: 'num dl-nowrap', render: (_: unknown, r: Row) => money(r.rate), responsive: ['md' as const] },
    { title: t('comm.amount'), key: 'amount', className: 'num dl-nowrap', render: (_: unknown, r: Row) => money(r.amount) },
    { title: t('comm.status'), key: 'status', className: 'dl-nowrap', render: (_: unknown, r: Row) => (
      <Space size={4}>
        <Tag>{t(`comm.statuses.${r.status}`, { defaultValue: r.status })}</Tag>
        {/* 「未配返佣」标签里每行都是，不再重复打（标题、说明已经写了），省出列宽 */}
        {r.reason === 'UNCONFIGURED' && !noRule && <Tag color="orange">{t('comm.unconfigured')}</Tag>}
      </Space>
    ) },
    { title: t('comm.serverDay'), dataIndex: 'serverDay', key: 'serverDay', className: 'dl-nowrap', responsive: ['md' as const] },
  ];

  return (
    <>
      <PageHead><h1>{noRule ? t('comm.noRuleTitle') : t('comm.title')}</h1></PageHead>
      <p className="muted">{noRule ? t('comm.noRuleSub') : t('comm.sub')}</p>
      {error && <Alert type="error" showIcon message={error} />}
      <Space style={{ marginBottom: 12 }} wrap>
        <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />
        {field('login', t('comm.login'))}
        {field('deal', t('comm.deal'))}
        {field('ibNo', t('comm.ibNo'))}
        <Button type="primary" onClick={() => setFilter(draft)}>{t('comm.search')}</Button>
        <Button onClick={clearFilters}>{t('comm.reset')}</Button>
      </Space>
      {tooLong && <RangeTooLong />}
      {stats?.to && !tooLong && <RangeHint from={stats.from ?? null} to={stats.to} />}
      <Space style={{ marginBottom: 12 }} wrap size={24} data-testid="comm-stats">
        <span>{t('comm.statItems')}：<b>{stats ? stats.items.toLocaleString('en-US') : '—'}</b></span>
        <span>{t('comm.statDeals')}：<b>{stats ? stats.deals.toLocaleString('en-US') : '—'}</b></span>
        <span data-testid="comm-stat-lots">{t('comm.statLots')}：<b>{stats ? money(stats.lots ?? '0.00') : '—'}</b></span>
        <span>{t('comm.statAmount')}：<b>{stats ? money(stats.amount) : '—'}</b></span>
        <span data-testid="comm-stat-norule">{t('comm.statNoRule')}：<b>{stats ? (stats.unconfigured ?? 0).toLocaleString('en-US') : '—'}</b></span>
      </Space>
      <Table<Row> className="comm-table" rowKey={(r) => `${r.deal}-${r.ibId}`} size="small" loading={loading} dataSource={rows} columns={cols} pagination={false}
        scroll={{ x: true }} locale={{ emptyText: <ListEmpty filtered={filtered} title={noRule ? t('comm.noRuleEmpty') : t('comm.empty')} desc="" onClear={clearFilters} timed /> }} />
      <div className="dl-foot">
        <span>{t('comm.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('comm.more')}</Button>}
      </div>
    </>
  );
}
