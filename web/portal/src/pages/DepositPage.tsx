import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Card, Segmented, Skeleton, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { ApiError, api, errorText } from '../api';
import { kycState, useKyc } from '../kyc';
import { useSession } from '../session';
import { LoadError, Wrap } from './common';

/**
 * 门户 › 入金（B3-1 前端半；AC-04-02 未认证不给地址、AC-04-03 开关关隐藏地址并给原因、AC-04-04 开地址失败可重试）。
 * 后端：GET /api/portal/deposit/address?chain=TRC20|ERC20|BSC（PortalDepositController）。
 * 本块只做地址卡片；“最近入金”列表要等 B3-3 的资金单数据，先放空态（产品已确认 2026-12-16）。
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

  const approved = kyc != null && kycState(kyc, session.kind === 'in' ? session.me.kycLocked : false) === 'approved';

  const loadAddress = useCallback(
    (c: DepositChain) => {
      setLoad({ kind: 'loading' });
      api<DepositAddressView>(`/api/portal/deposit/address?chain=${c}`)
        .then((v) => {
          if (!v.enabled) setLoad({ kind: 'paused', reason: v.reason ?? '' });
          else setLoad({ kind: 'ok', view: v });
        })
        .catch((e: unknown) => {
          if (e instanceof ApiError && e.status === 502) {
            setLoad({ kind: 'error', text: t('err.ADDRESS_TEMPORARY'), nonce: Date.now() });
          } else {
            setLoad({ kind: 'error', text: errorText(t, e), nonce: Date.now() });
          }
        });
    },
    [t],
  );

  useEffect(() => {
    if (!approved) return;
    loadAddress(chain);
  }, [approved, chain, loadAddress]);

  if (session.kind !== 'in') return null;
  if (kycError) return <LoadError error={kycError} onRetry={reloadKyc} />;
  if (!kyc) return <Skeleton active paragraph={{ rows: 4 }} />;

  // AC-04-02：未认证不读地址接口，只给认证引导
  if (!approved) {
    return (
      <div className="deposit">
        <h1>{t('deposit.title')}</h1>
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
      <h1>{t('deposit.title')}</h1>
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

          <Alert type="info" showIcon data-testid="dep-wait" message={t('deposit.waitTitle')} description={t('deposit.waitHint')} />

          <Card size="small" title={t('deposit.recentTitle')} data-testid="dep-recent">
            <div data-testid="dep-recent-empty">{t('deposit.recentEmpty')}</div>
            <Typography.Text type="secondary">{t('deposit.recentHint')}</Typography.Text>
          </Card>
        </Space>
      )}
    </div>
  );
}
