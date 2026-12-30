import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { Alert, Button, Card, Input, Select, Space } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { useMe } from '../auth/me';
import { PageHead } from '../components/PageHead';
import { NotFoundPage } from './PlaceholderPage';

/**
 * 模拟入金 / 交易（仅测试环境；crm-sim-console#1）：测试经理（超管）自己点，不再找 Amos 上服务器执行 sudo crm topup-sim / demo-trade。
 * 后端 crm-app 经 compose 内网调 mt5-sim 的 /sim/ 控制接口；参数核对、提示原文和命令行一致（后端管，这里原样显示后端的话）。
 * 只在后端说可用（/api/admin/me 的 simConsole：非生产 + 超管）时有菜单；直接输网址进来、不可用的显示"页面不存在"。
 * 每块一个操作，结果（成功没有、给人看的结果、模拟器回的原文）显示在那一块下面。改数据的按钮在请求回来之前不能再点（防止连点入两笔金）。
 */

/** 后端每次操作的回复 */
export interface SimResult {
  ok: boolean;
  text: string;
  simStatus: number | null;
  raw: string | null;
}

type Op = 'status' | 'deposit' | 'trade' | 'replay' | 'pause' | 'view' | 'deal';

const BASE = '/api/admin/sim-console';

function Result({ op, r, err }: { op: Op; r?: SimResult; err?: string }) {
  const { t } = useTranslation();
  if (err) return <Alert type="error" showIcon message={err} style={{ marginTop: 12 }} data-testid={`sim-con-${op}-error`} />;
  if (!r) return null;
  return (
    <div style={{ marginTop: 12 }} data-testid={`sim-con-${op}-result`}>
      <Alert
        type={r.ok ? 'success' : 'error'}
        showIcon
        message={r.ok ? t('simCon.ok') : t('simCon.failed')}
        description={<pre style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-all', margin: 0, fontFamily: 'inherit' }} data-testid={`sim-con-${op}-text`}>{r.text}</pre>}
      />
      {r.raw && (
        <details style={{ marginTop: 6 }}>
          <summary>
            {t('simCon.raw')}
            {r.simStatus != null && `（${t('simCon.simStatus', { n: r.simStatus })}）`}
          </summary>
          <pre style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-all', margin: '6px 0 0', fontSize: 12 }} data-testid={`sim-con-${op}-raw`}>{r.raw}</pre>
        </details>
      )}
    </div>
  );
}

function Field({ label, children }: { label: string; children: ReactNode }) {
  return (
    <label style={{ display: 'flex', flexDirection: 'column', gap: 4, minWidth: 140 }}>
      <span>{label}</span>
      {children}
    </label>
  );
}

export function SimConsolePage() {
  const { t } = useTranslation();
  const me = useMe();
  const allowed = !!me?.simConsole;
  const [busy, setBusy] = useState<Op | null>(null);
  const [results, setResults] = useState<Partial<Record<Op, SimResult>>>({});
  const [errors, setErrors] = useState<Partial<Record<Op, string>>>({});
  const busyRef = useRef<Op | null>(null);
  const alive = useRef(true);
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
    };
  }, []);

  const [customerNo, setCustomerNo] = useState('');
  const [amount, setAmount] = useState('');
  const [chain, setChain] = useState('TRC20');
  const [target, setTarget] = useState('');
  const [symbol, setSymbol] = useState('EURUSD');
  const [lots, setLots] = useState('0.10');
  const [profit, setProfit] = useState('25.00');
  const [holdLots, setHoldLots] = useState('0.10');
  const [eventId, setEventId] = useState('');
  const [replayAmount, setReplayAmount] = useState('');
  const [viewDeal, setViewDeal] = useState('');
  const [deal, setDeal] = useState('');
  const [dealLots, setDealLots] = useState('');

  /** 同一时间只做一件事：上一件没回来时别的按钮也不能点（模拟器的操作有先后，例如暂停后再入金） */
  const run = useCallback(
    async (op: Op, call: () => Promise<SimResult>) => {
      if (busyRef.current) return;
      busyRef.current = op;
      setBusy(op);
      setErrors((e) => ({ ...e, [op]: undefined }));
      try {
        const r = await call();
        if (alive.current) setResults((x) => ({ ...x, [op]: r }));
      } catch (e) {
        if (alive.current) {
          setResults((x) => ({ ...x, [op]: undefined }));
          setErrors((x) => ({ ...x, [op]: errorText(t, e) }));
        }
      } finally {
        busyRef.current = null;
        if (alive.current) setBusy(null);
      }
    },
    [t],
  );

  useEffect(() => {
    if (allowed) void run('status', () => api<SimResult>(BASE));
  }, [allowed, run]);

  if (!allowed) return <NotFoundPage />;

  const btn = (op: Op, label: string, onClick: () => void, extra: { danger?: boolean; testid?: string } = {}) => (
    <Button type="primary" danger={extra.danger} disabled={busy !== null} aria-busy={busy === op} data-testid={extra.testid ?? `sim-con-${op}`} onClick={onClick}>
      {label}
    </Button>
  );

  return (
    <div data-testid="sim-console">
      <PageHead className="ph">
        <h1>{t('simCon.title')}</h1>
      </PageHead>
      <Alert type="warning" showIcon style={{ marginBottom: 12 }} message={t('simCon.notice')} />

      <Card size="small" title={t('simCon.statusTitle')} style={{ marginBottom: 12 }} data-testid="sim-con-status-card"
        extra={<Button size="small" disabled={busy !== null} aria-busy={busy === 'status'} data-testid="sim-con-status" onClick={() => void run('status', () => api<SimResult>(BASE))}>{t('simCon.refresh')}</Button>}>
        <Result op="status" r={results.status} err={errors.status} />
      </Card>

      <Card size="small" title={t('simCon.depositTitle')} style={{ marginBottom: 12 }} data-testid="sim-con-deposit-card">
        <div className="hint" style={{ marginBottom: 8 }}>{t('simCon.depositHint')}</div>
        <Space wrap align="end">
          <Field label={t('simCon.customerNo')}>
            <Input value={customerNo} maxLength={40} placeholder={t('simCon.customerNoPh')} aria-label={t('simCon.customerNo')} data-testid="sim-con-deposit-no"
              onChange={(e) => setCustomerNo(e.target.value)} style={{ width: 260 }} />
          </Field>
          <Field label={t('simCon.amount')}>
            <Input value={amount} maxLength={20} inputMode="decimal" aria-label={t('simCon.amount')} data-testid="sim-con-deposit-amount" onChange={(e) => setAmount(e.target.value)} />
          </Field>
          <Field label={t('simCon.chain')}>
            <Select value={chain} onChange={setChain} aria-label={t('simCon.chain')} data-testid="sim-con-deposit-chain" style={{ width: 120 }}
              options={['TRC20', 'ERC20', 'BSC'].map((c) => ({ value: c, label: c }))} />
          </Field>
          {btn('deposit', t('simCon.deposit'), () => void run('deposit', () => api<SimResult>(`${BASE}/deposit`, { customerNo, amount, chain })))}
        </Space>
        <Result op="deposit" r={results.deposit} err={errors.deposit} />
      </Card>

      <Card size="small" title={t('simCon.tradeTitle')} style={{ marginBottom: 12 }} data-testid="sim-con-trade-card">
        <div className="hint" style={{ marginBottom: 8 }}>{t('simCon.tradeHint')}</div>
        <Space wrap align="end">
          <Field label={t('simCon.target')}>
            <Input value={target} maxLength={40} placeholder={t('simCon.targetPh')} aria-label={t('simCon.target')} data-testid="sim-con-trade-target"
              onChange={(e) => setTarget(e.target.value)} style={{ width: 260 }} />
          </Field>
          <Field label={t('simCon.symbol')}>
            <Input value={symbol} maxLength={32} aria-label={t('simCon.symbol')} data-testid="sim-con-trade-symbol" onChange={(e) => setSymbol(e.target.value)} />
          </Field>
          <Field label={t('simCon.lots')}>
            <Input value={lots} maxLength={10} inputMode="decimal" aria-label={t('simCon.lots')} data-testid="sim-con-trade-lots" onChange={(e) => setLots(e.target.value)} />
          </Field>
          <Field label={t('simCon.profit')}>
            <Input value={profit} maxLength={12} aria-label={t('simCon.profit')} data-testid="sim-con-trade-profit" onChange={(e) => setProfit(e.target.value)} />
          </Field>
          <Field label={t('simCon.holdLots')}>
            <Input value={holdLots} maxLength={10} inputMode="decimal" aria-label={t('simCon.holdLots')} data-testid="sim-con-trade-hold" onChange={(e) => setHoldLots(e.target.value)} />
          </Field>
          {btn('trade', t('simCon.trade'), () => void run('trade', () => api<SimResult>(`${BASE}/trade`, { target, symbol, lots, profit, holdLots })))}
        </Space>
        <Result op="trade" r={results.trade} err={errors.trade} />
      </Card>

      <Card size="small" title={t('simCon.replayTitle')} style={{ marginBottom: 12 }} data-testid="sim-con-replay-card">
        <div className="hint" style={{ marginBottom: 8 }}>{t('simCon.replayHint')}</div>
        <Space wrap align="end">
          <Field label={t('simCon.eventId')}>
            <Input value={eventId} maxLength={80} placeholder={t('simCon.eventIdPh')} aria-label={t('simCon.eventId')} data-testid="sim-con-replay-event"
              onChange={(e) => setEventId(e.target.value)} style={{ width: 260 }} />
          </Field>
          <Field label={t('simCon.replayAmount')}>
            <Input value={replayAmount} maxLength={20} inputMode="decimal" aria-label={t('simCon.replayAmount')} data-testid="sim-con-replay-amount"
              onChange={(e) => setReplayAmount(e.target.value)} />
          </Field>
          {btn('replay', t('simCon.replay'), () =>
            void run('replay', () => api<SimResult>(`${BASE}/replay`, replayAmount.trim() ? { eventId, amount: replayAmount } : { eventId })),
          )}
        </Space>
        <Result op="replay" r={results.replay} err={errors.replay} />
      </Card>

      <Card size="small" title={t('simCon.pauseTitle')} style={{ marginBottom: 12 }} data-testid="sim-con-pause-card">
        <div className="hint" style={{ marginBottom: 8 }}>{t('simCon.pauseHint')}</div>
        <Space wrap>
          {btn('pause', t('simCon.pause'), () => void run('pause', () => api<SimResult>(`${BASE}/pause`, { paused: true })), { danger: true, testid: 'sim-con-pause-on' })}
          {btn('pause', t('simCon.resume'), () => void run('pause', () => api<SimResult>(`${BASE}/pause`, { paused: false })), { testid: 'sim-con-pause-off' })}
        </Space>
        <Result op="pause" r={results.pause} err={errors.pause} />
      </Card>

      <Card size="small" title={t('simCon.viewTitle')} style={{ marginBottom: 12 }} data-testid="sim-con-view-card">
        <div className="hint" style={{ marginBottom: 8 }}>{t('simCon.viewHint')}</div>
        <Space wrap align="end">
          <Field label={t('simCon.deal')}>
            <Input value={viewDeal} maxLength={20} inputMode="numeric" aria-label={t('simCon.viewDeal')} data-testid="sim-con-view-no" onChange={(e) => setViewDeal(e.target.value)} />
          </Field>
          {/* 没填时发 0：后端按成交号格式拒，显示和改手数同一句提示（空路径会落到别的映射上） */}
          {btn('view', t('simCon.viewSubmit'), () => void run('view', () => api<SimResult>(`${BASE}/deals/${encodeURIComponent(viewDeal.trim() || '0')}`)))}
        </Space>
        <Result op="view" r={results.view} err={errors.view} />
      </Card>

      <Card size="small" title={t('simCon.dealTitle')} style={{ marginBottom: 12 }} data-testid="sim-con-deal-card">
        <div className="hint" style={{ marginBottom: 8 }}>{t('simCon.dealHint')}</div>
        <Space wrap align="end">
          <Field label={t('simCon.deal')}>
            <Input value={deal} maxLength={20} inputMode="numeric" aria-label={t('simCon.deal')} data-testid="sim-con-deal-no" onChange={(e) => setDeal(e.target.value)} />
          </Field>
          <Field label={t('simCon.dealLots')}>
            <Input value={dealLots} maxLength={10} inputMode="decimal" aria-label={t('simCon.dealLots')} data-testid="sim-con-deal-lots" onChange={(e) => setDealLots(e.target.value)} />
          </Field>
          {btn('deal', t('simCon.dealSubmit'), () => void run('deal', () => api<SimResult>(`${BASE}/deal-lots`, { deal, lots: dealLots })))}
        </Space>
        <Result op="deal" r={results.deal} err={errors.deal} />
      </Card>
    </div>
  );
}
