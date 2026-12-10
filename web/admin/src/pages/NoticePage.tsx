import { useCallback, useEffect, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Alert, Button, Input, Popconfirm, Select, Table, Tag } from 'antd';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { useNarrow } from '../hooks';
import { useMe } from '../auth/me';
import { Kpis } from '../components/ListBits';
import { ErrorRetry, ListEmpty, ListPager, RangeHint, SpanFilter, spanParams, type Span } from '../components/ListFilters';
import { Bidi, hasControls, visibleControls } from '../safeText';
import { useListState } from '../listState';
import { useCursorPages, type Page } from './listPaging';

/** 站内信有变化（标已读、全部标已读）：顶栏铃铛重取未读数 */
export const NOTICES_CHANGED_EVENT = 'crm:notices-changed';
const changed = () => window.dispatchEvent(new CustomEvent(NOTICES_CHANGED_EVENT));

export interface NoticeRow {
  id: number;
  type: string;
  event: string;
  params: string;
  objectType: string | null;
  objectId: string | null;
  at: string;
  read: boolean;
}

interface Stats {
  all: number;
  unread: number;
  today: number;
  /** 不限时间时是 null */
  from: string | null;
  to: string;
}

/** 原型的 7 类 */
export const NOTICE_TYPES = ['APPROVAL', 'CUSTOMER', 'FUNDS', 'REBATE', 'MT5', 'SYSTEM', 'SECURITY'] as const;
const TYPE_COLOR: Record<string, string | undefined> = { APPROVAL: 'blue', FUNDS: 'orange', SECURITY: 'red' };

function parse(p: string): Record<string, string> {
  try {
    const o = JSON.parse(p) as unknown;
    return o && typeof o === 'object' ? (o as Record<string, string>) : {};
  } catch {
    return {};
  }
}

/**
 * 站内信文案：后端只存参数，按当前语言拼（不存 HTML；React 按文本显示）。参数里用户填的字（驳回原因、单号……）先把双向控制符、
 * 零宽字符变成看得见的 \uXXXX（运维安全审查 🟢3），免得把后面的字倒过来显示。
 */
/** 参数里有没有方向控制符、零宽字符（noticeText 已经把它们换成 \uXXXX 了，"含隐藏字符"标签要看原文；PR #18 复审 🟢1） */
export function paramsHaveControls(params: string): boolean {
  return Object.values(parse(params)).some((v) => typeof v === 'string' && hasControls(v));
}

export function noticeText(t: TFunction, lang: string, n: Pick<NoticeRow, 'event' | 'params'>): string {
  const raw = parse(n.params);
  const p: Record<string, string> = {};
  for (const [k, v] of Object.entries(raw)) p[k] = typeof v === 'string' ? visibleControls(v) : v;
  if (n.event === 'E-39') {
    const type = (lang.startsWith('en') ? p.typeEn : p.typeZh) ?? p.type ?? '';
    if (p.result === 'REJECTED') return t('notices.e39.rejected', { no: p.no, type, reason: p.reason ?? '' });
    return t('notices.e39.approved', { no: p.no, type });
  }
  return t('notices.unknown', { event: n.event, no: p.no ?? '' });
}

/** 顶栏铃铛的未读数（/api/admin/notices/badge）：每分钟重取一次，标已读后马上重取；取不到时是 0 */
export function useNoticeBadge(): number {
  const me = useMe();
  const [n, setN] = useState(0);
  // 只按"是谁"重新订阅（不按 me 对象）：换页时外壳重取"我是谁"会换一个新对象，不能靠它顺带重取未读数，标已读后的重取靠 NOTICES_CHANGED 事件
  const who = me && !me.testAdmin ? me.staffId : null;
  useEffect(() => {
    if (who === null) return;
    let live = true;
    const load = () =>
      api<{ unread: number }>('/api/admin/notices/badge')
        .then((b) => live && setN(b.unread))
        .catch(() => live && setN(0));
    void load();
    window.addEventListener(NOTICES_CHANGED_EVENT, load);
    const timer = setInterval(load, 60_000);
    return () => {
      live = false;
      window.removeEventListener(NOTICES_CHANGED_EVENT, load);
      clearInterval(timer);
    };
  }, [who]);
  return n;
}

interface Filters {
  type?: string;
  read?: string;
  q: string;
  span?: Span;
  from?: string;
  to?: string;
  sort: 'desc' | 'asc';
  size: number;
}

const CLEARED: Partial<Filters> = { type: undefined, read: undefined, q: '', span: undefined, from: undefined, to: undefined };

/**
 * 通知中心（L23，原型 notices 页；说明书 32 的 TZ-8、TZ-9；第 1 批 D3a，PR #18 产品审查改）：自己的站内信。筛类型、已读，
 * 搜单号、类型、驳回原因（≥ 2 个字）；时间默认"全部"——LB-2 例外（🟡6）：和铃铛的全部未读、"全部标已读"同一口径，
 * 快捷 今天 / 近 7 天 / 近 30 天、自定义照常；
 * 统计卡 未读 / 今天 / 全部（按筛选后的全部结果）；未读加粗；点一条标已读并打开对应的页；全部标已读（页面里二次确认）。服务端分页 + 快照号。
 */
export function NoticeListPage() {
  const { t, i18n } = useTranslation();
  const narrow = useNarrow();
  const navigate = useNavigate();
  const [f, setF] = useListState<Filters>('notices', { q: '', sort: 'desc', size: 10 });
  const pg = useCursorPages();
  const { page, after, loaded, reset } = pg;
  const [q, setQ] = useState(f.q);
  const [qErr, setQErr] = useState('');
  const [data, setData] = useState<Page<NoticeRow, Stats> | null>(null);
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [showFilters, setShowFilters] = useState(false);
  /** 只认最后一次请求的结果（连着换筛选时，慢的旧响应不覆盖新的；🟢5） */
  const seq = useRef(0);
  /** 请求在路上（换页、换筛选时表格转圈，不让旧的行配着新的页码；PR #18 复审 🟢3） */
  const [loading, setLoading] = useState(true);

  const load = useCallback(() => {
    const ps = new URLSearchParams({ size: String(f.size), sort: f.sort });
    if (f.type) ps.set('type', f.type);
    if (f.read) ps.set('read', f.read);
    if (f.q.trim()) ps.set('q', f.q.trim());
    const sp = spanParams(f);
    for (const k of ['span', 'from', 'to'] as const) {
      const v = sp[k];
      if (v) ps.set(k, v);
    }
    if (after) ps.set('after', after);
    const my = ++seq.current;
    setError('');
    setLoading(true);
    api<Page<NoticeRow, Stats>>(`/api/admin/notices?${ps}`)
      .then((d) => {
        if (my !== seq.current) return;
        setData(d);
        setLoading(false);
        loaded(page, d.next);
      })
      .catch((e: unknown) => {
        if (my !== seq.current) return;
        setLoading(false);
        setError(errorText(t, e));
      });
  }, [f, page, after, loaded, t]);
  useEffect(load, [load]);

  /** 筛选变了回第 1 页（LB-5） */
  const filter = (patch: Partial<Filters>) => {
    setF(patch);
    reset();
  };
  const clear = () => {
    setQ('');
    setQErr('');
    filter(CLEARED);
  };
  const search = (v: string) => {
    const x = v.trim();
    // 按字（码点）数，和后端一样：一个表情是 1 个字（🟢4）
    if ([...x].length === 1) {
      setQErr(t('notices.qMin'));
      return;
    }
    setQErr('');
    filter({ q: x });
  };
  const open = async (n: NoticeRow) => {
    try {
      if (!n.read) await api(`/api/admin/notices/${n.id}/read`, {});
      changed();
    } catch (e) {
      setError(errorText(t, e));
      return;
    }
    if (n.objectType === 'approval' && n.objectId) navigate(`/approvals/${n.objectId}`);
    else load();
  };
  const readAll = async () => {
    setError('');
    try {
      const r = await api<{ marked: number }>('/api/admin/notices/read-all', {});
      setDone(t('notices.readAllDone', { n: r.marked }));
      changed();
      if (page === 1) load();
      else reset();
    } catch (e) {
      setError(errorText(t, e));
    }
  };
  const s = data?.stats;
  const kpis = s
    ? [
        { k: t('notices.kpi.unread'), v: s.unread, id: 'unread' },
        { k: t('notices.kpi.today'), v: s.today, id: 'today' },
        { k: t('notices.kpi.all'), v: s.all, id: 'all' },
      ]
    : [];
  const filterN = [f.type, f.read, f.span].filter(Boolean).length + (f.q.trim() ? 1 : 0);
  return (
    <>
      <div className="ph ph-row">
        <h1>{t('notices.title')}</h1>
        {!!s?.unread && (
          <Popconfirm title={t('notices.readAllConfirm')} okText={t('notices.readAll')} cancelText={t('notices.cancel')} onConfirm={() => void readAll()}>
            <Button data-testid="read-all">{t('notices.readAll')}</Button>
          </Popconfirm>
        )}
      </div>
      <p className="hint">{t('notices.sub')}</p>
      {error && <ErrorRetry message={error} onRetry={load} />}
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      {s &&
        (narrow ? (
          <p className="kpi-line" data-testid="kpi-line">
            {kpis.map((x, k) => (
              <span key={x.id} data-testid={`kpi-${x.id}`}>
                {k > 0 && ' · '}
                {x.k} <b className="v">{x.v}</b>
              </span>
            ))}
          </p>
        ) : (
          <Kpis items={kpis} />
        ))}
      {narrow && (
        <div className="filters">
          <Button size="small" aria-expanded={showFilters} aria-controls="nt-filters" onClick={() => setShowFilters((v) => !v)} data-testid="filters-toggle">
            {filterN ? t('apr.filtersN', { n: filterN }) : t('apr.filters')}
          </Button>
        </div>
      )}
      <div className="filters" id="nt-filters" hidden={narrow && !showFilters}>
        <Input.Search allowClear aria-label={t('notices.search')} placeholder={t('notices.search')} value={q} className="f-q f-q-wide"
          status={qErr ? 'error' : undefined} onChange={(e) => setQ(e.target.value)} onSearch={search} />
        <Select allowClear aria-label={t('notices.col.type')} placeholder={t('notices.col.type')} value={f.type} className="f-sel" onChange={(v) => filter({ type: v })}
          options={NOTICE_TYPES.map((x) => ({ value: x, label: t(`notices.type.${x}`) }))} />
        <Select allowClear aria-label={t('notices.col.status')} placeholder={t('notices.col.status')} value={f.read} className="f-sel" onChange={(v) => filter({ read: v })}
          options={(['unread', 'read'] as const).map((x) => ({ value: x, label: t(`notices.read.${x}`) }))} />
        {/* 默认"全部"：LB-2 例外（🟡6），见上面的说明 */}
        <SpanFilter value={f} fallback="all" onChange={(v) => filter(v)} />
      </div>
      {qErr && <p className="field-error" role="alert" data-testid="q-err">{qErr}</p>}
      {s && <RangeHint from={s.from} to={s.to} />}
      <div className="tbl-wrap">
        <Table<NoticeRow>
          rowKey="id"
          className="apr-table nt-table"
          size={narrow ? 'small' : undefined}
          loading={loading && !error}
          dataSource={data?.items ?? []}
          locale={{ emptyText: data ? <ListEmpty filtered={filterN > 0} onClear={clear} title={t('notices.empty')} desc={t('notices.emptyD')} /> : ' ' }}
          pagination={false}
          onChange={(_p, _f, sorter) => {
            const o = Array.isArray(sorter) ? sorter[0]?.order : sorter.order;
            const next = o === 'ascend' ? 'asc' : 'desc';
            if (next !== f.sort) filter({ sort: next });
          }}
          onRow={(n) => ({
            tabIndex: 0,
            className: `apr-row${n.read ? '' : ' nt-unread'}`,
            'aria-label': noticeText(t, i18n.language, n),
            onClick: () => void open(n),
            onKeyDown: (e) => {
              if (e.target !== e.currentTarget || (e.key !== 'Enter' && e.key !== ' ')) return;
              e.preventDefault();
              void open(n);
            },
          })}
          columns={[
            { title: t('notices.col.type'), dataIndex: 'type', className: 'nowrap', render: (v: string) => <Tag color={TYPE_COLOR[v]}>{t(`notices.type.${v}`)}</Tag> },
            {
              title: t('notices.col.at'),
              dataIndex: 'at',
              className: 'nowrap',
              responsive: ['md'],
              sorter: true,
              sortOrder: f.sort === 'asc' ? 'ascend' : 'descend',
              sortDirections: ['descend', 'ascend', 'descend'],
            },
            {
              title: t('notices.col.text'),
              key: 'text',
              render: (_: unknown, n) => (
                <>
                  <Bidi className="nt-text" text={noticeText(t, i18n.language, n)} hidden={paramsHaveControls(n.params)} />
                  {narrow && <div className="subtle">{n.at}</div>}
                </>
              ),
            },
            {
              title: t('notices.col.status'),
              dataIndex: 'read',
              className: 'nowrap',
              render: (v: boolean) => (v ? <span className="subtle">{t('notices.read.read')}</span> : <Tag color="blue">{t('notices.read.unread')}</Tag>),
            },
          ]}
        />
        {data && data.total > 0 && (
          <ListPager total={data.total} page={page} size={f.size} hasNext={pg.hasNext} onFirst={pg.reset} onPrev={pg.prev} onNext={pg.next} onSize={(size) => filter({ size })} />
        )}
      </div>
    </>
  );
}
