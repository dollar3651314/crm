import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Checkbox, Descriptions, Input, Modal, Select, Space, Table, Tabs, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useParams, useSearchParams } from 'react-router-dom';
import { api, errorText } from '../api';
import { RangeHint, RangeTooLong, SpanFilter, rangeTooLong, spanParams, useSpanState } from '../components/ListFilters';
import { can, useMe } from '../auth/me';
import { NoPermission } from './StaffPage';
import { QuotaTable, rowCheck, type IbView, type RowView } from './IbApplyPage';
import { PageHead, subNavTabBar } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/**
 * IB 列表、IB 详情下钻、换上级（第 5 批 B5-7；说明书 10 ⑩-1～⑩-2b，R-10-01～R-10-10a）：
 * <ul>
 *   <li>IB 列表（菜单 ibtree，IB-01）：搜姓名 / 客户号 / 推广码，筛层级、方案、状态；点一行进详情；另一个标签是换上级单；</li>
 *   <li>IB 详情（/ibtree/:no）：面包屑（顶级 → 本人，每段能点回去）、当前方案、压着的在审单、下级 IB / 直属客户两个标签（分页、点下级继续下钻）；</li>
 *   <li>"换上级"（IB-02）：选新上级 + "连同下线"（默认勾）→ 弹窗写影响几个 IB、层级从几变几、跨不跨树 → 每条受影响的链一张表重填（上限按新顶级的方案）
 *       → 写原因提交，O2（IB-03）在审批中心批准那一刻生效（{@link IbMoveReviewBlock}）。</li>
 * </ul>
 * 页面上 IB 一律用客户号（不给 ib_node 的 id）。后端提交、批准时都再校验，这里的标红只是提示。
 */

interface IbRow {
  ibNo: string;
  name: string;
  level: number;
  status: string;
  promoCode: string | null;
  parentNo: string | null;
  parentName: string | null;
  plan: string | null;
  customers: number;
  subIbs: number;
  sales: string | null;
}

interface Page<T> {
  items: T[];
  total: number;
  next: string | null;
  stats?: { plans?: { id: number; name: string }[]; from?: string | null; to?: string };
}

interface Detail extends IbRow {
  breadcrumb: { ibNo: string; name: string }[];
  pending: { orderType: string; orderNo: string }[];
}

interface CustomerRow {
  customerNo: string;
  name: string;
  accounts: number;
  split: boolean;
}

interface Affected extends IbView {
  from: number;
  to: number;
  parentChanged: boolean;
}

interface ChainView {
  bottom: IbView;
  members: IbView[];
  rows: RowView[];
}

export interface MovePreview {
  ib: IbView;
  oldParent: IbView | null;
  newParent: IbView;
  withSubtree: boolean;
  plan: { id: number; name: string };
  crossTree: boolean;
  affected: Affected[];
  chains: ChainView[];
  pending: { orderType: string; orderNo: string }[];
}

export interface MoveDetail extends Omit<MovePreview, 'crossTree' | 'pending'> {
  no: string;
  status: string;
  reason: string;
  rejectReason: string | null;
  initiator: string | null;
  createdAt: string;
  effectiveServer: string | null;
  approvalId: number | null;
  approvalStatus: string | null;
}

interface OrderRow {
  no: string;
  status: string;
  ibNo: string;
  ibName: string | null;
  oldParentNo: string | null;
  newParentNo: string;
  withSubtree: boolean;
  initiator: string | null;
  approvalId: number | null;
  effectiveServer: string | null;
  createdAt: string;
}

function ibText(v: IbView | null | undefined, none: string): string {
  return v ? `${v.name || v.ibNo}（${v.ibNo}）` : none;
}

/** 一条链的输入：格子 key → 每层一个字符串 */
type Values = Record<string, string[]>;

function toValues(rows: RowView[]): Values {
  const v: Values = {};
  for (const r of rows) v[r.key] = r.values.map((x) => x ?? '');
  return v;
}

/** 有格子超上限或只填一部分 → 不能提交 */
export function chainsBlocked(chains: ChainView[], values: Record<string, Values>): boolean {
  return chains.some((c) => c.rows.some((r) => ['OVER', 'PARTIAL'].includes(rowCheck(values[c.bottom.ibNo]?.[r.key] ?? [], r.cap))));
}

function AffectedTable({ affected }: { affected: Affected[] }) {
  const { t } = useTranslation();
  return (
    <Table<Affected>
      scroll={{ x: 'max-content' }}
      rowKey="ibNo"
      size="small"
      pagination={false}
      dataSource={affected}
      columns={[
        { title: t('ibtree.ib'), key: 'ib', render: (_: unknown, r) => ibText(r, '') },
        { title: t('ibtree.levelChange'), key: 'lv', render: (_: unknown, r) => t('ibtree.fromTo', { from: r.from, to: r.to }) },
        { title: t('ibtree.parentChanged'), key: 'pc', render: (_: unknown, r) => (r.parentChanged ? t('ibtree.yes') : '—') },
      ]}
    />
  );
}

/** 每条受影响的链一张表：列 = 新的人员（顶级 → 链底），最后一列是链底本人 */
function ChainTables({ chains, values, onChange }: { chains: ChainView[]; values: Record<string, Values>; onChange?: (bottom: string, v: Values) => void }) {
  const { t } = useTranslation();
  return (
    <>
      {chains.map((c) => (
        <div key={c.bottom.ibNo} style={{ marginTop: 12 }} data-testid={`chain-${c.bottom.ibNo}`}>
          <div className="subtle">{t('ibtree.chainOf', { chain: c.members.map((m) => m.name || m.ibNo).join(' → ') })}</div>
          <QuotaTable members={c.members.slice(0, -1)} rows={c.rows} values={values[c.bottom.ibNo] ?? toValues(c.rows)}
            newName={c.bottom.name || c.bottom.ibNo} onChange={onChange ? (v) => onChange(c.bottom.ibNo, v) : undefined} />
        </div>
      ))}
    </>
  );
}

// ------------------------------------------------------------------ 换上级弹窗

export function MoveDialog({ ibNo, open, onClose, onDone }: { ibNo: string; open: boolean; onClose: () => void; onDone: (no: string) => void }) {
  const { t } = useTranslation();
  const [parent, setParent] = useState('');
  const [withSubtree, setWithSubtree] = useState(true);
  const [p, setP] = useState<MovePreview | null>(null);
  const [values, setValues] = useState<Record<string, Values>>({});
  const [reason, setReason] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [requestId] = useState(() => (globalThis.crypto?.randomUUID ? globalThis.crypto.randomUUID() : `${Date.now()}-${Math.random()}`));

  const preview = async () => {
    setError('');
    setBusy(true);
    try {
      const qs = new URLSearchParams();
      qs.set('ib', ibNo);
      qs.set('parent', parent.trim());
      qs.set('withSubtree', String(withSubtree));
      const r = await api<MovePreview>(`/api/admin/ib/move/preview?${qs.toString()}`);
      setP(r);
      const v: Record<string, Values> = {};
      for (const c of r.chains) v[c.bottom.ibNo] = toValues(c.rows);
      setValues(v);
    } catch (e) {
      setP(null);
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };

  const submit = async () => {
    if (!p) return;
    setError('');
    setBusy(true);
    try {
      const body = {
        ib: ibNo,
        parent: p.newParent.ibNo,
        withSubtree,
        reason: reason.trim(),
        requestId,
        chains: p.chains.map((c) => ({
          bottom: c.bottom.ibNo,
          rows: c.rows.map((r) => ({ group: r.group, symbolGroup: r.symbolGroup, symbol: r.symbol, values: (values[c.bottom.ibNo]?.[r.key] ?? []).map((x) => x.trim()) })),
        })),
      };
      const r = await api<{ no: string }>('/api/admin/ib/move', body);
      onDone(r.no);
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };

  const blocked = !p || chainsBlocked(p.chains, values) || reason.trim() === '' || p.pending.length > 0;
  return (
    <Modal open={open} title={t('ibtree.moveTitle', { ib: ibNo })} onCancel={onClose} width={900} destroyOnHidden
      footer={p ? [
        <Button key="back" onClick={() => setP(null)}>{t('ibtree.back')}</Button>,
        <Button key="ok" type="primary" disabled={blocked || busy} loading={busy} onClick={() => void submit()}>{t('ibtree.submit')}</Button>,
      ] : [
        <Button key="cancel" onClick={onClose}>{t('ibtree.cancel')}</Button>,
        <Button key="next" type="primary" disabled={parent.trim() === '' || busy} loading={busy} onClick={() => void preview()}>{t('ibtree.next')}</Button>,
      ]}>
      {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 8 }} />}
      {!p ? (
        <Space direction="vertical" style={{ width: '100%' }}>
          <Input aria-label={t('ibtree.newParent')} placeholder={t('ibtree.newParentPh')} value={parent} onChange={(e) => setParent(e.target.value)} />
          <Checkbox checked={withSubtree} onChange={(e) => setWithSubtree(e.target.checked)}>{t('ibtree.withSubtree')}</Checkbox>
          {!withSubtree && <div className="subtle">{t('ibtree.withoutHint')}</div>}
        </Space>
      ) : (
        <>
          <Alert type="info" showIcon data-testid="move-impact"
            message={t('ibtree.impact', { n: p.affected.length, from: ibText(p.oldParent, t('ibtree.none')), to: ibText(p.newParent, '') })}
            description={p.crossTree ? t('ibtree.crossTree', { plan: p.plan.name }) : t('ibtree.samePlan', { plan: p.plan.name })} />
          {p.pending.length > 0 && (
            <Alert type="error" showIcon style={{ marginTop: 8 }} message={t('ibtree.pendingBlock', { no: p.pending.map((x) => x.orderNo).join('、') })} />
          )}
          <AffectedTable affected={p.affected} />
          <ChainTables chains={p.chains} values={values} onChange={(b, v) => setValues({ ...values, [b]: v })} />
          {chainsBlocked(p.chains, values) && <Alert type="warning" showIcon style={{ marginTop: 8 }} message={t('ibtree.rowsBad')} />}
          <Input.TextArea style={{ marginTop: 12 }} aria-label={t('ibtree.reason')} placeholder={t('ibtree.reason')} maxLength={500} value={reason}
            onChange={(e) => setReason(e.target.value)} />
        </>
      )}
    </Modal>
  );
}

// ------------------------------------------------------------------ 审批单里的换上级

/** 审批中心详情：换上级单的影响和各链额度（只读；批准时后端按锁住的结构再判一次） */
export function IbMoveReviewBlock({ no }: { no: string }) {
  const { t } = useTranslation();
  const [d, setD] = useState<MoveDetail | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    // crm-latest-request#2：依赖变了（换了单 / 客户 / 参数）时，上一次的回应后回来不写（清理时作废）
    let live = true;
    api<MoveDetail>(`/api/admin/ib/move-orders/${encodeURIComponent(no)}`)
      .then((v) => { if (live) setD(v); })
      .catch((e: unknown) => { if (live) setError(errorText(t, e)); });
    return () => { live = false; };
  }, [no, t]);
  if (error) return <Alert type="error" showIcon message={error} />;
  if (!d) return null;
  const values: Record<string, Values> = {};
  for (const c of d.chains) values[c.bottom.ibNo] = toValues(c.rows);
  return (
    <div data-testid="ib-move-review">
      <Descriptions size="small" column={2} bordered>
        <Descriptions.Item label={t('ibtree.ib')}>{ibText(d.ib, '')}</Descriptions.Item>
        <Descriptions.Item label={t('ibtree.withSubtree')}>{d.withSubtree ? t('ibtree.yes') : t('ibtree.no')}</Descriptions.Item>
        <Descriptions.Item label={t('ibtree.oldParent')}>{ibText(d.oldParent, t('ibtree.none'))}</Descriptions.Item>
        <Descriptions.Item label={t('ibtree.newParent')}>{ibText(d.newParent, '')}</Descriptions.Item>
        <Descriptions.Item label={t('ibtree.plan')}>{d.plan.name}</Descriptions.Item>
        <Descriptions.Item label={t('ibtree.reason')}>{d.reason}</Descriptions.Item>
        {d.effectiveServer && <Descriptions.Item label={t('ibtree.effective')}>{d.effectiveServer}</Descriptions.Item>}
        {d.rejectReason && <Descriptions.Item label={t('ibtree.rejectReason')}>{d.rejectReason}</Descriptions.Item>}
      </Descriptions>
      <AffectedTable affected={d.affected} />
      <ChainTables chains={d.chains} values={values} />
    </div>
  );
}

// ------------------------------------------------------------------ 列表

function IbTable({ rows, loading, empty }: { rows: IbRow[]; loading: boolean; empty: string }) {
  const { t } = useTranslation();
  return (
    <Table<IbRow>
      scroll={{ x: 'max-content' }}
      rowKey="ibNo"
      size="small"
      loading={loading}
      dataSource={rows}
      pagination={false}
      locale={{ emptyText: empty }}
      columns={[
        { title: t('ibtree.ib'), key: 'ib', render: (_: unknown, r) => <Link to={`/ibtree/${encodeURIComponent(r.ibNo)}`}>{`${r.name || ''} ${r.ibNo}`}</Link> },
        { title: t('ibtree.level'), key: 'lv', render: (_: unknown, r) => r.level },
        { title: t('ibtree.parent'), key: 'p', render: (_: unknown, r) => (r.parentNo ? `${r.parentName || ''} ${r.parentNo}` : t('ibtree.none')) },
        { title: t('ibtree.plan'), key: 'plan', render: (_: unknown, r) => r.plan ?? '—' },
        { title: t('ibtree.customers'), key: 'c', render: (_: unknown, r) => r.customers },
        { title: t('ibtree.subIbs'), key: 's', render: (_: unknown, r) => r.subIbs },
        { title: t('ibtree.sales'), key: 'sales', render: (_: unknown, r) => r.sales ?? '—' },
        { title: t('ibtree.status'), key: 'st', render: (_: unknown, r) => <Tag color={r.status === 'ACTIVE' ? 'green' : 'red'} data-testid="ib-status">{t(`ibtree.st.${r.status}`, { defaultValue: r.status })}</Tag> },
      ]}
    />
  );
}

function IbList() {
  const { t } = useTranslation();
  const [rows, setRows] = useState<IbRow[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [total, setTotal] = useState(0);
  const [plans, setPlans] = useState<{ id: number; name: string }[]>([]);
  const [q, setQ] = useState('');
  const [typed, setTyped] = useState('');
  const [level, setLevel] = useState<number | undefined>();
  const [planId, setPlanId] = useState<number | undefined>();
  const [status, setStatus] = useState<string | undefined>();
  // 第 6 批 B6-9g（AC-35-06 L19）：按成为 IB 的时间；IB 列表是目录，默认"全部"（LB-2 例外，同 L11 员工，主会话 12-22 定、报 Amos 作默认），选了时间段才带参数
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const [span, setSpan] = useSpanState('ib.list');
  const [range, setRange] = useState<{ from: string | null; to: string } | null>(null);
  const tooLong = rangeTooLong(span);
  const spanOn = !!span.span && span.span !== 'all';
  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    // 自定义超过 12 个月：前端拦，不发请求，不留上一次的行
    const live = after ? latest.join() : latest.begin();
    if (tooLong) {
      setRows([]); setRange(null); setTotal(0); setNext(null);
      setLoading(false); // 在途的旧请求作废了，它的 finally 不再清 loading，这里清
      return;
    }
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      const sp = spanParams(span);
      for (const k of ['span', 'from', 'to'] as const) {
        const v = sp[k];
        if (v && v !== 'all') qs.set(k, v);
      }
      if (q) qs.set('q', q);
      if (level) qs.set('level', String(level));
      if (planId) qs.set('planId', String(planId));
      if (status) qs.set('status', status);
      if (after) qs.set('after', after);
      const p = await api<Page<IbRow>>(`/api/admin/ib/list?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setNext(p.next);
      setTotal(p.total);
      setPlans(p.stats?.plans ?? []);
      setRange(p.stats?.to ? { from: p.stats.from ?? null, to: p.stats.to } : null);
    } catch (e) {
      // 第一页出错不留上一次的行（不然看着像这个时间段的结果）；"加载更多"出错保留已经显示的
      if (!live()) return;
      if (!after) { setRows([]); setRange(null); setTotal(0); setNext(null); }
      setError(errorText(t, e));
    } finally {
      if (live()) setLoading(false);
    }
  }, [t, q, level, planId, status, span, tooLong, latest]);
  useEffect(() => {
    void load();
  }, [load]);
  const filtered = q !== '' || level !== undefined || planId !== undefined || status !== undefined || spanOn;
  const clear = () => {
    setSpan({});
    setQ('');
    setTyped('');
    setLevel(undefined);
    setPlanId(undefined);
    setStatus(undefined);
  };
  return (
    <>
      <Space wrap style={{ marginBottom: 12 }}>
        <SpanFilter value={span} fallback="all" allLabel={t('staff.spanAll')} onChange={setSpan} />
        <Input.Search aria-label={t('ibtree.search')} placeholder={t('ibtree.search')} style={{ width: 260 }} value={typed} onChange={(e) => setTyped(e.target.value)}
          onSearch={(v) => setQ(v.trim())} allowClear />
        <Select allowClear aria-label={t('ibtree.level')} placeholder={t('ibtree.level')} style={{ width: 120 }} value={level} onChange={setLevel}
          options={[1, 2, 3, 4, 5].map((v) => ({ value: v, label: t('ibtree.levelN', { n: v }) }))} />
        <Select allowClear aria-label={t('ibtree.plan')} placeholder={t('ibtree.plan')} style={{ width: 180 }} value={planId} onChange={setPlanId}
          options={plans.map((p) => ({ value: p.id, label: p.name }))} />
        <Select allowClear aria-label={t('ibtree.status')} placeholder={t('ibtree.status')} style={{ width: 140 }} value={status} onChange={setStatus}
          options={['ACTIVE', 'SUSPENDED'].map((v) => ({ value: v, label: t(`ibtree.st.${v}`) }))} />
      </Space>
      {range && <RangeHint {...range} />}
      {tooLong && <RangeTooLong />}
      {error && <Alert type="error" showIcon message={error} />}
      <IbTable rows={rows} loading={loading} empty={filtered ? t('ibtree.emptyFiltered') : t('ibtree.empty')} />
      <div className="dl-foot">
        <span>{t('ibtree.total', { n: total })}</span>
        {filtered && rows.length === 0 && <Button onClick={clear}>{t('ibtree.clear')}</Button>}
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('ibtree.more')}</Button>}
      </div>
    </>
  );
}

function OrderList() {
  const { t } = useTranslation();
  const [rows, setRows] = useState<OrderRow[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [status, setStatus] = useState<string | undefined>();
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    const live = after ? latest.join() : latest.begin();
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      if (status) qs.set('status', status);
      if (after) qs.set('after', after);
      const p = await api<Page<OrderRow>>(`/api/admin/ib/move-orders?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setNext(p.next);
    } catch (e) {
      if (!live()) return;
      setError(errorText(t, e));
    } finally {
      if (live()) setLoading(false);
    }
  }, [t, status, latest]);
  useEffect(() => {
    void load();
  }, [load]);
  return (
    <>
      <Space wrap style={{ marginBottom: 12 }}>
        <Select allowClear aria-label={t('ibtree.orderStatus')} placeholder={t('ibtree.orderStatus')} style={{ width: 160 }} value={status} onChange={setStatus}
          options={['PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN'].map((v) => ({ value: v, label: t(`ibtree.ost.${v}`) }))} />
      </Space>
      {error && <Alert type="error" showIcon message={error} />}
      <Table<OrderRow>
        scroll={{ x: 'max-content' }}
        rowKey="no"
        size="small"
        loading={loading}
        dataSource={rows}
        pagination={false}
        locale={{ emptyText: t('ibtree.noOrders') }}
        columns={[
          { title: t('ibtree.orderNo'), key: 'no', render: (_: unknown, r) => (r.approvalId ? <Link to={`/approvals/${r.approvalId}`}>{r.no}</Link> : r.no) },
          { title: t('ibtree.ib'), key: 'ib', render: (_: unknown, r) => `${r.ibName || ''} ${r.ibNo}` },
          { title: t('ibtree.oldParent'), key: 'o', render: (_: unknown, r) => r.oldParentNo ?? t('ibtree.none') },
          { title: t('ibtree.newParent'), key: 'n', render: (_: unknown, r) => r.newParentNo },
          { title: t('ibtree.withSubtree'), key: 'w', render: (_: unknown, r) => (r.withSubtree ? t('ibtree.yes') : t('ibtree.no')) },
          { title: t('ibtree.orderStatus'), key: 'st', render: (_: unknown, r) => <Tag>{t(`ibtree.ost.${r.status}`, { defaultValue: r.status })}</Tag> },
          { title: t('ibtree.initiator'), key: 'i', render: (_: unknown, r) => r.initiator ?? '—' },
          { title: t('ibtree.effective'), key: 'e', render: (_: unknown, r) => r.effectiveServer ?? '—' },
        ]}
      />
      {next && <div className="dl-foot"><Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('ibtree.more')}</Button></div>}
    </>
  );
}

// ------------------------------------------------------------------ 详情

function SubIbs({ no }: { no: string }) {
  const { t } = useTranslation();
  const [rows, setRows] = useState<IbRow[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    const live = after ? latest.join() : latest.begin();
    setLoading(true);
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      if (after) qs.set('after', after);
      const p = await api<Page<IbRow>>(`/api/admin/ib/${encodeURIComponent(no)}/sub-ibs?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setNext(p.next);
    } catch (e) {
      if (!live()) return;
      setError(errorText(t, e));
    } finally {
      if (live()) setLoading(false);
    }
  }, [no, t, latest]);
  useEffect(() => {
    void load();
  }, [load]);
  return (
    <>
      {error && <Alert type="error" showIcon message={error} />}
      <IbTable rows={rows} loading={loading} empty={t('ibtree.noSubIbs')} />
      {next && <div className="dl-foot"><Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('ibtree.more')}</Button></div>}
    </>
  );
}

function Customers({ no }: { no: string }) {
  const { t } = useTranslation();
  const [rows, setRows] = useState<CustomerRow[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    const live = after ? latest.join() : latest.begin();
    setLoading(true);
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      if (after) qs.set('after', after);
      const p = await api<Page<CustomerRow>>(`/api/admin/ib/${encodeURIComponent(no)}/customers?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setNext(p.next);
    } catch (e) {
      if (!live()) return;
      setError(errorText(t, e));
    } finally {
      if (live()) setLoading(false);
    }
  }, [no, t, latest]);
  useEffect(() => {
    void load();
  }, [load]);
  return (
    <>
      {error && <Alert type="error" showIcon message={error} />}
      <Table<CustomerRow>
        scroll={{ x: 'max-content' }}
        rowKey="customerNo"
        size="small"
        loading={loading}
        dataSource={rows}
        pagination={false}
        locale={{ emptyText: t('ibtree.noCustomers') }}
        columns={[
          { title: t('ibtree.customer'), key: 'c', render: (_: unknown, r) => `${r.name || ''} ${r.customerNo}` },
          { title: t('ibtree.accounts'), key: 'a', render: (_: unknown, r) => r.accounts },
          { title: '', key: 's', render: (_: unknown, r) => (r.split ? <Tag color="orange">{t('ibtree.split')}</Tag> : null) },
        ]}
      />
      {next && <div className="dl-foot"><Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('ibtree.more')}</Button></div>}
    </>
  );
}

function IbDetail({ no }: { no: string }) {
  const { t } = useTranslation();
  const me = useMe();
  const [d, setD] = useState<Detail | null>(null);
  const [error, setError] = useState('');
  const [moving, setMoving] = useState(false);
  const [done, setDone] = useState('');
  const [key, setKey] = useState(0);
  useEffect(() => {
    setD(null);
    // crm-latest-request#2：换了 IB（no 变了）时，上一位的详情后回来不写
    let live = true;
    api<Detail>(`/api/admin/ib/${encodeURIComponent(no)}`)
      .then((v) => { if (live) setD(v); })
      .catch((e: unknown) => { if (live) setError(errorText(t, e)); });
    return () => { live = false; };
  }, [no, t, key]);
  return (
    <>
      <PageHead className="ph">
        <h1 data-testid="ib-breadcrumb">
          <Link to="/ibtree">{t('menu.ibtree')}</Link>
          {(d?.breadcrumb ?? []).map((c) => (
            <span key={c.ibNo}> / {c.ibNo === no ? `${c.name || ''} ${c.ibNo}` : <Link to={`/ibtree/${encodeURIComponent(c.ibNo)}`}>{`${c.name || ''} ${c.ibNo}`}</Link>}</span>
          ))}
        </h1>
      </PageHead>
      {error && <Alert type="error" showIcon message={error} />}
      {done && <Alert type="success" showIcon message={t('ibtree.submitted', { no: done })} style={{ marginBottom: 8 }} />}
      {d && (
        <>
          <Descriptions size="small" column={3} bordered>
            <Descriptions.Item label={t('ibtree.level')}>{d.level}</Descriptions.Item>
            <Descriptions.Item label={t('ibtree.parent')}>{d.parentNo ? `${d.parentName || ''} ${d.parentNo}` : t('ibtree.none')}</Descriptions.Item>
            <Descriptions.Item label={t('ibtree.plan')}>{d.plan ?? '—'}</Descriptions.Item>
            <Descriptions.Item label={t('ibtree.promo')}>{d.promoCode ?? '—'}</Descriptions.Item>
            <Descriptions.Item label={t('ibtree.sales')}>{d.sales ?? '—'}</Descriptions.Item>
            <Descriptions.Item label={t('ibtree.status')}>{t(`ibtree.st.${d.status}`, { defaultValue: d.status })}</Descriptions.Item>
          </Descriptions>
          {d.pending.length > 0 && (
            <Alert type="warning" showIcon style={{ marginTop: 8 }} message={t('ibtree.pendingOn', { no: d.pending.map((x) => x.orderNo).join('、') })} />
          )}
          {can(me, 'IB-02') && (
            <Space style={{ marginTop: 12 }}>
              <Button disabled={d.pending.length > 0} onClick={() => setMoving(true)}>{t('ibtree.move')}</Button>
            </Space>
          )}
          {moving && (
            <MoveDialog ibNo={no} open={moving} onClose={() => setMoving(false)} onDone={(n) => {
              setMoving(false);
              setDone(n);
              setKey((k) => k + 1);
            }} />
          )}
          <Tabs style={{ marginTop: 12 }} renderTabBar={subNavTabBar} items={[
            { key: 'sub', label: t('ibtree.subTab', { n: d.subIbs }), children: <SubIbs key={`s-${no}-${key}`} no={no} /> },
            { key: 'cust', label: t('ibtree.custTab', { n: d.customers }), children: <Customers key={`c-${no}-${key}`} no={no} /> },
          ]} />
        </>
      )}
    </>
  );
}

// ------------------------------------------------------------------ 页面

export function IbTreePage() {
  const { t } = useTranslation();
  const me = useMe();
  const { no } = useParams();
  const [sp, setSp] = useSearchParams();
  if (!can(me, 'IB-01')) return <NoPermission />;
  if (no) return <IbDetail no={no} />;
  const tab = sp.get('tab') === 'orders' ? 'orders' : 'list';
  return (
    <>
      <PageHead className="ph">
        <h1>{t('menu.ibtree')}</h1>
        <p className="muted">{t('ibtree.sub')}</p>
      </PageHead>
      <Tabs renderTabBar={subNavTabBar} activeKey={tab} onChange={(k) => setSp(k === 'orders' ? { tab: 'orders' } : {})} items={[
        { key: 'list', label: t('ibtree.listTab'), children: tab === 'list' ? <IbList /> : null },
        { key: 'orders', label: t('ibtree.ordersTab'), children: tab === 'orders' ? <OrderList /> : null },
      ]} />
    </>
  );
}
