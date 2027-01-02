import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Input, InputNumber, Modal, Select, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { ReasonModal } from './StaffPage';
import { at } from './CustomerPage';
import { useNarrow } from '../hooks';
import { DEFAULT_SPAN, ListEmpty, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, spanFiltered, useSpanState } from '../components/ListFilters';
import { PageHead } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 资金管理 › 对账差异（第 6 批 B6-3，W⑬-1）：看要 ZJ-09，领取 / 放回 / 认领 / 核实后标已处理 / 发起扣回调账要 ZJ-06。
 * 统计卡和列表由后端一起给（stats 不随状态筛选变）；发现超过 24 小时没处理完的整行标红（等调账的也红），等调账超过 3 天另有标签。
 * 每行能做的操作由后端按类型、状态、是不是我领的算好放在 actions 里，页面只照着显示——资金分支不在前端猜。
 * 扣回调账走已有的调账接口（佣金钱包、扣减、来源"扣回"、带差异编号，金额 = 差异上记的 CRM 佣金，不能改）。
 * 上方是对账批次（#115 审查 🔴1，W⑬-1 第 3 步）：一天一个对账方一张卡（状态、一致 / 差异 / 未处理条数、对完的时刻、失败原因），
 * 点"看这一批的差异"→ 下方差异按对账日 + 对账方筛（day + party），可清掉。窄屏（≤ 860px）差异列表一条一张卡片，不横滑。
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

export interface BatchRow {
  serverDay: string;
  party: string;
  status: string;
  matchCount: number | null;
  diffCount: number | null;
  coverageDone: number | null;
  coverageTotal: number | null;
  attempt: number;
  startedAt: string | null;
  endedAt: string | null;
  error: string | null;
  unhandled: number;
}
interface BatchPage { items: BatchRow[]; total: number; size: number; next: string | null }

interface Stats { diffs: number; open: number; overdue: number; waitOver3d: number; waiting: number; done: number }
/** B6-9：按发现时间段查时 stats 另回实际起止（服务器日） */
interface Page { items: DiffRow[]; total: number; size: number; next: string | null; stats: (Stats & { from?: string | null; to?: string }) | Record<string, never> }

const URL = '/api/admin/recon/diffs';
const STATUSES = ['OPEN', 'PROCESSING', 'WAITING_ADJUSTMENT', 'WAITING_REVIEW', 'DONE'];
const PARTIES = ['MT5', 'TOPUP'];
const TYPES = ['MT5_NON_CRM_BALANCE', 'MT5_MISSING', 'CRM_NOT_DONE', 'AMOUNT_MISMATCH', 'DEAL_MISSING', 'VOLUME_MISMATCH', 'DEAL_CONFLICT', 'MT5_DUP_DEAL', 'UNKNOWN_LOGIN', 'TOPUP_MISSING', 'TOPUP_REVERSED', 'TOPUP_AMOUNT_MISMATCH', 'PAYOUT_STATUS_MISMATCH', 'PAYOUT_PAID_AFTER_REFUND'];
/** 从客户主钱包扣回、金额 = 差异上的 CRM 金额的类型（B6-4 冲正、B6-5 出金退回后又付了、B6-6 钱包 → MT5 改判完成）；别的扣回是佣金钱包（B6-3） */
// B7-5：恢复后孤儿付款、孤儿成交（MT5 多加了钱）同样从主钱包扣回、金额 = 差异上的 crm 金额
const MAIN_CLAW = ['TOPUP_REVERSED', 'PAYOUT_PAID_AFTER_REFUND', 'CRM_NOT_DONE', 'RESTORE_ORPHAN_PAYOUT', 'RESTORE_ORPHAN_DEAL'];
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
  // B6-9 LB-2（AC-35-06 L3）：发现时间，默认近 30 天、前端显式发（原来是自己的开始 / 结束日期框、不填就后端默认）
  // B6-9b：时间段记 sessionStorage（LB-6），退出登录清掉
  const [span, setSpan] = useSpanState('recon.diffs');
  const [range, setRange] = useState<{ from: string | null; to: string } | null>(null);
  const [q, setQ] = useState('');
  const [query, setQuery] = useState('');
  const [reasonFor, setReasonFor] = useState<{ row: DiffRow; action: 'acknowledge' | 'close' | 'rejudge' } | null>(null);
  const [claw, setClaw] = useState<DiffRow | null>(null);
  const [makeup, setMakeup] = useState<DiffRow | null>(null);
  /** B6-6 补加（MT5 → 钱包改判完成后）：主钱包加回差异上的 crm 金额，来源 ADD_BACK */
  const [addBack, setAddBack] = useState<DiffRow | null>(null);
  const [addBackReason, setAddBackReason] = useState('');
  const [clawReason, setClawReason] = useState('');
  const [clawAmount, setClawAmount] = useState<number | null>(null);
  const [busy, setBusy] = useState(false);
  const narrow = useNarrow();
  const [batches, setBatches] = useState<BatchRow[]>([]);
  const [batchNext, setBatchNext] = useState<string | null>(null);
  const [batchError, setBatchError] = useState('');
  const [batch, setBatch] = useState<{ day: string; party: string } | null>(null);

  const loadBatches = useCallback(async (after?: string) => {
    if (!canView) return;
    setBatchError('');
    try {
      const qs = new URLSearchParams(); qs.set('size', '10');
      if (after) qs.set('after', after);
      const p = await api<BatchPage>(`/api/admin/recon/batches?${qs.toString()}`);
      setBatches((old) => (after ? [...old, ...p.items] : p.items));
      setBatchNext(p.next);
    } catch (e) { setBatchError(errorText(t, e, 'funds')); }
  }, [t, canView]);
  useEffect(() => { void loadBatches(); }, [loadBatches]);

  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    const live = after ? latest.join() : latest.begin();
    // B6-9b：自定义超过 12 个月先在前端拦，不发请求；不留上一次的行和范围提示（看一批时不带时间段，不拦）
    if (!batch && rangeTooLong(span)) {
      setRows([]); setRange(null); setTotal(0); setNext(null);
      setLoading(false); // 在途的旧请求作废了，它的 finally 不再清 loading，这里清
      return;
    }
    setLoading(true); setError('');
    try {
      const qs = new URLSearchParams(); qs.set('size', '20');
      if (after) qs.set('after', after);
      if (status) qs.set('status', status);
      if (batch) { qs.set('day', batch.day); qs.set('party', batch.party); } else if (party) qs.set('party', party);
      if (type) qs.set('type', type);
      // 从对账批次点进来（day）时按对账日看这一批，不带时间段（后端两个一起给回 400）
      if (!batch) {
        const sp = explicitSpanParams(span);
        for (const k of ['span', 'from', 'to'] as const) {
          const v = sp[k];
          if (v) qs.set(k, v);
        }
      }
      if (query) qs.set('q', query);
      const p = await api<Page>(`/api/admin/recon/diffs?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setStats(p.stats as Partial<Stats>);
      const st = p.stats as { from?: string | null; to?: string };
      setRange(st.to ? { from: st.from ?? null, to: st.to } : null);
      setTotal(p.total); setNext(p.next);
    } catch (e) {
      // B6-9b：第一页出错时不留上一次的行和范围提示；"加载更多"出错保留已经显示的
      if (!live()) return;
      if (!after) { setRows([]); setRange(null); setTotal(0); setNext(null); }
      setError(errorText(t, e, 'funds'));
    } finally { if (live()) setLoading(false); }
  }, [t, canView, status, party, type, span, query, batch, latest]);
  useEffect(() => { void load(); }, [load]);
  // 空状态（LB-8 / B6-9b）：说明只显示所选时间段；有筛选时"没有符合筛选的结果"+ 清除筛选（时间段、状态、对方、类型、搜索一起回默认，看一批的用批次那边的"清掉"）
  const clearFilters = () => { setStatus(undefined); setParty(undefined); setType(undefined); setQ(''); setQuery(''); setSpan({}); };
  const empty = (
    <ListEmpty filtered={!!(status || party || type || query) || (!batch && spanFiltered(span))} title={t('recon.emptyNone')} desc="" onClear={clearFilters} timed={!batch} />
  );

  const act = async (r: DiffRow, action: 'claim' | 'release') => {
    setBusy(true); setError('');
    try {
      await api(`${URL}/${r.id}/${action}`, {});
      await load();
    } catch (e) { setError(errorText(t, e, 'funds')); await load(); } finally { setBusy(false); }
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
    } catch (e) { setError(errorText(t, e, 'funds')); } finally { setBusy(false); }
  };

  const submitAddBack = async () => {
    if (!addBack) return;
    if (!addBackReason.trim()) return setError(t('funds.adjReasonRequired'));
    setBusy(true); setError('');
    try {
      await api('/api/admin/funds/adjustments', {
        customerNo: addBack.customerNo, walletKind: 'MAIN', direction: 'ADD', amount: Math.abs(Number(addBack.crmAmount)), source: 'ADD_BACK',
        reconDiffId: addBack.id, reason: addBackReason.trim(),
      });
      setAddBack(null); setAddBackReason('');
      await load();
    } catch (e) { setError(errorText(t, e, 'funds')); } finally { setBusy(false); }
  };

  /** B6-4 补单入账（按 TopUP 实付）：后端再向 TopUP 查一次这笔到账，一个事务建入金单、入账、通知、差异已处理 */
  const submitMakeup = async () => {
    if (!makeup) return;
    setBusy(true); setError('');
    try {
      await api(`${URL}/${makeup.id}/makeup`, {});
      setMakeup(null);
      await load();
    } catch (e) { setError(errorText(t, e, 'funds')); setMakeup(null); await load(); } finally { setBusy(false); }
  };

  if (!canView) return <Alert type="warning" showIcon message={t('recon.noPerm')} />;

  const statusTag = (r: DiffRow) => (
    <Space size={4} wrap>
      <Tag color={r.status === 'DONE' ? 'green' : r.status === 'WAITING_ADJUSTMENT' || r.status === 'WAITING_REVIEW' ? 'gold' : r.status === 'PROCESSING' ? 'blue' : undefined}>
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
        {r.actions.includes('addBack') && <Button size="small" type="link" onClick={() => { setAddBack(r); setAddBackReason(''); }}>{t('recon.addBack')}</Button>}
        {r.actions.includes('makeup') && <Button size="small" type="link" onClick={() => setMakeup(r)}>{t('recon.makeup')}</Button>}
        {r.actions.includes('rejudge') && <Button size="small" type="link" onClick={() => setReasonFor({ row: r, action: 'rejudge' })}>{t('recon.rejudge')}</Button>}
        {r.actions.includes('close') && <Button size="small" type="link" onClick={() => setReasonFor({ row: r, action: 'close' })}>{t('recon.close')}</Button>}
        {r.actions.includes('release') && <Button size="small" type="link" disabled={busy} onClick={() => void act(r, 'release')}>{t('recon.release')}</Button>}
      </Space>
    );
  };

  const batchCard = (b: BatchRow) => {
    const picked = batch?.day === b.serverDay && batch.party === b.party;
    return (
      <div className="card au-card recon-batch" data-testid="recon-batch" key={`${b.serverDay}-${b.party}`} aria-current={picked ? 'true' : undefined}>
        <div className="au-card-1">
          <b>{t(`recon.party.${b.party}`, { defaultValue: b.party })} · {b.serverDay}</b>
          <Tag color={b.status === 'DONE' ? 'green' : b.status === 'FAILED' ? 'red' : 'blue'}>{t(`recon.batch.status.${b.status}`, { defaultValue: b.status })}</Tag>
        </div>
        {b.matchCount !== null && <div>{t('recon.batch.counts', { match: b.matchCount, diff: b.diffCount ?? 0 })}</div>}
        <div className={b.unhandled > 0 ? 'recon-batch-open' : 'subtle'}>{t('recon.batch.unhandled', { n: b.unhandled })}</div>
        <div className="subtle">{b.endedAt ? t('recon.batch.endedAt', { at: at(b.endedAt) }) : t('recon.batch.startedAt', { at: at(b.startedAt) })}
          {b.attempt > 1 ? ` · ${t('recon.batch.attempt', { n: b.attempt })}` : ''}</div>
        {b.status === 'FAILED' && b.error && <div className="recon-batch-err">{t('recon.batch.error', { msg: b.error })}</div>}
        {b.status === 'FAILED' && <div className="subtle">{t('recon.batch.rerunHint', { day: b.serverDay })}</div>}
        <div>
          <Button size="small" type={picked ? 'primary' : 'default'} onClick={() => { setBatch({ day: b.serverDay, party: b.party }); setParty(undefined); }}>
            {t('recon.batch.view')}
          </Button>
        </div>
      </div>
    );
  };

  const diffCard = (r: DiffRow) => (
    <div className={`card au-card${r.overdue ? ' row-danger' : ''}`} data-testid="recon-diff-card" key={r.id}>
      <div className="au-card-1"><b>{t(`recon.party.${r.party}`, { defaultValue: r.party })} · {t(`recon.type.${r.type}`, { defaultValue: r.type })}</b>{statusTag(r)}</div>
      <div>{t('recon.refNo')}{t('recon.colon')}{r.refNo}</div>
      {r.detail && <div className="subtle" data-testid="recon-detail">{r.detail}</div>}
      <div className="subtle">{r.serverDay} · {t('recon.foundAt')}{t('recon.colon')}{at(r.foundAt)}</div>
      {r.customerNo && <div>{t('funds.customer')}{t('recon.colon')}{r.customerNo}{r.customerName ? ` · ${r.customerName}` : ''}</div>}
      <div>{t('recon.crmAmount')}{t('recon.colon')}{money(r.crmAmount)} · {t('recon.partyAmount')}{t('recon.colon')}{money(r.partyAmount)}</div>
      {r.claimedBy && <div className="subtle">{t('recon.claimedBy')}{t('recon.colon')}{r.claimedByMe ? t('recon.me') : r.claimedBy}</div>}
      {buttons(r)}
    </div>
  );

  const cols = [
    { title: t('recon.foundAt'), key: 'foundAt', width: 150, render: (_: unknown, r: DiffRow) => at(r.foundAt) },
    { title: t('recon.serverDay'), dataIndex: 'serverDay', key: 'serverDay', width: 110 },
    // crm-deal-conflict#1：差异说明（两边的内容）在类型下面一行，以前列表里看不到
    { title: t('recon.typeLabel'), key: 'type', width: 230, render: (_: unknown, r: DiffRow) => {
      const label = `${t(`recon.party.${r.party}`, { defaultValue: r.party })} · ${t(`recon.type.${r.type}`, { defaultValue: r.type })}`;
      return r.detail ? <><div>{label}</div><div className="subtle" data-testid="recon-detail">{r.detail}</div></> : label;
    } },
    { title: t('recon.refNo'), dataIndex: 'refNo', key: 'refNo', width: 180 },
    { title: t('funds.customer'), key: 'cust', width: 210, render: (_: unknown, r: DiffRow) => (r.customerNo ? `${r.customerNo}${r.customerName ? ` · ${r.customerName}` : ''}` : '—') },
    { title: t('recon.crmAmount'), key: 'crm', width: 110, render: (_: unknown, r: DiffRow) => money(r.crmAmount) },
    { title: t('recon.partyAmount'), key: 'pty', width: 110, render: (_: unknown, r: DiffRow) => money(r.partyAmount) },
    { title: t('funds.statusLabel'), key: 'status', width: 160, render: (_: unknown, r: DiffRow) => statusTag(r) },
    { title: t('recon.claimedBy'), key: 'claimedBy', width: 100, render: (_: unknown, r: DiffRow) => (r.claimedBy ? (r.claimedByMe ? t('recon.me') : r.claimedBy) : '—') },
    // 操作列钉在右边（crm-regression-fix-b 🟡16：1440 宽下表格比卡片宽，最后一列被截在外面、要横滑才看得到）
    { title: '', key: 'act', width: 230, fixed: 'right' as const, render: (_: unknown, r: DiffRow) => buttons(r) },
  ];

  return (
    <>
      <PageHead><h1>{t('recon.title')}</h1></PageHead>
      <p><Link to="/funds">{t('recon.back')}</Link></p>
      <section className="recon-batches" aria-labelledby="recon-batches-h">
        <h2 id="recon-batches-h">{t('recon.batch.title')}</h2>
        {batchError && <Alert type="error" showIcon message={batchError} />}
        {!batchError && batches.length === 0 && <p className="subtle" data-testid="recon-batch-empty">{t('recon.batch.empty')}</p>}
        <div className="recon-batch-grid" data-testid="recon-batches">{batches.map(batchCard)}</div>
        {batchNext && <Button size="small" onClick={() => void loadBatches(batchNext)}>{t('funds.more')}</Button>}
      </section>
      {batch && (
        <p data-testid="recon-batch-filter">
          <Tag color="processing">{t('recon.batch.filter', { day: batch.day, party: t(`recon.party.${batch.party}`, { defaultValue: batch.party }) })}</Tag>
          <Button size="small" type="link" onClick={() => setBatch(null)}>{t('recon.batch.clear')}</Button>
        </p>
      )}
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
        <Select allowClear placeholder={t('recon.partyLabel')} value={batch ? batch.party : party} disabled={!!batch} onChange={setParty} style={{ width: 130 }}
          options={PARTIES.map((v) => ({ value: v, label: t(`recon.party.${v}`) }))} />
        <Select allowClear placeholder={t('recon.typeLabel')} value={type} onChange={setType} style={{ width: 200 }}
          options={TYPES.map((v) => ({ value: v, label: t(`recon.type.${v}`) }))} />
        {!batch && <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />}
        <Input.Search allowClear placeholder={t('recon.q')} value={q} onChange={(e) => setQ(e.target.value)} onSearch={(v) => setQuery(v.trim())} style={{ width: 240 }} />
      </Space>
      {!batch && range && <RangeHint {...range} />}
      {!batch && rangeTooLong(span) && <RangeTooLong />}
      {!batch && <p className="kpi-line">{t('recon.defaultRange')}</p>}
      {error && <Alert type="error" showIcon message={error} />}
      {narrow ? (
        <div className="au-cards" data-testid="recon-diff-cards" aria-busy={loading}>
          {rows.length === 0 && !loading ? empty : rows.map(diffCard)}
        </div>
      ) : (
        <Table<DiffRow> rowKey="id" size="small" loading={loading} dataSource={rows} columns={cols} pagination={false} scroll={{ x: 'max-content' }} tableLayout="fixed"
          rowClassName={(r) => (r.overdue ? 'row-danger' : '')} locale={{ emptyText: empty }} />
      )}
      <div className="dl-foot">
        <span>{t('funds.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('funds.more')}</Button>}
      </div>
      <ReasonModal
        open={!!reasonFor}
        title={t(`recon.${reasonFor?.action ?? 'close'}`)}
        warn={reasonFor?.action === 'acknowledge' ? t('recon.ackWarn', { amount: money(reasonFor.row.partyAmount), ref: reasonFor.row.refNo })
          : reasonFor?.action === 'rejudge' && reasonFor.row.type === 'CRM_NOT_DONE' ? t(reasonFor.row.refNo.startsWith('M2W-') ? 'recon.rejudgeM2wWarn' : 'recon.rejudgeW2mWarn', { ref: reasonFor.row.refNo, amount: money(reasonFor.row.crmAmount), customer: reasonFor.row.customerNo ?? '' })
          : reasonFor?.action === 'rejudge' ? t('recon.rejudgeWarn', { ref: reasonFor.row.refNo, amount: money(reasonFor.row.crmAmount), customer: reasonFor.row.customerNo ?? '' })
            : reasonFor?.row.type === 'RESTORE_ORPHAN_PAYOUT' && !reasonFor.row.customerNo ? t('recon.closeReviewWarn')
              : reasonFor?.row.type === 'DEAL_CONFLICT' ? t('recon.closeWarnDealConflict') : t('recon.closeWarn')}
        okText={t('funds.confirm')}
        onCancel={() => setReasonFor(null)}
        onOk={doReason}
        staleCodes={['DIFF_NOT_MINE', 'DIFF_NOT_OPEN', 'DIFF_METHOD', 'IMPORTER_SELF']}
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
      <Modal open={!!addBack} title={t('recon.addBack')} onCancel={() => setAddBack(null)} onOk={() => void submitAddBack()} okText={t('funds.confirm')} confirmLoading={busy} destroyOnHidden>
        {addBack && (
          <Space direction="vertical" style={{ width: '100%' }} size="middle">
            <Alert type="warning" showIcon message={t('recon.addBackWarn', { customer: addBack.customerNo ?? '', amount: money(addBack.crmAmount), ref: addBack.refNo })} />
            <Input.TextArea rows={3} placeholder={t('funds.adjReason')} value={addBackReason} onChange={(e) => setAddBackReason(e.target.value)} />
          </Space>
        )}
      </Modal>
      <Modal open={!!makeup} title={t('recon.makeup')} onCancel={() => setMakeup(null)} onOk={() => void submitMakeup()} okText={t('funds.confirm')} confirmLoading={busy} destroyOnHidden>
        {makeup && <Alert type="warning" showIcon message={t('recon.makeupWarn', { customer: makeup.customerNo ?? '', amount: money(makeup.partyAmount), ref: makeup.refNo })} />}
      </Modal>
    </>
  );
}
