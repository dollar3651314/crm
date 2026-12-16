import { useCallback, useEffect, useRef, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { Alert, Button, Descriptions, Empty, Input, InputNumber, Modal, Result, Select, Skeleton, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import type { TFunction } from 'i18next';
import { ApiError, api, errorText } from '../api';
import { can, useMe, type Me } from '../auth/me';
import { DataList, type BatchAction, type BatchResult, type FilterDef, type ListState } from '../components/DataList';
import { NoPermission, ReasonModal } from './StaffPage';

/**
 * 后台第 2 批：客户列表（L1）+ 客户档案（原型 v6 的 customers / customer 页；说明书 12、30、35）。
 * 接口都在 crm-app CustomerProfileController（B2-5）、AdminIbController（B2-6）；数据范围由后端按角色的 data_scope 过滤（名下 / 全部；本团队先按名下）。
 * 按钮按权限点显示：KH-01 看、KH-02 看完整邮箱、KH-11 打标签、XS-02 写跟进、XS-04 改销售、IB-01 看账号归属、IB-02 改账号上级（走审批）、XT-03 改默认上级。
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
  parentIbId: number | null;
  parentIbName?: string | null;
  tags: string[];
  createdAt: string;
  refSource?: string | null;
  kycVerifiedAt?: string | null;
  lastLoginAt?: string | null;
  lastFollowUp?: string | null;
  lastFollowUpAt?: string | null;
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
  kycLocked: boolean;
  tags: { id: number; name: string }[];
  followUps: FollowUp[];
  accounts: Account[];
  /** 这位客户自己是 IB 时的 ib_node.id */
  ibId: number | null;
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

/** 上级 IB：没有写"没有上级（不返佣）"（原型 v6） */
export function ParentIb({ r }: { r: Pick<CustomerRow, 'parentIbId' | 'parentIbName'> }) {
  const { t } = useTranslation();
  if (!r.parentIbId) return <span className="subtle">{t('cust.noParent')}</span>;
  return <span>{r.parentIbName ?? ''} <span className="subtle mono">IB {r.parentIbId}</span></span>;
}

export function SalesCell({ r }: { r: Pick<CustomerRow, 'salesId' | 'salesName'> }) {
  const { t } = useTranslation();
  if (!r.salesId) return <Tag color="gold">{t('cust.unassigned')}</Tag>;
  return <span>{r.salesName ?? `#${r.salesId}`}</span>;
}

/** 销售下拉的选项（分配、交接、按销售筛）：拿不到就是空的，页面照常显示 */
export function useSalesOptions(enabled = true): SalesOption[] {
  const [opts, setOpts] = useState<SalesOption[]>([]);
  useEffect(() => {
    if (!enabled) return;
    let live = true;
    api<{ items: SalesOption[] }>('/api/admin/customers/sales-options')
      .then((r) => live && setOpts(r.items))
      .catch(() => live && setOpts([]));
    return () => {
      live = false;
    };
  }, [enabled]);
  return opts;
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

/** 批量改销售（XS-04）：一次 POST /assign，后端整批一个事务；注意后端现在每位客户各取一次当前时间，还不是 AC-12-56 要的"同一生效时刻"（PR #43 审查 🔴2，待补）；回改了几位 */
export async function assignSales(ids: number[], salesId: number, reason?: string): Promise<BatchResult> {
  const r = await api<{ changed: number }>('/api/admin/customers/assign', { customerIds: ids, salesId, reason: reason ?? '' });
  return { ok: r.changed, failed: [] };
}

/** 批量分配的确认框：选"分给谁"（只列在职的） */
export function useAssignBatch(me: Me | null, sales: SalesOption[], t: TFunction): BatchAction<CustomerRow> | null {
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
    check: () => (to ? undefined : t('cust.pickSales')),
    run: (rows) => assignSales(rows.map((r) => r.id), to as number),
  };
}

interface Filters extends ListState {
  q: string;
  status?: string;
  tagId?: string;
  salesId?: string;
}
const DEFAULTS: Filters = { q: '', sort: 'desc', size: 10 };
const CLEARED: Partial<Filters> = { q: '', status: undefined, tagId: undefined, salesId: undefined };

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
 * 客户列表（L1，原型 v6 customers）：统计卡（客户总数、已认证）、搜索（客户号精确 / 姓名前缀，后端规则）、认证状态、标签、销售筛选，
 * 整行点进档案；勾选后批量分配销售（XS-04）、批量打标签（KH-11）。名下 / 本团队的人标题写"名下客户"，列表上方写数据范围。
 * 原型里的"今日新增""已入金"、国家 / 来源 / 上级 IB 筛选、注册时间范围后端没有，这次不做（PR 里列了）。
 */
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
  const sales = useSalesOptions(all || can(me, 'XS-04'));
  const [total, setTotal] = useState<number | null>(null);
  const assign = useAssignBatch(me, sales, t);
  const tagBatch = useTagBatch(me, tags, t);
  const batch = [assign, tagBatch].filter((x): x is BatchAction<CustomerRow> => !!x);

  /** 这一次请求的网址（参数按名字 set，机器检查 M7） */
  const url = (f: Filters, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    for (const k of ['status', 'tagId', 'salesId'] as const) {
      const v = f[k];
      if (v) ps.set(k, v);
    }
    if (f.q.trim()) ps.set('q', f.q.trim());
    if (after) ps.set('after', after);
    return `/api/admin/customers?${ps}`;
  };
  const filters: FilterDef<Filters>[] = [
    { kind: 'search', key: 'q', label: t('cust.search') },
    { kind: 'select', key: 'status', label: t('cust.col.status'), testId: 'f-status', options: ['REGISTERED', 'ACTIVE', 'DISABLED'].map((v) => ({ value: v, label: t(`cust.st.${v}`) })) },
    { kind: 'select', key: 'tagId', label: t('cust.tag'), testId: 'f-tag', options: tags.map((x) => ({ value: String(x.id), label: x.name })) },
    ...(all
      ? [{ kind: 'select', key: 'salesId', label: t('cust.col.sales'), testId: 'f-sales', showSearch: true, options: sales.map((s) => ({ value: String(s.id), label: s.name })) } as FilterDef<Filters>]
      : []),
  ];
  const open = (r: CustomerRow) => navigate(`/customers/${r.id}`);
  return (
    <>
      <div className="ph">
        <h1>{all ? t('cust.title') : t('cust.titleOwn')}</h1>
      </div>
      <p className="hint">{t('cust.sub')}</p>
      <DataList<CustomerRow, Stats, Filters>
        id="customers"
        url={url}
        defaults={DEFAULTS}
        cleared={CLEARED}
        filters={filters}
        scoped={!all}
        rowKey={(r) => r.id}
        onData={(d) => setTotal(d.total)}
        kpis={(s) => [
          { k: t('cust.kpiTotal'), v: total ?? 0, id: 'total' },
          { k: t('cust.kpiVerified'), v: s.verified ?? 0, id: 'verified' },
        ]}
        empty={{ title: t('cust.empty'), desc: t('cust.emptyD') }}
        batch={batch.length ? batch : undefined}
        rowProps={(r) => ({ className: 'click', onClick: () => open(r), tabIndex: 0, onKeyDown: (e) => e.key === 'Enter' && open(r) })}
        card={{
          testId: 'cust-card',
          render: (r) => (
            <>
              <div>
                <Link className="dl-card-title" to={`/customers/${r.id}`} onClick={(e) => e.stopPropagation()}>{r.name || r.customerNo}</Link>{' '}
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
                <Link to={`/customers/${r.id}`} onClick={(e) => e.stopPropagation()}><b>{r.name || r.customerNo}</b></Link>
                <div className="subtle mono">{r.customerNo}</div>
              </div>
            ),
          },
          { title: t('cust.col.created'), dataIndex: 'createdAt', className: 'dl-nowrap', render: (v: string) => at(v) },
          // 短表头和短值不折行（1366 宽"国家""标签""自然流量"被挤成两行，e2e 排版检查抓到的）
          { title: t('cust.col.country'), dataIndex: 'countryCode', className: 'dl-nowrap' },
          { title: t('cust.col.status'), dataIndex: 'status', className: 'dl-nowrap', render: (v: string) => <CustomerStatus v={v} /> },
          { title: t('cust.col.kyc'), key: 'kyc', className: 'dl-nowrap', render: (_: unknown, r) => <Kyc v={r.kycVerifiedAt} /> },
          { title: t('cust.col.parent'), key: 'parent', render: (_: unknown, r) => <ParentIb r={r} /> },
          { title: t('cust.col.sales'), key: 'sales', render: (_: unknown, r) => <SalesCell r={r} /> },
          { title: t('cust.tag'), dataIndex: 'tags', className: 'dl-nowrap', render: (v: string[]) => (v.length ? v.map((x) => <Tag key={x}>{x}</Tag>) : '—') },
          { title: t('cust.col.lastLogin'), dataIndex: 'lastLoginAt', className: 'dl-nowrap', render: (v: string | null) => at(v) },
          { title: t('cust.col.source'), dataIndex: 'refSource', className: 'dl-nowrap', render: (v: string | null) => sourceText(t, v) },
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
      okButtonProps={{ loading: busy }} cancelText={t('staff.cancel')} destroyOnHidden>
      <label className="field">
        <span className="field-label">{t('cust.fuContent')}</span>
        <Input.TextArea rows={3} aria-label={t('cust.fuContent')} maxLength={2000} showCount value={text} onChange={(e) => setText(e.target.value)} placeholder={t('cust.fuPh')} />
      </label>
      <p className="hint">{t('cust.fuHint')}</p>
      {err && <Alert type="error" role="alert" data-testid="modal-error" message={err} />}
    </Modal>
  );
}

/** 改销售（XS-04，单个客户）：选接手的销售（在职的）+ 原因 + 二次确认 */
function ChangeSalesModal({ open, customer, sales, onClose, onDone }: { open: boolean; customer: CustomerDetail; sales: SalesOption[]; onClose: () => void; onDone: (msg: string) => void }) {
  const { t } = useTranslation();
  const [to, setTo] = useState<number | undefined>();
  useEffect(() => {
    if (open) setTo(undefined);
  }, [open]);
  const opts = sales.filter((s) => s.status === 'ACTIVE' && s.id !== customer.salesId);
  return (
    <ReasonModal open={open} danger={false} title={t('cust.changeSalesTitle', { name: customer.name || customer.customerNo })} warn={t('cust.changeSalesWarn')} okText={t('cust.changeSales')}
      onCancel={onClose} check={() => (to ? '' : t('cust.pickSales'))}
      onOk={async (reason) => {
        await assignSales([customer.id], to as number, reason);
        onDone(t('cust.changeSalesDone', { name: opts.find((s) => s.id === to)?.name ?? '' }));
      }}>
      <label className="field">
        <span className="field-label">{t('cust.assignTo')}</span>
        <Select<number> aria-label={t('cust.assignTo')} style={{ width: '100%' }} value={to} onChange={setTo} options={opts.map((s) => ({ value: s.id, label: s.name }))} />
      </label>
    </ReasonModal>
  );
}

/** 交易账号的当前上级 IB（IB-01；没有归属段写"没有上级"） */
function useOwners(logins: number[], enabled: boolean) {
  const [owners, setOwners] = useState<Record<number, { ibId?: number; ibName?: string } | null>>({});
  const [tick, setTick] = useState(0);
  const key = logins.join(',');
  useEffect(() => {
    if (!enabled || !key) return;
    let live = true;
    for (const login of key.split(',').map(Number)) {
      api<{ owner: { ibId?: number; ibName?: string } }>(`/api/admin/ib/accounts/${login}/owner`)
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

/**
 * 客户档案（原型 v6 customer 页）：概况（默认上级、销售、认证……）+ 标签 + 交易账号（每个账号的上级 IB、改这个账号的上级）+ 这位客户是 IB 时的名下账号和默认上级 + 跟进记录。
 * 原型里的个人资料、KYC 资料、银行和钱包地址、登录记录、操作记录、备注几个标签页，以及改客户整体的默认上级、禁用登录、撤销认证、重发 MT5 信息，
 * 后端这一批没有对应接口，这次不做（PR 里列了）。不在数据范围内的客户后端回 404，这里写"无权查看或客户不存在"（不区分，免得探出客户存在）。
 */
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
  const [modal, setModal] = useState<'fu' | 'sales' | 'owner' | 'dp' | null>(null);
  const [ownerLogin, setOwnerLogin] = useState<number | null>(null);
  const [ownerIb, setOwnerIb] = useState<number | null>(null);
  const [tagPick, setTagPick] = useState<number | undefined>();
  const [tagErr, setTagErr] = useState('');
  const canTag = can(me, 'KH-11');
  const tags = useTags(canTag);
  const sales = useSalesOptions(can(me, 'XS-04'));
  const ibView = can(me, 'IB-01');
  const load = useCallback(() => {
    setError(null);
    api<CustomerDetail>(`/api/admin/customers/${id}`)
      .then(setD)
      .catch((e: unknown) => setError({ code: e instanceof ApiError ? e.code : '', text: errorText(t, e) }));
  }, [id, t]);
  useEffect(load, [load]);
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
      <div className="ph ph-row">
        <h1>
          <Link to="/customers">{t('cust.title')}</Link> / {d ? `${d.name || d.customerNo} · ${t('cust.profile')}` : ''}
        </h1>
        {d && can(me, 'XS-02') && (
          <Button type="primary" onClick={() => setModal('fu')} data-testid="fu-add">
            {t('cust.fuAdd')}
          </Button>
        )}
      </div>
      <div ref={doneRef} />
      {error && <Alert type="error" message={error.text} style={{ marginBottom: 12 }} action={<Button size="small" onClick={load}>{t('list.retry')}</Button>} />}
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      {!d && !error && <Skeleton active />}
      {d && (
        <div className="cust-grid">
          <div className="card" data-testid="cust-overview">
            <h2>{t('cust.overview')}</h2>
            <Descriptions bordered size="small" column={1}>
              <Descriptions.Item label={t('cust.no')}><span className="mono">{d.customerNo}</span></Descriptions.Item>
              <Descriptions.Item label={t('cust.name')}>{d.name || '—'}</Descriptions.Item>
              <Descriptions.Item label={t('cust.email')}><span data-testid="cust-email">{d.email}</span></Descriptions.Item>
              <Descriptions.Item label={t('cust.col.country')}>{d.countryCode}</Descriptions.Item>
              <Descriptions.Item label={t('cust.col.created')}>{at(d.createdAt)}</Descriptions.Item>
              <Descriptions.Item label={t('cust.col.source')}>{sourceText(t, d.refSource)}{d.promoCode ? <span className="subtle mono"> · {d.promoCode}</span> : null}</Descriptions.Item>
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
            {can(me, 'XS-04') && (
              <div className="row-actions">
                <Button onClick={() => setModal('sales')} data-testid="change-sales">{t('cust.changeSales')}</Button>
              </div>
            )}
          </div>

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
                            return o ? <span data-testid={`owner-${a.login}`}>{o.ibName} <span className="subtle mono">IB {o.ibId}</span></span> : <span className="subtle" data-testid={`owner-${a.login}`}>{t('cust.noParent')}</span>;
                          },
                        }]
                      : []),
                    ...(can(me, 'IB-02')
                      ? [{
                          title: '',
                          key: 'act',
                          render: (_: unknown, a: Account) => (
                            <Button size="small" onClick={() => { setOwnerLogin(a.login); setOwnerIb(null); setModal('owner'); }} data-testid={`owner-move-${a.login}`}>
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

          {d.ibId && ibView && (
            <div className="card cust-wide" data-testid="cust-ib">
              <h2>{t('cust.ibTitle', { id: d.ibId })}</h2>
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

          <div className="card cust-wide" data-testid="cust-follow">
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
        </div>
      )}
      {d && (
        <>
          <FollowUpModal open={modal === 'fu'} customer={d} onClose={() => setModal(null)} onSaved={() => finish(t('cust.fuDone'))} />
          <ChangeSalesModal open={modal === 'sales'} customer={d} sales={sales} onClose={() => setModal(null)} onDone={finish} />
          <ReasonModal open={modal === 'owner'} danger={false} title={t('cust.ownerMoveTitle', { login: ownerLogin ?? '' })} warn={t('cust.ownerMoveWarn')} okText={t('cust.ownerSubmit')}
            onCancel={() => setModal(null)} check={() => (ownerIb ? '' : t('cust.pickIb'))}
            onOk={async (reason) => {
              await api(`/api/admin/ib/accounts/${ownerLogin}/owner`, { ibId: ownerIb, reason });
              reloadOwners();
              finish(t('cust.ownerDone', { login: ownerLogin ?? '' }));
            }}>
            <label className="field">
              <span className="field-label">{t('cust.ibNo')}</span>
              <InputNumber<number> aria-label={t('cust.ibNo')} min={1} precision={0} style={{ width: '100%' }} value={ownerIb} onChange={(v) => setOwnerIb(v ?? null)} />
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
