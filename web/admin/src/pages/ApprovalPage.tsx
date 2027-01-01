import { useCallback, useEffect, useMemo, useState } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { Alert, Button, Checkbox, Descriptions, Input, Modal, Radio, Select, Skeleton, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { Bidi } from '../safeText';
import type { TFunction } from 'i18next';
import { REASON_COUNT, codePoints } from '../config/limits';
import { ApiError, api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { useNarrow } from '../hooks';
import { Kpis } from '../components/ListBits';
import { DEFAULT_SPAN, ListEmpty, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, spanFiltered, useSpanState } from '../components/ListFilters';
import { NoPermission } from './StaffPage';
import { KycRejectModal, KycReviewBlock, type KycReviewData } from './kyc/KycReview';
import { RebateReviewBlock } from './PlansPage';
import { IbApplyReviewBlock } from './IbApplyPage';
import { IbMoveReviewBlock } from './IbTreePage';
import { CommissionReviewBlock, type CwdReview } from './CommissionReview';
import { PageHead, SubNav } from '../components/PageHead';
import { summaryText } from '../lib/sysText';
import { useLatestRequest } from '../useLatestRequest';

/** 审批中心查看（说明书 31）：看列表、详情、领取、审批都要它；能审哪些类型再按各类型的审核权限点（后端算好 canAct / why） */
export const APPROVAL_VIEW_PERM = 'SP-01';

/** 审批单列表 / 详情里通知别处（菜单角标、首页待办）重新取数 */
export const APPROVALS_CHANGED_EVENT = 'crm:approvals-changed';
const changed = () => window.dispatchEvent(new CustomEvent(APPROVALS_CHANGED_EVENT));

export type ApprovalStatus = 'PENDING' | 'CLAIMED' | 'SUSPENDED' | 'APPROVED' | 'REJECTED' | 'WITHDRAWN';

/** 截止（R-16-01）：剩不到 4 小时标橙、过了截止标红；seconds 负数 = 已超时多久。已结束的单没有 */
export interface Due {
  state: 'NORMAL' | 'ORANGE' | 'RED';
  seconds: number;
  /** 服务器时间，到秒 */
  deadline: string;
}

export interface ApprovalRow {
  id: number;
  no: string;
  type: string;
  typeName: { zh: string; en: string };
  summary: string;
  initiatorType: 'STAFF' | 'CUSTOMER' | 'SYSTEM';
  initiatorName: string;
  createdAt: string;
  status: ApprovalStatus;
  claimedByName: string | null;
  claimedByMe: boolean;
  due: Due | null;
  finishedAt: string | null;
  /** 现在能不能领取 / 审（后端判好）；不能时 why 是原因码 */
  canAct: boolean;
  why?: string;
}

interface ListResp {
  rows: ApprovalRow[];
  types: { type: string; zh: string; en: string }[];
  limit: number;
  claimMinutes: number;
  canCreateTest: boolean;
  /** 这份列表按哪一刻算的剩余时间、橙红（服务器时间，到秒）；页面不自动刷新，表头写"截至 HH:MM" */
  now?: string;
  /** B6-9b：按提交时间段查时回实际起止（服务器日） */
  from?: string | null;
  to?: string;
  /** B6-9b："我的待办"里早于所选时间段的单数（页面顶部提示，可一键看全部） */
  olderMine?: number;
}

interface History {
  at: string;
  actor: string;
  actorType: string;
  action: string;
  reason?: string;
  /** 审计 after（JSON 文本）：释放的原因在 why 里 */
  after: string | null;
}

interface Detail extends ApprovalRow {
  refId: string | null;
  resultReason: string | null;
  canWithdraw: boolean;
  suspends: { id: number; reason: string; at: string; by: string }[];
  history: History[];
  claimMinutes: number;
  claimUntil?: string;
  isTest: boolean;
  /** R-16-10：会产生生效时刻的类型在夏令时结束那一小时"通过"灰（后端同样拒，409 DST_END_HOUR） */
  dstLocked?: boolean;
}

/** 审批中心的错误提示：先找审批专用的（STATE_CHANGED 在员工页说的是"这位员工"），没有再按通用的 */
export function aprError(t: TFunction, e: unknown): string {
  if (e instanceof ApiError) {
    const why = typeof e.extra.why === 'string' ? `_${e.extra.why}` : '';
    const keys = [`apr.err.${e.code}${why}`, `apr.err.${e.code}`];
    if (keys.some((k) => i18n(t, k))) return t(keys, { ...e.extra });
  }
  return errorText(t, e);
}
const i18n = (t: TFunction, k: string) => t(k, { defaultValue: '' }) !== '';

const typeName = (r: { typeName: { zh: string; en: string } }, lang: string) => (lang.startsWith('en') ? r.typeName.en : r.typeName.zh);

/** 剩余 / 超时时长：天 + 小时、小时 + 分钟、分钟（不足 1 分钟写"不到 1 分钟"） */
export function span(t: TFunction, seconds: number): string {
  const s = Math.abs(seconds);
  const d = Math.floor(s / 86400);
  const h = Math.floor((s % 86400) / 3600);
  const m = Math.floor((s % 3600) / 60);
  if (d > 0) return t('apr.spanDH', { d, h });
  if (h > 0) return t('apr.spanHM', { h, m });
  if (m > 0) return t('apr.spanM', { m });
  return t('apr.spanLt1m');
}

/** 截止一栏：红 = 已超时、橙 = 剩不到 4 小时、平常 = 剩多久；下面一行是截止时刻（服务器时间） */
export function DueText({ due }: { due: Due | null }) {
  const { t } = useTranslation();
  if (!due) return <>—</>;
  const text = due.state === 'RED' ? t('apr.overdue', { span: span(t, due.seconds) }) : t('apr.left', { span: span(t, due.seconds) });
  return (
    <span className={`due due-${due.state.toLowerCase()}`} data-testid="due" data-state={due.state}>
      {due.state === 'NORMAL' ? text : <Tag color={due.state === 'RED' ? 'red' : 'orange'}>{text}</Tag>}
      <span className="due-at">{t('apr.deadlineAt', { at: due.deadline })}</span>
    </span>
  );
}

const STATUS_COLOR: Record<ApprovalStatus, string> = { PENDING: 'blue', CLAIMED: 'gold', SUSPENDED: 'purple', APPROVED: 'green', REJECTED: 'red', WITHDRAWN: 'default' };
const FINISHED: ApprovalStatus[] = ['APPROVED', 'REJECTED', 'WITHDRAWN'];

function StatusTag({ v }: { v: ApprovalStatus }) {
  const { t } = useTranslation();
  return (
    <Tag color={STATUS_COLOR[v]} className="tag-wrap">
      {t(`apr.st.${v}`)}
    </Tag>
  );
}

/** 不能审的原因（后端 blocker 码） */
const whyText = (t: TFunction, r: ApprovalRow) => t(`apr.why.${r.why}`, { by: r.claimedByName ?? '' });

/** 测试单能选的截止（分钟；后端只认这三个，产品审查 PR #17 🟡3）：24 小时后（默认）/ 3 小时后（看橙色）/ 1 小时前已超时（看红色） */
export const TEST_DEADLINES = [1440, 180, -60] as const;

/** 新建测试审批单（只在非生产；Amos 12-10 定：用 SP-01，不加新权限点）：审什么 + 截止 + 是否让原流程检查不过 */
function CreateTestModal({ open, claimMinutes, onClose, onCreated }: { open: boolean; claimMinutes: number; onClose: () => void; onCreated: (id: number) => void }) {
  const { t } = useTranslation();
  const [summary, setSummary] = useState('');
  const [deadline, setDeadline] = useState<number>(TEST_DEADLINES[0]);
  const [fail, setFail] = useState(false);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    if (open) {
      setSummary('');
      setDeadline(TEST_DEADLINES[0]);
      setFail(false);
      setError('');
    }
  }, [open]);
  const submit = async () => {
    if (!summary.trim()) return setError(t('apr.err.SUMMARY_REQUIRED'));
    setBusy(true);
    setError('');
    try {
      const r = await api<{ id: number }>('/api/admin/approvals/test', { summary: summary.trim(), failOnApprove: fail, deadlineMinutes: deadline });
      changed();
      onCreated(r.id);
    } catch (e) {
      setError(aprError(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal open={open} title={t('apr.createTest')} onCancel={onClose} onOk={() => void submit()} okText={t('apr.create')} okButtonProps={{ loading: busy, disabled: busy }} cancelText={t('staff.cancel')} destroyOnHidden>
      <Alert type="info" showIcon message={t('apr.testOnlyHint')} style={{ marginBottom: 12 }} />
      <label className="field">
        <span className="field-label">{t('apr.summary')}</span>
        <Input aria-label={t('apr.summary')} count={{ show: true, max: 200, strategy: codePoints }} value={summary} onChange={(e) => setSummary(e.target.value)} />
      </label>
      <div className="field" role="group" aria-label={t('apr.deadlineOpt')}>
        <span className="field-label">{t('apr.deadlineOpt')}</span>
        <Radio.Group value={deadline} onChange={(e) => setDeadline(e.target.value as number)} className="apr-deadlines">
          {TEST_DEADLINES.map((m) => (
            <Radio key={m} value={m} data-testid={`deadline-${m}`}>
              {t(`apr.deadlineM.${m < 0 ? 'm60' : m}`)}
            </Radio>
          ))}
        </Radio.Group>
        <div className="subtle">{t('apr.deadlineHint', { minutes: claimMinutes })}</div>
      </div>
      <Checkbox checked={fail} onChange={(e) => setFail(e.target.checked)}>
        {t('apr.failOnApprove')}
      </Checkbox>
      <Alert type="info" showIcon data-testid="self-hint" message={t('apr.selfHint')} style={{ marginTop: 12 }} />
      {error && <Alert type="error" role="alert" data-testid="modal-error" message={error} style={{ marginTop: 12 }} />}
    </Modal>
  );
}

/**
 * 审批中心列表（⑯ R-16-01）：两个标签页——我的待办（待领取 + 自己领取的）/ 全部（含已结束的）；统计卡（待领取、已挂起、审核中、已超时、已结束）；
 * 按类型、来源、状态筛选，搜单号 / 内容 / 提交人；"我的待办"里勾选后批量领取（R-16-03）。截止：剩不到 4 小时橙、过了红（服务器时间）。
 * 一次最多列 limit 张（500），筛选和统计在这一页里算；分页等审批单多起来再做（留给后续批次）。
 */
export function ApprovalListPage() {
  const { t, i18n: i } = useTranslation();
  const me = useMe();
  const narrow = useNarrow();
  const navigate = useNavigate();
  const [params, setParams] = useSearchParams();
  const tab = params.get('tab') === 'all' ? 'all' : 'mine';
  const [data, setData] = useState<ListResp | null>(null);
  const [mineN, setMineN] = useState<number | undefined>();
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [skips, setSkips] = useState<{ no: string; why: string }[]>([]);
  const [selected, setSelected] = useState<number[]>([]);
  const [creating, setCreating] = useState(false);
  const [fType, setFType] = useState<string | undefined>();
  const [fSrc, setFSrc] = useState<string | undefined>();
  const [fSt, setFSt] = useState<string | undefined>();
  const [q, setQ] = useState('');
  const [showFilters, setShowFilters] = useState(false);
  // 第 6 批 B6-9b LB-2（AC-35-06 L4）：按提交时间，默认近 30 天、前端显式发；记在 sessionStorage（LB-6）；自定义超 12 个月先在前端拦、不发请求
  const [span, setSpan] = useSpanState('approvals');
  const tooLong = rangeTooLong(span);
  const allowed = can(me, APPROVAL_VIEW_PERM);
  // crm-latest-request#2（审查 #44 🟡1）：连着切标签页 / 时间段时只认最后一次请求
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    setError('');
    // 超 12 个月：不发请求，也不留上一次的行（不然看着像这个时间段的结果）
    if (tooLong) {
      setData(null);
      return;
    }
    const qs = new URLSearchParams();
    qs.set('tab', tab);
    const sp = explicitSpanParams(span);
    for (const k of ['span', 'from', 'to'] as const) {
      const v = sp[k];
      if (v) qs.set(k, v);
    }
    api<ListResp>(`/api/admin/approvals?${qs.toString()}`)
      .then((d) => {
        if (!live()) return;
        setData(d);
        setSelected([]);
      })
      .catch((e: unknown) => {
        if (!live()) return;
        // 出错时不留上一次的行和范围提示（不然看着像这个时间段的结果）
        setData(null);
        setError(aprError(t, e));
      });
    // 标签上的数 = 能领的 + 我领取着的（产品审查 PR #17 🟡6；菜单角标、首页待办仍是 n = 只数能领的）
    api<{ n: number; mine: number }>('/api/admin/approvals/badge')
      .then((b) => {
        if (live()) setMineN(b.mine);
      })
      .catch(() => {
        if (live()) setMineN(undefined);
      });
    // span 是对象，按里面的值比
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [tab, t, span.span, span.from, span.to, tooLong, latest]);
  useEffect(() => {
    if (allowed) load();
  }, [allowed, load]);
  const rows = useMemo(() => {
    const needle = q.trim().toLowerCase();
    return (data?.rows ?? []).filter(
      (r) =>
        (!fType || r.type === fType) &&
        (!fSrc || r.initiatorType === fSrc) &&
        (!fSt || r.status === fSt) &&
        (!needle || `${r.no} ${r.summary} ${summaryText(r.summary, i.language)} ${r.initiatorName}`.toLowerCase().includes(needle)),
    );
  }, [data, fType, fSrc, fSt, q, i.language]);
  if (!allowed) return <NoPermission />;
  const n = (f: (r: ApprovalRow) => boolean) => rows.filter(f).length;
  const claimBatch = async () => {
    setError('');
    setDone('');
    setSkips([]);
    try {
      const r = await api<{ claimed: number; skipped: number; items?: { id: number; code: string }[] }>('/api/admin/approvals/claim-batch', { ids: selected });
      setDone(t('apr.batchDone', { claimed: r.claimed, skipped: r.skipped }));
      // 逐张写跳过原因（AC-16-52、界面清单 A4）：单号取自当前列表，原因按码翻译
      const noOf = new Map((data?.rows ?? []).map((x) => [x.id, x.no]));
      setSkips((r.items ?? []).filter((x) => x.code !== 'OK').map((x) => ({ no: noOf.get(x.id) ?? `#${x.id}`, why: t([`apr.skip.${x.code}`, 'apr.skip.OTHER'], { code: x.code }) })));
      changed();
      load();
    } catch (e) {
      setError(aprError(t, e));
    }
  };
  const setTab = (k: 'mine' | 'all') => setParams(k === 'all' ? { tab: 'all' } : {});
  const go = (r: ApprovalRow) => navigate(`/approvals/${r.id}`);
  // 统计：两个标签都是原型的 5 张卡（crm-proto-gap-2 H8，Amos 2026-12-30 按建议补齐）。我的待办只列待领取 + 我领取的，
  // 已挂起、已结束两张在这里通常是 0（以前按产品审查 🟢5 不显示，原型两处都有 5 张）；每张都按下面列出的行数
  const kpis = [
    { k: t('apr.st.PENDING'), v: n((r) => r.status === 'PENDING'), id: 'pending' },
    { k: t('apr.st.SUSPENDED'), v: n((r) => r.status === 'SUSPENDED'), id: 'suspended' },
    { k: t('apr.st.CLAIMED'), v: n((r) => r.status === 'CLAIMED'), id: 'claimed' },
    { k: t('apr.kpiOverdue'), v: n((r) => r.due?.state === 'RED'), d: t('apr.kpiOverdueD'), id: 'overdue' },
    { k: t('apr.kpiFinished'), v: n((r) => FINISHED.includes(r.status)), id: 'finished' },
  ];
  const filterN = [fType, fSrc, fSt].filter(Boolean).length + (q.trim() ? 1 : 0);
  const clearFilters = () => {
    setFType(undefined);
    setFSrc(undefined);
    setFSt(undefined);
    setQ('');
    setSpan({});
  };
  return (
    <>
      <PageHead className="ph ph-row">
        <h1>{t('menu.approvals')}</h1>
        {/* 手机上做成文字按钮，不和标题抢（产品审查 🟢2） */}
        {data?.canCreateTest && (
          <Button type={narrow ? 'link' : 'default'} className={narrow ? 'apr-create-link' : undefined} onClick={() => setCreating(true)}>
            {t('apr.createTest')}
          </Button>
        )}
      </PageHead>
      <p className="hint">{t('apr.sub', { minutes: data?.claimMinutes ?? 30 })}</p>
      <SubNav>
        <div className="tabs" role="tablist">
          {(['mine', 'all'] as const).map((k) => (
            <a key={k} href={k === 'all' ? '?tab=all' : '?'} role="tab" aria-selected={tab === k} className={tab === k ? 'on' : ''} onClick={(e) => { e.preventDefault(); setTab(k); }}>
              {t(`apr.tab.${k}`)}
              {k === 'mine' && mineN !== undefined && <span className="tab-n" data-testid="tab-n-mine">{mineN}</span>}
            </a>
          ))}
        </div>
      </SubNav>
      {error && <Alert type="error" message={error} style={{ marginBottom: 12 }} data-testid="error" />}
      {done && (
        <Alert
          type="success"
          showIcon
          closable
          message={done}
          description={
            skips.length > 0 ? (
              <ul className="apr-skips" data-testid="batch-skips">
                {skips.map((x) => (
                  <li key={x.no}>{t('apr.skipLine', { no: x.no, why: x.why })}</li>
                ))}
              </ul>
            ) : undefined
          }
          style={{ marginBottom: 12 }}
          data-testid="done"
          onClose={() => setDone('')}
        />
      )}
      {/* 手机：统计卡缩成一行小字、筛选收进"筛选"按钮，第一张单在第一屏（产品审查 PR #17 🟡2，390×844） */}
      {data &&
        (narrow ? (
          <p className="kpi-line" data-testid="kpi-line">
            {kpis.map((x, k) => (
              <span key={x.id} data-testid={`kpi-${x.id}`} className={x.id === 'overdue' && Number(x.v) > 0 ? 'kpi-red' : undefined}>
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
          <Button size="small" aria-expanded={showFilters} aria-controls="apr-filters" onClick={() => setShowFilters((v) => !v)} data-testid="filters-toggle">
            {filterN ? t('apr.filtersN', { n: filterN }) : t('apr.filters')}
          </Button>
          {tab === 'mine' && (
            <Button size="small" type="primary" disabled={selected.length === 0} onClick={() => void claimBatch()}>
              {t('apr.claimBatch', { n: selected.length })}
            </Button>
          )}
        </div>
      )}
      <div className="filters" id="apr-filters" hidden={narrow && !showFilters}>
        <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />
        <Input.Search allowClear aria-label={t('apr.search')} placeholder={t('apr.search')} value={q} onChange={(e) => setQ(e.target.value)} className="f-q" />
        <Select allowClear aria-label={t('apr.col.type')} placeholder={t('apr.col.type')} value={fType} onChange={setFType} className="f-sel"
          options={(data?.types ?? []).map((x) => ({ value: x.type, label: i.language.startsWith('en') ? x.en : x.zh }))} />
        <Select allowClear aria-label={t('apr.col.src')} placeholder={t('apr.col.src')} value={fSrc} onChange={setFSrc} className="f-sel"
          options={(['STAFF', 'CUSTOMER', 'SYSTEM'] as const).map((x) => ({ value: x, label: t(`apr.src.${x}`) }))} />
        <Select allowClear aria-label={t('apr.col.status')} placeholder={t('apr.col.status')} value={fSt} onChange={setFSt} className="f-sel"
          options={(tab === 'mine' ? (['PENDING', 'CLAIMED'] as const) : (['PENDING', 'CLAIMED', 'SUSPENDED', 'APPROVED', 'REJECTED', 'WITHDRAWN'] as const)).map((x) => ({ value: x, label: t(`apr.st.${x}`) }))} />
        {tab === 'mine' && !narrow && (
          <Button type="primary" disabled={selected.length === 0} onClick={() => void claimBatch()}>
            {t('apr.claimBatch', { n: selected.length })}
          </Button>
        )}
      </div>
      {tooLong && <RangeTooLong />}
      {data?.to && !tooLong && <RangeHint from={data.from ?? null} to={data.to} />}
      {tab === 'mine' && !tooLong && (data?.olderMine ?? 0) > 0 && (
        <Alert type="warning" showIcon data-testid="older-mine" style={{ marginBottom: 12 }} message={t('apr.olderMine', { n: data?.olderMine })}
          // 已经是"全部"（后端对"我的待办"真不限时间，#125 审查 🟡1）还有挡掉的就不放按钮：点了也看不到更多
          action={span.span === 'all' ? undefined : <Button size="small" onClick={() => setSpan({ span: 'all' })} data-testid="older-mine-all">{t('apr.olderMineAll')}</Button>} />
      )}
      {data && data.rows.length >= data.limit && <Alert type="info" showIcon message={t('apr.limitHint', { limit: data.limit })} style={{ marginBottom: 12 }} />}
      <Table<ApprovalRow>
        rowKey="id"
        className="apr-table"
        size={narrow ? 'small' : undefined}
        loading={data === null && !error}
        dataSource={rows}
        pagination={false}
        locale={{ emptyText: <ListEmpty filtered={filterN > 0 || spanFiltered(span)} title={t(tab === 'mine' ? 'apr.emptyMine' : 'apr.emptyAll')} desc="" onClear={clearFilters} timed /> }}
        rowSelection={
          tab === 'mine'
            ? {
                selectedRowKeys: selected,
                onChange: (k) => setSelected(k as number[]),
                getCheckboxProps: (r) => ({ disabled: !(r.status === 'PENDING' && r.canAct), 'aria-label': r.no }),
              }
            : undefined
        }
        // 整行单击进详情（各宽度一样，产品审查 PR #17 🟡1）；点勾选框、链接、按钮不算。键盘：Tab 到行上按回车或空格
        onRow={(r) => ({
          tabIndex: 0,
          className: 'apr-row',
          'aria-label': t('apr.openRow', { no: r.no }),
          onClick: (e) => {
            if ((e.target as HTMLElement).closest('a, button, input, label, .ant-table-selection-column')) return;
            go(r);
          },
          onKeyDown: (e) => {
            if (e.target !== e.currentTarget || (e.key !== 'Enter' && e.key !== ' ')) return;
            e.preventDefault();
            go(r);
          },
        })}
        columns={[
          // 手机上只留 审什么（下面一行是单号、类型，单号点进详情）、状态、截止；单号、类型、来源、提交人、按钮在平板以上
          // （按 useNarrow 去掉单号、类型两列，不用 antd 的 responsive：两边断点一致，单号总有一处能点）
          ...(narrow
            ? []
            : [
                { title: t('apr.col.no'), dataIndex: 'no', className: 'nowrap', render: (v: string, r: ApprovalRow) => <Link to={`/approvals/${r.id}`} className="mono">{v}</Link> },
                { title: t('apr.col.type'), key: 'type', className: 'nowrap', render: (_: unknown, r: ApprovalRow) => typeName(r, i.language) },
              ]),
          {
            title: t('apr.col.summary'),
            dataIndex: 'summary',
            render: (v: string, r) => (
              <>
                <span className="apr-summary">{summaryText(v, i.language)}</span>
                {narrow && (
                  <div className="subtle">
                    <Link to={`/approvals/${r.id}`} className="mono">{r.no}</Link> · {typeName(r, i.language)}
                  </div>
                )}
              </>
            ),
          },
          { title: t('apr.col.src'), dataIndex: 'initiatorType', className: 'nowrap', responsive: ['md'], render: (v: string) => t(`apr.src.${v}`) },
          {
            title: t('apr.col.by'),
            key: 'by',
            responsive: ['md'],
            render: (_, r) => (
              <>
                {r.initiatorName}
                <div className="subtle">{r.createdAt}</div>
              </>
            ),
          },
          {
            title: t('apr.col.status'),
            dataIndex: 'status',
            render: (v: ApprovalStatus, r) => (
              <>
                <StatusTag v={v} />
                {v === 'CLAIMED' && r.claimedByName && <div className="subtle">{r.claimedByMe ? t('apr.claimedByMe') : t('apr.claimedBy', { by: r.claimedByName })}</div>}
              </>
            ),
          },
          {
            // 页面不自动刷新：表头写这份数据截至几点（服务器时间），开久了知道"剩多久"是那一刻的（PR #17 测试审查 🟢4）
            title: (
              <>
                {t('apr.col.due')}
                {data?.now && (
                  <div className="subtle as-of" data-testid="as-of">
                    {t('apr.asOf', { at: data.now.slice(11, 16) })}
                  </div>
                )}
              </>
            ),
            key: 'due',
            render: (_, r) => <DueText due={r.due} />,
          },
          {
            title: '',
            key: 'act',
            responsive: ['md'],
            render: (_, r) =>
              FINISHED.includes(r.status) ? (
                <span className="subtle">{t('apr.finished')}</span>
              ) : r.canAct ? (
                <Button size="small" type="primary" onClick={() => go(r)}>
                  {t('apr.goReview')}
                </Button>
              ) : (
                <span className="subtle why">{whyText(t, r)}</span>
              ),
          },
        ]}
      />
      <CreateTestModal open={creating} claimMinutes={data?.claimMinutes ?? 30} onClose={() => setCreating(false)} onCreated={(id) => { setCreating(false); navigate(`/approvals/${id}`); }} />
    </>
  );
}

/** 驳回（R-16-04）：原因必填（看不见的字不算），最多 500 个字，可以换行；后端再判一次 */
function RejectModal({ open, onClose, onOk }: { open: boolean; onClose: () => void; onOk: (reason: string) => Promise<void> }) {
  const { t } = useTranslation();
  const [reason, setReason] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    if (open) {
      setReason('');
      setError('');
    }
  }, [open]);
  const submit = async () => {
    // 前端先拦空的和只有空白 / 看不见的字的（后端按同样的规则再判，AC-16-56）
    if (!reason.replace(/[\s\u200B-\u200F\u2060\uFEFF\u00AD\u180E\u3164]/g, '')) return setError(t('apr.err.REASON_REQUIRED'));
    setBusy(true);
    setError('');
    try {
      await onOk(reason);
    } catch (e) {
      setError(aprError(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal open={open} title={t('apr.reject')} onCancel={onClose} onOk={() => void submit()} okText={t('apr.reject')} okButtonProps={{ danger: true, loading: busy, disabled: busy }} cancelText={t('staff.cancel')} destroyOnHidden>
      <label className="field">
        <span className="field-label">{t('apr.rejectReason')}</span>
        <Input.TextArea rows={3} aria-label={t('apr.rejectReason')} count={REASON_COUNT} value={reason} onChange={(e) => setReason(e.target.value)} />
      </label>
      {error && <Alert type="error" role="alert" data-testid="modal-error" message={error} style={{ marginTop: 12 }} />}
    </Modal>
  );
}

const ACTION_KEY: Record<string, string> = { 新建: 'create', 领取: 'claim', 释放: 'release', 通过: 'approve', 驳回: 'reject', 撤回: 'withdraw', 挂起: 'suspend', 解除挂起: 'unsuspend' };

function historyLine(t: TFunction, h: History, minutes: number): string {
  let why = '';
  if (h.action === '释放' && h.after) {
    try {
      const w = (JSON.parse(h.after) as { why?: string }).why;
      if (w) why = t(`apr.releaseWhy.${w}`, { defaultValue: w, minutes });
    } catch {
      /* 不是 JSON 就不写原因 */
    }
  }
  const actor = h.actorType === 'SYSTEM' ? t('apr.system') : h.actor;
  const act = t(`apr.act.${ACTION_KEY[h.action] ?? 'other'}`, { defaultValue: h.action });
  return [h.at, actor, why ? t('apr.actWhy', { act, why }) : act].join(' · ');
}

/** 测试单"模拟挂起"：填挂起原因（必填，最多 200 个字；后端再判字符） */
function SuspendModal({ open, onClose, onOk }: { open: boolean; onClose: () => void; onOk: (reason: string) => Promise<void> }) {
  const { t } = useTranslation();
  const [reason, setReason] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    if (open) {
      setReason('');
      setError('');
    }
  }, [open]);
  const submit = async () => {
    if (!reason.trim()) return setError(t('apr.suspendReasonRequired'));
    setBusy(true);
    setError('');
    try {
      await onOk(reason.trim());
    } catch (e) {
      setError(aprError(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal open={open} title={t('apr.suspendMock')} onCancel={onClose} onOk={() => void submit()} okText={t('apr.suspendMock')} okButtonProps={{ loading: busy, disabled: busy }} cancelText={t('staff.cancel')} destroyOnHidden>
      <label className="field">
        <span className="field-label">{t('apr.suspendReason')}</span>
        <Input aria-label={t('apr.suspendReason')} count={{ show: true, max: 200, strategy: codePoints }} value={reason} onChange={(e) => setReason(e.target.value)} />
      </label>
      {error && <Alert type="error" role="alert" data-testid="modal-error" message={error} style={{ marginTop: 12 }} />}
    </Modal>
  );
}

/**
 * 测试单专用区（产品审查 PR #17 🔴1）：虚线框"测试用"，写明只在测试环境有；"模拟挂起"加一个挂起原因，每条原因后"解除这个原因"。
 * 调后端 test-suspend / test-unsuspend（生产 404，测试类型在生产也建不出来）。
 */
function TestBox({ d, busy, onSuspend, onUnsuspend }: { d: Detail; busy: boolean; onSuspend: () => void; onUnsuspend: (sid: number) => void }) {
  const { t } = useTranslation();
  return (
    <section className="apr-testbox" data-testid="test-box" aria-label={t('apr.testBox')}>
      <div className="apr-testbox-h">
        <b>{t('apr.testBox')}</b>
        <span className="subtle">{t('apr.testBoxHint')}</span>
      </div>
      {d.suspends.length > 0 ? (
        <ul className="apr-testbox-list">
          {d.suspends.map((s) => (
            <li key={s.id}>
              <span className="apr-summary">{s.reason}</span>
              <Button size="small" disabled={busy} onClick={() => onUnsuspend(s.id)} data-testid={`unsuspend-${s.id}`}>
                {t('apr.unsuspendOne')}
              </Button>
            </li>
          ))}
        </ul>
      ) : (
        <div className="subtle">{t('apr.noSuspends')}</div>
      )}
      <Button size="small" disabled={busy} onClick={onSuspend} data-testid="suspend-mock" style={{ marginTop: 8 }}>
        {t('apr.suspendMock')}
      </Button>
    </section>
  );
}

/**
 * 审批单详情（R-16-02～R-16-09）：先领取再审，领取后 30 分钟不提交自动释放；通过 / 驳回（原因必填）/ 放弃领取；发起人可以撤回（各类型规定什么时候能撤）。
 * 不能审时写原因（别人审核中、自己发起的、已挂起……）。审批记录取自审计。各类型自己的内容（出金、KYC……）在接上那个类型的批次做。
 */
interface WdDetail {
  txNo: string;
  customerNo: string;
  customerName: string | null;
  status: string;
  amount: string;
  chain: string;
  address: string;
  riskFlags?: string[];
}

/** 审批中心 › 出金单详情（B4-1）：客户、链、地址、金额、五项风险标记；只读，审批动作用上面通用按钮。 */
function WithdrawalReviewBlock({ refId }: { refId: string }) {
  const { t } = useTranslation();
  const [d, setD] = useState<WdDetail | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    // crm-latest-request#2：依赖变了（换了单 / 客户 / 参数）时，上一次的回应后回来不写（清理时作废）
    let live = true;
    api<WdDetail>(`/api/admin/funds/withdrawals/${refId}`).then((v) => { if (live) setD(v); }).catch((e: unknown) => { if (live) setError(errorText(t, e)); });
    return () => { live = false; };
  }, [refId, t]);
  if (error) return <Alert type="error" showIcon message={error} style={{ marginTop: 12 }} />;
  if (!d) return <Skeleton active paragraph={{ rows: 2 }} style={{ marginTop: 12 }} />;
  const mask = d.address.length > 14 ? `${d.address.slice(0, 7)}…${d.address.slice(-6)}` : d.address;
  return (
    <div className="card" style={{ marginTop: 12 }} data-testid="withdraw-review">
      <Descriptions size="small" column={{ xs: 1, md: 2 }}>
        <Descriptions.Item label={t('funds.txNo')}>{d.txNo}</Descriptions.Item>
        <Descriptions.Item label={t('funds.customer')}>{`${d.customerNo}${d.customerName ? ` · ${d.customerName}` : ''}`}</Descriptions.Item>
        <Descriptions.Item label={t('funds.chain')}>{d.chain}</Descriptions.Item>
        <Descriptions.Item label={t('funds.amount')}>{d.amount}</Descriptions.Item>
        <Descriptions.Item label={t('funds.address')} span={2}><span title={d.address}>{mask}</span></Descriptions.Item>
      </Descriptions>
      <div className="chips" style={{ marginTop: 8 }}>
        {(d.riskFlags ?? []).map((f) => <Tag key={f}>{t(`funds.risk.${f}`, { defaultValue: f })}</Tag>)}
      </div>
    </div>
  );
}

export function ApprovalDetailPage() {
  const { t, i18n: i } = useTranslation();
  const me = useMe();
  const { id } = useParams();
  const [d, setD] = useState<Detail | null>(null);
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [rejecting, setRejecting] = useState(false);
  const [confirming, setConfirming] = useState(false);
  const [withdrawing, setWithdrawing] = useState(false);
  const [suspending, setSuspending] = useState(false);
  const [busy, setBusy] = useState(false);
  const [kyc, setKyc] = useState<KycReviewData | null>(null);
  const [kycKey, setKycKey] = useState(0);
  /** IB 申请：三步里有拦着的（没认证、超上限、结构变了、有在审的单）或正在改 → "通过"灰（后端通过时再判一次） */
  const [ibBlocked, setIbBlocked] = useState(false);
  // 提佣核对的红色异常（B5-4，R-11-12）：有就要在确认框里写说明再通过
  const [cwdRed, setCwdRed] = useState<string[]>([]);
  const [note, setNote] = useState('');
  const onCwd = useCallback((x: CwdReview) => setCwdRed(x.red), []);
  const allowed = can(me, APPROVAL_VIEW_PERM);
  // crm-latest-request#2：换了审批单（id 变了）时，上一张的详情后回来不盖掉这一张的
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    api<Detail>(`/api/admin/approvals/${id}`)
      .then((v) => {
        if (!live()) return;
        setD(v);
      })
      .catch((e: unknown) => {
        if (!live()) return;
        setError(aprError(t, e));
      });
  }, [id, t, latest]);
  useEffect(() => {
    if (allowed) load();
  }, [allowed, load]);
  if (!allowed) return <NoPermission />;
  const act = async (path: string, ok: string, body: object = {}) => {
    setBusy(true);
    setError('');
    setDone('');
    try {
      await api(`/api/admin/approvals/${id}/${path}`, body);
      setDone(ok);
    } catch (e) {
      setError(aprError(t, e));
    } finally {
      setBusy(false);
      changed();
      load();
      setKycKey((k) => k + 1);
    }
  };
  const open = d && !FINISHED.includes(d.status);
  return (
    <>
      <PageHead className="ph ph-row">
        <h1>
          <Link to="/approvals">{t('menu.approvals')}</Link> / {d ? `${d.no} · ${typeName(d, i.language)}` : ''}
        </h1>
        {d?.canWithdraw && (
          <Button disabled={busy} onClick={() => setWithdrawing(true)}>
            {t('apr.withdraw')}
          </Button>
        )}
      </PageHead>
      <p className="hint">{t('apr.detailSub', { minutes: d?.claimMinutes ?? 30 })}</p>
      {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 12 }} data-testid="error" />}
      {done && <Alert type="success" showIcon message={done} style={{ marginBottom: 12 }} data-testid="done" />}
      {d && (
        <div className="card apr-card">
          <div className="apr-head">
            <div className="apr-what">
              <b className="apr-summary">{summaryText(d.summary, i.language)}</b>
              <div className="subtle">
                {t('apr.byLine', { by: d.initiatorName, src: t(`apr.src.${d.initiatorType}`), at: d.createdAt })}
              </div>
            </div>
            <div className="apr-st">
              <StatusTag v={d.status} />
              {d.isTest && <Tag>{t('apr.testTag')}</Tag>}
            </div>
          </div>
          <Descriptions size="small" column={{ xs: 1, md: 2 }} style={{ marginTop: 12 }}>
            <Descriptions.Item label={t('apr.col.no')}>{d.no}</Descriptions.Item>
            <Descriptions.Item label={t('apr.col.due')}>
              <DueText due={d.due} />
            </Descriptions.Item>
            {d.claimedByName && d.status === 'CLAIMED' && <Descriptions.Item label={t('apr.claimer')}>{d.claimedByName}</Descriptions.Item>}
            {d.finishedAt && <Descriptions.Item label={t('apr.finishedAt')}>{d.finishedAt}</Descriptions.Item>}
          </Descriptions>
          {d.type === 'KYC' && d.refId && <KycReviewBlock reload={kycKey} refId={d.refId} onData={setKyc} />}
          {d.type === 'WITHDRAW' && d.refId && <WithdrawalReviewBlock refId={d.refId} />}
          {d.type.startsWith('RB_') && <RebateReviewBlock no={d.no} />}
          {d.type === 'IB_APPLY' && <IbApplyReviewBlock no={d.no} reload={kycKey} onBlocked={setIbBlocked} />}
          {d.type === 'IB_MOVE' && <IbMoveReviewBlock no={d.no} />}
          {d.type === 'CWD' && d.refId && <CommissionReviewBlock key={kycKey} refId={d.refId} onData={onCwd} />}
          {d.suspends.length > 0 && (
            <Alert
              type="warning"
              showIcon
              data-testid="suspends"
              style={{ marginTop: 12 }}
              message={t('apr.suspendedTitle', { n: d.suspends.length })}
              description={
                <ul className="apr-suspends">
                  {d.suspends.map((s) => (
                    <li key={s.id}>
                      <Bidi multiline text={s.reason} />
                      {t('apr.suspendMeta', { at: s.at, by: s.by })}
                    </li>
                  ))}
                </ul>
              }
            />
          )}
          {!open && (
            <Alert
              type="info"
              showIcon
              data-testid="result"
              style={{ marginTop: 12 }}
              message={
                d.resultReason ? (
                  <>
                    {t('apr.resultWithReason', { st: t(`apr.st.${d.status}`) })}
                    <Bidi multiline text={d.resultReason} />
                  </>
                ) : (
                  t('apr.result', { st: t(`apr.st.${d.status}`) })
                )
              }
            />
          )}
          {/* 自己建的单：告诉他换一个有审批中心权限的账号来领（产品审查 PR #17 🟡4） */}
          {open && d.why === 'SELF_INITIATED' && <Alert type="info" showIcon data-testid="self-hint" style={{ marginTop: 12 }} message={t('apr.selfHint')} />}
          {/* 已挂起时上面已经列了原因，不再重复写"你现在不能审" */}
          {open && !d.canAct && d.why && d.why !== 'SUSPENDED' && d.why !== 'SELF_INITIATED' && (
            <Alert type="warning" showIcon data-testid="why" style={{ marginTop: 12 }} message={t('apr.cannotAct', { why: whyText(t, d) })} />
          )}
          {open && d.canAct && d.status === 'PENDING' && (
            <Space wrap style={{ marginTop: 12 }}>
              <Button type="primary" size="large" disabled={busy} onClick={() => void act('claim', t('apr.claimed'))}>
                {t('apr.claim')}
              </Button>
              <span className="subtle">{t('apr.claimHint', { minutes: d.claimMinutes })}</span>
            </Space>
          )}
          {open && d.claimedByMe && (
            <>
              {d.claimUntil && <Alert type="info" showIcon style={{ marginTop: 12 }} data-testid="claim-until" message={t('apr.claimUntil', { at: d.claimUntil, minutes: d.claimMinutes })} />}
              {d.dstLocked && <Alert type="warning" showIcon style={{ marginTop: 12 }} data-testid="dst-locked" message={t('apr.dstLocked')} />}
              <Space wrap style={{ marginTop: 12 }} className="pass-bar">
                <Button type="primary" disabled={busy || d.dstLocked === true || (d.type === 'IB_APPLY' && ibBlocked)} onClick={() => setConfirming(true)}>
                  {t('apr.approve')}
                </Button>
                <Button danger disabled={busy} onClick={() => setRejecting(true)}>
                  {t('apr.reject')}
                </Button>
                <Button disabled={busy} onClick={() => void act('release', t('apr.released'))}>
                  {t('apr.release')}
                </Button>
              </Space>
            </>
          )}
          {open && d.isTest && (
            <TestBox
              d={d}
              busy={busy}
              onSuspend={() => setSuspending(true)}
              onUnsuspend={(sid) => void act(`test-unsuspend/${sid}`, t('apr.unsuspendedOk'))}
            />
          )}
          <details className="aphist" style={{ marginTop: 12 }} open>
            <summary>{t('apr.history', { n: d.history.length })}</summary>
            <ol>
              {d.history.map((h, k) => (
                <li key={k}>
                  {historyLine(t, h, d.claimMinutes)}
                  {h.reason && (
                    <div className="apr-reason">
                      <Bidi multiline text={h.reason} />
                    </div>
                  )}
                </li>
              ))}
            </ol>
          </details>
        </div>
      )}
      <Modal
        open={confirming}
        title={cwdRed.length ? t('cwd.noteTitle') : t('apr.approveTitle')}
        onCancel={() => setConfirming(false)}
        onOk={() => {
          setConfirming(false);
          void act('approve', t('apr.approved'), note.trim() ? { note: note.trim() } : {});
          setNote('');
        }}
        okText={t('apr.approve')}
        okButtonProps={{ disabled: cwdRed.length > 0 && !note.trim(), danger: cwdRed.length > 0 }}
        cancelText={t('staff.cancel')}
        destroyOnHidden
      >
        {t('apr.approveConfirm', { no: d?.no ?? '' })}
        {cwdRed.length > 0 && (
          <>
            <Alert type="error" showIcon style={{ marginTop: 12 }} message={t('cwd.noteHint', { list: cwdRed.map((c) => t(`cwd.code.${c}`, { defaultValue: c })).join('、') })} />
            <Input.TextArea data-testid="approve-note" style={{ marginTop: 8 }} rows={3} maxLength={500} value={note} placeholder={t('cwd.notePlaceholder')}
              onChange={(e) => setNote(e.target.value)} />
          </>
        )}
      </Modal>
      {/* 撤回不能恢复：先确认（产品审查 PR #17 🟡5） */}
      <Modal
        open={withdrawing}
        title={t('apr.withdrawTitle')}
        onCancel={() => setWithdrawing(false)}
        onOk={() => {
          setWithdrawing(false);
          void act('withdraw', t('apr.withdrawn'));
        }}
        okText={t('apr.withdraw')}
        okButtonProps={{ danger: true }}
        cancelText={t('staff.cancel')}
        destroyOnHidden
      >
        <p data-testid="withdraw-confirm">{t('apr.withdrawConfirm', { no: d?.no ?? '' })}</p>
      </Modal>
      <SuspendModal
        open={suspending}
        onClose={() => setSuspending(false)}
        onOk={async (reason) => {
          try {
            await api(`/api/admin/approvals/${id}/test-suspend`, { reason });
          } finally {
            changed();
            load();
          }
          setSuspending(false);
          setError('');
          setDone(t('apr.suspendedOk'));
        }}
      />
      {d?.type === 'KYC' && (
        <KycRejectModal
          open={rejecting}
          approvalId={d.id}
          docType={kyc?.docType ?? 'ID_CARD'}
          rejectCount={kyc?.rejectCount ?? 0}
          onClose={() => setRejecting(false)}
          onStale={() => {
            changed();
            load();
            setKycKey((k) => k + 1);
          }}
          onDone={() => {
            setRejecting(false);
            setError('');
            setDone(t('apr.rejected'));
            changed();
            load();
            setKycKey((k) => k + 1);
          }}
        />
      )}
      <RejectModal
        open={rejecting && d?.type !== 'KYC'}
        onClose={() => setRejecting(false)}
        onOk={async (reason) => {
          try {
            await api(`/api/admin/approvals/${id}/reject`, { reason });
          } catch (e) {
            // 领取已过期被释放、别人改过：弹窗里显示原因，页面同时刷新成最新状态
            changed();
            load();
            throw e;
          }
          setRejecting(false);
          setError('');
          setDone(t('apr.rejected'));
          changed();
          load();
        }}
      />
    </>
  );
}
