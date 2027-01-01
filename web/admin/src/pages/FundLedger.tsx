import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Descriptions, Input, Modal, Select, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { Kpis } from '../components/ListBits';
import { DEFAULT_SPAN, ListEmpty, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, spanFiltered, useSpanState } from '../components/ListFilters';
import { at } from './CustomerPage';
import { sysText } from '../lib/sysText';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 资金管理 ›「全部流水」「入金」两个 tab（L2，原型 funds 页；crm-funds-list#1 C、D）：GET /api/admin/funds/ledger（ZJ-01，按客户销售的数据范围）。
 * 全部流水：统计卡（笔数、入金合计、出金合计、净入金 + 按类型）、类型 / 状态 / 日期筛选、关键字（单号、客户、TopUP 单号、MT5 deal）。
 * 入金：同一个接口带 type=DEPOSIT，列 实付 / 入账 / 差额 / TopUP 单号，"同号不同额待财务"打标签；处理还在下面的「入金回调待财务」。
 * 详情按字段显示（不是整段 JSON）。日期默认近 30 天，前端显式发（LB-2）。
 */
export interface LedgerRow {
  id: number;
  txNo: string;
  type: string;
  status: string;
  reversed: boolean;
  customerNo: string;
  customerName: string | null;
  amount: string;
  login: number | null;
  toLogin: number | null;
  chain: string | null;
  topupNo: string | null;
  payoutNo: string | null;
  mt5Deal: string | null;
  reason: string | null;
  paidAmount?: string | null;
  creditedAmount?: string | null;
  diffAmount?: string | null;
  pendingDiff?: number;
  createdAt: string;
}

interface LedgerStats {
  count: number;
  depositSum: string;
  depositCount: number;
  withdrawSum: string;
  withdrawCount: number;
  net: string;
  byType: { type: string; count: number; amount: string }[];
  from?: string | null;
  to?: string;
}

interface LedgerPage {
  items: LedgerRow[];
  total: number;
  next: string | null;
  stats: LedgerStats;
}

/** 类型筛选（互转子单不单列） */
const TYPES = ['DEPOSIT', 'WITHDRAW', 'WALLET_TO_MT5', 'MT5_TO_WALLET', 'TRANSFER_PARENT', 'ADJUSTMENT', 'MT5_BALANCE', 'COMMISSION_IN', 'COMMISSION_WITHDRAW'];
/** 状态筛选（常用的在前：下拉只渲染看得见的几项） */
const STATUSES = ['RECEIVED', 'REVERSED', 'DONE', 'PENDING', 'PROCESSING', 'PAYING', 'WAIT_PAYMENT', 'PAYOUT_UNKNOWN', 'PENDING_FIN_CONFIRM', 'MANUAL', 'UNKNOWN', 'PARTIAL',
  'FAILED', 'REJECTED', 'WITHDRAWN', 'REFUNDED'];
const DEPOSIT_STATUSES = ['RECEIVED', 'REVERSED'];

const money = (v: string | null | undefined) => {
  if (v == null || v === '') return '—';
  const neg = v.startsWith('-');
  const [i, d] = (neg ? v.slice(1) : v).split('.');
  return `${neg ? '-' : ''}${i.replace(/\B(?=(\d{3})+(?!\d))/g, ',')}${d != null ? `.${d}` : ''}`;
};

export function FundLedger({ deposit }: { deposit?: boolean }) {
  const { t, i18n } = useTranslation();
  const [rows, setRows] = useState<LedgerRow[]>([]);
  const [stats, setStats] = useState<LedgerStats | null>(null);
  const [total, setTotal] = useState(0);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [span, setSpan] = useSpanState(deposit ? 'funds.deposits' : 'funds.ledger');
  const [type, setType] = useState<string | undefined>();
  const [status, setStatus] = useState<string | undefined>();
  const [qInput, setQInput] = useState('');
  const [q, setQ] = useState('');
  const [detail, setDetail] = useState<Record<string, unknown> | null>(null);
  const tooLong = rangeTooLong(span);

  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    const live = after ? latest.join() : latest.begin();
    if (tooLong) {
      setRows([]); setStats(null); setTotal(0); setNext(null);
      setLoading(false); // 在途的旧请求作废了，它的 finally 不再清 loading，这里清
      return;
    }
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      const sp = explicitSpanParams(span);
      for (const k of ['span', 'from', 'to'] as const) {
        const v = sp[k];
        if (v) qs.set(k, v);
      }
      if (deposit) qs.set('type', 'DEPOSIT');
      else if (type) qs.set('type', type);
      if (status) qs.set('status', status);
      if (q) qs.set('q', q);
      if (after) qs.set('after', after);
      const p = await api<LedgerPage>(`/api/admin/funds/ledger?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setStats(p.stats);
      setTotal(p.total);
      setNext(p.next);
    } catch (e) {
      if (!live()) return;
      if (!after) { setRows([]); setStats(null); setTotal(0); setNext(null); }
      setError(errorText(t, e, 'funds'));
    } finally {
      if (live()) setLoading(false);
    }
  }, [t, span, type, status, q, deposit, tooLong, latest]);

  useEffect(() => { void load(); }, [load]);

  const open = async (r: LedgerRow) => {
    try {
      setDetail(await api<Record<string, unknown>>(`/api/admin/funds/ledger/${r.id}`));
    } catch (e) {
      setError(errorText(t, e, 'funds'));
    }
  };

  const typeLabel = (v: string) => t(`funds.ledger.type.${v}`, { defaultValue: v });
  const statusTag = (r: { type: string; status: string; reversed: boolean; pendingDiff?: number }) => (
    <Space size={4} wrap>
      <Tag color={r.reversed ? 'red' : r.status === 'DONE' || r.status === 'RECEIVED' ? 'green' : undefined}>
        {r.reversed ? t('funds.ledger.status.REVERSED') : t(`funds.ledger.status.${r.status}`, { defaultValue: r.status })}
      </Tag>
      {r.pendingDiff ? <Tag color="orange" data-testid="ledger-pending-diff">{t('funds.ledger.pendingDiff', { n: r.pendingDiff })}</Tag> : null}
    </Space>
  );
  const cust = (r: LedgerRow) => `${r.customerNo}${r.customerName ? ` · ${r.customerName}` : ''}`;
  const note = (r: LedgerRow) => {
    if (r.type === 'TRANSFER_PARENT') return `${r.login ?? '—'} → ${r.toLogin ?? '—'}`;
    if (r.type === 'WALLET_TO_MT5' || r.type === 'MT5_TO_WALLET') return `MT5 ${r.login ?? '—'}${r.mt5Deal ? ` · deal ${r.mt5Deal}` : ''}`;
    if (r.type === 'DEPOSIT') return [r.chain, r.topupNo].filter(Boolean).join(' · ');
    if (r.type === 'WITHDRAW') return [r.chain, r.payoutNo].filter(Boolean).join(' · ');
    return sysText(r.reason, i18n.language); // 英文界面系统说明翻成英文（crm-regression-fix-b#1 第 3 项）
  };
  const detailBtn = (r: LedgerRow) => <Button size="small" type="link" onClick={() => void open(r)}>{t('funds.detail')}</Button>;
  const cols = deposit
    ? [
        { title: t('funds.txNo'), dataIndex: 'txNo', key: 'txNo', className: 'dl-nowrap' },
        { title: t('funds.customer'), key: 'cust', width: 220, className: 'wrap-any', render: (_: unknown, r: LedgerRow) => cust(r) },
        { title: t('funds.chain'), key: 'chain', render: (_: unknown, r: LedgerRow) => r.chain ?? '—' },
        { title: t('funds.ledger.paid'), key: 'paid', align: 'right' as const, width: 96, className: 'dl-nowrap', render: (_: unknown, r: LedgerRow) => money(r.paidAmount) },
        { title: t('funds.ledger.credited'), key: 'credited', align: 'right' as const, width: 96, className: 'dl-nowrap', render: (_: unknown, r: LedgerRow) => money(r.creditedAmount) },
        { title: t('funds.ledger.diff'), key: 'diff', align: 'right' as const, width: 96, className: 'dl-nowrap', render: (_: unknown, r: LedgerRow) => money(r.diffAmount) },
        { title: t('funds.statusLabel'), key: 'status', render: (_: unknown, r: LedgerRow) => statusTag(r) },
        { title: t('funds.ledger.topupNo'), key: 'topup', render: (_: unknown, r: LedgerRow) => r.topupNo ?? '—' },
        { title: t('funds.createdAt'), key: 'createdAt', className: 'dl-nowrap', render: (_: unknown, r: LedgerRow) => at(r.createdAt) },
        { title: '', key: 'act', fixed: 'right' as const, render: (_: unknown, r: LedgerRow) => detailBtn(r) },
      ]
    : [
        { title: t('funds.txNo'), dataIndex: 'txNo', key: 'txNo', className: 'dl-nowrap' },
        { title: t('funds.typeLabel'), key: 'type', width: 120, className: 'dl-nowrap', render: (_: unknown, r: LedgerRow) => typeLabel(r.type) },
        { title: t('funds.customer'), key: 'cust', width: 220, className: 'wrap-any', render: (_: unknown, r: LedgerRow) => cust(r) },
        { title: t('funds.amount'), key: 'amount', align: 'right' as const, width: 96, className: 'dl-nowrap', render: (_: unknown, r: LedgerRow) => money(r.amount) },
        { title: t('funds.statusLabel'), key: 'status', render: (_: unknown, r: LedgerRow) => statusTag(r) },
        { title: t('funds.createdAt'), key: 'createdAt', className: 'dl-nowrap', render: (_: unknown, r: LedgerRow) => at(r.createdAt) },
        { title: t('funds.ledger.note'), key: 'note', width: 240, className: 'wrap-any', render: (_: unknown, r: LedgerRow) => note(r) },
        { title: '', key: 'act', fixed: 'right' as const, render: (_: unknown, r: LedgerRow) => detailBtn(r) },
      ];
  const filtered = spanFiltered(span) || !!type || !!status || !!q;
  const clear = () => { setSpan({}); setType(undefined); setStatus(undefined); setQ(''); setQInput(''); };

  return (
    <>
      <h2>{deposit ? t('funds.ledger.depositTitle') : t('funds.ledger.allTitle')}</h2>
      {stats && !tooLong && (
        <Kpis items={deposit
          ? [
              { id: 'dep-count', k: t('funds.ledger.count'), v: stats.count.toLocaleString('en-US') },
              { id: 'dep-sum', k: t('funds.ledger.depositSum'), v: money(stats.depositSum), d: t('funds.ledger.depositSumHint', { n: stats.depositCount }) },
            ]
          : [
              { id: 'count', k: t('funds.ledger.count'), v: stats.count.toLocaleString('en-US') },
              { id: 'dep', k: t('funds.ledger.depositSum'), v: money(stats.depositSum), d: t('funds.ledger.depositSumHint', { n: stats.depositCount }) },
              { id: 'wd', k: t('funds.ledger.withdrawSum'), v: money(stats.withdrawSum), d: t('funds.ledger.withdrawSumHint', { n: stats.withdrawCount }) },
              { id: 'net', k: t('funds.ledger.net'), v: money(stats.net), d: t('funds.ledger.netHint') },
            ]} />
      )}
      {!deposit && stats && stats.byType.length > 0 && !tooLong && (
        <p className="hint-inline" data-testid="ledger-by-type">
          {stats.byType.map((b) => `${typeLabel(b.type)} ${b.count} · ${money(b.amount)}`).join('　')}
        </p>
      )}
      <Space wrap style={{ marginBottom: 12 }}>
        <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />
        {!deposit && (
          <Select allowClear placeholder={t('funds.typeLabel')} aria-label={t('funds.typeLabel')} value={type} onChange={setType} style={{ width: 170 }} data-testid="ledger-type"
            options={TYPES.map((v) => ({ value: v, label: typeLabel(v) }))} />
        )}
        <Select allowClear placeholder={t('funds.statusLabel')} aria-label={t('funds.statusLabel')} value={status} onChange={setStatus} style={{ width: 160 }} data-testid="ledger-status"
          options={(deposit ? DEPOSIT_STATUSES : STATUSES).map((v) => ({ value: v, label: t(`funds.ledger.status.${v}`, { defaultValue: v }) }))} />
        <Input.Search allowClear placeholder={t('funds.ledger.search')} aria-label={t('funds.ledger.search')} value={qInput} style={{ width: 280, maxWidth: '100%' }}
          onChange={(e) => { setQInput(e.target.value); if (!e.target.value) setQ(''); }} onSearch={(v) => setQ(v.trim())} data-testid="ledger-search" />
      </Space>
      {stats?.to && !tooLong && <RangeHint from={stats.from ?? null} to={stats.to} />}
      {tooLong && <RangeTooLong />}
      {error && <Alert type="error" showIcon message={error} />}
      <Table<LedgerRow> rowKey="id" size="small" data-testid={deposit ? 'deposit-ledger' : 'ledger'}
        locale={{ emptyText: <ListEmpty filtered={filtered} title={deposit ? t('funds.ledger.emptyDeposit') : t('funds.ledger.empty')} desc="" onClear={clear} timed /> }}
        loading={loading} dataSource={rows} columns={cols} pagination={false} scroll={{ x: 'max-content' }} showHeader={rows.length > 0} />
      <div className="dl-foot">
        <span>{t('funds.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('funds.more')}</Button>}
      </div>
      <Modal open={!!detail} title={t('funds.ledger.detailTitle')} footer={null} width={720} onCancel={() => setDetail(null)}>
        {detail && <LedgerDetail d={detail} typeLabel={typeLabel} />}
      </Modal>
    </>
  );
}

/** 详情按字段（空的不显示）；互转父单带子单 */
function LedgerDetail({ d, typeLabel }: { d: Record<string, unknown>; typeLabel: (v: string) => string }) {
  const { t, i18n } = useTranslation();
  const s = (k: string) => (d[k] == null || d[k] === '' ? null : String(d[k]));
  const fields: [string, string | null][] = [
    ['txNo', s('txNo')],
    ['type', typeLabel(String(d.type))],
    ['status', d.reversed ? t('funds.ledger.status.REVERSED') : t(`funds.ledger.status.${String(d.status)}`, { defaultValue: String(d.status) })],
    ['customer', `${s('customerNo') ?? ''}${s('customerName') ? ` · ${s('customerName')}` : ''}`],
    ['amount', s('amount') && money(s('amount'))],
    ['walletKind', s('walletKind')],
    ['login', s('login')],
    ['toLogin', s('toLogin')],
    ['chain', s('chain')],
    ['address', s('address')],
    ['topupNo', s('topupNo')],
    ['paidAmount', s('paidAmount') && money(s('paidAmount'))],
    ['creditedAmount', s('creditedAmount') && money(s('creditedAmount'))],
    ['diffAmount', s('diffAmount') && money(s('diffAmount'))],
    ['pendingDiff', d.pendingDiff ? String(d.pendingDiff) : null],
    ['payoutNo', s('payoutNo')],
    ['mt5Deal', s('mt5Deal')],
    ['adjDirection', s('adjDirection')],
    ['adjSource', s('adjSource')],
    ['actualAmount', s('actualAmount') && money(s('actualAmount'))],
    ['debtAmount', s('debtAmount') && money(s('debtAmount'))],
    ['source', s('source')],
    ['reason', s('reason') && sysText(s('reason'), i18n.language)],
    ['createdAt', at(s('createdAt'))],
    ['updatedAt', s('updatedAt') && at(s('updatedAt'))],
  ];
  const children = Array.isArray(d.children) ? (d.children as Record<string, unknown>[]) : [];
  return (
    <Space direction="vertical" style={{ width: '100%' }} size="middle" data-testid="ledger-detail">
      <Descriptions size="small" column={1} bordered
        items={fields.filter(([, v]) => v != null && v !== '').map(([k, v]) => ({ key: k, label: t(`funds.ledger.f.${k}`), children: <span className="wrap-any">{v}</span> }))} />
      {children.length > 0 && (
        <Table size="small" rowKey={(r) => String(r.txNo)} pagination={false} dataSource={children} data-testid="ledger-children"
          columns={[
            { title: t('funds.txNo'), dataIndex: 'txNo' },
            { title: t('funds.ledger.f.leg'), dataIndex: 'leg' },
            { title: t('funds.login'), dataIndex: 'login' },
            { title: t('funds.amount'), dataIndex: 'amount', render: (v: unknown) => money(v == null ? null : String(v)) },
            { title: t('funds.statusLabel'), dataIndex: 'status', render: (v: unknown) => t(`funds.ledger.status.${String(v)}`, { defaultValue: String(v) }) },
          ]} />
      )}
    </Space>
  );
}
