import { useCallback, useEffect, useMemo, useRef, useState, type HTMLAttributes, type KeyboardEvent, type MutableRefObject, type ReactNode } from 'react';
import { Alert, Button, Checkbox, Input, Modal, Select, Skeleton, Spin, Table, type TableProps } from 'antd';
import type { ColumnType } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { useMe } from '../auth/me';
import { useNarrow } from '../hooks';
import { useListState } from '../listState';
import { useCursorPages, type Page } from '../pages/listPaging';
import { Kpis } from './ListBits';
import { DEFAULT_SPAN, ErrorRetry, ListEmpty, ListPager, RangeHint, SpanFilter, rangeTooLong, type Span } from './ListFilters';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 通用列表组件（第 1 批 D4-2；说明书 35 的 LB-1～LB-13，任务书 D4-a2）。从上到下五层（LB-1）：统计卡、筛选条、批量条（有批量的才有）、
 * 表格（手机 ≤ 860px 每行一张卡片，LB-13 按任务书）、分页。调用方给四样：接口地址 {@link DataListProps.url}、列定义 {@link DataListProps.columns}、
 * 筛选定义 {@link DataListProps.filters}、手机卡片写法 {@link DataListProps.card}；其余（统计卡、空状态的话、批量动作……）可选。
 *
 * - 翻页：游标 after / next（后端 Paging，按 (时间, id)），不用 OFFSET、不用快照号；记住每页的游标所以能往回翻，第 3 页起有"回第 1 页"（{@link useCursorPages}）。
 * - 筛选一变回第 1 页、清掉勾选；筛选、排序、每页条数记在 sessionStorage（{@link useListState}，退出登录清掉，LB-6）。
 * - 时间：默认近 30 天（span 筛选的 fallback，通知中心是 LB-2 例外写"all"）；自定义超过 12 个月就近提示、不发请求（AC-35-02，和后端 DayRange 同一条规则）。
 * - 空状态两种（LB-8）：没有筛选 = "还没有数据"（页面给说明和可选的按钮）；有筛选 = "没有符合筛选条件的结果" + 清除筛选。
 *   第一次取数用骨架屏；已有数据时换页、换筛选表格转圈（不让旧行配新页码）；出错给"重试"。
 * - 批量（LB-9）：只勾当前页；二次确认写清条数；结果"成功 N 条，失败 M 条"+ 每条失败的原因。没有导出（LB-10）。
 * - 数据范围（LB-7）：scoped 的列表上方一行"数据范围：名下 · 列表和统计只算你能看的"；列可以用 {@link dataScopeColumn} 显示某个角色的数据范围。
 *
 * 请求网址由调用方拼（url(筛选, after)）：机器检查 M7（adminParams.test.ts）按"请求这个接口的网址字面量 + 它引用的 URLSearchParams"核对参数，
 * 参数要在调用方自己的文件里按名字 set，共用函数里 set 的不算。
 */

/** 每个列表都有的状态：排序、每页条数；时间筛选（span / from / to）有 span 筛选的才用 */
export interface ListState {
  sort: 'desc' | 'asc';
  size: number;
  span?: Span;
  from?: string;
  to?: string;
}

type StrKey<F> = { [K in keyof F]-?: F[K] extends string | undefined ? K : never }[keyof F] & string;

/** 筛选定义（顺序 = 筛选条上的顺序） */
export type FilterDef<F> =
  /** 关键字：回车才查；minChars 按"字"（码点）数，少了就近提示、不发请求（和后端一样，表情算 1 个字） */
  | { kind: 'search'; key: StrKey<F>; label: string; minChars?: number; minMsg?: string; className?: string }
  /** 下拉：allowClear；patch 可以顺带改别的筛选（审计的"对象类型"清空时连编号一起清） */
  | {
      kind: 'select';
      key: StrKey<F>;
      label: string;
      options: { value: string; label: string }[];
      showSearch?: boolean;
      testId?: string;
      className?: string;
      patch?: (v: string | undefined, f: F) => Partial<F>;
    }
  /** 短文字（编号）：回车才查；disabled 时用 disabledHint 当占位 */
  | {
      kind: 'text';
      key: StrKey<F>;
      label: string;
      disabled?: (f: F) => boolean;
      disabledHint?: string;
      testId?: string;
      className?: string;
      /** false：不算进"筛选（N）"（审计的对象编号跟着对象类型，只算一次） */
      counted?: boolean;
    }
  /** 时间：全部 / 今天 / 近 7 天 / 近 30 天 / 自定义（LB-2）；fallback 是没选时用的（默认近 30 天） */
  | { kind: 'span'; fallback?: Span; allLabel?: string };

/** 列：antd 的列 + sortable（点表头按时间升降序，用 ListState.sort） */
export type DataListColumn<T> = ColumnType<T> & { sortable?: boolean };

export interface KpiItem {
  id: string;
  k: string;
  v: number | string;
  d?: string;
  /** 手机一行小字里标红（数字不是 0 时，例如高危操作） */
  red?: boolean;
}

export interface BatchResult {
  ok: number;
  failed: { id: string | number; reason: string }[];
}

export interface BatchAction<T> {
  key: string;
  label: string;
  danger?: boolean;
  /** 选中的行（只会是当前页的）→ 结果：成功几条、失败的每条和原因 */
  run: (rows: T[]) => Promise<BatchResult>;
  /** 确认框里条数上面的输入（批量分配的"分给谁"、批量打标签的"哪个标签"；后台第 2 批客户页面加） */
  form?: ReactNode;
  /** 点确认时先校验 form：回错误文字就不执行，留在确认框里显示 */
  check?: () => string | undefined;
  /** 现在不能做的原因（例如夏令时切换那一小时，AC-12-52）：有就把批量按钮置灰、原因写在按钮的 title 里 */
  disabledReason?: string;
}

export interface DataListHandle {
  /** 按当前筛选、当前页重取 */
  reload: () => void;
  /** 回第 1 页（已经在第 1 页就重取） */
  refresh: () => void;
}

/** 行的附加属性（整行可点、未读加粗……）：表格的行和手机卡片都用 */
export type RowProps = Pick<HTMLAttributes<HTMLElement>, 'className' | 'onClick' | 'tabIndex' | 'aria-label'> & {
  onKeyDown?: (e: KeyboardEvent<HTMLElement>) => void;
};

export interface DataListProps<T, S, F extends ListState> {
  /** sessionStorage 的键（每个列表一个），也是筛选条 id 的前缀 */
  id: string;
  /** ① 接口地址：按筛选和游标拼出这一次请求的网址（参数在调用方按名字 set，M7） */
  url: (f: F, after: string | null) => string;
  /** ② 列定义（宽屏表格） */
  columns: DataListColumn<T>[];
  /** ③ 筛选定义 */
  filters: FilterDef<F>[];
  /** ④ 手机卡片写法：一行一张卡片，卡片里每一块是 render 返回的直接子元素 */
  card: { render: (r: T) => ReactNode; className?: string; testId?: string; listClassName?: string; listTestId?: string };
  rowKey: (r: T) => string | number;
  /** 默认筛选（每页默认 10 条，LB-5） */
  defaults: F;
  /** "清除筛选"时改回的值 */
  cleared: Partial<F>;
  /** 别的页带来的筛选：只用带来的，不用记住的（useListState 的 override） */
  initial?: Partial<F>;
  /** 页面自己也要用筛选时（审计按时间范围取筛选项）：页面调 useListState(id, …) 传进来；不传就由组件自己记 */
  state?: [F, (patch: Partial<F>) => void];
  kpis?: (s: S) => KpiItem[];
  /** 时间范围小字（后端回的服务器日期） */
  range?: (s: S) => { from: string | null; to: string } | null;
  /** "还没有数据"那一种空状态：说明什么时候会有，可带去做的按钮（LB-8） */
  empty: { title: string; desc: string; action?: ReactNode };
  /** 列表按看的人的数据范围过滤（后端 @DataScoped）：上方一行提示 */
  scoped?: boolean;
  batch?: BatchAction<T>[];
  rowProps?: (r: T) => RowProps;
  tableClassName?: string;
  tableProps?: Pick<TableProps<T>, 'scroll' | 'tableLayout'>;
  /** 错误码要特别说的（审计 429 BUSY），回空就用通用的 */
  errorMessage?: (e: unknown) => string | undefined;
  /** 出错提示下面、统计卡上面的东西（页面自己的提示：筛选项取不到、"已标为已读"……） */
  above?: ReactNode;
  /** 每次取到一页（页头按钮要看统计，例如"全部标已读"） */
  onData?: (d: Page<T, S>) => void;
  handle?: MutableRefObject<DataListHandle | null>;
  /** 取数（默认调后台接口；示例页给内存里的假数据） */
  fetcher?: (url: string) => Promise<Page<T, S>>;
}

/** 自定义时间超过 12 个月：判断只写一处，在 ListFilters（B6-9b：不用 DataList 的列表页也要先在前端拦） */
export { rangeTooLong } from './ListFilters';

/** 按"字"（码点）数 */
const chars = (s: string) => [...s].length;
/**
 * 搜索框合起来最多多少字节（按网址编码后算，PR #29 第 4 轮 🟢2）：关键字放在请求网址里，web 的 Nginx 一行请求头（含请求行）最长 2 KB
 * （web/http.conf 的 large_client_header_buffers 4 2k），超了整个请求 400、页面只能显示"出错了"。路径和别的参数留 1 KB，关键字合计 1000 字节：
 * 一个汉字编码后 9 字节，约 110 个汉字；英文、数字 1 字节。
 */
export const Q_MAX_BYTES = 1000;
const qBytes = (vals: string[]) => vals.reduce((n, v) => n + encodeURIComponent(v.trim()).length, 0);
/** 输入框本身的字数上限（showCount 显示出来）：防止一下粘进几万字；合起来的限制是上面的字节数 */
export const Q_MAX_CHARS = 300;
/** 字节上限折成汉字（一个汉字网址编码后 9 字节）：提示里的数字由这两个常量插值，不写死在文案里（PR #29 第 5 轮，C140） */
export const Q_MAX_CJK = Math.floor(Q_MAX_BYTES / 9);

export function DataList<T extends object, S, F extends ListState>(props: DataListProps<T, S, F>) {
  return props.state ? <DataListView {...props} state={props.state} /> : <DataListOwnState {...props} />;
}

function DataListOwnState<T extends object, S, F extends ListState>(props: DataListProps<T, S, F>) {
  const state = useListState<F>(props.id, props.defaults, props.initial);
  return <DataListView {...props} state={state} />;
}

function DataListView<T extends object, S, F extends ListState>(props: DataListProps<T, S, F> & { state: [F, (patch: Partial<F>) => void] }) {
  const { id, url, columns, filters, card, rowKey, cleared, kpis, range, empty, scoped, batch, rowProps, tableClassName, tableProps, errorMessage, above, onData, handle, fetcher } = props;
  const { t } = useTranslation();
  const me = useMe();
  const narrow = useNarrow();
  const [f, setF] = props.state;
  const pg = useCursorPages();
  const { page, after, loaded, reset } = pg;
  const [data, setData] = useState<Page<T, S> | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  const [showFilters, setShowFilters] = useState(false);
  const [selected, setSelected] = useState<(string | number)[]>([]);
  /** 只认最后一次请求的结果（连着换筛选时，慢的旧响应不覆盖新的）；crm-latest-request#2 起用共用的 useLatestRequest（原来是自己的序号） */
  const latest = useLatestRequest();
  const [tick, setTick] = useState(0);

  // 关键字、编号的输入框：回车才查，所以框里的字和筛选分开记；筛选被别处改了（清除、对象类型清空）就跟着改
  const textKeys = useMemo(() => filters.filter((d) => d.kind === 'search' || d.kind === 'text').map((d) => (d as { key: StrKey<F> }).key), [filters]);
  const [drafts, setDrafts] = useState<Record<string, string>>(() => Object.fromEntries(textKeys.map((k) => [k, (f[k] as string | undefined) ?? ''])));
  const [draftErr, setDraftErr] = useState('');
  /** 这个框换成 v 以后，所有搜索框合起来超没超字节上限；别的框按框里的字算（含还没回车的），超了就近提示、不发请求 */
  const tooLongQ = (key: string, v: string) => {
    if (qBytes(textKeys.map((k) => (k === key ? v : (drafts[k] ?? '')))) <= Q_MAX_BYTES) return false;
    setDraftErr(t('dl.qTooLong', { perBox: Q_MAX_CHARS, maxCjk: Q_MAX_CJK }));
    return true;
  };
  const textVals = textKeys.map((k) => (f[k] as string | undefined) ?? '').join('\0');
  useEffect(() => {
    setDrafts(Object.fromEntries(textKeys.map((k) => [k, (f[k] as string | undefined) ?? ''])));
    // 只在筛选值变了时同步（textVals 是这些值拼起来的）
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [textVals]);

  const tooLong = rangeTooLong(f);
  const href = url(f, after);
  const fetchPage = fetcher ?? ((u: string) => api<Page<T, S>>(u));
  const fetchRef = useRef(fetchPage);
  fetchRef.current = fetchPage;
  const errRef = useRef(errorMessage);
  errRef.current = errorMessage;
  const onDataRef = useRef(onData);
  onDataRef.current = onData;

  const load = useCallback(() => {
    const live = latest.begin();
    setError('');
    setLoading(true);
    fetchRef.current(href)
      .then((d) => {
        if (!live()) return;
        setData(d);
        setLoading(false);
        setSelected([]);
        loaded(page, d.next);
        onDataRef.current?.(d);
      })
      .catch((e: unknown) => {
        if (!live()) return;
        // 出错不留上一次的行、统计、范围提示（不然看着像新筛选 / 新时间段的结果；#135 审查 🟡1）；点"重试"再取这一页
        setData(null);
        setLoading(false);
        setError(errRef.current?.(e) || errorText(t, e));
      });
    // tick：reload() 要求同一个网址再取一次
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [href, page, loaded, t, tick, latest]);
  useEffect(() => {
    // 自定义超过 12 个月：就近提示，不查（AC-35-02）
    if (tooLong) {
      latest.begin();
      setLoading(false);
      return;
    }
    load();
  }, [load, tooLong, latest]);

  const reload = useCallback(() => setTick((n) => n + 1), []);
  if (handle) handle.current = { reload, refresh: () => (page === 1 ? reload() : reset()) };

  /** 改筛选：回第 1 页（LB-5），勾选清掉 */
  const filter = (patch: Partial<F>) => {
    setF(patch);
    reset();
    setSelected([]);
  };
  const clear = () => {
    setDraftErr('');
    setDrafts(Object.fromEntries(textKeys.map((k) => [k, ''])));
    filter(cleared);
  };

  const countOf = (d: FilterDef<F>): boolean => {
    if (d.kind === 'span') return !!f.span;
    if (d.kind === 'text' && d.counted === false) return false;
    const v = f[d.key] as string | undefined;
    return d.kind === 'search' ? !!v?.trim() : !!v;
  };
  const filterN = filters.filter(countOf).length;
  const filtered = filterN > 0 || filters.some((d) => d.kind === 'text' && !!f[d.key]);
  // 自定义超过 12 个月（没有查）：不显示上一次的行、统计、分页，免得看着像新范围的结果还能翻页（PR #27 联合审查 🟡2）
  const view = tooLong ? null : data;
  const s = view?.stats;
  const ks = s && kpis ? kpis(s) : [];
  const filtersId = `${id}-filters`;
  const rows = view?.items ?? [];
  const emptyNode = view && rows.length === 0 ? <ListEmpty filtered={filtered} onClear={clear} title={empty.title} desc={empty.desc} action={empty.action}
    timed={filters.some((d) => d.kind === 'span' && (d.fallback ?? DEFAULT_SPAN) !== 'all')} /> : null;

  const sortCol = (c: DataListColumn<T>): ColumnType<T> => {
    const { sortable, ...rest } = c;
    if (!sortable) return rest;
    return { ...rest, sorter: true, sortOrder: f.sort === 'asc' ? 'ascend' : 'descend', sortDirections: ['descend', 'ascend', 'descend'] };
  };

  const pager = view && view.total > 0 && (
    <ListPager className={narrow ? 'dl-card-pager' : undefined} total={view.total} page={page} size={f.size} hasNext={pg.hasNext}
      onFirst={pg.reset} onPrev={pg.prev} onNext={pg.next} onSize={(size) => filter({ size } as Partial<F>)} />
  );
  const selectedRows = rows.filter((r) => selected.includes(rowKey(r)));

  return (
    <div className="dl" data-testid="datalist">
      {scoped && (
        <p className="hint-inline dl-scope" data-testid="scope-hint">
          {t('dl.scopeHint', { scope: t(`role.sc.${me?.dataScope ?? 'OWN'}`) })}
        </p>
      )}
      {error && <ErrorRetry message={error} onRetry={load} />}
      {above}
      {/* ① 统计卡（按当前筛选后的全部结果，后端算；LB-3） */}
      {ks.length > 0 &&
        (narrow ? (
          <p className="kpi-line" data-testid="kpi-line">
            {ks.map((x, k) => (
              <span key={x.id} data-testid={`kpi-${x.id}`} className={x.red && x.v ? 'kpi-red' : undefined}>
                {k > 0 && ' · '}
                {x.k} <b className="v">{x.v}</b>
              </span>
            ))}
          </p>
        ) : (
          <Kpis items={ks} />
        ))}
      {/* ② 筛选条（手机收进"筛选"按钮） */}
      {narrow && (
        <div className="filters">
          <Button size="small" aria-expanded={showFilters} aria-controls={filtersId} onClick={() => setShowFilters((v) => !v)} data-testid="filters-toggle">
            {filterN ? t('apr.filtersN', { n: filterN }) : t('apr.filters')}
          </Button>
        </div>
      )}
      <div className="filters" id={filtersId} hidden={narrow && !showFilters}>
        {filters.map((d, i) => {
          if (d.kind === 'span') return <SpanFilter key={`span-${i}`} value={f} fallback={d.fallback ?? DEFAULT_SPAN} allLabel={d.allLabel} onChange={(v) => filter(v as Partial<F>)} />;
          if (d.kind === 'select')
            return (
              <Select key={d.key} allowClear showSearch={d.showSearch} optionFilterProp={d.showSearch ? 'label' : undefined} aria-label={d.label} placeholder={d.label}
                value={f[d.key] as string | undefined} className={d.className ?? 'f-sel'} data-testid={d.testId}
                onChange={(v: string | undefined) => filter(d.patch ? d.patch(v, f) : ({ [d.key]: v } as Partial<F>))} options={d.options} />
            );
          if (d.kind === 'search')
            return (
              <Input.Search key={d.key} allowClear aria-label={d.label} placeholder={d.label} value={drafts[d.key] ?? ''} className={d.className ?? 'f-q f-q-wide'}
                status={draftErr ? 'error' : undefined} onChange={(e) => setDrafts((o) => ({ ...o, [d.key]: e.target.value }))}
                maxLength={Q_MAX_CHARS}
                showCount
                onSearch={(v) => {
                  const x = v.trim();
                  if (tooLongQ(d.key, x)) return;
                  if (d.minChars && x && chars(x) < d.minChars) {
                    setDraftErr(d.minMsg ?? t('dl.qMin', { n: d.minChars }));
                    return;
                  }
                  setDraftErr('');
                  filter({ [d.key]: x } as Partial<F>);
                }} />
            );
          const off = d.disabled?.(f) ?? false;
          return (
            <Input.Search key={d.key} allowClear aria-label={d.label} placeholder={off && d.disabledHint ? d.disabledHint : d.label} value={drafts[d.key] ?? ''}
              className={d.className ?? 'f-sel'} disabled={off} data-testid={d.testId}
              maxLength={Q_MAX_CHARS} showCount onChange={(e) => setDrafts((o) => ({ ...o, [d.key]: e.target.value }))}
              onSearch={(v) => {
                if (tooLongQ(d.key, v.trim())) return;
                setDraftErr('');
                filter({ [d.key]: v.trim() || undefined } as Partial<F>);
              }} />
          );
        })}
      </div>
      {draftErr && <p className="field-error" role="alert" data-testid="q-err">{draftErr}</p>}
      {tooLong && <p className="field-error" role="alert" data-testid="range-err">{t('dl.rangeTooLong')}</p>}
      {s && range && range(s) && <RangeHint {...range(s)!} />}
      {/* ③ 批量条：勾选后出现（LB-9） */}
      {batch && <BatchBar actions={batch} rows={selectedRows} onDone={reload} />}
      {/* ④ 表格 / 手机卡片；第一次取数用骨架屏 */}
      {!view && loading && !tooLong ? (
        <div className="dl-skeleton" data-testid="list-skeleton" aria-busy="true">
          <Skeleton active title={false} paragraph={{ rows: 6 }} />
        </div>
      ) : narrow ? (
        <div className={`dl-cards ${card.listClassName ?? ''}`} data-testid={card.listTestId ?? 'dl-cards'} aria-busy={loading && !error}>
          {loading && !error && view && <Spin className="au-cards-spin" data-testid="cards-loading" />}
          {emptyNode}
          {rows.map((r) => {
            const k = rowKey(r);
            const p = rowProps?.(r);
            return (
              <div key={k} {...p} className={`card dl-card ${card.className ?? ''} ${p?.className ?? ''}`} data-testid={card.testId ?? 'dl-card'}>
                {batch && (
                  <Checkbox className="dl-card-check" checked={selected.includes(k)} aria-label={t('dl.selectRow')} onClick={(e) => e.stopPropagation()}
                    onChange={(e) => setSelected((o) => (e.target.checked ? [...o, k] : o.filter((x) => x !== k)))} />
                )}
                {card.render(r)}
              </div>
            );
          })}
          {pager}
        </div>
      ) : (
        view && (
          <div className="tbl-wrap">
            <Table<T>
              rowKey={rowKey}
              className={`dl-table ${tableClassName ?? ''}`}
              loading={loading && !error}
              dataSource={rows}
              locale={{ emptyText: emptyNode ?? ' ' }}
              pagination={false}
              {...tableProps}
              rowSelection={
                batch
                  ? {
                      selectedRowKeys: selected,
                      onChange: (keys) => setSelected(keys as (string | number)[]),
                    }
                  : undefined
              }
              onChange={(_p, _f, sorter) => {
                const o = Array.isArray(sorter) ? sorter[0]?.order : sorter.order;
                const next = o === 'ascend' ? 'asc' : 'desc';
                if (next !== f.sort) filter({ sort: next } as Partial<F>);
              }}
              onRow={rowProps ? (r) => rowProps(r) as HTMLAttributes<HTMLElement> : undefined}
              columns={columns.map(sortCol)}
            />
            {/* ⑤ 分页 */}
            {pager}
          </div>
        )
      )}
    </div>
  );
}

/** 批量条（勾了才出现）+ 二次确认（写清条数）+ 结果"成功 N 条，失败 M 条"（LB-9；执行完重取这一页、勾选清掉，结果留着） */
function BatchBar<T>({ actions, rows, onDone }: { actions: BatchAction<T>[]; rows: T[]; onDone: () => void }) {
  const { t } = useTranslation();
  const [act, setAct] = useState<BatchAction<T> | null>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState('');
  const [result, setResult] = useState<BatchResult | null>(null);
  // 确认框打开期间页面重渲染（form 里的下拉改了值）：按 key 取这一次渲染的动作，form、check、run 都用最新的
  const cur = act ? (actions.find((a) => a.key === act.key) ?? act) : null;
  const run = async () => {
    if (!act || !cur) return;
    const bad = cur.check?.();
    if (bad) return setErr(bad);
    setBusy(true);
    setErr('');
    try {
      const r = await cur.run(rows);
      setResult(r);
      setAct(null);
      onDone();
    } catch (e) {
      setErr(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      {result && <BatchDone result={result} onClose={() => setResult(null)} />}
      {rows.length > 0 && (
        <div className="dl-batch" data-testid="batch-bar">
          <span>{t('dl.selected', { n: rows.length })}</span>
          {actions.map((a) => (
            <Button key={a.key} size="small" danger={a.danger} disabled={!!a.disabledReason} title={a.disabledReason} onClick={() => { setErr(''); setResult(null); setAct(a); }} data-testid={`batch-${a.key}`}>
              {a.label}
            </Button>
          ))}
        </div>
      )}
      <Modal open={!!act} title={act?.label} okText={t('dl.batchOk')} cancelText={t('notices.cancel')} okButtonProps={{ danger: act?.danger, loading: busy, disabled: busy }}
        onCancel={() => setAct(null)} onOk={() => void run()} destroyOnHidden>
        {cur?.form}
        <p data-testid="batch-confirm">{t('dl.batchConfirm', { n: rows.length, action: act?.label ?? '' })}</p>
        {err && <Alert type="error" role="alert" message={err} data-testid="batch-error" />}
      </Modal>
    </>
  );
}

/** 批量结果：一条都没失败是绿色；有失败的是黄色，下面列每条失败的原因 */
export function BatchDone({ result, onClose }: { result: BatchResult; onClose: () => void }) {
  const { t } = useTranslation();
  const failed = result.failed.length;
  return (
    <Alert type={failed ? 'warning' : 'success'} showIcon closable onClose={onClose} style={{ marginBottom: 12 }} data-testid="batch-result"
      message={t(failed ? 'dl.batchResult' : 'dl.batchAllOk', { ok: result.ok, failed })}
      description={
        failed ? (
          <ul className="dl-batch-fails">
            {result.failed.map((x) => (
              <li key={x.id}>{t('dl.batchFail', { id: x.id, reason: x.reason })}</li>
            ))}
          </ul>
        ) : undefined
      } />
  );
}

/** "数据范围"一列（全部 / 本团队 / 名下）：员工列表、示例页用；拿不到值写"—" */
export function DataScopeLabel({ v }: { v?: string | null }) {
  const { t } = useTranslation();
  if (v !== 'ALL' && v !== 'TEAM' && v !== 'OWN') return <span className="subtle">—</span>;
  return <span data-testid="scope-cell">{t(`role.sc.${v}`)}</span>;
}

export function dataScopeColumn<T>(title: string, get: (r: T) => string | null | undefined, extra: Partial<ColumnType<T>> = {}): DataListColumn<T> {
  return { title, key: 'dataScope', className: 'nowrap dl-nowrap', render: (_: unknown, r: T) => <DataScopeLabel v={get(r)} />, ...extra };
}

/** 按数据范围筛选的下拉选项（全部 / 本团队 / 名下） */
export function dataScopeOptions(t: (k: string) => string) {
  return (['ALL', 'TEAM', 'OWN'] as const).map((v) => ({ value: v, label: t(`role.sc.${v}`) }));
}
