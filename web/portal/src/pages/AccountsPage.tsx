import { useEffect, useState } from 'react';
import { App as AntApp, Alert, Button, Card, Form, Input, InputNumber, Modal, Radio, Select, Skeleton, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { ApiError, api, errorText } from '../api';
import {
  OPEN_IN_PROGRESS,
  atLimit,
  limitOf,
  money,
  mt5PasswordProblem,
  needsMarginConfirm,
  openBlocked as openBlockedOf,
  pendingLeverage,
  slotsInUse,
  typeName,
  useAccounts,
  withinTier,
  type Account,
  type AccountType,
  type LeverageOrder,
  type LeverageResult,
  type OpenOrder,
  type OpenResult,
} from '../accounts';
import { LEVERAGE_MAX, LEVERAGE_MIN, MT5_ACCOUNT_LIMIT_DEFAULT, MT5_PASSWORD_MAX, MT5_PASSWORD_MIN, SUPPORT_EMAIL } from '../config/limits';
import { kycState, useKyc } from '../kyc';
import { useSession } from '../session';
import { LoadError } from './common';
import { serverTimeText } from './KycPage';
import { PageHead } from '../components/PageHead';

/** 本页的错误文案：先找 acc.err.<码>（开户、改杠杆、改密码的业务码），没有再走通用的 errorText */
export function accError(t: ReturnType<typeof useTranslation>['t'], e: unknown): string {
  if (e instanceof ApiError) {
    const key = `acc.err.${e.code}`;
    const limit = typeof e.extra.limit === 'number' ? e.extra.limit : MT5_ACCOUNT_LIMIT_DEFAULT; // 后台可改，开户被拒时后端带当前上限
    const vars = { supportEmail: SUPPORT_EMAIL, limit, min: MT5_PASSWORD_MIN, max: MT5_PASSWORD_MAX, levMin: LEVERAGE_MIN, levMax: LEVERAGE_MAX };
    if (t(key, { defaultValue: '' })) return t(key, vars);
  }
  return errorText(t, e);
}

function useOffset(): number | null {
  const [offset, setOffset] = useState<number | null>(null);
  useEffect(() => {
    api<{ serverOffsetHours?: number }>('/api/ping').then(
      (p) => setOffset(Number.isInteger(p.serverOffsetHours) ? (p.serverOffsetHours as number) : null),
      () => setOffset(null),
    );
  }, []);
  return offset;
}

/**
 * 交易账号页（第 2 批，原型"MT5 账号"页，说明书 03 开户、15 改杠杆、CU-08 改 MT5 密码）。
 * 只用后端已有的门户接口：GET/POST /api/portal/accounts、GET /api/portal/accounts/types、POST /api/portal/accounts/{login}/password、GET/POST /api/portal/leverage。
 * 页面上不出现 MT5 组名、开户单号、改杠杆单号（后端也不给）。MT5 密码只在输入框里，成功后只提示、不回显。
 */
export function AccountsPage() {
  const { t } = useTranslation();
  const nav = useNavigate();
  const { state } = useSession();
  const kyc = useKyc();
  if (state.kind !== 'in') return null;
  if (kyc.error) return <LoadError error={kyc.error} onRetry={kyc.reload} />;
  if (!kyc.view) return <Skeleton active />;
  const s = kycState(kyc.view, state.me.kycLocked);
  if (s !== 'approved') {
    // R-03-01 / AC-03-04：没认证引导去认证，不建单（这里不发开户请求，也不读账号）
    return (
      <div className="acc-page">
        <PageHead><h1>{t('acc.title')}</h1></PageHead>
        <Card className="acc-empty" data-testid="acc-need-kyc">
          <h2>{t('acc.needKyc')}</h2>
          <p>{t('acc.needKycDesc')}</p>
          <Button type="primary" onClick={() => nav('/kyc')}>
            {t('acc.goKyc')}
          </Button>
        </Card>
      </div>
    );
  }
  return <Verified />;
}

function Verified() {
  const { t, i18n } = useTranslation();
  const zh = i18n.language.startsWith('zh');
  const { view, types, lev, error, loading, reload } = useAccounts();
  const offset = useOffset();
  const [opening, setOpening] = useState(false);
  const [lastOpen, setLastOpen] = useState<OpenResult | null>(null);
  const [levFor, setLevFor] = useState<Account | null>(null);
  const [pwdFor, setPwdFor] = useState<Account | null>(null);
  if (error && !view) return <LoadError error={error} onRetry={reload} />;
  if (!view) return <Skeleton active />;
  const used = slotsInUse(view);
  const limit = atLimit(view);
  const inProgress = view.orders.filter((o) => OPEN_IN_PROGRESS.includes(o.status));
  const pend = pendingLeverage(lev);
  // 开户单还在处理时照样能再开（需求 03 第 3.7 节、S-Q17）；处理中的单已经算进名额
  const openBlocked = openBlockedOf(view);

  return (
    <div className="acc-page">
      <PageHead><h1>{t('acc.title')}</h1></PageHead>
      <p className="acc-sub">{t('acc.sub', { limit: limitOf(view) })}</p>
      {error ? <LoadError error={error} onRetry={reload} /> : null}
      {view.paused && (
        <Alert type="warning" showIcon className="acc-alert" message={t('acc.paused')} description={t('acc.pausedDesc')} data-testid="acc-paused" />
      )}
      {lastOpen?.status === 'DONE' && lastOpen.login && (
        <SetPasswordCard login={lastOpen.login} onClose={() => setLastOpen(null)} />
      )}
      {lastOpen?.status === 'REFUSED' && (
        <Alert type="error" showIcon closable onClose={() => setLastOpen(null)} className="acc-alert" message={t('acc.openRefused')} data-testid="acc-open-refused" />
      )}
      {inProgress.map((o, i) => (
        <Alert
          key={`${o.login ?? 'x'}-${i}`}
          type={o.status === 'MANUAL' ? 'warning' : 'info'}
          showIcon
          className="acc-alert"
          data-testid="acc-opening"
          message={t(o.status === 'MANUAL' ? 'acc.openManual' : 'acc.openingTitle')}
          description={t(o.status === 'MANUAL' ? 'acc.openManualDesc' : 'acc.openingDesc', { login: o.login ?? '—' })}
        />
      ))}
      <div className="acc-bar">
        <span className="acc-count" data-testid="acc-count">
          {t('acc.count', { used, limit: limitOf(view) })}
        </span>
        <span className="acc-bar-btns">
          <Button onClick={() => void reload()} loading={loading} disabled={loading} data-testid="acc-refresh">
            {t('acc.refresh')}
          </Button>
          <Button type="primary" disabled={openBlocked} onClick={() => setOpening(true)} data-testid="acc-open">
            {t('acc.open')}
          </Button>
        </span>
      </div>
      {limit && <Alert type="warning" showIcon className="acc-alert" message={t('acc.limit', { limit: limitOf(view) })} data-testid="acc-limit" />}

      {view.accounts.length === 0 ? (
        <Card className="acc-empty" data-testid="acc-none">
          <h2>{t('acc.none')}</h2>
          <p>{t('acc.noneDesc')}</p>
        </Card>
      ) : (
        <div className="acc-grid">
          {view.accounts.map((a) => (
            <AccountCard
              key={a.login}
              a={a}
              zh={zh}
              offset={offset}
              serverName={view.serverName}
              pend={pend.get(a.login)}
              onLev={() => setLevFor(a)}
              onPwd={() => setPwdFor(a)}
            />
          ))}
        </div>
      )}

      <OrderList orders={view.orders} lev={lev} zh={zh} offset={offset} onChanged={() => void reload()} />

      {opening && (
        <OpenModal
          types={types}
          zh={zh}
          onClose={() => setOpening(false)}
          onDone={(r) => {
            setOpening(false);
            setLastOpen(r);
            void reload();
          }}
          onBlocked={() => void reload()}
        />
      )}
      {levFor && (
        <LeverageModal
          a={levFor}
          types={types}
          onClose={() => setLevFor(null)}
          onDone={() => {
            setLevFor(null);
            void reload();
          }}
        />
      )}
      {pwdFor && <PasswordModal login={pwdFor.login} onClose={() => setPwdFor(null)} />}
    </div>
  );
}

function AccountCard({
  a,
  zh,
  offset,
  serverName,
  pend,
  onLev,
  onPwd,
}: {
  a: Account;
  zh: boolean;
  offset: number | null;
  serverName: string | null;
  pend: LeverageOrder | undefined;
  onLev: () => void;
  onPwd: () => void;
}) {
  const { t } = useTranslation();
  const active = a.status === 'ACTIVE';
  const review = pend?.status === 'PENDING';
  return (
    <div className="acct-card" data-testid={`acc-${a.login}`}>
      <div className="acct-head">
        <b className="acct-login">MT5 {a.login}</b>
        {!active ? (
          <Tag color="error">{t('acc.disabled')}</Tag>
        ) : pend ? (
          <Tag color={review ? 'warning' : 'processing'} data-testid="acc-lev-tag">
            {t(review ? 'acc.levReviewTag' : 'acc.levProcessingTag')}
          </Tag>
        ) : (
          <Tag color="cyan">{typeName({ type: a.type, typeNameZh: a.typeNameZh, typeNameEn: a.typeNameEn }, zh)}</Tag>
        )}
      </div>
      {!active ? (
        <p className="acct-muted">{t('acc.disabledDesc')}</p>
      ) : (
        <>
          <dl className="acct-kv">
            <dt>{t('acc.type')}</dt>
            <dd>{typeName({ type: a.type, typeNameZh: a.typeNameZh, typeNameEn: a.typeNameEn }, zh)}</dd>
            {serverName && (
              <>
                <dt>{t('acc.server')}</dt>
                <dd data-testid="acc-server">{serverName}</dd>
              </>
            )}
            <dt>{t('acc.balance')}</dt>
            <dd className="num" data-testid="acc-balance">
              {a.unsynced ? <span className="acct-muted">{t('acc.unsynced')}</span> : money(a.balance)}
            </dd>
            <dt>{t('acc.credit')}</dt>
            <dd className="num" data-testid="acc-credit">
              {a.unsynced ? <span className="acct-muted">{t('acc.unsynced')}</span> : money(a.credit)}
            </dd>
            <dt>{t('acc.equity')}</dt>
            <dd className="num" data-testid="acc-equity">
              {money(a.equity)}
            </dd>
            <dt>{t('acc.positions')}</dt>
            <dd className="num" data-testid="acc-positions">
              {a.positions ?? '—'}
            </dd>
            <dt>{t('acc.leverage')}</dt>
            <dd data-testid="acc-leverage">
              {a.leverage ? `1:${a.leverage}` : '—'}
              {pend && (
                <span className="acct-pend">
                  {' → '}1:{pend.to} {t(review ? 'acc.levReviewNote' : 'acc.levProcessingNote')}
                </span>
              )}
            </dd>
            {a.openedAt && (
              <>
                <dt>{t('acc.openedAt')}</dt>
                <dd data-testid="acc-opened-at">{serverTimeText(a.openedAt, offset)}</dd>
              </>
            )}
          </dl>
          {pend && pend.status !== 'PENDING' && <Alert type="info" showIcon className="acc-alert" message={t('acc.levSlow')} />}
          <div className="acct-actions">
            <Button size="small" disabled={Boolean(pend)} onClick={onLev} data-testid="acc-lev-btn">
              {pend ? t(review ? 'acc.levReviewBtn' : 'acc.levProcessingBtn') : t('acc.changeLev')}
            </Button>
            <Button size="small" onClick={onPwd} data-testid="acc-pwd-btn">
              {t('acc.changePwd')}
            </Button>
          </div>
        </>
      )}
    </div>
  );
}

const OPEN_LABEL: Record<string, string> = { SENDING: 'processing', UNKNOWN: 'processing', MANUAL: 'manual', DONE: 'done', REFUSED: 'refused' };
const LEV_LABEL: Record<string, string> = {
  PENDING: 'review',
  APPROVED: 'processing',
  SENDING: 'processing',
  UNKNOWN: 'processing',
  MANUAL: 'manual',
  DONE: 'done',
  REFUSED: 'refused',
  REJECTED: 'rejected',
  WITHDRAWN: 'withdrawn',
};
const TAG_COLOR: Record<string, string> = { processing: 'processing', review: 'warning', manual: 'warning', done: 'success', refused: 'error', rejected: 'error', withdrawn: 'default' };

/** 开户单、改杠杆记录（最近的在前；后端各给最近 20 / 50 张） */
function OrderList({
  orders,
  lev,
  zh,
  offset,
  onChanged,
}: {
  orders: OpenOrder[];
  lev: LeverageOrder[];
  zh: boolean;
  offset: number | null;
  onChanged: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="acc-lists">
      <section className="acc-list" data-testid="open-orders">
        <h2>{t('acc.ordersTitle')}</h2>
        {orders.length === 0 ? (
          <p className="acct-muted">{t('acc.ordersNone')}</p>
        ) : (
          orders.map((o, i) => {
            const k = OPEN_LABEL[o.status] ?? 'processing';
            return (
              <div className="acc-row" key={i} data-testid="open-order">
                <div className="acc-row-main">
                  <b>{typeName(o, zh)}</b>
                  <span className="acct-muted">
                    {t('acc.loginLabel')} {o.login ?? '—'} · {serverTimeText(o.createdAt, offset)}
                  </span>
                  {o.status === 'REFUSED' && o.failReason && (
                    <span className="acc-why" data-testid="open-fail-reason">
                      {t(`acc.openFail.${o.failReason}`, { defaultValue: t('acc.openFail.VOID') })}
                    </span>
                  )}
                </div>
                <Tag color={TAG_COLOR[k]}>{t(`acc.openSt.${k}`)}</Tag>
              </div>
            );
          })
        )}
      </section>
      <section className="acc-list" data-testid="lev-orders">
        <h2>{t('acc.levTitle')}</h2>
        {lev.length === 0 ? (
          <p className="acct-muted">{t('acc.levNone')}</p>
        ) : (
          lev.map((o, i) => {
            const k = LEV_LABEL[o.status] ?? 'processing';
            return (
              <div className="acc-row" key={i} data-testid="lev-order">
                <div className="acc-row-main">
                  <b>
                    MT5 {o.login} · 1:{o.from} → 1:{o.to}
                  </b>
                  <span className="acct-muted">{serverTimeText(o.createdAt, offset)}</span>
                  {o.status === 'REFUSED' && o.failReason && (
                    <span className="acc-why" data-testid="lev-fail-reason">
                      {t(`acc.levFail.${o.failReason}`, { defaultValue: t('acc.levFail.MANUAL'), from: o.from })}
                    </span>
                  )}
                  {o.status === 'REJECTED' && (
                    <span className="acc-why" data-testid="lev-reject-reason">
                      {t('acc.levRejectReason', { reason: o.rejectReason || '—' })}
                    </span>
                  )}
                  {o.status === 'PENDING' && (o.withdrawable || o.reviewing) && <WithdrawLeverage o={o} onDone={onChanged} />}
                </div>
                <Tag color={TAG_COLOR[k]}>{t(`acc.levSt.${k}`)}</Tag>
              </div>
            );
          })
        )}
      </section>
    </div>
  );
}

/**
 * 撤回待审的改杠杆单（需求 15 第 3.7 节、S-Q21、AC-15-53）：还没人领取 → 能撤回；客服已领取 → 按钮灰，写"客服已在处理"。
 * 先确认再发；后端判定已领取（409 NOT_WITHDRAWABLE）时提示并刷新。
 */
function WithdrawLeverage({ o, onDone }: { o: LeverageOrder; onDone: () => void }) {
  const { t } = useTranslation();
  const { message, modal } = AntApp.useApp();
  const [busy, setBusy] = useState(false);
  if (o.reviewing) {
    return (
      <span className="acc-withdraw">
        <Button size="small" disabled data-testid="lev-withdraw">
          {t('acc.withdraw')}
        </Button>
        <span className="acct-muted" data-testid="lev-reviewing">
          {t('acc.reviewing')}
        </span>
      </span>
    );
  }
  const go = () =>
    modal.confirm({
      title: t('acc.withdrawTitle', { login: o.login, to: o.to }),
      content: t('acc.withdrawDesc', { from: o.from }),
      okText: t('acc.withdraw'),
      cancelText: t('acc.cancel'),
      onOk: async () => {
        setBusy(true);
        try {
          await api(`/api/portal/leverage/${o.login}/withdraw`, {});
          message.success(t('acc.withdrawDone'));
        } catch (e) {
          message.error(accError(t, e));
        } finally {
          setBusy(false);
          onDone();
        }
      },
    });
  return (
    <span className="acc-withdraw">
      <Button size="small" loading={busy} disabled={busy} onClick={go} data-testid="lev-withdraw">
        {t('acc.withdraw')}
      </Button>
    </span>
  );
}

/** 开户：选账号类型 → 杠杆档 → 提交（R-03-05、R-03-06）。提交中再点不发第二个请求 */
function OpenModal({
  types,
  zh,
  onClose,
  onDone,
  onBlocked,
}: {
  types: AccountType[];
  zh: boolean;
  onClose: () => void;
  onDone: (r: OpenResult) => void;
  onBlocked: () => void;
}) {
  const { t } = useTranslation();
  const [type, setType] = useState<string | undefined>(types.length === 1 ? types[0].code : undefined);
  const tiers = types.find((x) => x.code === type)?.tiers ?? [];
  const [leverage, setLeverage] = useState<number | undefined>(undefined);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const lev = leverage !== undefined && tiers.includes(leverage) ? leverage : tiers.includes(100) ? 100 : tiers[0];

  async function submit() {
    if (busy || !type || lev === undefined) return;
    setBusy(true);
    setErr(null);
    try {
      onDone(await api<OpenResult>('/api/portal/accounts', { type, leverage: lev }));
    } catch (e) {
      setErr(accError(t, e));
      // 暂停、上限、禁开：页面状态也刷新一下（按钮置灰、显示提示）
      if (e instanceof ApiError && e.status === 409) onBlocked();
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={t('acc.openTitle')}
      onCancel={busy ? undefined : onClose}
      closable={!busy}
      maskClosable={false}
      footer={[
        <Button key="c" onClick={onClose} disabled={busy}>
          {t('acc.cancel')}
        </Button>,
        <Button key="o" type="primary" loading={busy} disabled={busy || (!type || lev === undefined)} onClick={() => void submit()} data-testid="open-submit">
          {t('acc.openSubmit')}
        </Button>,
      ]}
    >
      {types.length === 0 ? (
        <Alert type="warning" showIcon message={t('acc.noTypes')} />
      ) : (
        <Form layout="vertical" noValidate>
          <Form.Item label={t('acc.type')} htmlFor="open-type">
            <Select
              id="open-type"
              value={type}
              onChange={(v) => {
                setType(v);
                setLeverage(undefined);
              }}
              placeholder={t('acc.typePh')}
              options={types.map((x) => ({ value: x.code, label: zh ? x.nameZh : x.nameEn }))}
              data-testid="open-type"
            />
          </Form.Item>
          <Form.Item label={t('acc.leverage')} extra={t('acc.tierHint')}>
            <Radio.Group
              value={lev}
              onChange={(e) => setLeverage(e.target.value as number)}
              disabled={!type}
              optionType="button"
              options={tiers.map((x) => ({ value: x, label: `1:${x}` }))}
              data-testid="open-leverage"
            />
          </Form.Item>
        </Form>
      )}
      {busy && <p className="acct-muted">{t('acc.openWait')}</p>}
      {err && <Alert type="error" showIcon message={err} data-testid="open-error" />}
    </Modal>
  );
}

/** 改杠杆：档内直接改（R-15-01），档外 / 其他杠杆走审核（R-15-02）；已有没结束的单后端回 LEVERAGE_PENDING（R-15-04） */
function LeverageModal({ a, types, onClose, onDone }: { a: Account; types: AccountType[]; onClose: () => void; onDone: () => void }) {
  const { t } = useTranslation();
  const { message, modal } = AntApp.useApp();
  const tiers = (types.find((x) => x.code === a.type)?.tiers ?? []).filter((x) => x !== a.leverage);
  const [choice, setChoice] = useState<number | 'other' | undefined>(tiers[0] ?? 'other');
  const [other, setOther] = useState<number | null>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const to = choice === 'other' ? other : choice;
  const inTier = to ? withinTier(types, a.type, to) : null;
  const bad =
    to === null || to === undefined
      ? null
      : !Number.isInteger(to) || to < LEVERAGE_MIN || to > LEVERAGE_MAX
        ? t('acc.levRange', { min: LEVERAGE_MIN, max: LEVERAGE_MAX })
        : to === a.leverage
          ? t('acc.err.LEVERAGE_SAME')
          : null;

  /** 有持仓（或持仓数没取到）先弹"保证金会变化"确认框，确认后才提交；取消不发请求、不建单（R-15-03、AC-15-03） */
  function confirmThenSubmit() {
    if (busy || !to || bad) return;
    if (!needsMarginConfirm(a)) {
      void submit();
      return;
    }
    modal.confirm({
      title: t('acc.levConfirmTitle'),
      content:
        a.positions === null || a.positions === undefined ? t('acc.levConfirmUnknown', { to }) : t('acc.levConfirmBody', { n: a.positions, to }),
      okText: t('acc.levConfirmOk'),
      cancelText: t('acc.cancel'),
      onOk: () => void submit(),
    });
  }

  async function submit() {
    if (busy || !to || bad) return;
    setBusy(true);
    setErr(null);
    try {
      const r = await api<LeverageResult>('/api/portal/leverage', { login: a.login, leverage: to });
      message.success(r.status === 'PENDING' ? t('acc.levSubmittedReview') : t('acc.levSubmittedDirect', { to: r.to }));
      onDone();
    } catch (e) {
      setErr(accError(t, e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={t('acc.levModalTitle', { login: a.login })}
      onCancel={busy ? undefined : onClose}
      closable={!busy}
      maskClosable={false}
      footer={[
        <Button key="c" onClick={onClose} disabled={busy}>
          {t('acc.cancel')}
        </Button>,
        <Button key="o" type="primary" loading={busy} disabled={busy || (!to || Boolean(bad))} onClick={confirmThenSubmit} data-testid="lev-submit">
          {t('acc.confirm')}
        </Button>,
      ]}
    >
      <p className="acct-muted">{t('acc.levNow', { lev: a.leverage ? `1:${a.leverage}` : '—' })}</p>
      <Form layout="vertical" noValidate>
        <Form.Item label={t('acc.levNew')}>
          <Radio.Group value={choice} onChange={(e) => setChoice(e.target.value)} className="lev-choices" data-testid="lev-choices">
            {tiers.map((x) => (
              <Radio key={x} value={x}>
                1:{x}
              </Radio>
            ))}
            <Radio value="other">{t('acc.levOther')}</Radio>
          </Radio.Group>
        </Form.Item>
        {choice === 'other' && (
          <Form.Item label={t('acc.levOtherLabel')} htmlFor="lev-other" validateStatus={bad ? 'error' : undefined} help={bad ?? undefined}>
            <InputNumber
              id="lev-other"
              min={LEVERAGE_MIN}
              max={LEVERAGE_MAX}
              precision={0}
              addonBefore="1:"
              value={other}
              onChange={(v) => setOther(typeof v === 'number' ? v : null)}
              data-testid="lev-other"
            />
          </Form.Item>
        )}
      </Form>
      {to && !bad && (
        <Alert
          type={inTier ? 'success' : 'warning'}
          showIcon
          data-testid="lev-mode"
          message={inTier ? t('acc.levDirect') : inTier === false ? t('acc.levNeedsReview') : t('acc.levMaybeReview')}
        />
      )}
      <p className="acct-muted acc-margin">{t('acc.levMargin')}</p>
      {err && <Alert type="error" showIcon message={err} data-testid="lev-error" />}
    </Modal>
  );
}

/** 改 MT5 密码的表单（主密码 / 只读密码，CU-08）：前端按 MT5 策略先拦（AC-03-09），成功只提示、清空输入框、不回显 */
function PasswordForm({ login, fixedType, onDone }: { login: number; fixedType?: 'main'; onDone: () => void }) {
  const { t } = useTranslation();
  const { message } = AntApp.useApp();
  const [type, setType] = useState<'main' | 'investor'>(fixedType ?? 'main');
  const [p1, setP1] = useState('');
  const [p2, setP2] = useState('');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [touched, setTouched] = useState(false);
  const problem = mt5PasswordProblem(p1);
  const mismatch = p2 !== '' && p1 !== p2;

  async function submit() {
    setTouched(true);
    if (busy || problem || p1 !== p2) return;
    setBusy(true);
    setErr(null);
    try {
      await api(`/api/portal/accounts/${login}/password`, { type, password: p1 });
      setP1('');
      setP2('');
      setTouched(false);
      message.success(t(type === 'main' ? 'acc.pwdDoneMain' : 'acc.pwdDoneInvestor', { login }));
      onDone();
    } catch (e) {
      setErr(accError(t, e));
    } finally {
      setBusy(false);
    }
  }

  const vars = { min: MT5_PASSWORD_MIN, max: MT5_PASSWORD_MAX };
  return (
    <Form layout="vertical" noValidate onFinish={() => void submit()} data-testid="pwd-form">
      {!fixedType && (
        <Form.Item label={t('acc.pwdType')}>
          <Radio.Group value={type} onChange={(e) => setType(e.target.value)} optionType="button" data-testid="pwd-type">
            <Radio.Button value="main">{t('acc.pwdMain')}</Radio.Button>
            <Radio.Button value="investor">{t('acc.pwdInvestor')}</Radio.Button>
          </Radio.Group>
        </Form.Item>
      )}
      <Form.Item
        label={t(type === 'main' ? 'acc.pwdNewMain' : 'acc.pwdNewInvestor')}
        htmlFor={`pwd1-${login}`}
        extra={touched && problem ? undefined : t('acc.pwdHint', vars)}
        validateStatus={touched && problem ? 'error' : undefined}
        help={touched && problem ? t(`acc.pwdBad_${problem}`, vars) : undefined}
      >
        <Input.Password id={`pwd1-${login}`} autoComplete="new-password" value={p1} onChange={(e) => setP1(e.target.value)} maxLength={64} />
      </Form.Item>
      <Form.Item
        label={t('acc.pwdRepeat')}
        htmlFor={`pwd2-${login}`}
        validateStatus={(touched || p2) && mismatch ? 'error' : undefined}
        help={(touched || p2) && mismatch ? t('acc.pwdMismatch') : undefined}
      >
        <Input.Password id={`pwd2-${login}`} autoComplete="new-password" value={p2} onChange={(e) => setP2(e.target.value)} maxLength={64} />
      </Form.Item>
      {err && <Alert type="error" showIcon message={err} className="acc-alert" data-testid="pwd-error" />}
      <Button type="primary" htmlType="submit" loading={busy} disabled={busy} data-testid="pwd-submit">
        {t('acc.pwdSubmit')}
      </Button>
      <p className="acct-muted acc-pwd-note">{t('acc.pwdNote')}</p>
    </Form>
  );
}

function PasswordModal({ login, onClose }: { login: number; onClose: () => void }) {
  const { t } = useTranslation();
  return (
    <Modal open title={t('acc.pwdTitle', { login })} onCancel={onClose} footer={null} maskClosable={false} destroyOnHidden>
      <PasswordForm login={login} onDone={onClose} />
    </Modal>
  );
}

/** 开户成功：只给登录号，引导客户自己设 MT5 主密码（R-03-12：crm 不保存、不显示 MT5 密码） */
function SetPasswordCard({ login, onClose }: { login: number; onClose: () => void }) {
  const { t } = useTranslation();
  return (
    <Card className="acc-done" data-testid="acc-open-done">
      <h2>{t('acc.openDoneTitle')}</h2>
      <p>
        {t('acc.loginLabel')} <b className="acct-login" data-testid="acc-new-login">{login}</b>
      </p>
      <p className="acct-muted">{t('acc.openDoneDesc')}</p>
      <PasswordForm login={login} fixedType="main" onDone={onClose} />
      <Button type="link" onClick={onClose} className="acc-later">
        {t('acc.later')}
      </Button>
    </Card>
  );
}
