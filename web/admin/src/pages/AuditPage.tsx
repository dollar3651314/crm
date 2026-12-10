import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, DatePicker, Input, Select, Table, Tag } from 'antd';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { api, errorText } from '../api';
import { useNarrow } from '../hooks';
import { Kpis } from '../components/ListBits';
import { can, useMe } from '../auth/me';
import { NoPermission } from './StaffPage';
import { useListState } from '../listState';
import { pager, type Page } from './listPaging';

export interface AuditRow {
  id: number;
  at: string;
  actorType: string;
  actorId: number | null;
  actorName: string;
  category: string;
  objectType: string;
  objectId: string;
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
  from: string;
  to: string;
}

interface Options {
  categories: string[];
  actors: { value: string; type: string; name: string }[];
  actions: string[];
}

/** 类别的英文名（库里存中文，SJ-2 的 10 类）；不认识的类别原样显示 */
const CATEGORY_EN: Record<string, string> = {
  账号与权限: 'Accounts & permissions',
  客户资料: 'Customer data',
  证件查看: 'ID document views',
  审批: 'Approvals',
  资金: 'Funds',
  返佣: 'Rebates',
  'IB 结构': 'IB structure',
  销售: 'Sales',
  风控: 'Risk',
  系统: 'System',
};

export function categoryLabel(lang: string, c: string): string {
  return lang.startsWith('en') ? (CATEGORY_EN[c] ?? c) : c;
}

/**
 * 经办人：员工写名字；系统只写"系统"；服务器命令、测试管理员、客户写"类型 · 名字"。
 * 库里服务器命令的名字是"服务器命令·<姓名>"（Audit.Actor），去掉这个前缀免得中文重复两遍、英文夹中文。
 */
export function actorLabel(t: TFunction, r: Pick<AuditRow, 'actorType' | 'actorName'>): string {
  if (r.actorType === 'STAFF') return r.actorName;
  const type = t(`audit.actor.${r.actorType}`, { defaultValue: r.actorType });
  if (r.actorType === 'SYSTEM') return type;
  const name = r.actorName.replace(/^服务器命令\s*[·・]\s*/, '');
  return name ? `${type} · ${name}` : type;
}

/** 改前 → 改后：JSON 原样（短的一行，长的在格子里换行）；都没有就是"—" */
function diff(r: AuditRow): string {
  if (!r.before && !r.after) return '—';
  return `${r.before ?? '—'} → ${r.after ?? '—'}`;
}

interface Filters {
  q: string;
  category?: string;
  actor?: string;
  action?: string;
  highRisk?: string;
  from?: string;
  to?: string;
  sort: 'desc' | 'asc';
  size: number;
}

/**
 * 审计日志（L12，原型 v6 audit 页；说明书 33 的 SJ-6、SJ-8，说明书 35 的列表规则；第 1 批 D3a）。要 XT-08。
 * 只能看：谁都不能改、不能删，第一期没有导出。不是超管只看"资金"类（后端强制，前端只是类别选项跟着少）。
 * 统计卡 记录 / 今天 / 高危操作 / 看证件；筛搜索（≥ 2 个字）、类别、经办人、动作、高危、日期（默认近 30 天，最多 12 个月）。
 */
export function AuditListPage() {
  const me = useMe();
  if (!can(me, 'XT-08')) return <NoPermission />;
  return <AuditList />;
}

function AuditList() {
  const { t, i18n } = useTranslation();
  const narrow = useNarrow();
  const [f, setF] = useListState<Filters>('audit', { q: '', sort: 'desc', size: 10 });
  const [page, setPage] = useState(1);
  const [asOf, setAsOf] = useState<number | undefined>();
  const [q, setQ] = useState(f.q);
  const [qErr, setQErr] = useState('');
  const [data, setData] = useState<Page<AuditRow, Stats> | null>(null);
  const [opts, setOpts] = useState<Options | null>(null);
  const [error, setError] = useState('');
  const [showFilters, setShowFilters] = useState(false);

  const range = new URLSearchParams();
  if (f.from) range.set('from', f.from);
  if (f.to) range.set('to', f.to);
  const rangeKey = range.toString();

  useEffect(() => {
    api<Options>(`/api/admin/audit/options${rangeKey ? `?${rangeKey}` : ''}`)
      .then(setOpts)
      .catch(() => setOpts(null));
  }, [rangeKey]);

  const load = useCallback(() => {
    const ps = new URLSearchParams({ page: String(page), size: String(f.size), sort: f.sort });
    for (const k of ['category', 'actor', 'action', 'highRisk', 'from', 'to'] as const) {
      const v = f[k];
      if (v) ps.set(k, v);
    }
    if (f.q.trim()) ps.set('q', f.q.trim());
    if (asOf !== undefined && page > 1) ps.set('asOf', String(asOf));
    setError('');
    api<Page<AuditRow, Stats>>(`/api/admin/audit?${ps}`)
      .then((d) => {
        setData(d);
        if (page === 1) setAsOf(d.asOf);
      })
      .catch((e: unknown) => setError(errorText(t, e)));
  }, [f, page, asOf, t]);
  useEffect(load, [load]);

  const filter = (patch: Partial<Filters>) => {
    setF(patch);
    setPage(1);
    setAsOf(undefined);
  };
  const search = (v: string) => {
    const s = v.trim();
    if (s.length === 1) {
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
        { k: t('audit.kpi.idViews'), v: s.idViews, id: 'idViews' },
      ]
    : [];
  const filterN = [f.category, f.actor, f.action, f.highRisk, f.from].filter(Boolean).length + (f.q ? 1 : 0);
  return (
    <>
      <div className="ph">
        <h1>{t('audit.title')}</h1>
      </div>
      <p className="hint">{t('audit.sub')}</p>
      {error && <Alert type="error" message={error} style={{ marginBottom: 12 }} data-testid="error" />}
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
        <Input.Search allowClear aria-label={t('audit.search')} placeholder={t('audit.search')} value={q} className="f-q" status={qErr ? 'error' : undefined}
          onChange={(e) => setQ(e.target.value)} onSearch={search} />
        <Select allowClear aria-label={t('audit.col.category')} placeholder={t('audit.col.category')} value={f.category} className="f-sel"
          onChange={(v) => filter({ category: v })}
          options={(opts?.categories ?? []).map((c) => ({ value: c, label: categoryLabel(i18n.language, c) }))} />
        <Select allowClear showSearch optionFilterProp="label" aria-label={t('audit.col.actor')} placeholder={t('audit.col.actor')} value={f.actor} className="f-sel"
          onChange={(v) => filter({ actor: v })}
          options={(opts?.actors ?? []).map((a) => ({ value: a.value, label: actorLabel(t, { actorType: a.type, actorName: a.name }) }))} />
        <Select allowClear showSearch aria-label={t('audit.col.action')} placeholder={t('audit.col.action')} value={f.action} className="f-sel"
          onChange={(v) => filter({ action: v })} options={(opts?.actions ?? []).map((a) => ({ value: a, label: a }))} />
        <Select allowClear aria-label={t('audit.highRisk')} placeholder={t('audit.highRisk')} value={f.highRisk} className="f-sel"
          onChange={(v) => filter({ highRisk: v })}
          options={[{ value: 'true', label: t('audit.highRiskOnly') }, { value: 'false', label: t('audit.highRiskNot') }]} />
        <DatePicker.RangePicker className="f-range" allowEmpty={[true, true]} aria-label={t('list.range')}
          placeholder={[t('list.from'), t('list.to')]}
          value={[f.from ? dayjs(f.from) : null, f.to ? dayjs(f.to) : null]}
          onChange={(v) => filter({ from: v?.[0]?.format('YYYY-MM-DD'), to: v?.[1]?.format('YYYY-MM-DD') })} />
      </div>
      {qErr && <p className="field-error" role="alert" data-testid="q-err">{qErr}</p>}
      {s && <p className="hint-inline range-hint">{t(f.from || f.to ? 'list.range2' : 'list.defaultRange', { from: s.from, to: s.to })}</p>}
      <div className="tbl-wrap">
        <Table<AuditRow>
          rowKey="id"
          className="apr-table au-table"
          size={narrow ? 'small' : undefined}
          loading={data === null && !error}
          dataSource={data?.items ?? []}
          scroll={{ x: 960 }}
          locale={{ emptyText: <div className="empty"><b>{t('audit.empty')}</b></div> }}
          pagination={pager(t, data, page, f.size, (p, size) => {
            if (size !== f.size) filter({ size });
            else setPage(p);
          })}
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
            { title: t('audit.col.actor'), key: 'actor', render: (_: unknown, r) => <span>{actorLabel(t, r)}{r.ip && <div className="subtle">{r.ip}</div>}</span> },
            { title: t('audit.col.category'), dataIndex: 'category', className: 'nowrap', render: (c: string) => categoryLabel(i18n.language, c) },
            {
              title: t('audit.col.action'),
              key: 'action',
              render: (_: unknown, r) => (
                <div className="au-act">
                  <span>{r.action}</span>
                  {r.highRisk && (
                    <div>
                      <Tag color="red" data-testid="high-risk">★ {t('audit.highRiskTag')}</Tag>
                    </div>
                  )}
                  <div className="subtle">{r.objectType} · {r.objectId}</div>
                </div>
              ),
            },
            { title: t('audit.col.diff'), key: 'diff', render: (_: unknown, r) => <code className="au-diff">{diff(r)}</code> },
            { title: t('audit.col.reason'), dataIndex: 'reason', render: (v: string | null) => v ?? '—' },
          ]}
        />
      </div>
    </>
  );
}
