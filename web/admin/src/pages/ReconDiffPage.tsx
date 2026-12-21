import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Input, InputNumber, Modal, Select, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { ReasonModal } from './StaffPage';
import { at } from './CustomerPage';

/**
 * 资金管理 › 对账差异（第 6 批 B6-3，W⑬-1）：看要 ZJ-09，领取 / 放回 / 认领 / 核实后标已处理 / 发起扣回调账要 ZJ-06。
 * 统计卡和列表由后端一起给（stats 不随状态筛选变）；发现超过 24 小时没处理完的整行标红（等调账的也红），等调账超过 3 天另有标签。
 * 每行能做的操作由后端按类型、状态、是不是我领的算好放在 actions 里，页面只照着显示——资金分支不在前端猜。
 * 扣回调账走已有的调账接口（佣金钱包、扣减、来源"扣回"、带差异编号，金额 = 差异上记的 CRM 佣金，不能改）。
 */
export interface DiffRow {
  id: number;
  serverDay: string;
  party: string;
  type: string;
  refNo: string;
  customerNo: string | null;
  customerName: string | null;
  crmAmount: string | number | null;
  partyAmount: string | number | null;
  detail: string | null;
  status: string;
  foundAt: string;
  claimedBy: string | null;
  claimedByMe: boolean;
  claimedAt: string | null;
  adjustmentFundTxId: number | null;
  handleMethod: string | null;
  handleReason: string | null;
  handledAt: string | null;
  overdue: boolean;
  waitOver3d: boolean;
  crmVolumeRaw?: number | null;
  partyVolumeRaw?: number | null;
  /** 能扣回时：上限（这个 IB 在这笔拿的佣金）、预填、是不是必须正好是上限（成交被删）；不能扣回为空。扣回对象是差异上的 IB（ib_id），不是交易员 */
  clawback?: { max: string | number; suggested: string | number; exact: boolean } | null;
  actions: string[];
}

interface Stats { diffs: number; open: number; overdue: number; waitOver3d: number; waiting: number; done: number }
interface Page { items: DiffRow[]; total: number; size: number; next: string | null; stats: Stats | Record<string, never> }

const URL = '/api/admin/recon/diffs';
const STATUSES = ['OPEN', 'PROCESSING', 'WAITING_ADJUSTMENT', 'DONE'];
const PARTIES = ['MT5', 'TOPUP'];
const TYPES = ['MT5_NON_CRM_BALANCE', 'MT5_MISSING', 'CRM_NOT_DONE', 'AMOUNT_MISMATCH', 'DEAL_MISSING', 'VOLUME_MISMATCH', 'UNKNOWN_LOGIN', 'TOPUP_MISSING', 'TOPUP_REVERSED', 'TOPUP_AMOUNT_MISMATCH', 'PAYOUT_STATUS_MISMATCH', 'PAYOUT_PAID_AFTER_REFUND'];
/** 从客户主钱包扣回、金额 = 差异上的 CRM 金额的类型（B6-4 冲正、B6-5 出金退回后又付了）；别的扣回是佣金钱包（B6-3） */
const MAIN_CLAW = ['TOPUP_REVERSED', 'PAYOUT_PAID_AFTER_REFUND'];
const STAT_KEYS: (keyof Stats)[] = ['diffs', 'open', 'overdue', 'waitOver3d', 'waiting', 'done'];

const money = (v: string | number | null) => (v === null || v === undefined ? '—' : typeof v === 'number' ? v.toFixed(2) : v);

export function ReconDiffPage() {
  const { t } = useTranslation();
  const me = useMe();
  const canView = can(me, 'ZJ-09');
  const canHandle = can(me, 'ZJ-06');
  const [rows, setRows] = useState<DiffRow[]>([]);
  const [stats, setStats] = useState<Partial<Stats>>({});
  const [total, setTotal] = useState(0);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [status, setStatus] = useState<string | undefined>();
  const [party, setParty] = useState<string | undefined>();
  const [type, setType] = useState<string | undefined>();
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [q, setQ] = useState('');
  const [query, setQuery] = useState('');
  const [reasonFor, setReasonFor] = useState<{ row: DiffRow; action: 'acknowledge' | 'close' | 'rejudge' } | null>(null);
  const [claw, setClaw] = useState<DiffRow | null>(null);
  const [makeup, setMakeup] = useState<DiffRow | null>(null);
  const [clawReason, setClawReason] = useState('');
  const [clawAmount, setClawAmount] = useState<number | null>(null);
  const [busy, setBusy] = useState(false);

  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    setLoading(true); setError('');
    try {
      const qs = new URLSearchParams(); qs.set('size', '20');
      if (after) qs.set('after', after);
      if (status) qs.set('status', status);
      if (party) qs.set('party', party);
      if (type) qs.set('type', type);
      if (from) qs.set('from', from);
      if (to) qs.set('to', to);
      if (query) qs.set('q', query);
      const p = await api<Page>(`/api/admin/recon/diffs?${qs.toString()}`);
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setStats(p.stats as Partial<Stats>);
      setTotal(p.total); setNext(p.next);
    } catch (e) { setError(errorText(t, e)); } finally { setLoading(false); }
  }, [t, canView, status, party, type, from, to, query]);
  useEffect(() => { void load(); }, [load]);

  const act = async (r: DiffRow, action: 'claim' | 'release') => {
    setBusy(true); setError('');
    try {
      await api(`${URL}/${r.id}/${action}`, {});
      await load();
    } catch (e) { setError(errorText(t, e)); await load(); } finally { setBusy(false); }
  };

  const doReason = async (reason: string) => {
    if (!reasonFor) return;
    const { row, action } = reasonFor;
    // 三个接口各写全路径（check-admin-entries 按字面找页面入口）
    const path = action === 'acknowledge' ? `${URL}/${row.id}/acknowledge` : action === 'rejudge' ? `${URL}/${row.id}/rejudge` : `${URL}/${row.id}/close`;
    await api(path, { reason });
    setReasonFor(null);
    await load();
  };

  const submitClaw = async () => {
    if (!claw) return;
    if (!clawReason.trim()) return setError(t('funds.adjReasonRequired'));
    // TopUP 冲正（B6-4）没有佣金扣回规则，上限就是差异上的 crm 入账额
    const maxText = MAIN_CLAW.includes(claw.type) ? claw.crmAmount : (claw.clawback?.max ?? null);
    const max = Number(maxText ?? 0);
    if (!clawAmount || clawAmount <= 0 || clawAmount > max) return setError(t('recon.clawAmountRange', { max: money(maxText) }));
    setBusy(true); setError('');
    try {
      await api('/api/admin/funds/adjustments', {
        // TopUP 冲正从主钱包扣回（B6-4，AC-04-55），成交差异从佣金钱包扣回（B6-3）
        customerNo: claw.customerNo, walletKind: MAIN_CLAW.includes(claw.type) ? 'MAIN' : 'COMMISSION', direction: 'SUBTRACT', amount: clawAmount, source: 'CLAWBACK',
        reconDiffId: claw.id, reason: clawReason.trim(),
      });
      setClaw(null); setClawReason('');
      await load();
    } catch (e) { setError(errorText(t, e)); } finally { setBusy(false); }
  };

  /** B6-4 补单入账（按 TopUP 实付）：后端再向 TopUP 查一次这笔到账，一个事务建入金单、入账、通知、差异已处理 */
  const submitMakeup = async () => {
    if (!makeup) return;
    setBusy(true); setError('');
    try {
      await api(`${URL}/${makeup.id}/makeup`, {});
      setMakeup(null);
      await load();
    } catch (e) { setError(errorText(t, e)); setMakeup(null); await load(); } finally { setBusy(false); }
  };

  if (!canView) return <Alert type="warning" showIcon message={t('recon.noPerm')} />;

  const statusTag = (r: DiffRow) => (
    <Space size={4} wrap>
      <Tag color={r.status === 'DONE' ? 'green' : r.status === 'WAITING_ADJUSTMENT' ? 'gold' : r.status === 'PROCESSING' ? 'blue' : undefined}>
        {t(`recon.status.${r.status}`, { defaultValue: r.status })}
      </Tag>
      {r.overdue && <Tag color="red">{t('recon.overdueTag')}</Tag>}
      {r.waitOver3d && <Tag color="volcano">{t('recon.waitOver3dTag')}</Tag>}
    </Space>
  );

  const buttons = (r: DiffRow) => {
    if (!canHandle) return null;
    return (
      <Space size={0} wrap>
        {r.actions.includes('claim') && <Button size="small" type="link" disabled={busy} onClick={() => void act(r, 'claim')}>{t('recon.claim')}</Button>}
        {r.actions.includes('acknowledge') && <Button size="small" type="link" onClick={() => setReasonFor({ row: r, action: 'acknowledge' })}>{t('recon.acknowledge')}</Button>}
        {r.actions.includes('clawback') && <Button size="small" type="link" danger onClick={() => {
          setClaw(r); setClawReason('');
          setClawAmount(MAIN_CLAW.includes(r.type) ? Number(r.crmAmount) : Number(r.clawback?.suggested ?? 0));
        }}>{t('recon.clawback')}</Button>}
        {r.actions.includes('makeup') && <Button size="small" type="link" onClick={() => setMakeup(r)}>{t('recon.makeup')}</Button>}
        {r.actions.includes('rejudge') && <Button size="small" type="link" onClick={() => setReasonFor({ row: r, action: 'rejudge' })}>{t('recon.rejudge')}</Button>}
        {r.actions.includes('close') && <Button size="small" type="link" onClick={() => setReasonFor({ row: r, action: 'close' })}>{t('recon.close')}</Button>}
        {r.actions.includes('release') && <Button size="small" type="link" disabled={busy} onClick={() => void act(r, 'release')}>{t('recon.release')}</Button>}
      </Space>
    );
  };

  const cols = [
    { title: t('recon.foundAt'), key: 'foundAt', render: (_: unknown, r: DiffRow) => at(r.foundAt) },
    { title: t('recon.serverDay'), dataIndex: 'serverDay', key: 'serverDay' },
    { title: t('recon.typeLabel'), key: 'type', render: (_: unknown, r: DiffRow) => `${t(`recon.party.${r.party}`, { defaultValue: r.party })} · ${t(`recon.type.${r.type}`, { defaultValue: r.type })}` },
    { title: t('recon.refNo'), dataIndex: 'refNo', key: 'refNo' },
    { title: t('funds.customer'), key: 'cust', render: (_: unknown, r: DiffRow) => (r.customerNo ? `${r.customerNo}${r.customerName ? ` · ${r.customerName}` : ''}` : '—') },
    { title: t('recon.crmAmount'), key: 'crm', render: (_: unknown, r: DiffRow) => money(r.crmAmount) },
    { title: t('recon.partyAmount'), key: 'pty', render: (_: unknown, r: DiffRow) => money(r.partyAmount) },
    { title: t('funds.statusLabel'), key: 'status', render: (_: unknown, r: DiffRow) => statusTag(r) },
    { title: t('recon.claimedBy'), key: 'claimedBy', render: (_: unknown, r: DiffRow) => (r.claimedBy ? (r.claimedByMe ? t('recon.me') : r.claimedBy) : '—') },
    { title: '', key: 'act', render: (_: unknown, r: DiffRow) => buttons(r) },
  ];

  return (
    <>
      <h1>{t('recon.title')}</h1>
      <p><Link to="/funds">{t('recon.back')}</Link></p>
      <div className="lstats" data-testid="recon-stats">
        {STAT_KEYS.map((k) => (
          <div className="kpi" key={k}>
            <div className="k">{t(`recon.stats.${k}`)}</div>
            <div className="v" style={k === 'overdue' && (stats[k] ?? 0) > 0 ? { color: 'var(--danger)' } : undefined}>{stats[k] ?? 0}</div>
          </div>
        ))}
      </div>
      <Space wrap style={{ marginBottom: 12 }}>
        <Select allowClear placeholder={t('funds.statusLabel')} value={status} onChange={setStatus} style={{ width: 170 }}
          options={STATUSES.map((v) => ({ value: v, label: t(`recon.status.${v}`) }))} />
        <Select allowClear placeholder={t('recon.partyLabel')} value={party} onChange={setParty} style={{ width: 130 }}
          options={PARTIES.map((v) => ({ value: v, label: t(`recon.party.${v}`) }))} />
        <Select allowClear placeholder={t('recon.typeLabel')} value={type} onChange={setType} style={{ width: 200 }}
          options={TYPES.map((v) => ({ value: v, label: t(`recon.type.${v}`) }))} />
        <Input type="date" aria-label={t('recon.from')} value={from} onChange={(e) => setFrom(e.target.value)} style={{ width: 160 }} />
        <Input type="date" aria-label={t('recon.to')} value={to} onChange={(e) => setTo(e.target.value)} style={{ width: 160 }} />
        <Input.Search allowClear placeholder={t('recon.q')} value={q} onChange={(e) => setQ(e.target.value)} onSearch={(v) => setQuery(v.trim())} style={{ width: 240 }} />
      </Space>
      <p className="kpi-line">{t('recon.defaultRange')}</p>
      {error && <Alert type="error" showIcon message={error} />}
      <Table<DiffRow> rowKey="id" size="small" loading={loading} dataSource={rows} columns={cols} pagination={false} scroll={{ x: 1280 }}
        rowClassName={(r) => (r.overdue ? 'row-danger' : '')} />
      <div className="dl-foot">
        <span>{t('funds.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading}>{t('funds.more')}</Button>}
      </div>
      <ReasonModal
        open={!!reasonFor}
        title={t(`recon.${reasonFor?.action ?? 'close'}`)}
        warn={reasonFor?.action === 'acknowledge' ? t('recon.ackWarn', { amount: money(reasonFor.row.partyAmount), ref: reasonFor.row.refNo })
          : reasonFor?.action === 'rejudge' ? t('recon.rejudgeWarn', { ref: reasonFor.row.refNo, amount: money(reasonFor.row.crmAmount), customer: reasonFor.row.customerNo ?? '' })
            : t('recon.closeWarn')}
        okText={t('funds.confirm')}
        onCancel={() => setReasonFor(null)}
        onOk={doReason}
        staleCodes={['DIFF_NOT_MINE', 'DIFF_NOT_OPEN']}
        onRefresh={() => { setReasonFor(null); void load(); }}
      />
      <Modal open={!!claw} title={t('recon.clawback')} onCancel={() => setClaw(null)} onOk={() => void submitClaw()} okText={t('funds.confirm')} confirmLoading={busy} destroyOnHidden>
        {claw && (
          <Space direction="vertical" style={{ width: '100%' }} size="middle">
            <Alert type="warning" showIcon message={t(MAIN_CLAW.includes(claw.type) ? 'recon.clawMainWarn' : 'recon.clawWarn', { customer: claw.customerNo ?? '', amount: money(clawAmount), ref: claw.refNo })} />
            {claw.clawback && !claw.clawback.exact && (
              <Alert type="info" showIcon message={t('recon.clawVolumeHint', {
                crm: claw.crmVolumeRaw ?? '—', party: claw.partyVolumeRaw ?? '—', paid: money(claw.clawback.max), suggested: money(claw.clawback.suggested),
              })} />
            )}
            <Input aria-label={t('funds.adjCustomerNo')} value={claw.customerNo ?? ''} disabled />
            <InputNumber aria-label={t('funds.amount')} value={clawAmount} min={0.01} max={claw.clawback ? Number(claw.clawback.max) : undefined} precision={2}
              disabled={claw.clawback?.exact ?? true} onChange={setClawAmount} style={{ width: '100%' }} />
            <Input.TextArea rows={3} placeholder={t('funds.adjReason')} value={clawReason} onChange={(e) => setClawReason(e.target.value)} />
          </Space>
        )}
      </Modal>
      <Modal open={!!makeup} title={t('recon.makeup')} onCancel={() => setMakeup(null)} onOk={() => void submitMakeup()} okText={t('funds.confirm')} confirmLoading={busy} destroyOnHidden>
        {makeup && <Alert type="warning" showIcon message={t('recon.makeupWarn', { customer: makeup.customerNo ?? '', amount: money(makeup.partyAmount), ref: makeup.refNo })} />}
      </Modal>
    </>
  );
}
