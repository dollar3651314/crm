import { useCallback, useEffect, useRef, useState } from 'react';
import { Link, useLocation, useNavigate, useParams } from 'react-router-dom';
import { Alert, Button, Descriptions, Empty, Input, Modal, Result, Select, Skeleton, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import type { TFunction } from 'i18next';
import { ApiError, api, errorText } from '../api';
import { can, useMe, type Me } from '../auth/me';
import { DataList, type BatchAction, type BatchResult, type FilterDef, type ListState } from '../components/DataList';
import { explicitSpanParams } from '../components/ListFilters';
import { NoPermission, ReasonModal } from './StaffPage';
import { IbApplyButton } from './IbApplyPage';
import { AddressCard, NoteCard, UnbanModal } from './CustomerActions';
import { ActivityCard, LoginLogCard } from './CustomerBlocks';
import { TransferCard } from './CustomerTransfers';
import { PageHead } from '../components/PageHead';
import { money } from './CommissionPage';
import { useLatestRequest } from '../useLatestRequest';
import { useCrumbTail } from '../components/TopCrumb';
import { RiskCard, summaryStats, useCustomerSummary, type SummaryState } from './CustomerSummary';

/**
 * 后台第 2 批：客户列表（L1）+ 客户档案（原型 v6 的 customers / customer 页；说明书 12、30、35）。
 * 接口都在 crm-app CustomerProfileController（B2-5）、AdminIbController（B2-6）；数据范围由后端按角色的 data_scope 过滤（名下 / 全部；本团队先按名下）。
 * 按钮按权限点显示：KH-01 看、KH-02 看完整邮箱和 KYC 资料块、KH-03 看完整证件号、KH-04 重置驳回次数、KH-13 撤销认证、KH-18 清理证件资料、
 * KH-11 打标签、XS-02 写跟进、XS-04 改销售、IB-01 看账号归属、IB-02 改账号上级（走审批）、XT-03 改默认上级。
 * 上级 IB 一律显示客户号 / 推广码，不给人看 ib_node 的内部 id（PR #43 审查 🟡）。
 */

/** 列表里的一行（GET /api/admin/customers；时间是服务器存的 UTC 文本） */
export interface CustomerRow {
  id: number;
  customerNo: string;
  email: string;
  name: string | null;
  countryCode: string;
  /** REGISTERED 已注册 / ACTIVE 正常 / DISABLED 已禁用 */
  status: string;
  salesId: number | null;
  salesName?: string | null;
  parentIbName?: string | null;
  /** 上级 IB 本人的客户号；空 = 没有上级（B223：接口不再回上级的内部 id） */
  parentIbNo?: string | null;
  tags: string[];
  createdAt: string;
  refSource?: string | null;
  kycVerifiedAt?: string | null;
  lastLoginAt?: string | null;
  lastFollowUp?: string | null;
  lastFollowUpAt?: string | null;
  /** crm-proto-gap-2 H6：MT5 账号数（含被禁用的） */
  mtAccounts?: number;
  /** crm-proto-gap-2 H6：主钱包余额（不含佣金钱包） */
  walletBalance?: string;
}

export interface FollowUp {
  id: number;
  staffId: number | null;
  staffName: string | null;
  content: string;
  createdAt: string;
}

interface Account {
  login: number;
  group: string;
  leverage: number;
  status: string;
}

interface CustomerDetail extends Omit<CustomerRow, 'tags'> {
  promoCode: string | null;
  /** crm-proto-gap-2 新 13：注册时手填、但无效的推广码原文和原因（BAD_FORMAT / NOT_FOUND / IB_DISABLED；只在后台看，客户那边不提示） */
  badPromoCode?: string | null;
  badPromoReason?: string | null;
  kycLocked: boolean;
  tags: { id: number; name: string }[];
  followUps: FollowUp[];
  /** 交易账号：只有 KH-15 才回（没有时接口整块不给） */
  accounts?: Account[];
  /** 这位客户自己是 IB 时的 ib_node.id（只给接口用，页面不显示） */
  ibId: number | null;
  /** 这位客户自己是 IB 时的推广码 */
  ibPromoCode?: string | null;
  /** 近 30 天 MT5 侧直接改了这位客户的账号（AC-15-02，档案顶上黄条） */
  mt5Changes?: Mt5Change[];
}

export interface Mt5Change {
  login: number;
  kind: string;
  before: string | null;
  after: string | null;
  detectedAt: string;
}

/** GET /api/admin/kyc/customers/{id}/archive 的 kyc（最近一版；证件号只给后 4 位，清理后为空） */
export interface KycArchive {
  applicationId: number;
  version: number;
  docType: string;
  last4: string | null;
  submittedAt: string | null;
  purgedAt: string | null;
  /** 以下审核结果只有 KH-05 才回（没有时接口整项不给） */
  status?: string;
  decidedAt?: string | null;
  decidedByName?: string | null;
  rejectCount?: number;
  verifiedAt?: string | null;
  verifiedByName?: string | null;
}

export interface SalesOption {
  id: number;
  name: string;
  status: string;
}

interface TagOption {
  id: number;
  name: string;
}

interface Stats {
  verified?: number;
  /** 界面改版 PR2：认证通过率 = 已认证 ÷ 总数（同筛选、同范围），一位小数；总数 0 → null */
  verifiedRate?: string | null;
  /** crm-proto-gap-2 H6：注册在服务器今天的人数、有到账入金的人数、主钱包余额合计（都按当前筛选、数据范围） */
  todayNew?: number;
  funded?: number;
  walletSum?: string;
  /** B6-9：这次按时间段查的服务器日起止（前端总带时间参数，后端就回） */
  from?: string | null;
  to?: string;
}

/** 后端 Paging.Page（标签、IB 名下账号、默认上级这几个小目录也用它） */
interface PageOf<T> {
  items: T[];
  next: string | null;
}

/** 时间：后端给 "2026-12-09T11:00" 或带秒、毫秒的 ISO 文本，显示成"日期 时分秒" */
export function at(v: string | null | undefined): string {
  if (!v) return '—';
  return v.replace('T', ' ').replace(/\.\d+$/, '').slice(0, 19);
}

const STATUS_COLOR: Record<string, string> = { REGISTERED: 'default', ACTIVE: 'green', DISABLED: 'red' };

export function CustomerStatus({ v }: { v: string }) {
  const { t } = useTranslation();
  return <Tag color={STATUS_COLOR[v]} className="tag-wrap">{t(`cust.st.${v}`, { defaultValue: v })}</Tag>;
}

function Kyc({ v }: { v?: string | null }) {
  const { t } = useTranslation();
  return v ? <Tag color="green">{t('cust.kycOk')}</Tag> : <Tag>{t('cust.kycNo')}</Tag>;
}

/** 来源：后端存的是代码（PROMO_LINK 推广链接 / PROMO_CODE 推广码 / NATURAL 自然流量，Customers.REF_*）；认不得的原样 */
export function sourceText(t: TFunction, v?: string | null) {
  if (!v) return '—';
  return t(`cust.src.${v}`, { defaultValue: v });
}

/** 上级 IB：名字 + 客户号（不显示内部 id，PR #43 审查 🟡）；没有写"没有上级（不返佣）"（原型 v6） */
export function ParentIb({ r }: { r: Pick<CustomerRow, 'parentIbName' | 'parentIbNo'> }) {
  const { t } = useTranslation();
  if (!r.parentIbNo) return <span className="subtle">{t('cust.noParent')}</span>;
  return <span>{r.parentIbName ?? ''} <span className="subtle mono">{r.parentIbNo}</span></span>;
}

export function SalesCell({ r }: { r: Pick<CustomerRow, 'salesId' | 'salesName'> }) {
  const { t } = useTranslation();
  if (!r.salesId) return <Tag color="gold">{t('cust.unassigned')}</Tag>;
  return <span>{r.salesName ?? `#${r.salesId}`}</span>;
}

/**
 * 销售下拉的选项（分配、交接、按销售筛）+ 现在是不是夏令时切换那一小时（dstFreeze，AC-12-51～53：分配、改销售、交接的确认按钮置灰）。
 * 拿不到就是空的、不冻结，页面照常显示（后端照样会拒，409 DST_SWITCHING）。
 */
export function useSalesInfo(enabled = true): { items: SalesOption[]; dstFreeze: boolean } {
  const [info, setInfo] = useState<{ items: SalesOption[]; dstFreeze: boolean }>({ items: [], dstFreeze: false });
  useEffect(() => {
    if (!enabled) return;
    let live = true;
    api<{ items: SalesOption[]; dstFreeze?: boolean }>('/api/admin/customers/sales-options')
      .then((r) => live && setInfo({ items: r.items, dstFreeze: !!r.dstFreeze }))
      .catch(() => live && setInfo({ items: [], dstFreeze: false }));
    return () => {
      live = false;
    };
  }, [enabled]);
  return info;
}

/** 夏令时切换那一小时的提示（AC-12-51～53）：放在被置灰的按钮旁边 */
export function DstHint() {
  const { t } = useTranslation();
  return <Alert type="warning" showIcon message={t('cust.dstFreeze')} style={{ marginBottom: 12 }} data-testid="dst-freeze" />;
}

/** 客户标签目录（超管维护的固定小目录）：按页取完 */
function useTags(enabled = true): TagOption[] {
  const [tags, setTags] = useState<TagOption[]>([]);
  useEffect(() => {
    if (!enabled) return;
    let live = true;
    (async () => {
      const all: TagOption[] = [];
      let after: string | null = null;
      for (let i = 0; i < 20; i++) {
        const r: PageOf<TagOption> = await api<PageOf<TagOption>>(`/api/admin/customers/tags?size=50${after ? `&after=${encodeURIComponent(after)}` : ''}`);
        all.push(...r.items);
        after = r.next;
        if (!after) break;
      }
      if (live) setTags(all);
    })().catch(() => live && setTags([]));
    return () => {
      live = false;
    };
  }, [enabled]);
  return tags;
}

/**
 * 批量改销售（XS-04）：一次 POST /assign，后端整批一个事务、整批同一生效时刻（AC-12-56）。
 * {@code rows} 带页面上看到的"改前销售"（expectedSales：客户 id → 销售 id，待分配是 null）：别人先改了，后端整批 409 SALES_CHANGED"客户销售已变，请刷新"（AC-12-60）。
 */
export async function assignSales(rows: Pick<CustomerRow, 'id' | 'salesId'>[], salesId: number, reason?: string): Promise<BatchResult> {
  const expectedSales: Record<string, number | null> = {};
  for (const r of rows) expectedSales[String(r.id)] = r.salesId ?? null;
  const r = await api<{ changed: number }>('/api/admin/customers/assign', { customerIds: rows.map((x) => x.id), salesId, reason: reason ?? '', expectedSales });
  return { ok: r.changed, failed: [] };
}

/** 批量分配的确认框：选"分给谁"（只列在职的）；夏令时切换那一小时不执行（AC-12-52） */
export function useAssignBatch(me: Me | null, sales: SalesOption[], t: TFunction, dstFreeze = false): BatchAction<CustomerRow> | null {
  const [to, setTo] = useState<number | undefined>();
  if (!can(me, 'XS-04')) return null;
  return {
    key: 'assign',
    label: t('cust.batchAssign'),
    form: (
      <label className="field">
        <span className="field-label">{t('cust.assignTo')}</span>
        <Select<number> aria-label={t('cust.assignTo')} style={{ width: '100%' }} value={to} onChange={setTo} data-testid="batch-assign-to"
          options={sales.filter((s) => s.status === 'ACTIVE').map((s) => ({ value: s.id, label: s.name }))} />
      </label>
    ),
    disabledReason: dstFreeze ? t('cust.dstFreeze') : undefined,
    check: () => (dstFreeze ? t('cust.dstFreeze') : to ? undefined : t('cust.pickSales')),
    run: (rows) => assignSales(rows, to as number),
  };
}

interface Filters extends ListState {
  q: string;
  status?: string;
  tagId?: string;
  salesId?: string;
  /** AC-35-05：按认证筛（true 已认证 / false 未认证） */
  verified?: string;
  /** crm-proto-gap-2 H6：注册来源、国家（两位代码）、上级 IB（客户号） */
  source?: string;
  country?: string;
  parentIb?: string;
  /** crm-proto-gap-2 新 13：只看注册时带了无效推广码的（手填或推广链接带来的都算，#270 审查 🟡1）（'true'） */
  badPromo?: string;
}
const DEFAULTS: Filters = { q: '', sort: 'desc', size: 10 };
const CLEARED: Partial<Filters> = {
  q: '', status: undefined, tagId: undefined, salesId: undefined, verified: undefined, source: undefined, country: undefined, parentIb: undefined, badPromo: undefined, span: undefined, from: undefined, to: undefined,
};
const SOURCES = ['PROMO_LINK', 'PROMO_CODE', 'NATURAL', 'IB_INVITE'];

/** 打标签（KH-11）的批量动作：一位一位 POST，失败的写原因（禁用的客户也能打，AC-35-07） */
function useTagBatch(me: Me | null, tags: TagOption[], t: TFunction): BatchAction<CustomerRow> | null {
  const [tag, setTag] = useState<number | undefined>();
  if (!can(me, 'KH-11')) return null;
  return {
    key: 'tag',
    label: t('cust.batchTag'),
    form: (
      <label className="field">
        <span className="field-label">{t('cust.tag')}</span>
        <Select<number> aria-label={t('cust.tag')} style={{ width: '100%' }} value={tag} onChange={setTag} data-testid="batch-tag-pick"
          options={tags.map((x) => ({ value: x.id, label: x.name }))} />
      </label>
    ),
    check: () => (tag ? undefined : t('cust.pickTag')),
    run: async (rows) => {
      const res: BatchResult = { ok: 0, failed: [] };
      for (const r of rows) {
        try {
          await api(`/api/admin/customers/${r.id}/tags`, { tagIds: [tag] });
          res.ok++;
        } catch (e) {
          res.failed.push({ id: r.customerNo, reason: errorText(t, e) });
        }
      }
      return res;
    },
  };
}

/**
 * 客户列表（L1，原型 v6 customers）：统计卡（客户总数、已认证）、搜索（客户号精确 / 姓名前缀，后端规则）、状态、认证（AC-35-05）、标签、销售筛选，
 * 整行点进档案；勾选后批量分配销售（XS-04）、批量打标签（KH-11）。名下 / 本团队的人标题写"名下客户"，列表上方写数据范围。
 * 原型里的"今日新增""已入金"、国家 / 来源 / 上级 IB 筛选后端没有，这次不做（PR 里列了）。
 * 第 6 批 B6-9：注册时间筛选（LB-2，默认近 30 天，前端显式发 span）。
 */
/** 顶栏全局搜索跳过来时网址里的筛选：有 q 才算；span 只认 all */
export function topSearchFilters(search: string): Partial<Filters> | null {
  const sp = new URLSearchParams(search);
  const q = sp.get('q')?.trim();
  if (!q) return null;
  return sp.get('span') === 'all' ? { q, span: 'all' } : { q };
}

export function CustomerListPage() {
  const me = useMe();
  if (!can(me, 'KH-01')) return <NoPermission />;
  return <CustomerList me={me} />;
}

function CustomerList({ me }: { me: Me | null }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const all = !!me?.superAdmin || me?.dataScope === 'ALL';
  const tags = useTags();
  const salesInfo = useSalesInfo(all || can(me, 'XS-04'));
  const sales = salesInfo.items;
  const [total, setTotal] = useState<number | null>(null);
  const assign = useAssignBatch(me, sales, t, salesInfo.dstFreeze);
  const tagBatch = useTagBatch(me, tags, t);
  const batch = [assign, tagBatch].filter((x): x is BatchAction<CustomerRow> => !!x);

  /** 这一次请求的网址（参数按名字 set，机器检查 M7） */
  const url = (f: Filters, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    // B6-9 LB-2：按注册时间，默认近 30 天；前端显式发（后端不带时间参数就不筛，待分配池也用这个接口）
    const sp = explicitSpanParams(f);
    for (const k of ['span', 'from', 'to'] as const) {
      const v = sp[k];
      if (v) ps.set(k, v);
    }
    for (const k of ['status', 'tagId', 'salesId', 'verified', 'source', 'badPromo'] as const) {
      const v = f[k];
      if (v) ps.set(k, v);
    }
    for (const k of ['country', 'parentIb'] as const) {
      const v = f[k]?.trim();
      if (v) ps.set(k, v);
    }
    if (f.q.trim()) ps.set('q', f.q.trim());
    if (after) ps.set('after', after);
    return `/api/admin/customers?${ps}`;
  };
  const filters: FilterDef<Filters>[] = [
    { kind: 'search', key: 'q', label: t('cust.search') },
    { kind: 'span' },
    { kind: 'select', key: 'status', label: t('cust.col.status'), testId: 'f-status', options: ['REGISTERED', 'ACTIVE', 'DISABLED'].map((v) => ({ value: v, label: t(`cust.st.${v}`) })) },
    { kind: 'select', key: 'verified', label: t('cust.col.kyc'), testId: 'f-verified', options: [{ value: 'true', label: t('cust.kycOk') }, { value: 'false', label: t('cust.kycNo') }] },
    { kind: 'select', key: 'badPromo', label: t('cust.fBadPromo'), testId: 'f-bad-promo', options: [{ value: 'true', label: t('cust.badPromoOnly') }] },
    { kind: 'select', key: 'tagId', label: t('cust.tag'), testId: 'f-tag', options: tags.map((x) => ({ value: String(x.id), label: x.name })) },
    { kind: 'select', key: 'source', label: t('cust.col.source'), testId: 'f-source', options: SOURCES.map((v) => ({ value: v, label: sourceText(t, v) })) },
    { kind: 'text', key: 'country', label: t('cust.fCountry'), testId: 'f-country', className: 'f-q' },
    { kind: 'text', key: 'parentIb', label: t('cust.fParentIb'), testId: 'f-parent-ib', className: 'f-q' },
    ...(all
      ? [{ kind: 'select', key: 'salesId', label: t('cust.col.sales'), testId: 'f-sales', showSearch: true, options: sales.map((s) => ({ value: String(s.id), label: s.name })) } as FilterDef<Filters>]
      : []),
  ];
  const open = (r: CustomerRow) => navigate(`/customers/${r.id}`);
  // 顶栏全局搜索带来的关键词（界面改版 PR1b）：/customers?q=…&span=all，只用带来的筛选；换了关键词列表重新挂载
  const { search } = useLocation();
  const fromTop = topSearchFilters(search);
  return (
    <>
      <PageHead className="ph">
        <h1>{all ? t('cust.title') : t('cust.titleOwn')}</h1>
      </PageHead>
      <p className="hint">{t('cust.sub')}</p>
      {salesInfo.dstFreeze && can(me, 'XS-04') && <DstHint />}
      <DataList<CustomerRow, Stats, Filters>
        id="customers"
        key={fromTop ? search : 'customers'}
        initial={fromTop ?? undefined}
        url={url}
        defaults={DEFAULTS}
        cleared={CLEARED}
        filters={filters}
        scoped={!all}
        rowKey={(r) => r.id}
        range={(s) => (s.to ? { from: s.from ?? null, to: s.to } : null)}
        onData={(d) => setTotal(d.total)}
        kpis={(s) => [
          { k: t('cust.kpiTotal'), v: total ?? 0, id: 'total' },
          { k: t('cust.kpiVerified'), v: s.verified ?? 0, id: 'verified', d: s.verifiedRate === undefined ? undefined : t('cust.kpiVerifiedRate', { v: s.verifiedRate === null ? '—' : `${s.verifiedRate}%` }) },
          { k: t('cust.kpiTodayNew'), v: s.todayNew ?? 0, id: 'today-new' },
          { k: t('cust.kpiFunded'), v: s.funded ?? 0, id: 'funded' },
          { k: t('cust.kpiWalletSum'), v: money(s.walletSum ?? '0.00'), id: 'wallet-sum' },
        ]}
        empty={{ title: t('cust.empty'), desc: t('cust.emptyD') }}
        batch={batch.length ? batch : undefined}
        rowProps={(r) => ({ className: 'click', onClick: () => open(r), tabIndex: 0, onKeyDown: (e) => e.key === 'Enter' && open(r) })}
        card={{
          testId: 'cust-card',
          render: (r) => (
            <>
              <div>
                <Link className="dl-card-title" to={`/customers/${r.id}`} onClick={(e) => e.stopPropagation()}>{r.name || <span className="subtle">{t('cust.noName')}</span>}</Link>{' '}
                <span className="subtle mono">{r.customerNo}</span> <CustomerStatus v={r.status} />
              </div>
              <div><span className="subtle">{t('cust.col.kyc')}{t('audit.colon')}</span><Kyc v={r.kycVerifiedAt} /> <span className="subtle">{t('cust.col.sales')}{t('audit.colon')}</span><SalesCell r={r} /></div>
              <div><span className="subtle">{t('cust.col.parent')}{t('audit.colon')}</span><ParentIb r={r} /></div>
              <div className="subtle">{t('cust.col.created')} {at(r.createdAt)} · {r.countryCode}</div>
            </>
          ),
        }}
        columns={[
          {
            title: t('cust.col.customer'),
            key: 'customer',
            render: (_: unknown, r) => (
              <div>
                <Link to={`/customers/${r.id}`} onClick={(e) => e.stopPropagation()}>{r.name ? <b>{r.name}</b> : <span className="subtle">{t('cust.noName')}</span>}</Link>
                <div className="subtle mono">{r.customerNo}</div>
              </div>
            ),
          },
          { title: t('cust.col.created'), dataIndex: 'createdAt', className: 'dl-nowrap', render: (v: string) => at(v) },
          // 短表头和短值不折行（1366 宽"国家""标签""自然流量"被挤成两行，e2e 排版检查抓到的）
          { title: t('cust.col.country'), dataIndex: 'countryCode', className: 'dl-nowrap' },
          { title: t('cust.col.status'), dataIndex: 'status', className: 'dl-nowrap', render: (v: string) => <CustomerStatus v={v} /> },
          { title: t('cust.col.kyc'), key: 'kyc', className: 'dl-nowrap', render: (_: unknown, r) => <Kyc v={r.kycVerifiedAt} /> },
          { title: t('cust.col.parent'), key: 'parent', className: 'dl-nowrap', render: (_: unknown, r) => <ParentIb r={r} /> },
          // 销售不换行：H6 加了 MT5 账号数、钱包余额两列后，1440 宽下销售一列被挤成一字一行
          { title: t('cust.col.sales'), key: 'sales', className: 'dl-nowrap', render: (_: unknown, r) => <SalesCell r={r} /> },
          { title: t('cust.tag'), dataIndex: 'tags', className: 'dl-nowrap', render: (v: string[]) => (v.length ? v.map((x) => <Tag key={x}>{x}</Tag>) : '—') },
          { title: t('cust.col.lastLogin'), dataIndex: 'lastLoginAt', className: 'dl-nowrap', render: (v: string | null) => at(v) },
          { title: t('cust.col.source'), dataIndex: 'refSource', className: 'dl-nowrap', render: (v: string | null) => sourceText(t, v) },
          { title: t('cust.col.mtAccounts'), dataIndex: 'mtAccounts', className: 'num dl-nowrap', render: (v?: number) => <span data-testid="cust-mt-accounts">{v ?? 0}</span> },
          { title: t('cust.col.wallet'), dataIndex: 'walletBalance', className: 'num dl-nowrap', render: (v?: string) => <span data-testid="cust-wallet">{money(v ?? '0.00')}</span> },
        ]}
      />
    </>
  );
}

/** 写跟进（XS-02）：内容必填、最多 2000 字（和后端一样）；只追加、不能删 */
export function FollowUpModal({ open, customer, onClose, onSaved }: { open: boolean; customer: { id: number; name: string | null; customerNo: string }; onClose: () => void; onSaved: () => void }) {
  const { t } = useTranslation();
  const [text, setText] = useState('');
  const [err, setErr] = useState('');
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    if (open) {
      setText('');
      setErr('');
    }
  }, [open]);
  const save = async () => {
    if (!text.trim()) return setErr(t('cust.fuEmpty'));
    setBusy(true);
    setErr('');
    try {
      await api(`/api/admin/customers/${customer.id}/follow-ups`, { content: text.trim() });
      onSaved();
    } catch (e) {
      setErr(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal open={open} title={t('cust.fuTitle', { name: customer.name || customer.customerNo })} onCancel={onClose} onOk={() => void save()} okText={t('cust.fuSave')}
      okButtonProps={{ loading: busy, disabled: busy }} cancelText={t('staff.cancel')} destroyOnHidden>
      <label className="field">
        <span className="field-label">{t('cust.fuContent')}</span>
        <Input.TextArea rows={3} aria-label={t('cust.fuContent')} maxLength={2000} showCount value={text} onChange={(e) => setText(e.target.value)} placeholder={t('cust.fuPh')} />
      </label>
      <p className="hint">{t('cust.fuHint')}</p>
      {err && <Alert type="error" role="alert" data-testid="modal-error" message={err} />}
    </Modal>
  );
}

/**
 * 改销售（XS-04，单个客户）：选接手的销售（在职的）+ 原因 + 二次确认。带上打开档案时看到的销售（AC-12-60）：
 * 别人先改了 → 红框"客户销售已变，请刷新"+"刷新"按钮（关弹窗、重取档案）。
 */
function ChangeSalesModal({ open, customer, sales, onClose, onDone, onRefresh }: { open: boolean; customer: CustomerDetail; sales: SalesOption[]; onClose: () => void; onDone: (msg: string) => void; onRefresh: () => void }) {
  const { t } = useTranslation();
  const [to, setTo] = useState<number | undefined>();
  useEffect(() => {
    if (open) setTo(undefined);
  }, [open]);
  const opts = sales.filter((s) => s.status === 'ACTIVE' && s.id !== customer.salesId);
  return (
    <ReasonModal open={open} danger={false} title={t('cust.changeSalesTitle', { name: customer.name || customer.customerNo })} warn={t('cust.changeSalesWarn')} okText={t('cust.changeSales')}
      onCancel={onClose} check={() => (to ? '' : t('cust.pickSales'))} staleCodes={['SALES_CHANGED']} onRefresh={onRefresh}
      onOk={async (reason) => {
        await assignSales([customer], to as number, reason);
        onDone(t('cust.changeSalesDone', { name: opts.find((s) => s.id === to)?.name ?? '' }));
      }}>
      <label className="field">
        <span className="field-label">{t('cust.assignTo')}</span>
        <Select<number> aria-label={t('cust.assignTo')} style={{ width: '100%' }} value={to} onChange={setTo} options={opts.map((s) => ({ value: s.id, label: s.name }))} />
      </label>
    </ReasonModal>
  );
}

/** 账号的上级 IB：ibId 只给程序用，显示名字 + 客户号 */
interface Owner {
  ibId?: number;
  ibName?: string;
  ibNo?: string;
  ibPromoCode?: string;
}

/** 交易账号的当前上级 IB（IB-01；没有归属段写"没有上级"） */
function useOwners(logins: number[], enabled: boolean) {
  const [owners, setOwners] = useState<Record<number, Owner | null>>({});
  const [tick, setTick] = useState(0);
  const key = logins.join(',');
  useEffect(() => {
    if (!enabled || !key) return;
    let live = true;
    for (const login of key.split(',').map(Number)) {
      api<{ owner: Owner }>(`/api/admin/ib/accounts/${login}/owner`)
        .then((r) => live && setOwners((o) => ({ ...o, [login]: r.owner?.ibId ? r.owner : null })))
        .catch(() => live && setOwners((o) => ({ ...o, [login]: undefined as never })));
    }
    return () => {
      live = false;
    };
  }, [key, enabled, tick]);
  return { owners, reload: () => setTick((n) => n + 1) };
}

/** 这位客户是 IB 时：归属这个 IB 的交易账号（IB-01，按页取完） */
function useIbAccounts(ibId: number | null, enabled: boolean) {
  const [rows, setRows] = useState<{ login: number; effectiveFrom: string }[] | null>(null);
  const [err, setErr] = useState('');
  const { t } = useTranslation();
  useEffect(() => {
    if (!enabled || !ibId) return;
    let live = true;
    (async () => {
      const all: { login: number; effectiveFrom: string }[] = [];
      let after: string | null = null;
      for (let i = 0; i < 50; i++) {
        const r: PageOf<{ login: number; effectiveFrom: string }> = await api<PageOf<{ login: number; effectiveFrom: string }>>(
          `/api/admin/ib/accounts?ibId=${ibId}&size=50${after ? `&after=${encodeURIComponent(after)}` : ''}`,
        );
        all.push(...r.items);
        after = r.next;
        if (!after) break;
      }
      if (live) setRows(all);
    })().catch((e: unknown) => live && setErr(errorText(t, e)));
    return () => {
      live = false;
    };
  }, [ibId, enabled, t]);
  return { rows, err };
}

/** 系统的"默认上级"参数（IB-01 看，XT-03 改）：一个客户号 */
function useDefaultParent(enabled: boolean) {
  const [v, setV] = useState<{ customerId: string; customerNo: string; name: string } | null>(null);
  const [tick, setTick] = useState(0);
  useEffect(() => {
    if (!enabled) return;
    let live = true;
    (async () => {
      let after: string | null = null;
      let item: { customerId: string; customerNo: string; name: string } | null = null;
      for (let i = 0; i < 5; i++) {
        const r: PageOf<{ customerId: string; customerNo: string; name: string }> = await api<PageOf<{ customerId: string; customerNo: string; name: string }>>(
          `/api/admin/ib/default-parent?size=10${after ? `&after=${encodeURIComponent(after)}` : ''}`,
        );
        item = item ?? r.items[0] ?? null;
        after = r.next;
        if (!after) break;
      }
      if (live) setV(item ?? { customerId: '', customerNo: '', name: '' });
    })().catch(() => live && setV(null));
    return () => {
      live = false;
    };
  }, [enabled, tick]);
  return { v, reload: () => setTick((n) => n + 1) };
}

/** 完整证件号显示多久后自动收起（原型：看完就收；AC-36-01） */
export const DOC_NO_SHOW_MS = 30_000;

/** 证件号打码：只给后 4 位 */
function maskedDocNo(last4: string | null) {
  return last4 ? `**** **** ${last4}` : '—';
}

/**
 * 档案里的"KYC 资料"块（KH-02 才看得到；原型 v6 customer 的"个人资料 / KYC 资料"）：
 * 认证状态、证件类型、打码的证件号 +"看完整号码"（KH-03，每次后端记一条高危审计，显示 30 秒后收起，AC-36-01）、提交 / 审核时间、累计驳回次数 +"重置驳回次数"（KH-04，AC-02-07）、
 * "清理证件资料…"（KH-18 ★，原因必填，AC-36-09）；清理过的写"已清理"和"曾认证"记录。证件图大图在审批中心的 KYC 审核页看（这次不搬过来）。
 */
function KycCard({ me, customer, onChanged }: { me: Me | null; customer: CustomerDetail; onChanged: (msg: string) => void }) {
  const { t } = useTranslation();
  const [k, setK] = useState<KycArchive | null | undefined>(undefined);
  const [err, setErr] = useState('');
  const [full, setFull] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [modal, setModal] = useState<'reset' | 'purge' | null>(null);
  const [tick, setTick] = useState(0);
  const id = customer.id;
  useEffect(() => {
    let live = true;
    setErr('');
    api<{ kyc: KycArchive | null }>(`/api/admin/kyc/customers/${id}/archive`)
      .then((r) => live && setK(r.kyc))
      .catch((e: unknown) => live && setErr(errorText(t, e)));
    return () => {
      live = false;
    };
  }, [id, t, tick]);
  // 完整号码 30 秒后收起
  useEffect(() => {
    if (full === null) return;
    const h = setTimeout(() => setFull(null), DOC_NO_SHOW_MS);
    return () => clearTimeout(h);
  }, [full]);
  const showFull = async () => {
    setBusy(true);
    setErr('');
    try {
      const r = await api<{ docNo: string }>(`/api/admin/kyc/customers/${id}/doc-no`, {});
      setFull(r.docNo);
    } catch (e) {
      setErr(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  const resetDo = async () => {
    setBusy(true);
    setErr('');
    try {
      await api(`/api/admin/kyc/customers/${id}/reset-reject`, {});
      setModal(null);
      setTick((n) => n + 1);
      onChanged(t('cust.kyc.resetDone'));
    } catch (e) {
      setErr(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  const purged = !!k?.purgedAt;
  // KH-05（看 KYC 审核结果）：没有就不显示审核结果那几行（接口本来也不回）
  const review = can(me, 'KH-05');
  return (
    <div className="card" data-testid="cust-kyc">
      <h2>{t('cust.kyc.title')}</h2>
      {err && <Alert type="error" role="alert" message={err} style={{ marginBottom: 8 }} />}
      {k === undefined && !err && <Skeleton active paragraph={{ rows: 2 }} />}
      {k === null && <p className="subtle" data-testid="kyc-none">{t('cust.kyc.none')}</p>}
      {k && (
        <>
          {purged && <Alert type="info" showIcon message={t('cust.kyc.purged', { at: at(k.purgedAt) })} style={{ marginBottom: 8 }} data-testid="kyc-purged" />}
          <Descriptions bordered size="small" column={1}>
            {review && <Descriptions.Item label={t('cust.kyc.status')}>{t(`cust.kyc.st.${k.status}`, { defaultValue: k.status })}</Descriptions.Item>}
            <Descriptions.Item label={t('cust.kyc.docType')}>{t(`kyc.docType.${k.docType}`, { defaultValue: k.docType })}</Descriptions.Item>
            <Descriptions.Item label={t('cust.kyc.docNo')}>
              {purged ? <span className="subtle">{t('cust.kyc.docGone')}</span> : (
                <span>
                  <span className="mono" data-testid="kyc-docno">{full ?? maskedDocNo(k.last4)}</span>{' '}
                  {full !== null && <Tag color="blue" data-testid="kyc-docno-audited">{t('cust.kyc.audited')}</Tag>}
                  {full === null && can(me, 'KH-03') && (
                    <Button size="small" loading={busy} disabled={busy} onClick={() => void showFull()} data-testid="kyc-docno-show">{t('cust.kyc.showFull')}</Button>
                  )}
                </span>
              )}
            </Descriptions.Item>
            <Descriptions.Item label={t('cust.kyc.submitted')}>{at(k.submittedAt)}</Descriptions.Item>
            {review && <Descriptions.Item label={t('cust.kyc.decided')}>{k.decidedAt ? `${at(k.decidedAt)} · ${k.decidedByName ?? '—'}` : '—'}</Descriptions.Item>}
            {review && (
              <Descriptions.Item label={t('cust.kyc.verified')}>
                <span data-testid="kyc-verified">{k.verifiedAt ? `${at(k.verifiedAt)} · ${k.verifiedByName ?? '—'}` : t('cust.kyc.neverVerified')}</span>
              </Descriptions.Item>
            )}
            {review && (
              <Descriptions.Item label={t('cust.kyc.rejects')}>
                <span data-testid="kyc-rejects">{k.rejectCount}</span>
                {customer.kycLocked && <Tag color="red" style={{ marginLeft: 8 }}>{t('cust.kycLocked')}</Tag>}
              </Descriptions.Item>
            )}
          </Descriptions>
          {!purged && can(me, 'KH-03') && <p className="hint" style={{ margin: '8px 0 12px' }}>{t('cust.kyc.docHint')}</p>}
          <div className="row-actions">
            {can(me, 'KH-04') && (customer.kycLocked || (k.rejectCount ?? 0) > 0) && (
              <Button onClick={() => setModal('reset')} data-testid="kyc-reset">{t('cust.kyc.reset')}</Button>
            )}
            {can(me, 'KH-18') && !purged && (
              <Button danger onClick={() => setModal('purge')} data-testid="kyc-purge">{t('cust.kyc.purge')}</Button>
            )}
          </div>
        </>
      )}
      <Modal open={modal === 'reset'} title={t('cust.kyc.resetTitle', { name: customer.name || customer.customerNo })} onCancel={() => setModal(null)} onOk={() => void resetDo()}
        okText={t('cust.kyc.reset')} okButtonProps={{ loading: busy, disabled: busy }} cancelText={t('staff.cancel')} destroyOnHidden>
        <p>{t('cust.kyc.resetWarn')}</p>
        {err && <Alert type="error" role="alert" data-testid="modal-error" message={err} />}
      </Modal>
      <ReasonModal open={modal === 'purge'} title={t('cust.kyc.purgeTitle')} warn={t('cust.kyc.purgeWarn')} okText={t('cust.kyc.purgeOk')}
        onCancel={() => setModal(null)}
        onOk={async (reason) => {
          const r = await api<{ files: number }>(`/api/admin/kyc/customers/${id}/purge`, { reason });
          setModal(null);
          setFull(null);
          setTick((n) => n + 1);
          onChanged(t('cust.kyc.purgeDone', { n: r.files }));
        }} />
    </div>
  );
}

/** AC-15-02：MT5 侧直接改了这位客户的账号（同步时发现的），档案顶上黄条；crm 已照 MT5 同步 */
function Mt5Changes({ list }: { list: Mt5Change[] }) {
  const { t } = useTranslation();
  if (!list.length) return null;
  return (
    <div data-testid="mt5-changes">
      {list.map((c, i) => (
        <Alert key={`${c.login}-${i}`} type="warning" showIcon style={{ marginBottom: 8 }}
          message={<span><b>{t('cust.mt5.title')}</b>{t('audit.colon')}{t('cust.mt5.line', { login: c.login, kind: t(`cust.mt5.kind.${c.kind}`, { defaultValue: c.kind }), before: c.before ?? '—', after: c.after ?? '—', at: at(c.detectedAt) })}</span>} />
      ))}
    </div>
  );
}

/**
 * 客户档案（原型 v6 customer 页）：MT5 侧修改黄条（AC-15-02）+ 概况（默认上级、销售、认证……；撤销认证 KH-13）+ KYC 资料（KH-02）+ 标签 + 交易账号（每个账号的上级 IB、改这个账号的上级）
 * + 这位客户是 IB 时的名下账号和默认上级 + 跟进记录。
 * B6-11a 加了登录记录（KH-08）、操作记录（KH-09）两块（`CustomerBlocks.tsx`）；B6-11c 加了划转 / 互转（KH-17，`CustomerTransfers.tsx`）；原型里的银行和钱包地址、备注，以及改客户整体的默认上级、禁用登录、重发 MT5 信息、改资料还没做（B6-11b 等）。
 * 不在数据范围内的客户后端回 404（并记一条"越权访问"审计，AC-31-02），这里写"无权查看或客户不存在"（不区分，免得探出客户存在）。
 */
/**
 * 档案卡下面一排关键数字（界面改版 PR1b，需求说明前端页第 4 节详情页 2：都来自现有接口）：MT5 账号数（有 KH-15 才有）、跟进记录、标签、注册、最后登录。
 * 累计出金、MT5 净值（界面改版 PR2）来自 /summary 接口，见 CustomerSummary.tsx。
 */
function CustomerPStats({ d, sum }: { d: CustomerDetail; sum: SummaryState }) {
  const { t } = useTranslation();
  const day = (v: string | null | undefined) => (v ? at(v).slice(0, 10) : '—');
  const items: { id: string; k: string; v: string | number; d?: string }[] = [
    ...(d.accounts ? [{ id: 'accounts', k: t('cust.col.mtAccounts'), v: d.accounts.length }] : []),
    { id: 'follow', k: t('cust.follow'), v: d.followUps.length },
    { id: 'tags', k: t('cust.tag'), v: d.tags.length },
    { id: 'created', k: t('cust.col.created'), v: day(d.createdAt) },
    { id: 'last-login', k: t('cust.col.lastLogin'), v: day(d.lastLoginAt) },
    ...summaryStats(t, sum),
  ];
  return (
    <div className="pstats" data-testid="cust-pstats">
      {items.map((x) => (
        <div className="kpi" key={x.id} data-testid={`pstat-${x.id}`}>
          <div className="k">{x.k}</div>
          <div className="v">{x.v}</div>
          {x.d && <div className="d">{x.d}</div>}
        </div>
      ))}
    </div>
  );
}

export function CustomerDetailPage() {
  const me = useMe();
  if (!can(me, 'KH-01')) return <NoPermission />;
  return <CustomerDetailView me={me} />;
}

function CustomerDetailView({ me }: { me: Me | null }) {
  const { t } = useTranslation();
  const { id } = useParams();
  const [d, setD] = useState<CustomerDetail | null>(null);
  const [error, setError] = useState<{ code: string; text: string } | null>(null);
  const [done, setDone] = useState('');
  const [modal, setModal] = useState<'fu' | 'sales' | 'owner' | 'dp' | 'revoke' | 'disable' | 'unban' | null>(null);
  const [ownerLogin, setOwnerLogin] = useState<number | null>(null);
  /** 新上级：IB 的客户号或推广码（后端换成内部 id） */
  const [ownerIb, setOwnerIb] = useState('');
  const [tagPick, setTagPick] = useState<number | undefined>();
  const [tagErr, setTagErr] = useState('');
  const canTag = can(me, 'KH-11');
  const tags = useTags(canTag);
  const salesInfo = useSalesInfo(can(me, 'XS-04'));
  const sales = salesInfo.items;
  const ibView = can(me, 'IB-01');
  // crm-latest-request#2：换了客户（id 变了）时，上一次的回应后回来不盖掉这一次的
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    setError(null);
    api<CustomerDetail>(`/api/admin/customers/${id}`)
      .then((v) => { if (live()) setD(v); })
      .catch((e: unknown) => { if (live()) setError({ code: e instanceof ApiError ? e.code : '', text: errorText(t, e) }); });
  }, [id, t, latest]);
  useEffect(load, [load]);
  const sum = useCustomerSummary(id, d);
  // 顶栏面包屑最后一段：客户姓名（没有姓名用客户号；界面改版 PR1b）
  useCrumbTail(d ? d.name || d.customerNo : null);
  const logins = (d?.accounts ?? []).map((a) => a.login);
  const { owners, reload: reloadOwners } = useOwners(logins, ibView);
  const ibAcc = useIbAccounts(d?.ibId ?? null, ibView);
  const dp = useDefaultParent(ibView && !!d?.ibId);
  const doneRef = useRef<HTMLDivElement>(null);
  const finish = (msg: string) => {
    setModal(null);
    setDone(msg);
    load();
    doneRef.current?.scrollIntoView?.({ block: 'nearest' });
  };

  if (error?.code === 'CUSTOMER_NOT_FOUND') {
    return (
      <div data-testid="cust-not-found">
        <Result status="403" title={t('cust.notFound')} subTitle={t('cust.notFoundD')}
          extra={<Link to="/customers" className="ant-btn ant-btn-primary">{t('cust.backList')}</Link>} />
      </div>
    );
  }
  const addTag = async () => {
    if (!d || !tagPick) return setTagErr(t('cust.pickTag'));
    setTagErr('');
    try {
      await api(`/api/admin/customers/${d.id}/tags`, { tagIds: [tagPick] });
      setTagPick(undefined);
      load();
    } catch (e) {
      setTagErr(errorText(t, e));
    }
  };
  const removeTag = async (tagId: number) => {
    if (!d) return;
    setTagErr('');
    try {
      await api(`/api/admin/customers/${d.id}/tags/${tagId}`, undefined, 'DELETE');
      load();
    } catch (e) {
      setTagErr(errorText(t, e));
    }
  };
  const isDefault = !!d && !!dp.v && dp.v.customerId === String(d.id);
  return (
    <>
      <PageHead className="ph ph-row cust-head">
        <div className="cust-id">
          {d && <span className="avatar avatar-lg" aria-hidden="true">{Array.from((d.name || d.customerNo).trim())[0] ?? ''}</span>}
          <div className="cust-id-main">
            <h1>
              <Link to="/customers">{t('cust.title')}</Link> / {d ? `${d.name || d.customerNo} · ${t('cust.profile')}` : ''}
            </h1>
          </div>
        </div>
        {d && can(me, 'XS-02') && (
          <Button type="primary" onClick={() => setModal('fu')} data-testid="fu-add">
            {t('cust.fuAdd')}
          </Button>
        )}
      </PageHead>
      {/* 档案卡的关键属性一行（界面改版 PR1b，需求说明前端页第 4 节详情页 1）：编号、状态、认证、国家、来源、销售，都是详情接口现有的字段。
          放在贴顶的页头外面、跟着内容滚走：放进页头会让页头超过屏幕 1/6，PageHead 往上挪时标题被顶栏盖住（#363 CI customers.spec 红过） */}
      {d && (
        <div className="cust-meta" data-testid="cust-meta">
          <span className="mono">{d.customerNo}</span>
          <CustomerStatus v={d.status} />
          <Kyc v={d.kycVerifiedAt} />
          <span className="cust-meta-i">{t('cust.col.country')} {d.countryCode || '—'}</span>
          <span className="cust-meta-i">{t('cust.col.source')} {sourceText(t, d.refSource)}</span>
          <span className="cust-meta-i">{t('cust.col.sales')} <SalesCell r={d} /></span>
        </div>
      )}
      <div ref={doneRef} />
      {error && <Alert type="error" message={error.text} style={{ marginBottom: 12 }} action={<Button size="small" onClick={load}>{t('list.retry')}</Button>} />}
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      {!d && !error && <Skeleton active />}
      {d && can(me, 'KH-15') && <Mt5Changes list={d.mt5Changes ?? []} />}
      {d && <CustomerPStats d={d} sum={sum} />}
      {d && (
        <div className="cust-cols">
          <aside className="cust-side">
          <div className="card" data-testid="cust-overview">
            <h2>{t('cust.overview')}</h2>
            <Descriptions bordered size="small" column={1}>
              <Descriptions.Item label={t('cust.no')}><span className="mono">{d.customerNo}</span></Descriptions.Item>
              <Descriptions.Item label={t('cust.name')}>{d.name || '—'}</Descriptions.Item>
              <Descriptions.Item label={t('cust.email')}><span data-testid="cust-email">{d.email}</span></Descriptions.Item>
              <Descriptions.Item label={t('cust.col.country')}>{d.countryCode}</Descriptions.Item>
              <Descriptions.Item label={t('cust.col.created')}>{at(d.createdAt)}</Descriptions.Item>
              <Descriptions.Item label={t('cust.col.source')}>{sourceText(t, d.refSource)}{d.promoCode ? <span className="subtle mono"> · {d.promoCode}</span> : null}</Descriptions.Item>
              {d.badPromoReason && (
                // crm-proto-gap-2 新 13：注册时带的推广码无效（手填或链接带来，后台不区分；客户那边没提示）；要改归属用"换上级"
                <Descriptions.Item label={t('cust.badPromo')}>
                  <span data-testid="cust-bad-promo"><span className="mono">{d.badPromoCode || '—'}</span> · {t(`cust.badPromoWhy.${d.badPromoReason}`, { defaultValue: d.badPromoReason })}</span>
                </Descriptions.Item>
              )}
              <Descriptions.Item label={t('cust.defaultParent')}><span data-testid="cust-parent"><ParentIb r={d} /></span></Descriptions.Item>
              <Descriptions.Item label={t('cust.col.sales')}><span data-testid="cust-sales"><SalesCell r={d} /></span></Descriptions.Item>
              <Descriptions.Item label={t('cust.col.status')}><CustomerStatus v={d.status} /></Descriptions.Item>
              <Descriptions.Item label={t('cust.col.kyc')}>
                <Kyc v={d.kycVerifiedAt} /> {d.kycVerifiedAt && <span className="subtle">{at(d.kycVerifiedAt)}</span>}
                {d.kycLocked && <Tag color="red">{t('cust.kycLocked')}</Tag>}
              </Descriptions.Item>
              <Descriptions.Item label={t('cust.col.lastLogin')}>{at(d.lastLoginAt)}</Descriptions.Item>
            </Descriptions>
            {!can(me, 'KH-02') && <p className="hint">{t('cust.emailMasked')}</p>}
            {/* R-06-22：没有 KH-17 的角色"划转 / 互转"块不显示，这里列出"你的角色看不到"（遗留资金 B6-11c ⑤；以后别的按权限藏的块也列在这里） */}
            {!can(me, 'KH-17') && <p className="hint" data-testid="cust-cannot-see">{t('cust.cannotSee', { list: t('cust.xfer.title') })}</p>}
            {/* 升级为 IB（第 5 批 B5-6，KH-14）：已经是 IB 的不显示 */}
            {!d.ibId && can(me, 'KH-14') && <div className="row-actions" data-testid="ib-apply"><IbApplyButton customerId={d.id} me={me} onChanged={load} /></div>}
            {can(me, 'XS-04') && salesInfo.dstFreeze && <p className="hint" data-testid="dst-freeze">{t('cust.dstFreeze')}</p>}
            {(can(me, 'XS-04') || (can(me, 'KH-13') && !!d.kycVerifiedAt) || can(me, 'KH-12')) && (
              <div className="row-actions">
                {can(me, 'XS-04') && (
                  <Button onClick={() => setModal('sales')} disabled={salesInfo.dstFreeze} title={salesInfo.dstFreeze ? t('cust.dstFreeze') : undefined} data-testid="change-sales">
                    {t('cust.changeSales')}
                  </Button>
                )}
                {can(me, 'KH-13') && d.kycVerifiedAt && (
                  <Button danger onClick={() => setModal('revoke')} data-testid="kyc-revoke">{t('cust.kyc.revoke')}</Button>
                )}
                {/* B6-11b 禁用登录 / 解禁（KH-12★，原型 custBan、custUnban：已禁用的客户"解禁…"替换"禁用登录…"） */}
                {can(me, 'KH-12') && d.status !== 'DISABLED' && (
                  <Button danger onClick={() => setModal('disable')} data-testid="cust-disable">{t('cust.b.disable')}</Button>
                )}
                {can(me, 'KH-12') && d.status === 'DISABLED' && (
                  <Button type="primary" onClick={() => setModal('unban')} data-testid="cust-unban">{t('cust.b.unban')}</Button>
                )}
              </div>
            )}
          </div>

          <RiskCard s={sum} />

          <div className="card" data-testid="cust-tags">
            <h2>{t('cust.tag')}</h2>
            <div className="chips">
              {d.tags.length === 0 && <span className="subtle">{t('cust.noTags')}</span>}
              {d.tags.map((x) => (
                <Tag key={x.id} closable={canTag} onClose={(e) => { e.preventDefault(); void removeTag(x.id); }} data-testid="cust-tag">
                  {x.name}
                </Tag>
              ))}
            </div>
            {canTag && (
              <div className="filters" style={{ marginTop: 8 }}>
                <Select<number> aria-label={t('cust.tag')} placeholder={t('cust.tag')} className="f-sel" value={tagPick} onChange={setTagPick} data-testid="tag-pick"
                  options={tags.filter((x) => !d.tags.some((y) => y.id === x.id)).map((x) => ({ value: x.id, label: x.name }))} />
                <Button onClick={() => void addTag()} data-testid="tag-add">{t('cust.tagAdd')}</Button>
              </div>
            )}
            {tagErr && <p className="field-error" role="alert">{tagErr}</p>}
          </div>

          <div className="card" data-testid="cust-follow">
            <h2>{t('cust.follow')}</h2>
            {d.followUps.length === 0 ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('cust.noFollow')} /> : (
              <ul className="cust-fu">
                {d.followUps.map((f) => (
                  <li key={f.id} data-testid="fu-item">
                    <div className="cust-fu-text">{f.content}</div>
                    <div className="subtle">{f.staffName ?? '—'} · {at(f.createdAt)}</div>
                  </li>
                ))}
              </ul>
            )}
            <p className="hint">{t('cust.fuHint')}</p>
          </div>
          </aside>
          <div className="cust-main">
          {can(me, 'KH-02') && <KycCard me={me} customer={d} onChanged={finish} />}

          {can(me, 'KH-06') && <AddressCard customerId={d.id} canBlock={can(me, 'KH-07')} />}

          {d.accounts && can(me, 'KH-15') && (
            <div className="card cust-wide" data-testid="cust-accounts">
              <h2>{t('cust.accounts')}</h2>
              {d.accounts.length === 0 ? (
                <p className="subtle">{t('cust.noAccounts')}</p>
              ) : (
                <div className="tbl-wrap">
                  <Table<Account>
                    rowKey="login"
                    size="small"
                    pagination={false}
                    dataSource={d.accounts}
                    columns={[
                      { title: t('cust.login'), dataIndex: 'login', render: (v: number) => <span className="mono">{v}</span> },
                      { title: t('cust.group'), dataIndex: 'group' },
                      { title: t('cust.leverage'), dataIndex: 'leverage', render: (v: number) => `1:${v}` },
                      { title: t('cust.col.status'), dataIndex: 'status' },
                      ...(ibView
                        ? [{
                            title: t('cust.ownerIb'),
                            key: 'owner',
                            render: (_: unknown, a: Account) => {
                              const o = owners[a.login];
                              if (o === undefined) return <span className="subtle">…</span>;
                              return o ? <span data-testid={`owner-${a.login}`}>{o.ibName} <span className="subtle mono">{o.ibNo ?? ''}</span></span> : <span className="subtle" data-testid={`owner-${a.login}`}>{t('cust.noParent')}</span>;
                            },
                          }]
                        : []),
                      ...(can(me, 'IB-02')
                        ? [{
                            title: '',
                            key: 'act',
                            render: (_: unknown, a: Account) => (
                              <Button size="small" onClick={() => { setOwnerLogin(a.login); setOwnerIb(''); setModal('owner'); }} data-testid={`owner-move-${a.login}`}>
                                {t('cust.ownerMove')}
                              </Button>
                            ),
                          }]
                        : []),
                    ]}
                  />
                </div>
              )}
              {can(me, 'IB-02') && d.accounts.length > 0 && <p className="hint">{t('cust.accountsHint')}</p>}
            </div>
          )}

          {d.ibId && ibView && (
            <div className="card cust-wide" data-testid="cust-ib">
              <h2>{t('cust.ibTitle', { code: d.ibPromoCode ?? d.customerNo })}</h2>
              <p>
                <span className="subtle">{t('cust.dpLabel')}{t('audit.colon')}</span>
                {dp.v === null ? <span className="subtle">…</span> : isDefault ? <Tag color="blue" data-testid="dp-yes">{t('cust.dpYes')}</Tag> : (
                  <span data-testid="dp-no">{dp.v.customerNo ? t('cust.dpOther', { no: dp.v.customerNo, name: dp.v.name }) : t('cust.dpNone')}</span>
                )}
                {can(me, 'XT-03') && dp.v && (
                  <Button size="small" style={{ marginLeft: 8 }} onClick={() => setModal('dp')} data-testid="dp-set">
                    {isDefault ? t('cust.dpClear') : t('cust.dpSet')}
                  </Button>
                )}
              </p>
              <h3>{t('cust.ibAccounts')}</h3>
              {ibAcc.err && <Alert type="error" message={ibAcc.err} />}
              {ibAcc.rows && (ibAcc.rows.length === 0 ? <p className="subtle">{t('cust.ibNoAccounts')}</p> : (
                <ul className="cust-ib-accs" data-testid="ib-accounts">
                  {ibAcc.rows.map((r) => <li key={r.login}><span className="mono">{r.login}</span> <span className="subtle">{t('cust.since', { at: at(r.effectiveFrom) })}</span></li>)}
                </ul>
              ))}
            </div>
          )}

          {can(me, 'KH-17') && <TransferCard customerId={d.id} canFunds={can(me, 'ZJ-01')} />}
          {can(me, 'KH-08') && <LoginLogCard customerId={d.id} />}
          {can(me, 'KH-09') && <ActivityCard customerId={d.id} />}

          {can(me, 'KH-10') && <NoteCard customerId={d.id} />}
          </div>
        </div>
      )}
      {d && (
        <>
          <FollowUpModal open={modal === 'fu'} customer={d} onClose={() => setModal(null)} onSaved={() => finish(t('cust.fuDone'))} />
          <ChangeSalesModal open={modal === 'sales'} customer={d} sales={sales} onClose={() => setModal(null)} onDone={finish} onRefresh={() => { setModal(null); load(); }} />
          <ReasonModal open={modal === 'disable'} title={t('cust.b.disableTitle', { name: d.name || d.customerNo })} warn={t('cust.b.disableWarn')} okText={t('cust.b.disableOk')}
            onCancel={() => setModal(null)}
            onOk={async (reason) => {
              await api(`/api/admin/customers/${d.id}/disable`, { reason });
              finish(t('cust.b.disableDone'));
            }} />
          <UnbanModal open={modal === 'unban'} customerId={d.id} name={d.name || d.customerNo} onCancel={() => setModal(null)} onDone={() => finish(t('cust.b.unbanDone'))} />
          <ReasonModal open={modal === 'revoke'} title={t('cust.kyc.revokeTitle', { name: d.name || d.customerNo })} warn={t('cust.kyc.revokeWarn')} okText={t('cust.kyc.revokeOk')}
            onCancel={() => setModal(null)}
            onOk={async (reason) => {
              await api(`/api/admin/kyc/customers/${d.id}/revoke`, { reason });
              finish(t('cust.kyc.revokeDone'));
            }} />
          <ReasonModal open={modal === 'owner'} danger={false} title={t('cust.ownerMoveTitle', { login: ownerLogin ?? '' })} warn={t('cust.ownerMoveWarn')} okText={t('cust.ownerSubmit')}
            onCancel={() => setModal(null)} check={() => (ownerIb.trim() ? '' : t('cust.pickIb'))}
            onOk={async (reason) => {
              await api(`/api/admin/ib/accounts/${ownerLogin}/owner`, { ib: ownerIb.trim(), reason });
              reloadOwners();
              finish(t('cust.ownerDone', { login: ownerLogin ?? '' }));
            }}>
            <label className="field">
              <span className="field-label">{t('cust.ibNo')}</span>
              <Input aria-label={t('cust.ibNo')} maxLength={32} value={ownerIb} onChange={(e) => setOwnerIb(e.target.value)} placeholder={t('cust.ibNoPh')} data-testid="owner-ib" />
            </label>
          </ReasonModal>
          <ReasonModal open={modal === 'dp'} danger={false} title={isDefault ? t('cust.dpClear') : t('cust.dpSet')} warn={t('cust.dpWarn')} okText={t('staff.save')}
            onCancel={() => setModal(null)}
            onOk={async (reason) => {
              await api('/api/admin/ib/default-parent', { customerNo: isDefault ? '' : d.customerNo, reason });
              dp.reload();
              finish(t(isDefault ? 'cust.dpCleared' : 'cust.dpDone'));
            }} />
        </>
      )}
    </>
  );
}
