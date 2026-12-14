import { Alert, Skeleton, Steps } from 'antd';
import { useTranslation } from 'react-i18next';
import { SUPPORT_EMAIL } from '../config/limits';
import { kycState, useKyc } from '../kyc';
import { useSession } from '../session';
import { LoadError } from './common';

/** 认证页只读骨架（方案 3.4：F1 只显示状态和 4 个步骤；表单、上传、补件在 F2） */
export function KycPage() {
  const { t } = useTranslation();
  const { state } = useSession();
  const { view, error, reload } = useKyc();
  if (state.kind !== 'in') return null;
  if (error) return <LoadError error={error} onRetry={reload} />;
  if (!view) return <Skeleton active />;
  const s = kycState(view, state.me.kycLocked);
  return (
    <div className="kyc-skeleton" data-testid="kyc-skeleton">
      <h1>{t('kyc.title')}</h1>
      <Alert type="info" showIcon message={t(`home.kyc_${s}`, { supportEmail: SUPPORT_EMAIL })} />
      <Steps
        className="kyc-steps"
        direction="vertical"
        current={s === 'none' || s === 'revoked' ? 0 : 3}
        items={[1, 2, 3, 4].map((i) => ({ title: t(`kyc.step${i}`), description: t(`kyc.step${i}Desc`) }))}
      />
      <Alert type="warning" message={t('kyc.comingSoon')} data-testid="kyc-coming" />
    </div>
  );
}
