import { useEffect, useState } from 'react';
import { Tag, Tooltip } from 'antd';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { useLocation, useNavigate } from 'react-router-dom';
import { ApiError, api, errorText } from '../api';
import { DataList, type FilterDef, type ListState } from '../components/DataList';
import { ErrorRetry, spanParams } from '../components/ListFilters';
import { Bidi, visibleControls } from '../safeText';
import { can, useMe } from '../auth/me';
import { NoPermission } from './StaffPage';
import { useListState } from '../listState';
import { OBJECT_TYPE_KEYS, actionLabel, actionOptions, categoryLabel, changes, extras, objectLabel, objectTypeLabel, systemSuffix, type Shown } from './auditText';
import { PageHead } from '../components/PageHead';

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

/** 时间：日期、时分秒各一块，宽屏表格里可以分两行 */
function AtCell({ v }: { v: string }) {
  const [d, tm] = v.split(' ');
  return (
    <span className="au-at">
      <span>{d}</span> {tm && <span>{tm}</span>}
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

interface Filters extends ListState {
  q: string;
  category?: string;
  actor?: string;
  objectType?: string;
  objectId?: string;
  action?: string;
  highRisk?: string;
}

const DEFAULTS: Filters = { q: '', sort: 'desc', size: 10 };
const CLEARED: Partial<Filters> = {
  q: '', category: undefined, actor: undefined, objectType: undefined, objectId: undefined, action: undefined, highRisk: undefined,
  span: undefined, from: undefined, to: undefined,
};

/**
 * 审计日志（L12，原型 v6 audit 页；说明书 33 的 SJ-6、SJ-8，说明书 35 的列表规则；第 1 批 D3a，PR #18 产品审查改；第 1 批 D4-2 改用 DataList，行为不变）。要 XT-08。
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
  // 别的页带来的筛选（通知模板编辑页的"查看修改记录"：对象 = 这个模板、时间 = 全部；PR #19 产品审查 🟡4）：只用带来的，记住的旧筛选不要（useListState 的 override）；用一次就从历史记录里清掉
  const location = useLocation();
  const navigate = useNavigate();
  const incoming = (location.state as { auditFilter?: Partial<Filters> } | null)?.auditFilter;
  const state = useListState<Filters>('audit', DEFAULTS, incoming ? { span: 'all', ...incoming } : undefined);
  const span = state[0];
  useEffect(() => {
    if (incoming) navigate(location.pathname, { replace: true, state: null });
  }, [incoming, location.pathname, navigate]);
  const [opts, setOpts] = useState<Options | null>(null);
  const [optsErr, setOptsErr] = useState('');
  const [optsTry, setOptsTry] = useState(0);
  const range = new URLSearchParams();
  const sp = spanParams(span);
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

  /** 这一次请求的网址（参数按名字 set，机器检查 M7 读这里） */
  const url = (f: Filters, after: string | null) => {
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
    return `/api/admin/audit?${ps}`;
  };

  const star = (r: AuditRow) => r.highRisk && <Tag color="red" className="au-star" data-testid="high-risk">★ {t('audit.highRiskTag')}</Tag>;
  const filters: FilterDef<Filters>[] = [
    { kind: 'search', key: 'q', label: t(superAdmin ? 'audit.search' : 'audit.searchFunds'), minChars: 2, minMsg: t('audit.qMin') },
    { kind: 'select', key: 'category', label: t('audit.col.category'), options: (opts?.categories ?? []).map((c) => ({ value: c, label: categoryLabel(lang, c).text })) },
    {
      kind: 'select', key: 'actor', label: t('audit.col.actor'), showSearch: true,
      options: (opts?.actors ?? []).map((a) => ({ value: a.value, label: visibleControls(actorLabel(t, lang, { actorType: a.type, actorName: a.name })) })),
    },
    {
      kind: 'select', key: 'objectType', label: t('audit.objType'), testId: 'obj-type',
      options: OBJECT_TYPE_KEYS.map((k) => ({ value: k, label: objectTypeLabel(lang, k).text })),
      patch: (v, f) => ({ objectType: v, objectId: v ? f.objectId : undefined }),
    },
    { kind: 'text', key: 'objectId', label: t('audit.objId'), disabledHint: t('audit.objIdNeedsType'), disabled: (f) => !f.objectType, testId: 'obj-id', className: 'f-sel f-objid', counted: false },
    { kind: 'select', key: 'action', label: t('audit.col.action'), showSearch: true, options: actionOptions(lang, opts?.actions ?? []) },
    { kind: 'select', key: 'highRisk', label: t('audit.highRisk'), options: [{ value: 'true', label: t('audit.highRiskOnly') }, { value: 'false', label: t('audit.highRiskNot') }] },
    { kind: 'span', fallback: '30d', allLabel: t('list.spanAll12') },
  ];
  return (
    <>
      <PageHead className="ph">
        <h1>{t('audit.title')}</h1>
      </PageHead>
      <p className="hint">{t('audit.sub')}</p>
      <DataList<AuditRow, Stats, Filters>
        id="audit"
        url={url}
        defaults={DEFAULTS}
        cleared={CLEARED}
        state={state}
        filters={filters}
        rowKey={(r) => r.id}
        // 每人同时只跑一个审计查询：429 BUSY 说清楚是"你自己上一个还没完"（PR #18 复审 🟢2），不用通用的"系统繁忙"
        errorMessage={(e) => (e instanceof ApiError && e.code === 'BUSY' ? t('audit.busy') : undefined)}
        above={optsErr && <ErrorRetry id="opts-error" message={t('audit.optsFailed', { msg: optsErr })} onRetry={() => setOptsTry((n) => n + 1)} />}
        kpis={(s) => [
          { k: t('audit.kpi.records'), v: s.records, id: 'records' },
          { k: t('audit.kpi.today'), v: s.today, id: 'today' },
          { k: t('audit.kpi.highRisk'), v: s.highRisk, id: 'highRisk', red: true },
          // 看证件只有超管看得到（别人只看资金类，这个数永远是 0；🟢12）
          ...(superAdmin ? [{ k: t('audit.kpi.idViews'), v: s.idViews, id: 'idViews' }] : []),
        ]}
        range={(s) => ({ from: s.from, to: s.to })}
        empty={{ title: t(superAdmin ? 'audit.empty' : 'audit.emptyFunds'), desc: t(superAdmin ? 'audit.emptyD' : 'audit.emptyFundsD') }}
        tableClassName="apr-table au-table"
        card={{
          className: 'au-card',
          testId: 'au-card',
          listClassName: 'au-cards',
          listTestId: 'au-cards',
          render: (r) => (
            <>
              <div className="au-card-1">
                <b><RawText v={actionLabel(lang, r.action)} /></b> {star(r)}
              </div>
              <div className="subtle"><Bidi text={actorLabel(t, lang, r)} /> · {r.at}</div>
              <div><ObjectCell r={r} /> <span className="subtle">· <RawText v={categoryLabel(lang, r.category)} /></span></div>
              <Changes r={r} />
              {r.reason && <div className="subtle">{t('audit.col.reason')}{t('audit.colon')}<Bidi multiline text={r.reason} /></div>}
            </>
          ),
        }}
        columns={[
          // 日期、时间分两行（各自不折）：1280 宽六列都放得下、不用横滑（PR #27 第 3 轮复审 🟡B：以前这一列 189px，"原因"一半在可视区外）
          { title: t('audit.col.at'), dataIndex: 'at', className: 'au-at-col', sortable: true, render: (v: string) => <AtCell v={v} /> },
          // 经办人、对象是名字类：长名字在定宽里折行（PR #27 联合审查 🔴1 的修法之一），不把改动、原因挤出屏幕
          { title: t('audit.col.actor'), key: 'actor', render: (_: unknown, r) => <div className="au-name"><Bidi text={actorLabel(t, lang, r)} />{r.ip && <div className="subtle">{r.ip}</div>}</div> },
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
          { title: t('audit.col.object'), key: 'object', render: (_: unknown, r) => <div className="au-name"><ObjectCell r={r} /></div> },
          // 改动、原因里会有没空格的长串（可以任意折行）：给最小宽度，不然宽屏这两列被挤成一两个字宽、逐字竖排（PR #27 联合审查 🔴1）；表格在自己的容器里横滑
          { title: t('audit.col.diff'), key: 'diff', render: (_: unknown, r) => <div className="au-diff"><Changes r={r} /></div> },
          { title: t('audit.col.reason'), dataIndex: 'reason', render: (v: string | null) => (v ? <div className="au-why"><Bidi multiline text={v} /></div> : '—') },
        ]}
      />
    </>
  );
}
