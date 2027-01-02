import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Descriptions, Input, InputNumber, Modal, Radio, Select, Space, Table, Tag, Tooltip, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { ReasonModal } from './StaffPage';
import { at } from './CustomerPage';
import { FundLedger } from './FundLedger';
import { DEFAULT_SPAN, ListEmpty, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, spanFiltered, useSpanState } from '../components/ListFilters';
import { PageHead, SubNav } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 后台「资金 › 划转记录」（B3-5；原型 v6 funds 页的划转列表）。看要 ZJ-01（B6-12 前是 KH-17，那是客户详情里的划转块）；
 * 财务标完成 / 标失败要 ZJ-04（★），只能对待人工的单做，原因必填。
 */
interface Row {
  id: number;
  txNo: string;
  type: string;
  status: string;
  customerId: number;
  customerNo: string;
  customerName: string | null;
  login: number | null;
  toLogin?: number | null;
  leg?: number | null;
  amount: string;
  mt5Deal: string | null;
  reason: string | null;
  createdAt: string;
  updatedAt: string;
}

interface Page {
  items: Row[];
  total: number;
  size: number;
  next: string | null;
  /** B6-9：按时间段查时后端回实际起止（服务器日） */
  stats?: { from?: string | null; to?: string };
}

/** B6-9 LB-2：这次查的时间段（后端回的服务器日起止）；没回就不显示 */
function rangeOf(p: Page): { from: string | null; to: string } | null {
  return p.stats?.to ? { from: p.stats.from ?? null, to: p.stats.to } : null;
}

/** 调账来源：普通、扣回（B6-3）、补加（B6-6：MT5 → 钱包划转改判完成后加回，只能加、必须关联差异） */
const ADJ_SOURCES = ['NORMAL', 'CLAWBACK', 'ADD_BACK'];
const URL = '/api/admin/funds/transfers';

interface WdRow {
  id: number;
  txNo: string;
  customerNo: string;
  customerName: string | null;
  status: string;
  amount: string;
  chain: string;
  address: string;
  payoutNo: string | null;
  payoutState?: string | null;
  suspended?: boolean;
  suspendReasons?: string[] | string | null;
  payoutMismatch?: boolean;
  reason?: string | null;
  unknownAt?: string | null;
  txHash: string | null;
  createdAt: string;
}

/** 资金管理 › 出金（B4-1）：列表 + 详情；审批在审批中心做，这里只读。 */
/**
 * 出金"不能退回"的原因（crm-batch-b#1，遗留 资金 B3）：后端给原因码 refundBlockedCode（+ 对账差异号 refundBlockedDiff）就按码翻译，
 * 英文界面不再显示后端中文；没有码的旧数据照显示 refundBlockedReason。
 */
export function refundBlockedText(t: (k: string, o?: Record<string, unknown>) => string, d: Record<string, unknown>): string {
  const reason = d.refundBlockedReason == null ? '' : String(d.refundBlockedReason);
  const code = typeof d.refundBlockedCode === 'string' ? d.refundBlockedCode : '';
  return code ? t(`funds.refundBlocked.${code}`, { diff: d.refundBlockedDiff ?? '', defaultValue: reason }) : reason;
}

type T = (k: string, o?: Record<string, unknown>) => string;
const str = (d: Record<string, unknown>, k: string) => (d[k] == null || d[k] === '' ? null : String(d[k]));

/** 详情按字段显示（crm-batch-b#1，遗留 资金 B6：以前是整段 JSON）；空的字段不显示 */
function FieldList({ testId, fields }: { testId: string; fields: [string, string | null][] }) {
  return (
    <Descriptions size="small" column={1} bordered data-testid={testId}
      items={fields.filter(([, v]) => v != null && v !== '').map(([label, v]) => ({ key: label, label, children: <span className="wrap-any">{v}</span> }))} />
  );
}

function customerText(d: Record<string, unknown>): string | null {
  const no = str(d, 'customerNo');
  const name = str(d, 'customerName');
  return no ? `${no}${name ? ` · ${name}` : ''}` : null;
}

/** 调账详情的字段 */
export function adjFields(t: T, d: Record<string, unknown>): [string, string | null][] {
  const code = (k: string, ns: string) => (str(d, k) ? t(`${ns}.${String(d[k])}`, { defaultValue: String(d[k]) }) : null);
  return [
    [t('funds.txNo'), str(d, 'txNo')],
    [t('funds.customer'), customerText(d)],
    [t('funds.adjWallet'), code('walletKind', 'funds.adjWalletKind')],
    [t('funds.adjDirection'), code('direction', 'funds.adjDir')],
    [t('funds.adjSource'), code('source', 'funds.adjSrc')],
    [t('funds.amount'), str(d, 'amount')],
    [t('funds.adjActual'), str(d, 'actualAmount')],
    [t('funds.adjDebt'), str(d, 'debtAmount')],
    [t('funds.adjDiffId'), str(d, 'reconDiffId')],
    [t('funds.statusLabel'), code('status', 'funds.adjStatus')],
    [t('funds.adjReason'), str(d, 'reason')],
    [t('funds.createdAt'), str(d, 'createdAt') && at(str(d, 'createdAt'))],
    [t('funds.ledger.f.updatedAt'), str(d, 'updatedAt') && at(str(d, 'updatedAt'))],
  ];
}

/** 出金详情的字段（状态、风险标记、挂起原因在上面的标签里） */
export function withdrawFields(t: T, d: Record<string, unknown>): [string, string | null][] {
  const c = (d.customer && typeof d.customer === 'object' ? d.customer : {}) as Record<string, unknown>;
  const a = (d.approval && typeof d.approval === 'object' ? d.approval : {}) as Record<string, unknown>;
  const time = (k: string) => str(d, k) && at(str(d, k));
  return [
    [t('funds.txNo'), str(d, 'txNo')],
    [t('funds.customer'), customerText({ customerNo: c.no ?? d.customerNo, customerName: c.name ?? d.customerName })],
    [t('funds.amount'), str(d, 'amount')],
    [t('funds.chain'), str(d, 'chain')],
    [t('funds.address'), str(d, 'address')],
    [t('funds.payoutNo'), str(d, 'payoutNo')],
    [t('funds.wdF.txHash'), str(d, 'txHash')],
    [t('funds.wdF.approvalNo'), str(a, 'approval_no')],
    // 资金第 12 条（crm-batch-b#2，和 #327 合并时并进来）：审批单的状态、摘要
    [t('funds.wdF.approvalStatus'), str(a, 'status') && t(`apr.st.${String(a.status)}`, { defaultValue: String(a.status) })],
    [t('funds.wdF.approvalSummary'), str(a, 'summary')],
    [t('funds.wdF.reason'), str(d, 'reason')],
    [t('funds.wdF.manualCheckResult'), str(d, 'manualCheckResult')],
    [t('funds.createdAt'), time('createdAt')],
    [t('funds.wdF.sentAt'), time('sentAt')],
    [t('funds.wdF.unknownAt'), time('unknownAt')],
    [t('funds.wdF.refundedAt'), time('refundedAt')],
    [t('funds.wdF.refundedBy'), str(d, 'refundedByName')],
  ];
}

/** 全部资金单（划转 / 互转）详情的字段 */
export function transferFields(t: T, d: Record<string, unknown>): [string, string | null][] {
  return [
    [t('funds.txNo'), str(d, 'txNo')],
    [t('funds.customer'), customerText(d)],
    [t('funds.typeLabel'), str(d, 'type') && t(`funds.type.${String(d.type)}`, { defaultValue: String(d.type) })],
    [t('funds.statusLabel'), str(d, 'status') && t(`funds.status.${String(d.status)}`, { defaultValue: String(d.status) })],
    [t('funds.amount'), str(d, 'amount')],
    [t('funds.login'), str(d, 'login')],
    [t('funds.toLogin'), str(d, 'toLogin')],
    [t('funds.ledger.f.leg'), str(d, 'leg')],
    [t('funds.ledger.f.mt5Deal'), str(d, 'mt5Deal')],
    [t('funds.ledger.f.reason'), str(d, 'reason')],
    [t('funds.createdAt'), str(d, 'createdAt') && at(str(d, 'createdAt'))],
    [t('funds.ledger.f.updatedAt'), str(d, 'updatedAt') && at(str(d, 'updatedAt'))],
  ];
}

function Withdrawals({ canView }: { canView: boolean }) {
  const { t } = useTranslation();
  const me = useMe();
  const [rows, setRows] = useState<WdRow[]>([]);
  const [total, setTotal] = useState(0);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  // B6-9b 复审 🟡：时间段记 sessionStorage（LB-6），退出登录清掉
  const [span, setSpan] = useSpanState('funds.withdrawals');
  const [range, setRange] = useState<{ from: string | null; to: string } | null>(null);
  const [error, setError] = useState('');
  const [detail, setDetail] = useState<Record<string, unknown> | null>(null);
  const [status, setStatus] = useState<string | undefined>();
  const [chain, setChain] = useState<string | undefined>();
  const [refundOpen, setRefundOpen] = useState(false);
  const [refundReason, setRefundReason] = useState('');
  const [manualCheck, setManualCheck] = useState('');
  const [refunding, setRefunding] = useState(false);

  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    const live = after ? latest.join() : latest.begin();
    // B6-9b 复审 🟡：自定义超过 12 个月先在前端拦，不发请求；不留上一次的行和范围提示
    if (rangeTooLong(span)) {
      setRows([]); setRange(null); setTotal(0); setNext(null);
      setLoading(false); // 在途的旧请求作废了，它的 finally 不再清 loading，这里清
      return;
    }
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      // B6-9 LB-2：默认近 30 天，前端显式发
      const sp = explicitSpanParams(span);
      for (const k of ['span', 'from', 'to'] as const) {
        const v = sp[k];
        if (v) qs.set(k, v);
      }
      if (after) qs.set('after', after);
      if (status) qs.set('status', status);
      if (chain) qs.set('chain', chain);
      const p = await api<Page>(`/api/admin/funds/withdrawals?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...(p.items as unknown as WdRow[])] : (p.items as unknown as WdRow[])));
      setRange(rangeOf(p));
      setTotal(p.total);
      setNext(p.next);
    } catch (e) {
      // B6-9b 复审 🟡：第一页出错时不留上一次的行和范围提示（不然看着像这个时间段的结果）；"加载更多"出错保留已经显示的
      if (!live()) return;
      if (!after) { setRows([]); setRange(null); setTotal(0); setNext(null); }
      setError(errorText(t, e, 'funds'));
    } finally {
      if (live()) setLoading(false);
    }
  }, [t, canView, status, chain, span, latest]);

  useEffect(() => { void load(); }, [load]);

  const open = async (r: WdRow) => {
    try {
      setDetail(await api<Record<string, unknown>>(`/api/admin/funds/withdrawals/${r.id}`));
    } catch (e) {
      setError(errorText(t, e, 'funds'));
    }
  };

  const doRefund = async () => {
    if (!detail || !refundReason.trim()) return setError(t('funds.wdRefundReasonRequired'));
    setRefunding(true); setError('');
    try {
      const updated = await api<Record<string, unknown>>(`/api/admin/funds/withdrawals/${detail.id}/refund`, {
        reason: refundReason.trim(), manualCheckResult: manualCheck.trim() || null,
      });
      setDetail(updated); setRefundOpen(false); setRefundReason(''); setManualCheck('');
      await load();
    } catch (e) { setError(errorText(t, e, 'funds')); } finally { setRefunding(false); }
  };

  const mask = (v: string) => (v && v.length > 14 ? `${v.slice(0, 7)}…${v.slice(-6)}` : v || '—');
  const cols = [
    { title: t('funds.txNo'), dataIndex: 'txNo', key: 'txNo' },
    { title: t('funds.customer'), key: 'cust', render: (_: unknown, r: WdRow) => `${r.customerNo}${r.customerName ? ` · ${r.customerName}` : ''}` },
    { title: t('funds.chain'), dataIndex: 'chain', key: 'chain' },
    { title: t('funds.address'), key: 'address', render: (_: unknown, r: WdRow) => <span title={r.address}>{mask(r.address)}</span> },
    { title: t('funds.amount'), dataIndex: 'amount', key: 'amount', className: 'num' },
    { title: t('funds.statusLabel'), key: 'status', render: (_: unknown, r: WdRow) => (
        <Space size={4} wrap>
          <Tag>{t(`funds.wdStatus.${r.status}`, { defaultValue: r.status })}</Tag>
          {r.suspended ? <Tag color="orange">{t('funds.wdSuspended')}</Tag> : null}
        </Space>
      ) },
    { title: t('funds.payoutNo'), key: 'payoutNo', render: (_: unknown, r: WdRow) => r.payoutNo ?? '—' },
    { title: t('funds.createdAt'), key: 'createdAt', render: (_: unknown, r: WdRow) => at(r.createdAt) },
    { title: '', key: 'act', render: (_: unknown, r: WdRow) => <Button size="small" type="link" onClick={() => void open(r)}>{t('funds.detail')}</Button> },
  ];

  if (!canView) return null;
  return (
    <>
      <h2>{t('funds.withdrawTitle')}</h2>
      <Space wrap style={{ marginBottom: 12 }}>
        <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />
        <Select allowClear placeholder={t('funds.statusLabel')} value={status} onChange={setStatus} style={{ width: 160 }}
          options={['PENDING', 'PAYING', 'WAIT_PAYMENT', 'PAYOUT_UNKNOWN', 'PENDING_FIN_CONFIRM', 'REFUNDED', 'DONE', 'REJECTED', 'WITHDRAWN'].map((v) => ({ value: v, label: t(`funds.wdStatus.${v}`, { defaultValue: v }) }))} />
        <Select allowClear placeholder={t('funds.chain')} value={chain} onChange={setChain} style={{ width: 140 }}
          options={['TRC20', 'ERC20', 'BSC'].map((v) => ({ value: v, label: v }))} />
      </Space>
      {range && <RangeHint {...range} />}
      {rangeTooLong(span) && <RangeTooLong />}
      {error && <Alert type="error" showIcon message={error} />}
      <Table<WdRow> rowKey="id" size="small" locale={{ emptyText: <ListEmpty filtered={spanFiltered(span) || !!status || !!chain} title={t('funds.emptyWd')} desc="" onClear={() => { setSpan({}); setStatus(undefined); setChain(undefined); }} timed /> }} loading={loading} dataSource={rows} columns={cols} pagination={false} scroll={{ x: 'max-content' }} showHeader={rows.length > 0} />
      <div className="dl-foot">
        <span>{t('funds.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('funds.more')}</Button>}
      </div>
      <Modal open={!!detail} title={t('funds.withdrawDetail')} footer={null} width={720} onCancel={() => setDetail(null)}>
        {detail && (
          <Space direction="vertical" style={{ width: '100%' }} size="middle">
            <Space wrap>
              <Tag>{t(`funds.wdStatus.${String(detail.status)}`, { defaultValue: String(detail.status) })}</Tag>
              {detail.payoutState ? <Tag>{t(`funds.wdPayoutState.${String(detail.payoutState)}`, { defaultValue: String(detail.payoutState) })}</Tag> : null}
              {detail.payoutMismatch ? <Tag color="red">{t('funds.wdMismatch')}</Tag> : null}
              {Array.isArray(detail.suspendReasons) && detail.suspendReasons.length
                ? <Tag color="orange">{t('funds.wdSuspendedReasons', { reasons: detail.suspendReasons.join(' / ') })}</Tag>
                : null}
              {/* #263 审查 🟡3：风险标记按中文显示（和审批页同一套 funds.risk.*），不只在下面原样 JSON 里写英文码 */}
              {Array.isArray(detail.riskFlags) && detail.riskFlags.map((f) => (
                <Tag key={String(f)} color="gold" data-testid="withdraw-risk">{t(`funds.risk.${String(f)}`, { defaultValue: String(f) })}</Tag>
              ))}
            </Space>
            <FieldList testId="withdraw-detail" fields={withdrawFields(t, detail)} />
            {detail.refundable
              ? <Button danger onClick={() => setRefundOpen(true)} disabled={!can(me, 'ZJ-05')}>{t('funds.wdRefund')}</Button>
              : (
                <Space wrap>
                  <Tooltip title={refundBlockedText(t, detail)}><Button disabled>{t('funds.wdRefund')}</Button></Tooltip>
                  {/* AC-05-54（B6-5）：置灰时原因直接写出来，不只放在悬停提示里 */}
                  {detail.refundBlockedReason || detail.refundBlockedCode ? <Typography.Text type="secondary" data-testid="refund-blocked-reason">{refundBlockedText(t, detail)}</Typography.Text> : null}
                </Space>
              )}
          </Space>
        )}
      </Modal>
      <Modal open={refundOpen} title={t('funds.wdRefund')} okText={t('funds.confirm')} confirmLoading={refunding}
        onCancel={() => setRefundOpen(false)} onOk={() => void doRefund()} destroyOnHidden>
        <Space direction="vertical" style={{ width: '100%' }} size="middle">
          {detail?.needManualCheck ? (
            <Input.TextArea rows={3} placeholder={t('funds.wdManualCheck')} value={manualCheck}
              onChange={(e) => setManualCheck(e.target.value)} />
          ) : null}
          <Input.TextArea rows={3} placeholder={t('funds.wdRefundReason')} value={refundReason}
            onChange={(e) => setRefundReason(e.target.value)} />
        </Space>
      </Modal>
    </>
  );
}


/** 调账状态筛选的选项（也是地址栏 ?status= 认的值） */
const ADJ_STATUSES = ['PENDING', 'APPROVED_WAITING', 'EXEC_FAILED', 'DONE', 'REJECTED', 'WITHDRAWN'];

interface AdjRow {
  id: number; txNo: string; customerNo: string; customerName: string | null; status: string; amount: string;
  direction: string; source: string; reason: string | null; reconDiffId: number | null; walletKind?: string;
  actualAmount: string | null; debtAmount: string | null; createdAt: string;
}

/** 资金管理 › 调账（B4-3）：ZJ-07 发起 / 查看；审核在审批中心（ZJ-08）。 */
function Adjustments({ canView }: { canView: boolean }) {
  const { t } = useTranslation();
  const [rows, setRows] = useState<AdjRow[]>([]);
  const [total, setTotal] = useState(0);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  // B6-9b 复审 🟡：时间段记 sessionStorage（LB-6），退出登录清掉
  const [span, setSpan] = useSpanState('funds.adjustments');
  const [range, setRange] = useState<{ from: string | null; to: string } | null>(null);
  const [error, setError] = useState('');
  // 第 7 批 B7-4 ②（crm-batch-b#5）：首页待办"调账执行失败"点进来带 ?status=EXEC_FAILED，按它筛好；不认识的值不带
  const [urlParams] = useSearchParams();
  const [status, setStatus] = useState<string | undefined>(() => {
    const v = urlParams.get('status');
    return v && ADJ_STATUSES.includes(v) ? v : undefined;
  });
  const [source, setSource] = useState<string | undefined>();
  const [detail, setDetail] = useState<Record<string, unknown> | null>(null);
  const [open, setOpen] = useState(false);
  const [customerNo, setCustomerNo] = useState('');
  const [direction, setDirection] = useState('ADD');
  const [walletKind, setWalletKind] = useState('MAIN');
  const [amount, setAmount] = useState<number | null>(null);
  const [src, setSrc] = useState('NORMAL');
  const [diffId, setDiffId] = useState<number | null>(null);
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState(false);
  // #346 复审 crm-review#83 🟡1：执行失败·可用不足的调账"已核（附说明）"，首页待办只数没核过的
  const [ackNote, setAckNote] = useState('');
  const [ackErr, setAckErr] = useState('');

  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    const live = after ? latest.join() : latest.begin();
    // B6-9b 复审 🟡：自定义超过 12 个月先在前端拦，不发请求；不留上一次的行和范围提示
    if (rangeTooLong(span)) {
      setRows([]); setRange(null); setTotal(0); setNext(null);
      setLoading(false); // 在途的旧请求作废了，它的 finally 不再清 loading，这里清
      return;
    }
    setLoading(true); setError('');
    try {
      const qs = new URLSearchParams(); qs.set('size', '20');
      // B6-9 LB-2：默认近 30 天，前端显式发
      const sp = explicitSpanParams(span);
      for (const k of ['span', 'from', 'to'] as const) {
        const v = sp[k];
        if (v) qs.set(k, v);
      }
      if (after) qs.set('after', after);
      if (status) qs.set('status', status);
      if (source) qs.set('source', source);
      const p = await api<Page>(`/api/admin/funds/adjustments?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...(p.items as unknown as AdjRow[])] : (p.items as unknown as AdjRow[])));
      setRange(rangeOf(p));
      setTotal(p.total); setNext(p.next);
    } catch (e) {
      // B6-9b 复审 🟡：第一页出错时不留上一次的行和范围提示（不然看着像这个时间段的结果）；"加载更多"出错保留已经显示的
      if (!live()) return;
      if (!after) { setRows([]); setRange(null); setTotal(0); setNext(null); }
      setError(errorText(t, e, 'funds'));
    } finally { if (live()) setLoading(false); }
  }, [t, canView, status, source, span, latest]);
  useEffect(() => { void load(); }, [load]);

  const submit = async () => {
    if (!customerNo.trim()) return setError(t('funds.adjCustomerRequired'));
    if (!amount || amount <= 0) return setError(t('funds.adjAmountRequired'));
    if (!reason.trim()) return setError(t('funds.adjReasonRequired'));
    if (src !== 'NORMAL' && !diffId) return setError(t('funds.adjDiffRequired'));
    setBusy(true); setError('');
    try {
      await api('/api/admin/funds/adjustments', {
        customerNo: customerNo.trim(), walletKind, direction, amount, source: src,
        reconDiffId: src !== 'NORMAL' ? diffId : null, reason: reason.trim(),
      });
      setOpen(false); setCustomerNo(''); setAmount(null); setDiffId(null); setReason(''); setSrc('NORMAL'); setDirection('ADD'); setWalletKind('MAIN');
      await load();
    } catch (e) { setError(errorText(t, e, 'funds')); } finally { setBusy(false); }
  };
  const openDetail = async (r: AdjRow) => {
    setAckNote(''); setAckErr('');
    try { setDetail(await api<Record<string, unknown>>(`/api/admin/funds/adjustments/${r.id}`)); }
    catch (e) { setError(errorText(t, e, 'funds')); }
  };
  const ackExecFailed = async () => {
    if (!detail) return;
    if (!ackNote.trim()) return setAckErr(t('funds.adjAck.noteRequired'));
    setBusy(true); setAckErr('');
    try {
      setDetail(await api<Record<string, unknown>>(`/api/admin/funds/adjustments/${String(detail.id)}/ack-exec-failed`, { note: ackNote.trim() }));
      setAckNote('');
    } catch (e) { setAckErr(errorText(t, e, 'funds')); } finally { setBusy(false); }
  };
  const ack = (detail?.execFailedAck && typeof detail.execFailedAck === 'object' ? detail.execFailedAck : null) as Record<string, unknown> | null;

  if (!canView) return null;
  const cols = [
    { title: t('funds.txNo'), dataIndex: 'txNo', key: 'txNo' },
    { title: t('funds.customer'), key: 'cust', render: (_: unknown, r: AdjRow) => `${r.customerNo}${r.customerName ? ` · ${r.customerName}` : ''}` },
    { title: t('funds.adjWallet'), key: 'wallet', render: (_: unknown, r: AdjRow) => t(`funds.adjWalletKind.${r.walletKind ?? 'MAIN'}`) },
    { title: t('funds.adjDirection'), key: 'dir', width: 64, render: (_: unknown, r: AdjRow) => t(`funds.adjDir.${r.direction}`, { defaultValue: r.direction }) },
    { title: t('funds.adjSource'), key: 'src', render: (_: unknown, r: AdjRow) => t(`funds.adjSrc.${r.source}`, { defaultValue: r.source }) },
    { title: t('funds.amount'), dataIndex: 'amount', key: 'amount', className: 'num' },
    { title: t('funds.adjActual'), key: 'actual', render: (_: unknown, r: AdjRow) => r.actualAmount ?? '—' },
    { title: t('funds.adjDebt'), key: 'debt', render: (_: unknown, r: AdjRow) => r.debtAmount ?? '—' },
    { title: t('funds.statusLabel'), key: 'status', render: (_: unknown, r: AdjRow) => <Tag>{t(`funds.adjStatus.${r.status}`, { defaultValue: r.status })}</Tag> },
    { title: t('funds.createdAt'), key: 'createdAt', render: (_: unknown, r: AdjRow) => at(r.createdAt) },
    { title: '', key: 'act', render: (_: unknown, r: AdjRow) => <Button size="small" type="link" onClick={() => void openDetail(r)}>{t('funds.detail')}</Button> },
  ];
  return (
    <>
      <h2>{t('funds.adjTitle')}</h2>
      <Space wrap style={{ marginBottom: 12 }}>
        <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />
        <Select allowClear placeholder={t('funds.statusLabel')} value={status} onChange={setStatus} style={{ width: 160 }}
          options={ADJ_STATUSES.map((v) => ({ value: v, label: t(`funds.adjStatus.${v}`) }))} />
        <Select allowClear placeholder={t('funds.adjSource')} value={source} onChange={setSource} style={{ width: 160 }}
          options={ADJ_SOURCES.map((v) => ({ value: v, label: t(`funds.adjSrc.${v}`) }))} />
        <Button type="primary" onClick={() => setOpen(true)}>{t('funds.adjCreate')}</Button>
      </Space>
      {range && <RangeHint {...range} />}
      {rangeTooLong(span) && <RangeTooLong />}
      {error && <Alert type="error" showIcon message={error} />}
      <Table<AdjRow> rowKey="id" size="small" locale={{ emptyText: <ListEmpty filtered={spanFiltered(span) || !!status || !!source} title={t('funds.emptyAdj')} desc="" onClear={() => { setSpan({}); setStatus(undefined); setSource(undefined); }} timed /> }} loading={loading} dataSource={rows} columns={cols} pagination={false} scroll={{ x: 'max-content' }} showHeader={rows.length > 0} />
      <div className="dl-foot">
        <span>{t('funds.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('funds.more')}</Button>}
      </div>
      <Modal open={open} title={t('funds.adjCreate')} onCancel={() => setOpen(false)} onOk={() => void submit()} okText={t('funds.confirm')} confirmLoading={busy} destroyOnHidden>
        <Space direction="vertical" style={{ width: '100%' }} size="middle">
          <Input placeholder={t('funds.adjCustomerNo')} value={customerNo} onChange={(e) => setCustomerNo(e.target.value)} />
          <Select aria-label={t('funds.adjWallet')} value={walletKind} onChange={setWalletKind} style={{ width: '100%' }}
            options={['MAIN', 'COMMISSION'].map((v) => ({ value: v, label: t(`funds.adjWalletKind.${v}`) }))} />
          <Select value={direction} onChange={setDirection} style={{ width: '100%' }}
            options={['ADD', 'SUBTRACT'].map((v) => ({ value: v, label: t(`funds.adjDir.${v}`) }))} />
          <InputNumber min={0.01} precision={2} placeholder={t('funds.amount')} value={amount} onChange={setAmount} style={{ width: '100%' }} />
          <Select value={src} onChange={setSrc} style={{ width: '100%' }}
            options={ADJ_SOURCES.map((v) => ({ value: v, label: t(`funds.adjSrc.${v}`) }))} />
          {src !== 'NORMAL' && <InputNumber min={1} placeholder={t('funds.adjDiffId')} value={diffId} onChange={setDiffId} style={{ width: '100%' }} />}
          <Input.TextArea rows={3} placeholder={t('funds.adjReason')} value={reason} onChange={(e) => setReason(e.target.value)} />
        </Space>
      </Modal>
      <Modal open={!!detail} title={t('funds.adjDetail')} footer={null} width={720} onCancel={() => setDetail(null)}>
        {detail && <FieldList testId="adjustment-detail" fields={adjFields(t, detail)} />}
        {detail?.status === 'EXEC_FAILED' && (ack
          ? <Alert data-testid="adj-ack-info" type="info" showIcon style={{ marginTop: 12 }}
            message={t('funds.adjAck.done', { name: String(ack.actorName ?? ''), at: String(ack.at ?? ''), note: String(ack.reason ?? '') })} />
          : (
            <Space direction="vertical" style={{ width: '100%', marginTop: 12 }}>
              <Alert type="warning" showIcon message={t('funds.adjAck.hint')} />
              <Input.TextArea data-testid="adj-ack-note" rows={2} maxLength={500} placeholder={t('funds.adjAck.notePh')} value={ackNote}
                onChange={(e) => setAckNote(e.target.value)} />
              {ackErr && <Alert type="error" showIcon message={ackErr} />}
              <Button data-testid="adj-ack-btn" onClick={() => void ackExecFailed()} loading={busy} disabled={busy}>{t('funds.adjAck.btn')}</Button>
            </Space>
          ))}
      </Modal>
    </>
  );
}

interface DepRow {
  id: number; eventId: string; customerNo: string; customerName: string | null; paidAmount: string | null;
  creditedAmount: string | null; diffAmount: string | null; financeStatus: string; message: string | null;
  receivedAt: string; claimedBy: number | null; adjustmentFundTxId: number | null;
}

/** 资金管理 › 入金回调待财务（B4-3 / AC-04-07）：ZJ-03 领取、标不入账或发起补差。 */
function DepositExceptions({ canView }: { canView: boolean }) {
  const { t } = useTranslation();
  const me = useMe();
  const [rows, setRows] = useState<DepRow[]>([]);
  const [total, setTotal] = useState(0);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  // B6-9b 复审 🟡：时间段记 sessionStorage（LB-6），退出登录清掉
  const [span, setSpan] = useSpanState('funds.deposit-exceptions');
  const [range, setRange] = useState<{ from: string | null; to: string } | null>(null);
  const [error, setError] = useState('');
  const [status, setStatus] = useState<string | undefined>('PENDING');
  const [action, setAction] = useState<{ row: DepRow; kind: 'not-credit' | 'adjustment' } | null>(null);

  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    const live = after ? latest.join() : latest.begin();
    // B6-9b 复审 🟡：自定义超过 12 个月先在前端拦，不发请求；不留上一次的行和范围提示
    if (rangeTooLong(span)) {
      setRows([]); setRange(null); setTotal(0); setNext(null);
      setLoading(false); // 在途的旧请求作废了，它的 finally 不再清 loading，这里清
      return;
    }
    setLoading(true); setError('');
    try {
      const qs = new URLSearchParams(); qs.set('size', '20');
      // B6-9 LB-2：默认近 30 天，前端显式发
      const sp = explicitSpanParams(span);
      for (const k of ['span', 'from', 'to'] as const) {
        const v = sp[k];
        if (v) qs.set(k, v);
      }
      if (after) qs.set('after', after);
      if (status) qs.set('status', status);
      const p = await api<Page>(`/api/admin/funds/deposit-exceptions?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...(p.items as unknown as DepRow[])] : (p.items as unknown as DepRow[])));
      setRange(rangeOf(p));
      setTotal(p.total); setNext(p.next);
    } catch (e) {
      // B6-9b 复审 🟡：第一页出错时不留上一次的行和范围提示（不然看着像这个时间段的结果）；"加载更多"出错保留已经显示的
      if (!live()) return;
      if (!after) { setRows([]); setRange(null); setTotal(0); setNext(null); }
      setError(errorText(t, e, 'funds'));
    } finally { if (live()) setLoading(false); }
  }, [t, canView, status, span, latest]);
  useEffect(() => { void load(); }, [load]);

  const claim = async (r: DepRow) => {
    try { await api(`/api/admin/funds/deposit-exceptions/${r.id}/claim`, {}); await load(); }
    catch (e) { setError(errorText(t, e, 'funds')); }
  };
  const submit = async (reason: string) => {
    if (!action) return;
    const path = action.kind === 'not-credit'
      ? `/api/admin/funds/deposit-exceptions/${action.row.id}/not-credit`
      : `/api/admin/funds/deposit-exceptions/${action.row.id}/adjustment`;
    await api(path, { reason });
    setAction(null); await load();
  };

  if (!canView) return null;
  const cols = [
    { title: t('funds.adjEventId'), dataIndex: 'eventId', key: 'eventId' },
    { title: t('funds.customer'), key: 'cust', render: (_: unknown, r: DepRow) => `${r.customerNo}${r.customerName ? ` · ${r.customerName}` : ''}` },
    { title: t('funds.adjPaid'), key: 'paid', render: (_: unknown, r: DepRow) => r.paidAmount ?? '—' },
    { title: t('funds.adjCredited'), key: 'credited', render: (_: unknown, r: DepRow) => r.creditedAmount ?? '—' },
    { title: t('funds.adjDiff'), key: 'diff', render: (_: unknown, r: DepRow) => r.diffAmount ?? '—' },
    { title: t('funds.statusLabel'), key: 'status', render: (_: unknown, r: DepRow) => <Tag>{t(`funds.depStatus.${r.financeStatus}`, { defaultValue: r.financeStatus })}</Tag> },
    { title: t('funds.createdAt'), key: 'createdAt', render: (_: unknown, r: DepRow) => at(r.receivedAt) },
    { title: '', key: 'act', render: (_: unknown, r: DepRow) => (
      <span>
        {r.financeStatus === 'PENDING' && <Button size="small" type="link" onClick={() => void claim(r)}>{t('funds.depClaim')}</Button>}
        {r.financeStatus === 'CLAIMED' && r.claimedBy === me?.staffId && (
          <>
            <Button size="small" type="link" onClick={() => setAction({ row: r, kind: 'not-credit' })}>{t('funds.depNotCredit')}</Button>
            <Button size="small" type="link" onClick={() => setAction({ row: r, kind: 'adjustment' })}>{t('funds.depAdjust')}</Button>
          </>
        )}
      </span>
    ) },
  ];
  return (
    <>
      <h2>{t('funds.depTitle')}</h2>
      <Space wrap style={{ marginBottom: 12 }}>
        <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />
        <Select allowClear placeholder={t('funds.statusLabel')} value={status} onChange={setStatus} style={{ width: 180 }}
          options={['PENDING', 'CLAIMED', 'NOT_CREDITED', 'ADJUSTED'].map((v) => ({ value: v, label: t(`funds.depStatus.${v}`) }))} />
      </Space>
      {range && <RangeHint {...range} />}
      {rangeTooLong(span) && <RangeTooLong />}
      {error && <Alert type="error" showIcon message={error} />}
      <Table<DepRow> rowKey="id" size="small" locale={{ emptyText: <ListEmpty filtered={spanFiltered(span) || status !== 'PENDING'} title={t('funds.emptyDep')} desc="" onClear={() => { setSpan({}); setStatus('PENDING'); }} timed /> }} loading={loading} dataSource={rows} columns={cols} pagination={false} scroll={{ x: 'max-content' }} showHeader={rows.length > 0} />
      <div className="dl-foot">
        <span>{t('funds.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('funds.more')}</Button>}
      </div>
      <ReasonModal
        open={!!action}
        title={action?.kind === 'not-credit' ? t('funds.depNotCredit') : t('funds.depAdjust')}
        warn={action?.kind === 'not-credit' ? t('funds.depNotCreditWarn') : t('funds.depAdjustWarn')}
        okText={t('funds.confirm')}
        onCancel={() => setAction(null)}
        onOk={submit}
        danger={action?.kind === 'not-credit'}
      />
    </>
  );
}

/**
 * 资金管理页的 7 个 tab（原型 funds 页；crm-funds-list#1 D）：全部流水、入金、出金、划转 / 互转、调账、对账差异、恢复核对。
 * 当前 tab 记在网址 ?tab=（刷新、返回都在原处）；没有权限的 tab 不显示；对账差异、恢复核对是去现有页面的链接（/funds/recon、/funds/restore-check）。
 */
export type FundsTab = 'all' | 'deposit' | 'withdraw' | 'transfer' | 'adjust' | 'recon' | 'restore';

export function FundsPage() {
  const me = useMe();
  const { t } = useTranslation();
  const [sp] = useSearchParams();
  const zj01 = can(me, 'ZJ-01');
  const tabs: { key: FundsTab; show: boolean; to?: string }[] = [
    { key: 'all', show: zj01 },
    { key: 'deposit', show: zj01 || can(me, 'ZJ-03') },
    { key: 'withdraw', show: zj01 },
    { key: 'transfer', show: zj01 },
    { key: 'adjust', show: can(me, 'ZJ-07') },
    { key: 'recon', show: can(me, 'ZJ-09'), to: '/funds/recon' },
    { key: 'restore', show: can(me, 'ZJ-06'), to: '/funds/restore-check' },
  ];
  const shown = tabs.filter((x) => x.show);
  const asked = sp.get('tab') as FundsTab | null;
  const tab = shown.find((x) => x.key === asked && !x.to)?.key ?? shown.find((x) => !x.to)?.key;
  return (
    <>
      <PageHead><h1>{t('funds.title')}</h1></PageHead>
      <SubNav>
        <div className="tabs" role="tablist" data-testid="funds-tabs">
          {shown.map((x) => (
            <Link key={x.key} to={x.to ?? `/funds?tab=${x.key}`} role="tab" aria-selected={tab === x.key} className={tab === x.key ? 'on' : ''} data-testid={`funds-tab-${x.key}`}>
              {t(`funds.tab.${x.key}`)}{x.to ? ' →' : ''}
            </Link>
          ))}
        </div>
      </SubNav>
      {tab === 'all' && <FundLedger />}
      {tab === 'deposit' && (
        <>
          {zj01 && <FundLedger deposit />}
          <DepositExceptions canView={can(me, 'ZJ-03')} />
        </>
      )}
      {tab === 'withdraw' && <Withdrawals canView={zj01} />}
      {tab === 'transfer' && <Funds canView={zj01} />}
      {tab === 'adjust' && <Adjustments canView={can(me, 'ZJ-07')} />}
    </>
  );
}

/** 资金第 4 条：MT5 现在按单号查到的那几笔（GET …/same-no-deals） */
interface SameNoDeals {
  id: number;
  txNo: string;
  amount: string;
  duplicate: boolean;
  deals: { ticket: string; profit: string; matches: boolean }[];
  pendingApprovalNo: string | null;
}

/** 因 MT5 同单号多笔转待人工的钱包 ↔ MT5 单（原因开头和后端 SameNoDeals.DUP_REASON 一致） */
export function isDupManual(r: Pick<Row, 'status' | 'type' | 'reason'>): boolean {
  return r.status === 'MANUAL' && (r.type === 'WALLET_TO_MT5' || r.type === 'MT5_TO_WALLET') && (r.reason ?? '').startsWith('MT5 同单号多笔');
}

function Funds({ canView }: { canView: boolean }) {
  const { t } = useTranslation();
  // 按单号找（R-06-27：客户档案"在资金管理打开这张单"跳过来带 ?no=单号；遗留资金 B6-11c ③）：列出这张单（互转连同父单 / 子单），不按时间段筛
  const [params, setParams] = useSearchParams();
  const no = params.get('no') ?? '';
  const me = useMe();
  const [rows, setRows] = useState<Row[]>([]);
  const [total, setTotal] = useState(0);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  // B6-9b 复审 🟡：时间段记 sessionStorage（LB-6），退出登录清掉
  const [span, setSpan] = useSpanState('funds.transfers');
  const [range, setRange] = useState<{ from: string | null; to: string } | null>(null);
  const [error, setError] = useState('');
  const [detail, setDetail] = useState<Row | null>(null);
  const [mark, setMark] = useState<{ row: Row; done: boolean } | null>(null);
  // 资金第 4 条（Amos 01-01 定）：MT5 同单号多笔的待人工单，选金额对得上的一笔提交复核（另一位财务在审批中心通过才记完成，其余几笔转对账差异）
  const [pick, setPick] = useState<Row | null>(null);
  const [deals, setDeals] = useState<SameNoDeals | null>(null);
  const [ticket, setTicket] = useState('');
  const [picked, setPicked] = useState('');

  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    const live = after ? latest.join() : latest.begin();
    // B6-9b 复审 🟡：自定义超过 12 个月先在前端拦，不发请求；不留上一次的行和范围提示
    if (rangeTooLong(span)) {
      setRows([]); setRange(null); setTotal(0); setNext(null);
      setLoading(false); // 在途的旧请求作废了，它的 finally 不再清 loading，这里清
      return;
    }
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      // B6-9 LB-2：默认近 30 天，前端显式发
      const sp = explicitSpanParams(span);
      for (const k of ['span', 'from', 'to'] as const) {
        const v = sp[k];
        if (v) qs.set(k, v);
      }
      if (no) qs.set('no', no);
      if (after) qs.set('after', after);
      const q = `/api/admin/funds/transfers?${qs.toString()}`;
      const p = await api<Page>(q);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setRange(rangeOf(p));
      setTotal(p.total);
      setNext(p.next);
    } catch (e) {
      // B6-9b 复审 🟡：第一页出错时不留上一次的行和范围提示（不然看着像这个时间段的结果）；"加载更多"出错保留已经显示的
      if (!live()) return;
      if (!after) { setRows([]); setRange(null); setTotal(0); setNext(null); }
      setError(errorText(t, e, 'funds'));
    } finally {
      if (live()) setLoading(false);
    }
  }, [t, canView, span, no, latest]);

  useEffect(() => { void load(); }, [load]);

  const open = async (r: Row) => {
    try {
      setDetail(await api<Row>(`${URL}/${r.id}`));
    } catch (e) {
      setError(errorText(t, e, 'funds'));
    }
  };

  const doMark = async (reason: string) => {
    if (!mark) return;
    const path = `${URL}/${mark.row.id}/${mark.done ? 'mark-done' : 'mark-failed'}`;
    await api(path, { reason, confirm: true });
    setMark(null);
    await load();
  };

  const openPick = async (r: Row) => {
    setPick(r); setDeals(null); setTicket(''); setPicked('');
    try {
      setDeals(await api<SameNoDeals>(`${URL}/${r.id}/same-no-deals`));
    } catch (e) {
      setPick(null);
      setError(errorText(t, e, 'funds'));
    }
  };

  const doPick = async (reason: string) => {
    if (!pick) return;
    const res = await api<{ approvalNo: string }>(`${URL}/${pick.id}/pick-deal`, { ticket, reason, confirm: true });
    setPick(null);
    setPicked(res.approvalNo);
    await load();
  };

  const cols = [
    { title: t('funds.customer'), key: 'cust', render: (_: unknown, r: Row) => `${r.customerNo}${r.customerName ? ` · ${r.customerName}` : ''}` },
    { title: t('funds.typeLabel'), key: 'type', render: (_: unknown, r: Row) => t(`funds.type.${r.type}`, { defaultValue: r.type }) },
    { title: t('funds.amount'), dataIndex: 'amount', key: 'amount', className: 'num' },
    { title: t('funds.login'), dataIndex: 'login', key: 'login' },
    { title: t('funds.toLogin'), key: 'toLogin', render: (_: unknown, r: Row) => r.toLogin ?? '—' },
    { title: t('funds.statusLabel'), key: 'status', render: (_: unknown, r: Row) => <Tag>{t(`funds.status.${r.status}`, { defaultValue: r.status })}</Tag> },
    { title: t('funds.createdAt'), key: 'createdAt', render: (_: unknown, r: Row) => at(r.createdAt) },
    { title: '', key: 'act', render: (_: unknown, r: Row) => (
      <span>
        <Button size="small" type="link" onClick={() => void open(r)}>{t('funds.detail')}</Button>
        {/* crm-transfer-child-manual#1：互转子单待人工也能标（父单按两段结果推进）；父单不能人工改 */}
        {can(me, 'ZJ-04') && r.status === 'MANUAL' && (r.type === 'WALLET_TO_MT5' || r.type === 'MT5_TO_WALLET' || r.type === 'TRANSFER_CHILD') && (
          <>
            <Button size="small" type="link" onClick={() => setMark({ row: r, done: true })}>{t('funds.markDone')}</Button>
            <Button size="small" type="link" danger onClick={() => setMark({ row: r, done: false })}>{t('funds.markFailed')}</Button>
          </>
        )}
        {can(me, 'ZJ-04') && isDupManual(r) && (
          <Button size="small" type="link" data-testid="pick-deal" onClick={() => void openPick(r)}>{t('funds.pickDeal.open')}</Button>
        )}
      </span>
    ) },
  ];

  return (
    <>
      <h2>{t('funds.listTitle')}</h2>
      <Space wrap style={{ marginBottom: 12 }}>
        {!no && <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />}
        {no && (
          <Tag closable data-testid="funds-no" onClose={() => setParams((old) => { const n = new URLSearchParams(old); n.delete('no'); return n; })}>
            {t('funds.byNo', { no })}
          </Tag>
        )}
      </Space>
      {range && !no && <RangeHint {...range} />}
      {rangeTooLong(span) && <RangeTooLong />}
      {error && <Alert type="error" showIcon message={error} />}
      {picked && <Alert type="success" showIcon closable onClose={() => setPicked('')} data-testid="pick-deal-sent" message={t('funds.pickDeal.sent', { no: picked })} />}
      {/* 没有行时不显示表头：max-content 下空表的表头被挤成 40px 一格（B6-9b 空状态排版用例第一次跑发现），只留空状态说明 */}
      <Table<Row> rowKey="id" size="small" locale={{ emptyText: <ListEmpty filtered={spanFiltered(span)} title={t('funds.emptyTransfers')} desc="" onClear={() => { setSpan({}); }} timed /> }} loading={loading} dataSource={rows} columns={cols} pagination={false} scroll={{ x: 'max-content' }} showHeader={rows.length > 0} />
      <div className="dl-foot">
        <span>{t('funds.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('funds.more')}</Button>}
      </div>
      <Modal open={!!detail} title={t('funds.detail')} footer={null} onCancel={() => setDetail(null)}>
        {detail && <FieldList testId="fund-detail" fields={transferFields(t, detail as unknown as Record<string, unknown>)} />}
      </Modal>
      <ReasonModal
        open={!!mark}
        title={mark?.done ? t('funds.markDone') : t('funds.markFailed')}
        warn={mark?.done ? t('funds.warnDone') : t('funds.warnFailed')}
        okText={t('funds.confirm')}
        onCancel={() => setMark(null)}
        onOk={doMark}
        danger={!mark?.done}
      />
      <ReasonModal
        open={!!pick && !!deals}
        title={t('funds.pickDeal.title')}
        warn={t('funds.pickDeal.warn')}
        okText={t('funds.pickDeal.submit')}
        onCancel={() => setPick(null)}
        onOk={doPick}
        danger={false}
        check={() => (ticket ? '' : t('funds.pickDeal.needTicket'))}
      >
        {deals && (
          <div data-testid="pick-deal-list" style={{ marginBottom: 12 }}>
            <Typography.Paragraph>{t('funds.pickDeal.order', { no: deals.txNo, amount: deals.amount })}</Typography.Paragraph>
            {!deals.duplicate && <Alert type="warning" showIcon message={t('funds.pickDeal.notDup')} />}
            {deals.pendingApprovalNo && <Alert type="warning" showIcon message={t('funds.pickDeal.pending', { no: deals.pendingApprovalNo })} />}
            <Radio.Group value={ticket} onChange={(e) => setTicket(e.target.value as string)}>
              <Space direction="vertical">
                {deals.deals.map((d) => (
                  <Radio key={d.ticket} value={d.ticket} disabled={!d.matches}>
                    {t('funds.pickDeal.deal', { ticket: d.ticket, profit: d.profit })}{!d.matches && ` · ${t('funds.pickDeal.noMatch')}`}
                  </Radio>
                ))}
              </Space>
            </Radio.Group>
          </div>
        )}
      </ReasonModal>
    </>
  );
}
