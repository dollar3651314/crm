import { useCallback, useEffect, useRef, useState } from 'react';
import { Button, Input, Select, Spin, Table, Tag, Tooltip } from 'antd';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { useLocation, useNavigate } from 'react-router-dom';
import { ApiError, api, errorText } from '../api';
import { useNarrow } from '../hooks';
import { Kpis } from '../components/ListBits';
import { ErrorRetry, ListEmpty, ListPager, RangeHint, SpanFilter, spanParams, type Span } from '../components/ListFilters';
import { Bidi, visibleControls } from '../safeText';
import { can, useMe } from '../auth/me';
import { NoPermission } from './StaffPage';
import { useListState } from '../listState';
import { useCursorPages, type Page } from './listPaging';
import { OBJECT_TYPE_KEYS, actionLabel, actionOptions, categoryLabel, changes, extras, objectLabel, objectTypeLabel, systemSuffix, type Shown } from './auditText';

export interface AuditRow {
  id: number;
  at: string;
  actorType: string;
  actorId: number | null;
  actorName: string;
  category: string;
  objectType: string | null;
  objectId: string | null;
  /** 后端按对象类型批量查的显示名（员工名字、APR- 单号……）；查不到、没权限看是 null */
  objectName?: string | null;
  action: string;
  before: string | null;
  after: string | null;
  extra: string | null;
  ip: string | null;
  reason: string | null;
  highRisk: boolean;
}

interface Stats {
  records: number;
  today: number;
  highRisk: number;
  idViews: number;
  from: string | null;
  to: string;
}

interface Options {
  categories: string[];
  actors: { value: string; type: string; name: string }[];
  actions: string[];
}

/** 查不到对照的值：原样显示，后面灰字"原始值"（🔴1） */
export function RawText({ v }: { v: Shown }) {
  const { t } = useTranslation();
  // 藏起来的值：虚线下划线 + 悬停说明（PR #20 审查 🟢4：只看到"已隐藏 → 已隐藏"看不出为什么）
  if (v.hidden)
    return (
      <Tooltip title={t('audit.hiddenTip')}>
        <span className="hidden-val" data-testid="hidden-val" tabIndex={0} aria-label={`${v.text}（${t('audit.hiddenTip')}）`}>
          <Bidi text={v.text} />
        </span>
      </Tooltip>
    );
  if (!v.raw) return <Bidi text={v.text} />;
  return (
    <>
      <Bidi text={v.text} />
      <Tooltip title={t('audit.rawTip')}>
        <span className="raw-tag" data-testid="raw">{t('audit.raw')}</span>
      </Tooltip>
    </>
  );
}

/**
 * 经办人：员工写名字；系统写"系统"，名字有后缀的写"系统 · 定时器"（🟢11）；服务器命令、测试管理员、客户写"类型 · 名字"。
 * 库里服务器命令的名字是"服务器命令·<姓名>"（Audit.Actor），去掉这个前缀免得中文重复两遍、英文夹中文。
 */
export function actorLabel(t: TFunction, lang: string, r: Pick<AuditRow, 'actorType' | 'actorName'>): string {
  if (r.actorType === 'STAFF') return r.actorName;
  const type = t(`audit.actor.${r.actorType}`, { defaultValue: r.actorType });
  if (r.actorType === 'SYSTEM') {
    const suffix = systemSuffix(lang, r.actorName ?? '');
    return suffix ? `${type} · ${suffix.text}` : type;
  }
  const name = r.actorName.replace(/^服务器命令\s*[·・]\s*/, '');
  return name ? `${type} · ${name}` : type;
}

/** 对象：类型 + 名字 / 单号 */
function ObjectCell({ r }: { r: AuditRow }) {
  const { i18n } = useTranslation();
  const o = objectLabel(i18n.language, r);
  if (!o) return <span className="subtle">—</span>;
  return (
    <span data-testid="au-object">
      <RawText v={o.type} /> <Bidi className="au-obj-name" text={o.name} />
    </span>
  );
}

/** 改了什么：逐字段一行；"附带："一行 */
function Changes({ r }: { r: AuditRow }) {
  const { t, i18n } = useTranslation();
  const cs = changes(i18n.language, r);
  const xs = extras(i18n.language, r);
  if (!cs.length && !xs.length) return <span className="subtle">—</span>;
  return (
    <div className="au-diff" data-testid="au-diff">
      {cs.map((c) => (
        <div key={c.key}>
          <RawText v={c.field} />
          {t('audit.colon')}
          {c.before && (
            <>
              <RawText v={c.before} /> →{' '}
            </>
          )}
          {c.after && <RawText v={c.after} />}
          {c.note && (
            <>
              {i18n.language.startsWith('en') ? ' (' : '（'}
              <RawText v={c.note} />
              {i18n.language.startsWith('en') ? ')' : '）'}
            </>
          )}
        </div>
      ))}
      {xs.length > 0 && (
        <div className="au-extra" data-testid="au-extra">
          {t('audit.extra')}
          {xs.map((x, k) => (
            <span key={k}>
              {k > 0 && t('audit.sep')}
              <RawText v={x} />
            </span>
          ))}
        </div>
      )}
    </div>
  );
}

interface Filters {
  q: string;
  category?: string;
  actor?: string;
  objectType?: string;
  objectId?: string;
  action?: string;
  highRisk?: string;
  span?: Span;
  from?: string;
  to?: string;
  sort: 'desc' | 'asc';
  size: number;
}

const DEFAULTS: Filters = { q: '', sort: 'desc', size: 10 };
const CLEARED: Partial<Filters> = {
  q: '', category: undefined, actor: undefined, objectType: undefined, objectId: undefined, action: undefined, highRisk: undefined,
  span: undefined, from: undefined, to: undefined,
};

/**
 * 审计日志（L12，原型 v6 audit 页；说明书 33 的 SJ-6、SJ-8，说明书 35 的列表规则；第 1 批 D3a，PR #18 产品审查改）。要 XT-08。
 * 只能看：谁都不能改、不能删，第一期没有导出。不是超管只看"资金"类（后端强制，前端只是类别选项跟着少，也不显示"看证件"统计卡）。
 * 一行写成人话：动作、对象、改了什么按 config/auditLabels.json 翻成当前语言（auditText.ts），查不到的原样 + 灰字"原始值"。
 * 统计卡 记录 / 今天 / 高危操作 / 看证件（只超管）；筛搜索（≥ 2 个字）、类别、经办人、对象（类型 + 编号）、动作、高危、时间
 * （全部 = 最近 12 个月 / 今天 / 近 7 天 / 近 30 天（默认）/ 自定义，最多 12 个月）。窄屏（390）每条一张卡片：做了什么 + ★、经办人 · 时间、对象、改了什么、原因。
 */
export function AuditListPage() {
  const me = useMe();
  if (!can(me, 'XT-08')) return <NoPermission />;
  return <AuditList superAdmin={!!me?.superAdmin} />;
}

function AuditList({ superAdmin }: { superAdmin: boolean }) {
  const { t, i18n } = useTranslation();
  const lang = i18n.language;
  const narrow = useNarrow();
  // 别的页带来的筛选（通知模板编辑页的"查看修改记录"：对象 = 这个模板、时间 = 全部；PR #19 产品审查 🟡4）：只用带来的，记住的旧筛选不要（useListState 的 override）；用一次就从历史记录里清掉
  const location = useLocation();
  const navigate = useNavigate();
  const incoming = (location.state as { auditFilter?: Partial<Filters> } | null)?.auditFilter;
  const [f, setF] = useListState<Filters>('audit', DEFAULTS, incoming ? { span: 'all', ...incoming } : undefined);
  useEffect(() => {
    if (incoming) navigate(location.pathname, { replace: true, state: null });
  }, [incoming, location.pathname, navigate]);
  const pg = useCursorPages();
  const { page, after, loaded, reset } = pg;
  const [q, setQ] = useState(f.q);
  const [qErr, setQErr] = useState('');
  const [objId, setObjId] = useState(f.objectId ?? '');
  const [data, setData] = useState<Page<AuditRow, Stats> | null>(null);
  const [opts, setOpts] = useState<Options | null>(null);
  const [optsErr, setOptsErr] = useState('');
  const [optsTry, setOptsTry] = useState(0);
  const [error, setError] = useState('');
  /** 只认最后一次请求的结果（连着换筛选时，慢的旧响应不覆盖新的；🟢5） */
  const seq = useRef(0);
  /** 请求在路上（换页、换筛选时表格转圈，不让旧的行配着新的页码；PR #18 复审 🟢3） */
  const [loading, setLoading] = useState(true);
  const [showFilters, setShowFilters] = useState(false);

  const range = new URLSearchParams();
  const sp = spanParams(f);
  for (const k of ['span', 'from', 'to'] as const) {
    const v = sp[k];
    if (v) range.set(k, v);
  }
  const rangeKey = range.toString();

  // 筛选项取不到要说出来、给"重试"（运维安全审查 🟡1：原来悄悄变成空下拉，像"没有数据"）
  useEffect(() => {
    let live = true;
    setOptsErr('');
    api<Options>(`/api/admin/audit/options${rangeKey ? `?${rangeKey}` : ''}`)
      .then((o) => live && setOpts(o))
      .catch((e: unknown) => {
        if (!live) return;
        setOpts(null);
        setOptsErr(errorText(t, e));
      });
    return () => {
      live = false;
    };
  }, [rangeKey, optsTry, t]);

  const load = useCallback(() => {
    const ps = new URLSearchParams({ size: String(f.size), sort: f.sort });
    for (const k of ['category', 'actor', 'objectType', 'objectId', 'action', 'highRisk'] as const) {
      const v = f[k];
      if (v) ps.set(k, v);
    }
    const sp = spanParams(f);
    for (const k of ['span', 'from', 'to'] as const) {
      const v = sp[k];
      if (v) ps.set(k, v);
    }
    if (f.q.trim()) ps.set('q', f.q.trim());
    if (after) ps.set('after', after);
    const my = ++seq.current;
    setError('');
    setLoading(true);
    api<Page<AuditRow, Stats>>(`/api/admin/audit?${ps}`)
      .then((d) => {
        if (my !== seq.current) return;
        setData(d);
        setLoading(false);
        loaded(page, d.next);
      })
      .catch((e: unknown) => {
        if (my !== seq.current) return;
        setLoading(false);
        // 每人同时只跑一个审计查询：429 BUSY 说清楚是"你自己上一个还没完"（PR #18 复审 🟢2），不用通用的"系统繁忙"
        setError(e instanceof ApiError && e.code === 'BUSY' ? t('audit.busy') : errorText(t, e));
      });
  }, [f, page, after, loaded, t]);
  useEffect(load, [load]);

  const filter = (patch: Partial<Filters>) => {
    setF(patch);
    reset();
  };
  const clear = () => {
    setQ('');
    setQErr('');
    setObjId('');
    filter(CLEARED);
  };
  const search = (v: string) => {
    const s = v.trim();
    // 按字（码点）数，和后端一样：一个表情是 1 个字（🟢4）
    if ([...s].length === 1) {
      setQErr(t('audit.qMin'));
      return;
    }
    setQErr('');
    filter({ q: s });
  };
  const s = data?.stats;
  const kpis = s
    ? [
        { k: t('audit.kpi.records'), v: s.records, id: 'records' },
        { k: t('audit.kpi.today'), v: s.today, id: 'today' },
        { k: t('audit.kpi.highRisk'), v: s.highRisk, id: 'highRisk' },
        // 看证件只有超管看得到（别人只看资金类，这个数永远是 0；🟢12）
        ...(superAdmin ? [{ k: t('audit.kpi.idViews'), v: s.idViews, id: 'idViews' }] : []),
      ]
    : [];
  const filterN = [f.category, f.actor, f.objectType, f.action, f.highRisk, f.span].filter(Boolean).length + (f.q ? 1 : 0);
  const filtered = filterN > 0;
  const empty = (
    <ListEmpty filtered={filtered} onClear={clear} title={t(superAdmin ? 'audit.empty' : 'audit.emptyFunds')}
      desc={t(superAdmin ? 'audit.emptyD' : 'audit.emptyFundsD')} />
  );
  const star = (r: AuditRow) => r.highRisk && <Tag color="red" className="au-star" data-testid="high-risk">★ {t('audit.highRiskTag')}</Tag>;
  return (
    <>
      <div className="ph">
        <h1>{t('audit.title')}</h1>
      </div>
      <p className="hint">{t('audit.sub')}</p>
      {error && <ErrorRetry message={error} onRetry={load} />}
      {optsErr && <ErrorRetry id="opts-error" message={t('audit.optsFailed', { msg: optsErr })} onRetry={() => setOptsTry((n) => n + 1)} />}
      {s &&
        (narrow ? (
          <p className="kpi-line" data-testid="kpi-line">
            {kpis.map((x, k) => (
              <span key={x.id} data-testid={`kpi-${x.id}`} className={x.id === 'highRisk' && x.v ? 'kpi-red' : undefined}>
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
          <Button size="small" aria-expanded={showFilters} aria-controls="au-filters" onClick={() => setShowFilters((v) => !v)} data-testid="filters-toggle">
            {filterN ? t('apr.filtersN', { n: filterN }) : t('apr.filters')}
          </Button>
        </div>
      )}
      <div className="filters" id="au-filters" hidden={narrow && !showFilters}>
        <Input.Search allowClear aria-label={t(superAdmin ? 'audit.search' : 'audit.searchFunds')} placeholder={t(superAdmin ? 'audit.search' : 'audit.searchFunds')} value={q} className="f-q f-q-wide" status={qErr ? 'error' : undefined}
          onChange={(e) => setQ(e.target.value)} onSearch={search} />
        <Select allowClear aria-label={t('audit.col.category')} placeholder={t('audit.col.category')} value={f.category} className="f-sel"
          onChange={(v) => filter({ category: v })}
          options={(opts?.categories ?? []).map((c) => ({ value: c, label: categoryLabel(lang, c).text }))} />
        <Select allowClear showSearch optionFilterProp="label" aria-label={t('audit.col.actor')} placeholder={t('audit.col.actor')} value={f.actor} className="f-sel"
          onChange={(v) => filter({ actor: v })}
          options={(opts?.actors ?? []).map((a) => ({ value: a.value, label: visibleControls(actorLabel(t, lang, { actorType: a.type, actorName: a.name })) }))} />
        <Select allowClear aria-label={t('audit.objType')} placeholder={t('audit.objType')} value={f.objectType} className="f-sel" data-testid="obj-type"
          onChange={(v) => {
            if (!v) setObjId('');
            filter({ objectType: v, objectId: v ? f.objectId : undefined });
          }}
          options={OBJECT_TYPE_KEYS.map((k) => ({ value: k, label: objectTypeLabel(lang, k).text }))} />
        <Input.Search allowClear aria-label={t('audit.objId')} placeholder={f.objectType ? t('audit.objId') : t('audit.objIdNeedsType')} value={objId}
          className="f-sel f-objid" disabled={!f.objectType} data-testid="obj-id"
          onChange={(e) => setObjId(e.target.value)} onSearch={(v) => filter({ objectId: v.trim() || undefined })} />
        <Select allowClear showSearch optionFilterProp="label" aria-label={t('audit.col.action')} placeholder={t('audit.col.action')} value={f.action} className="f-sel"
          onChange={(v) => filter({ action: v })} options={actionOptions(lang, opts?.actions ?? [])} />
        <Select allowClear aria-label={t('audit.highRisk')} placeholder={t('audit.highRisk')} value={f.highRisk} className="f-sel"
          onChange={(v) => filter({ highRisk: v })}
          options={[{ value: 'true', label: t('audit.highRiskOnly') }, { value: 'false', label: t('audit.highRiskNot') }]} />
        <SpanFilter value={f} fallback="30d" allLabel={t('list.spanAll12')} onChange={(v) => filter(v)} />
      </div>
      {qErr && <p className="field-error" role="alert" data-testid="q-err">{qErr}</p>}
      {s && <RangeHint from={s.from} to={s.to} />}
      {narrow ? (
        <div className="au-cards" data-testid="au-cards" aria-busy={loading && !error}>
          {loading && !error && <Spin className="au-cards-spin" data-testid="cards-loading" />}
          {data && data.items.length === 0 && empty}
          {data?.items.map((r) => (
            <div key={r.id} className="card au-card" data-testid="au-card">
              <div className="au-card-1">
                <b><RawText v={actionLabel(lang, r.action)} /></b> {star(r)}
              </div>
              <div className="subtle"><Bidi text={actorLabel(t, lang, r)} /> · {r.at}</div>
              <div><ObjectCell r={r} /> <span className="subtle">· <RawText v={categoryLabel(lang, r.category)} /></span></div>
              <Changes r={r} />
              {r.reason && <div className="subtle">{t('audit.col.reason')}{t('audit.colon')}<Bidi multiline text={r.reason} /></div>}
            </div>
          ))}
          {data && data.total > 0 && (
            <ListPager className="au-card-pager" total={data.total} page={page} size={f.size} hasNext={pg.hasNext} onFirst={pg.reset} onPrev={pg.prev} onNext={pg.next}
              onSize={(size) => filter({ size })} />
          )}
        </div>
      ) : (
        <div className="tbl-wrap">
          <Table<AuditRow>
            rowKey="id"
            className="apr-table au-table"
            loading={loading && !error}
            dataSource={data?.items ?? []}
            scroll={{ x: 1100 }}
            locale={{ emptyText: data ? empty : ' ' }}
            pagination={false}
            onChange={(_p, _f, sorter) => {
              const o = Array.isArray(sorter) ? sorter[0]?.order : sorter.order;
              const next = o === 'ascend' ? 'asc' : 'desc';
              if (next !== f.sort) filter({ sort: next });
            }}
            columns={[
              {
                title: t('audit.col.at'),
                dataIndex: 'at',
                className: 'nowrap',
                sorter: true,
                sortOrder: f.sort === 'asc' ? 'ascend' : 'descend',
                sortDirections: ['descend', 'ascend', 'descend'],
              },
              { title: t('audit.col.actor'), key: 'actor', render: (_: unknown, r) => <span><Bidi text={actorLabel(t, lang, r)} />{r.ip && <div className="subtle">{r.ip}</div>}</span> },
              {
                title: t('audit.col.action'),
                key: 'action',
                render: (_: unknown, r) => (
                  <div className="au-act">
                    <span><RawText v={actionLabel(lang, r.action)} /></span>
                    {r.highRisk && <div>{star(r)}</div>}
                    <div className="subtle"><RawText v={categoryLabel(lang, r.category)} /></div>
                  </div>
                ),
              },
              { title: t('audit.col.object'), key: 'object', render: (_: unknown, r) => <ObjectCell r={r} /> },
              { title: t('audit.col.diff'), key: 'diff', render: (_: unknown, r) => <Changes r={r} /> },
              { title: t('audit.col.reason'), dataIndex: 'reason', render: (v: string | null) => (v ? <Bidi multiline text={v} /> : '—') },
            ]}
          />
          {data && data.total > 0 && (
            <ListPager total={data.total} page={page} size={f.size} hasNext={pg.hasNext} onFirst={pg.reset} onPrev={pg.prev} onNext={pg.next} onSize={(size) => filter({ size })} />
          )}
        </div>
      )}
    </>
  );
}
