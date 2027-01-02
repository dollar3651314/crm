import { useEffect, useState } from 'react';
import { Alert, Button, Card, Skeleton } from 'antd';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { api } from '../api';
import type { AccountsView } from '../accounts';
import { SUPPORT_EMAIL } from '../config/limits';
import { kycState, useKyc } from '../kyc';
import { useSession } from '../session';
import { useUnread } from '../notices';
import { LoadError, Wrap } from './common';
import { ManagerLine } from './MePage';
import { PageHead } from '../components/PageHead';

/**
 * 首页 MT5 卡片（待统一修复 B16）：没认证写"认证通过后可以开户"；已认证读一次 GET /api/portal/accounts——
 * 没有账号给"去开户"，有账号写个数和"看账号"，都去交易账号页。读失败就只给"看账号"按钮，不挡首页。
 */
function Mt5Card({ approved }: { approved: boolean }) {
  const { t } = useTranslation();
  const nav = useNavigate();
  const [n, setN] = useState<number | null | 'error'>(null);
  const [pl, setPl] = useState<number | null | undefined>(undefined);
  useEffect(() => {
    if (!approved) return;
    let alive = true;
    api<AccountsView>('/api/portal/accounts').then(
      (v) => {
        if (!alive) return;
        const active = (v.accounts ?? []).filter((a) => a.status === 'ACTIVE');
        setN(active.length);
        setPl(floatingSum(active.map((a) => a.floatingPl)));
      },
      () => alive && setN('error'),
    );
    return () => {
      alive = false;
    };
  }, [approved]);
  if (!approved) return <span data-testid="home-mt5">{t('home.noMt5')}</span>;
  if (n === null) return <Skeleton active paragraph={false} />;
  const none = n === 0;
  return (
    <div className="home-mt5" data-testid="home-mt5">
      {n !== 'error' && <span>{none ? t('home.noMt5Verified') : t('home.mt5Count', { count: n })}</span>}
      {n !== 'error' && !none && pl !== undefined && (
        <span className="home-pl" data-testid="home-mt5-pl">
          {t('home.floatingPl')}{' '}
          <b className={pl === null || pl === 0 ? '' : pl > 0 ? 'pos' : 'neg'}>{pl === null ? '—' : `${pl > 0 ? '+' : pl < 0 ? '−' : ''}${Math.abs(pl).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`}</b>{' '}
          <small className="muted">USDT</small>
        </span>
      )}
      <Button type={none ? 'primary' : 'default'} onClick={() => nav('/accounts')} data-testid="home-mt5-go">
        {none ? t('home.goOpen') : t('home.viewAccounts')}
      </Button>
    </div>
  );
}

/**
 * 首页 MT5 卡的浮动盈亏（界面改版 PR2）：正常账号的 floatingPl 相加（后端每个账号按 净值 − 余额 − 信用 算好）；
 * 老后端没有这个字段 → undefined（不显示）；有字段但全部取不到 → null（"—"）；部分取不到只加取到的。按分相加，不出 0.1 + 0.2 的尾巴。
 */
export function floatingSum(vals: (number | string | null | undefined)[]): number | null | undefined {
  if (vals.every((v) => v === undefined)) return undefined;
  const got = vals.filter((v): v is number | string => v !== null && v !== undefined && Number.isFinite(Number(v)));
  if (got.length === 0) return null;
  return got.reduce<number>((s, v) => s + Math.round(Number(v) * 100), 0) / 100;
}

/** 界面改版 PR1b（需求说明前端页第 4 节门户首页）：认证状态那条有要做的事（去认证 / 去修改 / 看进度）时就是"现在最该做的事"——一张卡一个按钮（.home-todo）；
 * 钱包卡渐变蓝、白字（.home-wallet）。文字都是原来的 i18n。问候语要新文字，这次没加（PR 正文写明）。 */
/** 首页（未认证各态，方案 3.5、界面清单 P14）：读 /me + GET /api/portal/kyc；MT5 卡片已认证后去开户 / 看账号（B16）；
 * 钱包卡下面有“入金 / 出金”两个按钮（原型首页钱包卡，crm-funds-list#1 F；没认证点进去各页自己给认证引导） */
export function HomePage() {
  const { t } = useTranslation();
  const nav = useNavigate();
  const { state } = useSession();
  const { view, error, reload } = useKyc();
  const unread = useUnread().count;
  if (state.kind !== 'in') return null;
  const me = state.me;
  if (error) return <LoadError error={error} onRetry={reload} />;
  if (!view) return <Skeleton active />;
  const s = kycState(view, me.kycLocked);
  const action =
    s === 'none' || s === 'revoked' ? (
      <Button type="primary" onClick={() => nav('/kyc')} data-testid="go-kyc">
        {t('home.goKyc')}
      </Button>
    ) : s === 'rejected' ? (
      <Button type="primary" onClick={() => nav('/kyc')}>
        {t('home.goFix')}
      </Button>
    ) : s === 'pending' ? (
      <Button onClick={() => nav('/kyc')}>{t('home.progress')}</Button>
    ) : null;
  return (
    <div className="home">
      <PageHead><h1>{t('home.title')}</h1></PageHead>
      <Alert
        type={s === 'approved' ? 'success' : s === 'locked' ? 'error' : s === 'rejected' ? 'warning' : 'info'}
        showIcon
        message={t(`home.kyc_${s}`, { supportEmail: SUPPORT_EMAIL })}
        action={action}
        data-testid="kyc-state"
        className={action ? 'home-kyc home-todo' : 'home-kyc'}
      />
      {unread > 0 && (
        <Alert
          type="info"
          showIcon
          className="home-unread"
          message={t('msg.homeUnread', { n: unread })}
          action={<Button size="small" onClick={() => nav('/messages')} data-testid="home-messages">{t('msg.goRead')}</Button>}
          data-testid="home-unread"
        />
      )}
      <div className="home-cards">
        <Card size="small" title={t('home.wallet')} className="home-wallet">
          <div className="big-num" data-testid="wallet">
            {String(me.mainBalance)}
          </div>
          <div className="home-wallet-btns">
            <Button type="primary" onClick={() => nav('/deposit')} data-testid="home-deposit">
              {t('nav.deposit')}
            </Button>
            <Button onClick={() => nav('/withdraw')} data-testid="home-withdraw">
              {t('nav.withdraw')}
            </Button>
          </div>
        </Card>
        <Card size="small" title={t('home.mt5')}>
          <Mt5Card approved={s === 'approved'} />
        </Card>
        <Card size="small" title={t('me.manager')}>
          <Wrap>
            <ManagerLine me={me} />
          </Wrap>
        </Card>
      </div>
    </div>
  );
}
