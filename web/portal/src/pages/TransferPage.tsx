import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Card, Form, InputNumber, Segmented, Select, Skeleton, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api, errorText } from '../api';
import { typeName, useAccounts, type Account } from '../accounts';
import { kycState, useKyc } from '../kyc';
import { useSession } from '../session';
import { LoadError } from './common';
import { PageHead } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 门户 › 资金 · 划转（B3-5 钱包↔MT5；B3-6 账号互转）。
 * 只调 /api/portal/transfers 下四个接口；页面不显示单号 / 自增 id / MT5 组名（C162、ExternalIdLeakContractTest）。
 * 失败原因按后端错误码翻译；M2W 提交前显示最多可转，超过当场拦（R-06-09）。
 */
interface TransferRow {
  type: string;
  status: string;
  login: number | null;
  toLogin?: number | null;
  amount: string | number;
  createdAt: string;
  updatedAt: string;
  /** crm-transfer-child-manual#1：互转第二段财务标失败、钱还冻着等日对账（父单"处理中"）时为 true */
  checking?: boolean;
}

interface MaxView {
  balance: string | number;
  marginFree: string | number;
  inFlight: string | number;
  max: string | number;
}

type Direction = 'WALLET_TO_MT5' | 'MT5_TO_WALLET' | 'ACCOUNT_TO_ACCOUNT';

function newRequestId(): string {
  try {
    return crypto.randomUUID();
  } catch {
    return `tr-${Date.now()}-${Math.random().toString(36).slice(2)}`;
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

export function TransferPage() {
  const { t, i18n } = useTranslation();
  const zh = !i18n.language.toLowerCase().startsWith('en');
  const { state: session } = useSession();
  const { view: kyc, error: kycError, reload: reloadKyc } = useKyc();
  const accounts = useAccounts();
  const [direction, setDirection] = useState<Direction>('WALLET_TO_MT5');
  const [login, setLogin] = useState<number | null>(null);
  const [toLogin, setToLogin] = useState<number | null>(null);
  const [amount, setAmount] = useState<number | null>(null);
  const [requestId, setRequestId] = useState(newRequestId);
  const [max, setMax] = useState<MaxView | null>(null);
  const [maxError, setMaxError] = useState('');
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<{ kind: 'ok' | 'warn' | 'error'; text: string } | null>(null);
  const [rows, setRows] = useState<TransferRow[]>([]);
  const [historyError, setHistoryError] = useState('');

  const approved = kyc != null && kycState(kyc, session.kind === 'in' ? session.me.kycLocked : false) === 'approved';
  const active = (accounts.view?.accounts ?? []).filter((a) => a.status === 'ACTIVE' || a.status == null);
  const selected = active.find((a) => a.login === login) ?? null;

  useEffect(() => {
    if (login == null && active.length > 0) setLogin(active[0].login);
  }, [active, login]);

  // crm-latest-request#2：刷新连着发时（操作后刷新、轮询）只认最后一次
  const latest = useLatestRequest();
  const loadHistory = useCallback(() => {
    const live = latest.begin();
    api<{ items: TransferRow[] }>('/api/portal/transfers')
      .then((r) => { if (!live()) return; setRows(r.items ?? []); setHistoryError(''); })
      .catch((e: unknown) => { if (live()) setHistoryError(errorText(t, e)); });
  }, [t, latest]);

  useEffect(() => { if (approved) loadHistory(); }, [approved, loadHistory]);

  useEffect(() => {
    if (!approved || direction !== 'MT5_TO_WALLET' || login == null) { setMax(null); setMaxError(''); return; }
    setMax(null);
    setMaxError('');
    // crm-latest-request#2：连着换账号时，上一个账号的"最多可转"后回来不显示在这个账号下
    let live = true;
    api<MaxView>(`/api/portal/transfers/max?login=${login}`)
      .then((v) => { if (live) setMax(v); })
      .catch((e: unknown) => { if (live) setMaxError(errorText(t, e)); });
    return () => { live = false; };
  }, [approved, direction, login, t]);

  if (session.kind !== 'in') return null;
  if (kycError) return <LoadError error={kycError} onRetry={reloadKyc} />;
  if (!kyc) return <Skeleton active paragraph={{ rows: 5 }} />;
  if (!accounts.view) {
    return accounts.error ? <LoadError error={accounts.error} onRetry={accounts.reload} /> : <Skeleton active paragraph={{ rows: 5 }} />;
  }
  if (!approved) {
    return (
      <div className="deposit">
        <PageHead><h1>{t('tr.title')}</h1></PageHead>
        <Alert type="warning" showIcon data-testid="tr-need-kyc" message={t('tr.kycTitle')} description={t('tr.kycHint')} />
      </div>
    );
  }
  const submit = async () => {
    setNotice(null);
    if (login == null) return setNotice({ kind: 'error', text: t('tr.needAccount') });
    if (direction === 'ACCOUNT_TO_ACCOUNT' && toLogin == null) return setNotice({ kind: 'error', text: t('tr.needToAccount') });
    if (direction === 'ACCOUNT_TO_ACCOUNT' && toLogin === login) return setNotice({ kind: 'error', text: t('tr.sameAccount') });
    if (amount == null || !(amount > 0)) return setNotice({ kind: 'error', text: t('tr.needAmount') });
    if (direction === 'MT5_TO_WALLET' && max != null && amount > Number(max.max)) {
      return setNotice({ kind: 'error', text: t('tr.overMax', { max: money(max.max) }) });
    }
    setBusy(true);
    try {
      const path = direction === 'WALLET_TO_MT5' ? '/api/portal/transfers/wallet-to-mt5'
        : direction === 'MT5_TO_WALLET' ? '/api/portal/transfers/mt5-to-wallet' : '/api/portal/transfers/account-to-account';
      const body = direction === 'ACCOUNT_TO_ACCOUNT'
        ? { fromLogin: login, toLogin, amount: amount.toFixed(2), requestId }
        : { login, amount: amount.toFixed(2), requestId };
      const r = await api<{ status: string }>(path, body);
      if (r.status === 'DONE') setNotice({ kind: 'ok', text: t('tr.done') });
      else if (r.status === 'FAILED' || r.status === 'FAILED_VOID') setNotice({ kind: 'error', text: t('tr.failed') });
      else setNotice({ kind: 'warn', text: t('tr.processing') });
      setAmount(null);
      setRequestId(newRequestId());
      loadHistory();
    } catch (e: unknown) {
      // 请求编号保留：客户改金额重试时同一个编号只算一笔（R-06-04）；后端说编号已用则换新的
      if (e instanceof ApiError && e.code === 'REQUEST_ID_USED') setRequestId(newRequestId());
      setNotice({ kind: 'error', text: errorText(t, e) });
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="deposit">
      <PageHead><h1>{t('tr.title')}</h1></PageHead>
      <p className="hint">{t('tr.sub')}</p>
      {accounts.view.paused && <Alert type="warning" showIcon message={t('tr.paused')} description={t('tr.pausedHint')} data-testid="tr-paused" />}
      <Card>
        <Space direction="vertical" size={14} style={{ width: '100%' }}>
          <Segmented
            value={direction}
            onChange={(v) => {
              const d = v as Direction;
              setDirection(d);
              setAmount(null);
              if (d === 'ACCOUNT_TO_ACCOUNT') setToLogin(active.find((a) => a.login !== login)?.login ?? null);
            }}
            options={[
              { label: t('tr.walletToMt5'), value: 'WALLET_TO_MT5' },
              { label: t('tr.mt5ToWallet'), value: 'MT5_TO_WALLET' },
              { label: t('tr.accountToAccount'), value: 'ACCOUNT_TO_ACCOUNT' },
            ]}
            data-testid="tr-direction"
          />
          <Form layout="vertical" noValidate>
            <Form.Item label={direction === 'ACCOUNT_TO_ACCOUNT' ? t('tr.fromAccount') : t('tr.account')}>
              <Select
                value={login ?? undefined}
                onChange={setLogin}
                placeholder={t('tr.accountPlaceholder')}
                options={active.map((a: Account) => ({ value: a.login, label: accountLabel(a, zh) }))}
                data-testid="tr-account"
              />
            </Form.Item>
            {direction === 'ACCOUNT_TO_ACCOUNT' && (
              <Form.Item label={t('tr.toAccount')}>
                <Select
                  value={toLogin ?? undefined}
                  onChange={setToLogin}
                  placeholder={t('tr.toAccountPlaceholder')}
                  options={active.filter((a) => a.login !== login).map((a: Account) => ({ value: a.login, label: accountLabel(a, zh) }))}
                  data-testid="tr-to-account"
                />
              </Form.Item>
            )}
            {direction === 'MT5_TO_WALLET' && max && (
              <Alert
                type="info"
                showIcon
                data-testid="tr-max"
                message={t('tr.maxLine', { max: money(max.max), balance: money(max.balance), margin: money(max.marginFree), inFlight: money(max.inFlight) })}
              />
            )}
            {maxError && <Alert type="error" showIcon message={maxError} data-testid="tr-max-error" />}
            <Form.Item label={t('tr.amount')}>
              <InputNumber
                min={0.01}
                step={0.01}
                precision={2}
                value={amount}
                onChange={(v) => setAmount(typeof v === 'number' ? v : null)}
                style={{ width: '100%' }}
                data-testid="tr-amount"
              />
            </Form.Item>
          </Form>
          <Space>
            <Button type="primary" loading={busy} disabled={busy || (!selected || accounts.view.paused)} onClick={() => void submit()} data-testid="tr-submit">
              {t('tr.submit')}
            </Button>
            <Typography.Text type="secondary">{t('tr.requestHint')}</Typography.Text>
          </Space>
          {notice && <Alert type={notice.kind === 'ok' ? 'success' : notice.kind === 'warn' ? 'warning' : 'error'} showIcon message={notice.text} data-testid="tr-notice" />}
        </Space>
      </Card>

      <h2>{t('tr.history')}</h2>
      {historyError && <Alert type="error" showIcon message={historyError} />}
      {rows.length === 0 ? <p className="hint">{t('tr.empty')}</p> : (
        <div className="tr-list">
          {rows.map((r, i) => (
            <Card size="small" key={`${r.createdAt}-${i}`} data-testid="tr-row">
              <Space wrap>
                <Tag>{t(`tr.type.${r.type}`, { defaultValue: r.type })}</Tag>
                <Tag color={r.status === 'DONE' ? 'green' : r.status === 'FAILED' || r.status === 'FAILED_VOID' ? 'red' : 'gold'}>
                  {t(`tr.status.${r.status}`, { defaultValue: r.status })}
                </Tag>
                <b>{money(r.amount)}</b>
                <span>{t('tr.login', { login: r.login ?? '—' })}</span>
                {r.toLogin != null && <span>{t('tr.toLogin', { login: r.toLogin })}</span>}
                <Typography.Text type="secondary">{when(r.updatedAt || r.createdAt)}</Typography.Text>
                {r.checking && <Typography.Text type="warning" data-testid="tr-checking">{t('tr.checking')}</Typography.Text>}
              </Space>
            </Card>
          ))}
        </div>
      )}
    </div>
  );
}

/** 账号下拉的文字：登录号 · 账户类型（按界面语言取中文 / 英文名，crm-regression-fix-b#1 第 17 项：英文模式还写"标准账户"）；没类型只写登录号 */
function accountLabel(a: Account, zh: boolean): string {
  const name = a.type || a.typeNameZh || a.typeNameEn ? typeName({ type: a.type, typeNameZh: a.typeNameZh, typeNameEn: a.typeNameEn }, zh) : '';
  return name ? `${a.login} · ${name}` : String(a.login);
}
