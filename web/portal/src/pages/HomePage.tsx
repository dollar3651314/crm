import { Alert, Button, Card, Skeleton } from 'antd';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { SUPPORT_EMAIL } from '../config/limits';
import { kycState, useKyc } from '../kyc';
import { useSession } from '../session';
import { LoadError, Wrap } from './common';
import { ManagerLine } from './MePage';

/** 首页（未认证各态，方案 3.5、界面清单 P14）：读 /me + GET /api/portal/kyc；本批不放开户、入金按钮 */
export function HomePage() {
  const { t } = useTranslation();
  const nav = useNavigate();
  const { state } = useSession();
  const { view, error, reload } = useKyc();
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
      <h1>{t('home.title')}</h1>
      <Alert
        type={s === 'approved' ? 'success' : s === 'locked' ? 'error' : s === 'rejected' ? 'warning' : 'info'}
        showIcon
        message={t(`home.kyc_${s}`, { supportEmail: SUPPORT_EMAIL })}
        action={action}
        data-testid="kyc-state"
        className="home-kyc"
      />
      <div className="home-cards">
        <Card size="small" title={t('home.wallet')}>
          <div className="big-num" data-testid="wallet">
            {String(me.mainBalance)}
          </div>
        </Card>
        <Card size="small" title={t('home.mt5')}>
          {t('home.noMt5')}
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
