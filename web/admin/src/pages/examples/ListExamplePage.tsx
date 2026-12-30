import { useMemo, useRef } from 'react';
import { Button, Segmented, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { useSearchParams } from 'react-router-dom';
import { ApiError } from '../../api';
import { DataList, dataScopeColumn, type BatchResult, type FilterDef, type ListState } from '../../components/DataList';
import { spanParams } from '../../components/ListFilters';
import { Bidi } from '../../safeText';
import type { Page } from '../listPaging';
import './exampleText';
import { PageHead } from '../../components/PageHead';

/** 构建检查用的记号：生产构建的包里不许出现（examplesBuild.test.ts） */
export const EXAMPLE_MARKER = 'crm-examples-datalist';

export const EXAMPLE_STATES = ['normal', 'empty', 'filtered', 'loading', 'error'] as const;
type State = (typeof EXAMPLE_STATES)[number];

interface Row {
  id: string;
  name: string;
  amount: number;
  status: 'NEW' | 'FOLLOW' | 'CLOSED';
  scope: 'ALL' | 'TEAM' | 'OWN';
  at: string;
  /** 游标用的内部号（同一秒注册的按它排） */
  seq: number;
}
interface Stats {
  total: number;
  amount: number;
  follow: number;
  closed: number;
  from: string | null;
  to: string;
}
interface Filters extends ListState {
  q: string;
  status?: string;
}

/** 没空格的长串：看表格、卡片会不会被撑宽 */
const LONG = 'WithdrawalVerificationForCustomerAccountNumber51002993WithoutSpaces';
const TODAY = '2026-12-10';

/** 57 个假客户：时间从新到旧，第 5、6 个同一秒（翻页按 (时间, 编号) 不重不漏） */
export function exampleRows(): Row[] {
  const st: Row['status'][] = ['NEW', 'FOLLOW', 'CLOSED'];
  const sc: Row['scope'][] = ['OWN', 'TEAM', 'ALL'];
  return Array.from({ length: 57 }, (_, i) => {
    const sec = i >= 5 ? i - 1 : i;
    const d = new Date(Date.UTC(2026, 11, 10, 18, 0, 0) - sec * 9 * 3600_000);
    return {
      id: `C${10001 + i}`,
      name: i % 7 === 0 ? `${LONG}${i}` : i % 3 === 0 ? `Alexandra Konstantinopolskaya-Wahlberg ${i}` : `客户${'王李张刘陈'[i % 5]}${i}`,
      amount: Math.round((i * 137.5 + 20) * 100) / 100,
      status: st[i % 3],
      scope: sc[i % 3],
      at: d.toISOString().slice(0, 19).replace('T', ' '),
      seq: 1000 - i,
    };
  });
}

const cursorOf = (r: Row) => `${Date.parse(`${r.at.replace(' ', 'T')}Z`)}_${r.seq}`;
const dayOf = (r: Row) => r.at.slice(0, 10);
const minus = (day: string, n: number) => new Date(Date.parse(`${day}T00:00:00Z`) - n * 86400_000).toISOString().slice(0, 10);

/** 内存里的"后端"：和 Paging 一样按 (时间, 编号) 排、after 接着上一页最后一行取、统计按筛选后的全部结果算 */
export function fakeFetch(rows: Row[], url: string): Page<Row, Stats> {
  const ps = new URLSearchParams(url.split('?')[1] ?? '');
  const size = Number(ps.get('size') ?? 10);
  const asc = ps.get('sort') === 'asc';
  const q = (ps.get('q') ?? '').toLowerCase();
  const span = ps.get('span') ?? (ps.get('from') || ps.get('to') ? 'custom' : '30d');
  const from = span === 'all' ? null : span === 'today' ? TODAY : span === '7d' ? minus(TODAY, 6) : span === '30d' ? minus(TODAY, 29) : ps.get('from') || minus(TODAY, 29);
  const to = span === 'custom' ? ps.get('to') || TODAY : TODAY;
  const all = rows
    .filter((r) => (!ps.get('status') || r.status === ps.get('status')) && (!q || `${r.id} ${r.name}`.toLowerCase().includes(q)))
    .filter((r) => (!from || dayOf(r) >= from) && dayOf(r) <= to)
    .sort((a, b) => (a.at === b.at ? a.seq - b.seq : a.at < b.at ? -1 : 1) * (asc ? 1 : -1));
  const after = ps.get('after');
  const start = after ? all.findIndex((r) => cursorOf(r) === after) + 1 : 0;
  const items = all.slice(start, start + size);
  const more = start + size < all.length;
  return {
    items,
    total: all.length,
    size,
    next: more ? cursorOf(items[items.length - 1]) : null,
    stats: {
      total: all.length,
      amount: Math.round(all.reduce((s, r) => s + r.amount, 0) * 100) / 100,
      follow: all.filter((r) => r.status === 'FOLLOW').length,
      closed: all.filter((r) => r.status === 'CLOSED').length,
      from,
      to,
    },
  };
}

const usd = (n: number) => n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const COLOR: Record<string, string> = { NEW: 'blue', FOLLOW: 'gold', CLOSED: 'default' };

/**
 * 示例页 /admin/_examples/list（第 1 批 D4-2）：DataList 的各个状态——正常（长串、同一秒注册的两行、批量部分失败）、还没有数据（带按钮）、
 * 筛选后没结果、加载中（骨架屏）、出错（点重试恢复）；上方有数据范围提示。网址 ?state= 选状态（截图用）。只进开发、测试构建（App.tsx 按构建模式挂路由）。
 */
export default function ListExamplePage() {
  const { t } = useTranslation();
  const [sp, setSp] = useSearchParams();
  const state = (EXAMPLE_STATES as readonly string[]).includes(sp.get('state') ?? '') ? (sp.get('state') as State) : 'normal';
  const store = useRef<Row[]>(exampleRows());
  // "出错"：点"重试"之前一直失败。以前按"第 1 次失败"算，开发模式 StrictMode 把取数跑两次，第 2 次就成功了，看不到出错（PR #27 联合审查 🟢1）
  const retried = useRef(false);
  const fetcher = useMemo(() => {
    retried.current = false;
    return (url: string): Promise<Page<Row, Stats>> => {
      if (state === 'loading') return new Promise(() => {});
      if (state === 'error' && !retried.current) return Promise.reject(new ApiError(503, 'UNAVAILABLE', ''));
      const rows = state === 'empty' ? [] : store.current;
      return new Promise((ok) => setTimeout(() => ok(fakeFetch(rows, url)), 120));
    };
  }, [state]);

  /** 这一次请求的网址（示例的假接口，参数和真列表一样按名字 set） */
  const url = (f: Filters, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size), sort: f.sort });
    if (f.status) ps.set('status', f.status);
    if (f.q.trim()) ps.set('q', f.q.trim());
    const s = spanParams(f);
    for (const k of ['span', 'from', 'to'] as const) {
      const v = s[k];
      if (v) ps.set(k, v);
    }
    if (after) ps.set('after', after);
    return `examples/customers?${ps}`;
  };
  const follow = async (rows: Row[]): Promise<BatchResult> => {
    const failed = rows.filter((r) => r.status === 'CLOSED').map((r) => ({ id: r.id, reason: t('ex.closedFail') }));
    for (const r of rows) if (r.status !== 'CLOSED') r.status = 'FOLLOW';
    return { ok: rows.length - failed.length, failed };
  };
  const filters: FilterDef<Filters>[] = [
    { kind: 'search', key: 'q', label: t('ex.search'), minChars: 2 },
    { kind: 'select', key: 'status', label: t('ex.status'), options: (['NEW', 'FOLLOW', 'CLOSED'] as const).map((v) => ({ value: v, label: t(`ex.st.${v}`) })) },
    { kind: 'span' },
  ];
  const status = (v: string) => <Tag color={COLOR[v]}>{t(`ex.st.${v}`)}</Tag>;
  return (
    <div data-example={EXAMPLE_MARKER} onClickCapture={(e) => {
      // 只认"重试"按钮；点错误框里别的地方（文字、关闭）不算重试（PR #27 第 3 轮复审 🟢D）
      if ((e.target as HTMLElement).closest('[data-testid="retry"]')) retried.current = true;
    }}>
      <PageHead className="ph">
        <h1>{t('ex.title')}</h1>
      </PageHead>
      <p className="hint">{t('ex.sub')}</p>
      <div className="filters">
        <span className="hint-inline">{t('ex.state')}</span>
        {/* 5 个状态在 390 宽放不下一行：只在自己的框里横滑，不把整页撑宽（截图时量出来的） */}
        <div className="ex-states">
          <Segmented size="small" value={state} data-testid="ex-state" onChange={(v) => setSp({ state: String(v) }, { replace: true })}
            options={EXAMPLE_STATES.map((s) => ({ value: s, label: t(`ex.states.${s}`) }))} />
        </div>
      </div>
      <DataList<Row, Stats, Filters>
        key={state}
        id={`example-${state}`}
        url={url}
        fetcher={fetcher}
        scoped
        defaults={{ q: '', sort: 'desc', size: 10 }}
        cleared={{ q: '', status: undefined, span: undefined, from: undefined, to: undefined }}
        initial={state === 'filtered' ? { q: 'zzz-no-such-customer' } : undefined}
        filters={filters}
        rowKey={(r) => r.id}
        batch={state === 'normal' ? [{ key: 'follow', label: t('ex.batchFollow'), run: follow }] : undefined}
        kpis={(s) => [
          { id: 'total', k: t('ex.kpi.total'), v: s.total },
          { id: 'amount', k: t('ex.kpi.amount'), v: usd(s.amount) },
          { id: 'follow', k: t('ex.kpi.follow'), v: s.follow },
          { id: 'closed', k: t('ex.kpi.closed'), v: s.closed, red: true },
        ]}
        range={(s) => ({ from: s.from, to: s.to })}
        empty={{ title: t('ex.empty'), desc: t('ex.emptyD'), action: <Button size="small" type="primary">{t('ex.emptyBtn')}</Button> }}
        tableClassName="ex-table"
        tableProps={{ tableLayout: 'fixed' }}
        card={{
          render: (r) => (
            <>
              <div className="nt-card-1">
                <b><Bidi text={r.name} /></b> {status(r.status)}
              </div>
              <div className="subtle">
                <span className="mono">{r.id}</span> · {r.at}
              </div>
              <div>
                {t('ex.col.amount')}：{usd(r.amount)} · {t('ex.col.scope')}：{t(`role.sc.${r.scope}`)}
              </div>
            </>
          ),
        }}
        columns={[
          { title: t('ex.col.id'), dataIndex: 'id', className: 'mono', width: 100 },
          { title: t('ex.col.name'), dataIndex: 'name', render: (v: string) => <Bidi text={v} /> },
          dataScopeColumn<Row>(t('ex.col.scope'), (r) => r.scope, { width: 130 }),
          { title: t('ex.col.amount'), dataIndex: 'amount', align: 'right', width: 140, render: (v: number) => usd(v) },
          { title: t('ex.col.status'), dataIndex: 'status', width: 120, render: (v: string) => status(v) },
          { title: t('ex.col.at'), dataIndex: 'at', className: 'nowrap', width: 190, sortable: true },
        ]}
      />
    </div>
  );
}
