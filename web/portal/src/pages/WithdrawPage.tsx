import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Card, Form, Input, Select, Skeleton, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api, cooldownSeconds, errorText, waitMinutes } from '../api';
import { useSession } from '../session';
import { PageHead } from '../components/PageHead';
import { tronChecksumOk } from '../tronAddress';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 门户 › 资金 · 出金（第 4 批 B4-1）。只调 /api/portal/withdrawals 下五个接口；
 * 页面不显示出金单号 / 自增 id / TopUP 付款编号，客户用请求编号认单（C162、Q6 A）。
 */
interface Row {
  requestId: string;
  status: string;
  statusText: string;
  chain: string;
  address: string;
  amount: string | number;
  fee: string | number;
  currency: string;
  txHash: string | null;
  createdAt: string;
  sentAt: string | null;
  cancellable?: boolean;
}

interface Quote {
  chain: string;
  available: string | number;
  min: string | number;
  max: string | number;
  fee: string | number;
  currency: string;
}

const CHAINS = ['TRC20', 'ERC20', 'BSC'];
/** 地址格式（和后端 WithdrawalPayoutService.validateAddress 一致）：前端先拦，不让填错的提交发到服务器（crm-regression-fix-a#1 X11） */
const ADDRESS_RE: Record<string, RegExp> = {
  TRC20: /^T[1-9A-HJ-NP-Za-km-z]{33}$/,
  ERC20: /^0x[0-9a-fA-F]{40}$/,
  BSC: /^0x[0-9a-fA-F]{40}$/,
};
/** 金额只收"数字 + 最多两位小数"；0、负数、文字都不改写成别的数，直接提示（以前输入框把 0 / 负数改成 0.01、不提示） */
const AMOUNT_RE = /^\d+(\.\d+)?$/;

/**
 * 校验过的金额原文规范成两位小数再发（#263 审查 🟡4：不经 Number 转一圈，大数不丢精度）：去掉整数部分多余的前导 0，小数补足两位。
 * 调用前已保证是"数字 + 可选小数、小数最多两位"
 */
export function twoDecimals(raw: string): string {
  const [int, frac = ''] = raw.split('.');
  return `${int.replace(/^0+(?=\d)/, '')}.${frac.padEnd(2, '0')}`;
}
/** 提交后等后端确认的上限；超时不能当失败让客户再提一笔（AC-05-08）。 */
const SUBMIT_TIMEOUT_MS = 10_000;

function newRequestId(): string {
  try {
    return crypto.randomUUID();
  } catch {
    return `wd-${Date.now()}-${Math.random().toString(36).slice(2)}`;
  }
}

function money(v: string | number | null | undefined): string {
  if (v == null || v === '') return '—';
  const n = Number(v);
  return Number.isFinite(n) ? n.toFixed(2) : String(v);
}

function when(v: string | null | undefined): string {
  if (!v) return '—';
  return v.replace('T', ' ').replace(/\.\d+$/, '').slice(0, 19);
}

function maskAddress(v: string): string {
  return v.length > 14 ? `${v.slice(0, 7)}…${v.slice(-6)}` : v;
}

export function WithdrawPage() {
  const { t } = useTranslation();
  const { state } = useSession();
  const [chain, setChain] = useState('TRC20');
  const [address, setAddress] = useState('');
  const [amount, setAmount] = useState('');
  const [code, setCode] = useState('');
  const [requestId, setRequestId] = useState(newRequestId);
  const [quote, setQuote] = useState<Quote | null>(null);
  const [quoteError, setQuoteError] = useState('');
  const [busy, setBusy] = useState(false);
  const [sending, setSending] = useState(false);
  const [seconds, setSeconds] = useState(0);
  const [notice, setNotice] = useState<{ kind: 'ok' | 'warn' | 'error'; text: string } | null>(null);
  const [rows, setRows] = useState<Row[]>([]);
  const [historyError, setHistoryError] = useState('');

  // crm-latest-request#2：刷新连着发时（操作后刷新、轮询）只认最后一次
  const latest = useLatestRequest();
  const loadHistory = useCallback(() => {
    const live = latest.begin();
    api<{ items: Row[] }>('/api/portal/withdrawals')
      .then((r) => { if (!live()) return; setRows(r.items ?? []); setHistoryError(''); })
      .catch((e: unknown) => { if (live()) setHistoryError(errorText(t, e)); });
  }, [t, latest]);

  useEffect(() => { void loadHistory(); }, [loadHistory]);

  useEffect(() => {
    setQuote(null);
    setQuoteError('');
    // crm-latest-request#2：连着切网络时，上一个网络的手续费报价后回来不显示在这个网络下
    let live = true;
    api<Quote>(`/api/portal/withdrawals/quote?chain=${chain}`)
      .then((v) => { if (live) setQuote(v); })
      .catch((e: unknown) => { if (live) setQuoteError(errorText(t, e)); });
    return () => { live = false; };
  }, [chain, t]);

  useEffect(() => {
    if (seconds <= 0) return;
    const id = window.setTimeout(() => setSeconds((s) => Math.max(0, s - 1)), 1000);
    return () => window.clearTimeout(id);
  }, [seconds]);

  if (state.kind !== 'in') return null;

  const sendCode = async () => {
    setSending(true);
    setNotice(null);
    try {
      await api('/api/portal/auth/code', { purpose: 'withdraw' });
      setSeconds(60);
      setNotice({ kind: 'ok', text: t('wd.codeSent') });
    } catch (e: unknown) {
      const wait = cooldownSeconds(e);
      if (wait > 0) setSeconds(wait);
      setNotice({ kind: 'error', text: errorText(t, e, 'code') });
    } finally {
      setSending(false);
    }
  };

  const submit = async () => {
    setNotice(null);
    if (!address.trim()) return setNotice({ kind: 'error', text: t('wd.needAddress') });
    if (!(ADDRESS_RE[chain] ?? /^$/).test(address.trim())) return setNotice({ kind: 'error', text: t('wd.addressFormat', { chain }) });
    // 字符对、长度对，但校验位对不上（抄错一位）：前端也拦（crm-a-batch#3#2，和后端同一个算法）
    if (chain === 'TRC20' && !tronChecksumOk(address.trim())) return setNotice({ kind: 'error', text: t('wd.addressFormat', { chain }) });
    const raw = amount.trim();
    if (!AMOUNT_RE.test(raw) || !(Number(raw) > 0)) return setNotice({ kind: 'error', text: t('wd.needAmount') });
    if ((raw.split('.')[1] ?? '').length > 2) return setNotice({ kind: 'error', text: t('wd.amountDecimals') });
    const value = Number(raw);
    if (quote && value < Number(quote.min)) return setNotice({ kind: 'error', text: t('wd.belowMin', { min: money(quote.min) }) });
    if (quote && value > Number(quote.max)) return setNotice({ kind: 'error', text: t('wd.overMax', { max: money(quote.max) }) });
    if (quote && value > Number(quote.available)) return setNotice({ kind: 'error', text: t('wd.overAvailable', { available: money(quote.available) }) });
    if (!code.trim()) return setNotice({ kind: 'error', text: t('wd.needCode') });
    setBusy(true);
    const controller = new AbortController();
    const timeout = window.setTimeout(() => controller.abort(), SUBMIT_TIMEOUT_MS);
    try {
      const r = await api<Row>('/api/portal/withdrawals', {
        chain, address: address.trim(), amount: twoDecimals(raw), code: code.trim(), requestId,
      }, { signal: controller.signal });
      setNotice({ kind: 'warn', text: r.status === 'DONE' ? t('wd.done') : t('wd.processing') });
      setAmount('');
      setCode('');
      setRequestId(newRequestId());
      loadHistory();
    } catch (e: unknown) {
      if (controller.signal.aborted || !(e instanceof ApiError)) {
        // 响应超时 / 网络断：保留同一请求编号，提示结果不明；刷新后记录里按编号查真实状态，绝不自动再提交一笔。
        setNotice({ kind: 'warn', text: t('wd.unknown') });
        loadHistory();
      } else {
        if (e.code === 'REQUEST_ID_USED') setRequestId(newRequestId());
        setNotice({ kind: 'error', text: errorText(t, e) });
      }
    } finally {
      window.clearTimeout(timeout);
      setBusy(false);
    }
  };

  const cancel = async (requestIdToCancel: string) => {
    setNotice(null);
    try {
      await api(`/api/portal/withdrawals/${encodeURIComponent(requestIdToCancel)}/cancel`, {});
      setNotice({ kind: 'ok', text: t('wd.cancelled') });
      loadHistory();
    } catch (e: unknown) {
      setNotice({ kind: 'error', text: errorText(t, e) });
    }
  };

  return (
    <div className="deposit">
      <PageHead><h1>{t('wd.title')}</h1></PageHead>
      <p className="hint">{t('wd.sub')}</p>
      {quoteError && <Alert type="error" showIcon message={quoteError} data-testid="wd-quote-error" />}
      <Card>
        <Space direction="vertical" size={14} style={{ width: '100%' }}>
          {!quote && !quoteError ? <Skeleton active paragraph={{ rows: 1 }} /> : quote && (
            <Alert type="info" showIcon data-testid="wd-quote"
              message={t('wd.availableLine', { available: money(quote.available), min: money(quote.min), max: money(quote.max) })} />
          )}
          <Form layout="vertical" noValidate>
            <Form.Item label={t('wd.chain')}>
              <Select value={chain} onChange={setChain} options={CHAINS.map((c) => ({ value: c, label: c }))} data-testid="wd-chain" />
            </Form.Item>
            <Form.Item label={t('wd.address')} extra={t('wd.addressHint')}>
              <Input value={address} onChange={(e) => setAddress(e.target.value)} placeholder={t('wd.addressPlaceholder')}
                data-testid="wd-address" autoComplete="off" />
            </Form.Item>
            <Form.Item label={t('wd.amount')}>
              <Input value={amount} onChange={(e) => setAmount(e.target.value)} inputMode="decimal" autoComplete="off"
                data-testid="wd-amount" />
            </Form.Item>
            <Form.Item label={t('wd.code')}>
              <Space.Compact style={{ width: '100%' }}>
                <Input value={code} onChange={(e) => setCode(e.target.value)} placeholder={t('wd.codePlaceholder')}
                  data-testid="wd-code" autoComplete="one-time-code" inputMode="numeric" />
                <Button onClick={() => void sendCode()} loading={sending} disabled={sending || seconds > 0} data-testid="wd-send-code">
                  {seconds > 0 ? (waitMinutes(seconds) ? t('wd.resendInMin', { m: waitMinutes(seconds) }) : t('wd.resendIn', { seconds })) : t('wd.sendCode')}
                </Button>
              </Space.Compact>
            </Form.Item>
          </Form>
          <Space>
            <Button type="primary" loading={busy} disabled={busy} onClick={() => void submit()} data-testid="wd-submit">{t('wd.submit')}</Button>
            <Typography.Text type="secondary">{t('wd.requestHint')}</Typography.Text>
          </Space>
          {notice && <Alert type={notice.kind === 'ok' ? 'success' : notice.kind === 'warn' ? 'warning' : 'error'}
            showIcon message={notice.text} data-testid="wd-notice" />}
        </Space>
      </Card>

      <h2>{t('wd.history')}</h2>
      {/* crm-batch-b#1（遗留 资金 B10）：接口回对外状态码（REVIEWING / PAYING / UNCONFIRMED / DONE / PAY_FAILED / REJECTED / CANCELLED / FAILED），不是内部状态名 */}
      {rows.some((r) => r.status === 'UNCONFIRMED') && (
        <Alert type="warning" showIcon message={t('wd.unknown')} data-testid="wd-unknown" />
      )}
      {historyError && <Alert type="error" showIcon message={historyError} />}
      {rows.length === 0 ? <p className="hint">{t('wd.empty')}</p> : (
        <div className="tr-list">
          {rows.map((r) => (
            <Card size="small" key={r.requestId} data-testid="wd-row">
              <div className="tr-row-head">
                <b>{r.chain} · {money(r.amount)} {r.currency}</b>
                <Tag>{t(`wd.status.${r.status}`, { defaultValue: r.statusText })}</Tag>
              </div>
              <div className="hint">{t('wd.toAddress', { address: maskAddress(r.address) })}</div>
              <div className="hint">{t('wd.at', { at: when(r.createdAt) })}</div>
              {r.txHash && <div className="hint wrap-any" data-testid="wd-txhash">{t('wd.txHash', { hash: r.txHash })}</div>}
              {(r.cancellable ?? r.status === 'REVIEWING') && (
                <Button size="small" onClick={() => void cancel(r.requestId)} data-testid="wd-cancel">{t('wd.cancel')}</Button>
              )}
            </Card>
          ))}
        </div>
      )}
    </div>
  );
}
