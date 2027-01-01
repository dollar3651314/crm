import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Card, Segmented, Skeleton, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { ApiError, api, errorText } from '../api';
import { kycState, useKyc } from '../kyc';
import { useSession } from '../session';
import { atSecond, loadFundRecords, signedMoney, type FundRecord } from '../fundRecords';
import { LoadError, Wrap } from './common';
import { PageHead } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 门户 › 入金（B3-1 前端半；AC-04-02 未认证不给地址、AC-04-03 开关关隐藏地址并给原因、AC-04-04 开地址失败可重试）。
 * 后端：GET /api/portal/deposit/address?chain=TRC20|ERC20|BSC（PortalDepositController）。
 * “最近入金”（crm-funds-list#1 B）：读资金记录接口 GET /api/portal/fund-records?span=30d&kind=DEPOSIT，列最近 5 笔，“查看全部”去资金记录页。
 * “等待确认，请不要重复转账”（crm-proto-gap-2 新 14）：只在有在途入金（到了还没入账）时显示，GET /api/portal/deposit/in-transit 回的笔数 > 0；
 * 读失败按没有处理（不显示，不挡地址）。
 */
export interface DepositAddressView {
  chain: string;
  enabled: boolean;
  reason: string | null;
  address: string | null;
  coin: string | null;
}

export const DEPOSIT_CHAINS = ['TRC20', 'ERC20', 'BSC'] as const;
export type DepositChain = (typeof DEPOSIT_CHAINS)[number];

type LoadState =
  | { kind: 'loading' }
  | { kind: 'paused'; reason: string }
  | { kind: 'error'; text: string; nonce: number }
  | { kind: 'ok'; view: DepositAddressView };

export function DepositPage() {
  const { t } = useTranslation();
  const nav = useNavigate();
  const { state: session } = useSession();
  const { view: kyc, error: kycError, reload: reloadKyc } = useKyc();
  const [chain, setChain] = useState<DepositChain>('TRC20');
  const [load, setLoad] = useState<LoadState>({ kind: 'loading' });
  const [copied, setCopied] = useState(false);
  const [inTransit, setInTransit] = useState(0);

  const approved = kyc != null && kycState(kyc, session.kind === 'in' ? session.me.kycLocked : false) === 'approved';

  // crm-latest-request#2：连着切网络时只认最后一次——先选的网络的地址后回来，不能显示在后选的网络下（客户会往错的网络打钱）
  const latest = useLatestRequest();
  const loadAddress = useCallback(
    (c: DepositChain) => {
      const live = latest.begin();
      setLoad({ kind: 'loading' });
      api<DepositAddressView>(`/api/portal/deposit/address?chain=${c}`)
        .then((v) => {
          if (!live()) return;
          if (!v.enabled) setLoad({ kind: 'paused', reason: v.reason ?? '' });
          else setLoad({ kind: 'ok', view: v });
        })
        .catch((e: unknown) => {
          if (!live()) return;
          if (e instanceof ApiError && e.status === 502) {
            setLoad({ kind: 'error', text: t('err.ADDRESS_TEMPORARY'), nonce: Date.now() });
          } else {
            setLoad({ kind: 'error', text: errorText(t, e), nonce: Date.now() });
          }
        });
    },
    [t, latest],
  );

  useEffect(() => {
    if (!approved) return;
    loadAddress(chain);
  }, [approved, chain, loadAddress]);

  useEffect(() => {
    if (!approved) return;
    let alive = true;
    api<{ count: number }>('/api/portal/deposit/in-transit').then(
      (v) => alive && setInTransit(v.count ?? 0),
      () => alive && setInTransit(0),
    );
    return () => {
      alive = false;
    };
  }, [approved]);

  if (session.kind !== 'in') return null;
  if (kycError) return <LoadError error={kycError} onRetry={reloadKyc} />;
  if (!kyc) return <Skeleton active paragraph={{ rows: 4 }} />;

  // AC-04-02：未认证不读地址接口，只给认证引导
  if (!approved) {
    return (
      <div className="deposit">
        <PageHead><h1>{t('deposit.title')}</h1></PageHead>
        <Alert
          type="warning"
          showIcon
          data-testid="dep-need-kyc"
          message={t('deposit.kycTitle')}
          description={t('deposit.kycHint')}
          action={
            <Button type="primary" onClick={() => nav('/kyc')} data-testid="dep-go-kyc">
              {t('deposit.goKyc')}
            </Button>
          }
        />
      </div>
    );
  }

  const copy = async (addr: string) => {
    try {
      await navigator.clipboard.writeText(addr);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1500);
    } catch {
      /* 旧浏览器没有剪贴板权限时不报错，地址仍可手工选择 */
    }
  };

  return (
    <div className="deposit">
      <PageHead><h1>{t('deposit.title')}</h1></PageHead>
      <p className="hint">{t('deposit.sub')}</p>

      {load.kind === 'loading' && <Skeleton active paragraph={{ rows: 6 }} data-testid="dep-loading" />}

      {load.kind === 'paused' && (
        <Alert
          type="warning"
          showIcon
          data-testid="dep-paused"
          message={t('deposit.pausedTitle')}
          description={t('deposit.pausedHint', { reason: load.reason || '—' })}
        />
      )}

      {load.kind === 'error' && (
        <Alert
          type="error"
          showIcon
          data-testid="dep-error"
          message={t('deposit.failTitle')}
          description={load.text}
          action={
            <Button onClick={() => loadAddress(chain)} data-testid="dep-retry">
              {t('deposit.retry')}
            </Button>
          }
        />
      )}

      {load.kind === 'ok' && (
        <Space direction="vertical" size={16} style={{ width: '100%' }}>
          <Card data-testid="dep-address-card">
            <div className="dep-chain">
              <Segmented
                value={chain}
                onChange={(v) => setChain(v as DepositChain)}
                options={DEPOSIT_CHAINS.map((c) => ({ label: t(`deposit.chainNames.${c}`), value: c }))}
                aria-label={t('deposit.chainLabel')}
              />
            </div>
            <Typography.Text type="secondary">{t('deposit.addressLabel')}</Typography.Text>
            <div className="dep-address" data-testid="dep-address">
              <Wrap>{load.view.address}</Wrap>
            </div>
            <Space wrap>
              <Button type="primary" onClick={() => copy(load.view.address ?? '')} data-testid="dep-copy">
                {copied ? t('deposit.copied') : t('deposit.copy')}
              </Button>
              <Tag color="green">{load.view.coin ?? 'USDT'}</Tag>
            </Space>
            <ul className="dep-rules">
              <li>{t('deposit.ruleChain', { coin: load.view.coin ?? 'USDT', chain })}</li>
              <li>{t('deposit.ruleAmount')}</li>
              <li>{t('deposit.ruleNetwork')}</li>
            </ul>
          </Card>

          {inTransit > 0 && <Alert type="info" showIcon data-testid="dep-wait" message={t('deposit.inTransitTitle')} description={t('deposit.inTransitHint', { n: inTransit })} />}

          <RecentDeposits />
        </Space>
      )}
    </div>
  );
}

/** 最近入金：近 30 天最新 5 笔（读失败只在卡片里提示，不挡地址） */
const RECENT = 5;
function RecentDeposits() {
  const { t } = useTranslation();
  const nav = useNavigate();
  const [rows, setRows] = useState<FundRecord[] | null>(null);
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    let alive = true;
    loadFundRecords({ kind: 'DEPOSIT', span: '30d' }).then(
      (v) => alive && setRows(v.items.slice(0, RECENT)),
      () => alive && setFailed(true),
    );
    return () => {
      alive = false;
    };
  }, []);
  return (
    <Card size="small" title={t('deposit.recentTitle')} data-testid="dep-recent"
      extra={<Button type="link" size="small" onClick={() => nav('/records')} data-testid="dep-recent-all">{t('deposit.recentAll')}</Button>}>
      {failed ? (
        <Typography.Text type="secondary" data-testid="dep-recent-error">{t('deposit.recentError')}</Typography.Text>
      ) : rows == null ? (
        <Skeleton active paragraph={{ rows: 2 }} title={false} />
      ) : rows.length === 0 ? (
        <div data-testid="dep-recent-empty">{t('deposit.recentEmpty')}</div>
      ) : (
        <div className="dep-recent-list">
          {rows.map((r, i) => (
            <div className="dep-recent-row" key={`${r.createdAt}-${i}`} data-testid="dep-recent-row">
              <span className="dep-recent-amt">{signedMoney(r.amount)} USDT</span>
              <span className="muted">{r.chain ?? ''}</span>
              <Tag color={r.state === 'REVERSED' ? 'red' : 'green'}>{t(`rec.state.${r.state}`, { defaultValue: r.state })}</Tag>
              <span className="muted">{atSecond(r.createdAt)}</span>
            </div>
          ))}
        </div>
      )}
    </Card>
  );
}
