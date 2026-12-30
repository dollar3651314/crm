import { useState } from 'react';
import { App as AntApp, Button, Descriptions, Radio, Typography } from 'antd';
import { CopyOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { api, beginSignOut } from '../api';
import { setLanguage } from '../i18n';
import { displayCustomerNo } from '../lib/customerNo';
import { countryName } from '../lib/countries';
import { kycState, useKyc } from '../kyc';
import { useSession, type Me } from '../session';
import { useThemeMode, type ThemeChoice } from '../themeMode';
import { ChangePassword } from './ChangePassword';
import { Wrap } from './common';
import { PageHead } from '../components/PageHead';

/** 客户经理：已分配显示销售姓名和工作邮箱；待分配"正在为你安排客户经理"（方案 3.5、Amos 12-08） */
export function ManagerLine({ me }: { me: Me }) {
  const { t } = useTranslation();
  if (!me.accountManager) return <>{t('me.managerPending')}</>;
  return (
    <span data-testid="manager">
      {me.accountManager.name} · <a href={`mailto:${me.accountManager.email}`}>{me.accountManager.email}</a>
    </span>
  );
}

/** 我的（方案 3.6、界面清单 P15）：客户号分段 + 复制、资料、推荐人（只读）、客户经理；安全（改登录密码，crm-proto-gap#1）；语言、主题；退出 */
export function MePage() {
  const { t, i18n } = useTranslation();
  const { message } = AntApp.useApp();
  const { state, signedOut } = useSession();
  const { choice, setChoice } = useThemeMode();
  const { view } = useKyc();
  const [leaving, setLeaving] = useState(false);
  if (state.kind !== 'in') return null;
  const me = state.me;
  const zh = i18n.language.startsWith('zh');

  async function copy() {
    try {
      await navigator.clipboard.writeText(me.customerNo);
      message.success(t('me.copied'));
    } catch {
      message.error(t('me.copyFailed'));
    }
  }
  async function logout() {
    setLeaving(true);
    // 先于退出请求：之前发出、退出后才回 401 的请求（换页时的未读数、KYC 状态）不再把"已退出"盖成"登录已过期"（crm-portal-logout-race#1）
    beginSignOut();
    // 退出失败也清本地状态、回登录页（方案 3.6）
    await api('/api/portal/auth/logout', {}).catch(() => {});
    signedOut('logout');
  }
  function lang(v: 'zh-CN' | 'en') {
    setLanguage(v);
    api('/api/portal/auth/lang', { lang: v === 'en' ? 'en' : 'zh' }).catch(() => {});
  }

  return (
    <div className="me">
      <PageHead><h1>{t('me.title')}</h1></PageHead>
      <Descriptions column={1} bordered size="small" className="me-info">
        <Descriptions.Item label={t('me.customerNo')}>
          <span className="cust-no" data-testid="customer-no">
            {displayCustomerNo(me.customerNo)}
          </span>
          <Button size="small" type="link" icon={<CopyOutlined />} onClick={copy} aria-label={t('me.copy')}>
            {t('me.copy')}
          </Button>
          <Typography.Text type="secondary" className="cust-no-hint">
            {t('me.customerNoHint')}
          </Typography.Text>
        </Descriptions.Item>
        <Descriptions.Item label={t('me.name')}>{me.name ? <Wrap>{me.name}</Wrap> : t('me.none')}</Descriptions.Item>
        <Descriptions.Item label={t('me.email')}>
          <Wrap>{me.email}</Wrap>
        </Descriptions.Item>
        <Descriptions.Item label={t('me.country')}>{countryName(me.country, i18n.language)}</Descriptions.Item>
        <Descriptions.Item label={t('me.kyc')}>
          <span data-testid="me-kyc">{view ? t(`me.kyc_${kycState(view, me.kycLocked)}`) : '…'}</span>
        </Descriptions.Item>
        <Descriptions.Item label={t('me.referrer')}>{me.referrer ? <Wrap>{me.referrer}</Wrap> : t('me.none')}</Descriptions.Item>
        <Descriptions.Item label={t('me.manager')}>
          <Wrap>
            <ManagerLine me={me} />
          </Wrap>
        </Descriptions.Item>
      </Descriptions>
      <section className="me-security" aria-labelledby="me-security-h" data-testid="me-security">
        <h2 id="me-security-h">{t('me.security')}</h2>
        <ChangePassword email={me.email} onDone={() => signedOut('passwordChanged')} />
      </section>
      <div className="me-prefs">
        <div className="pref-row">
          <span className="pref-label">{t('me.language')}</span>
          <Radio.Group value={zh ? 'zh-CN' : 'en'} onChange={(e) => lang(e.target.value)} optionType="button" aria-label={t('me.language')}>
            <Radio.Button value="zh-CN">中文</Radio.Button>
            <Radio.Button value="en">English</Radio.Button>
          </Radio.Group>
        </div>
        <div className="pref-row">
          <span className="pref-label">{t('me.theme')}</span>
          <Radio.Group value={choice} onChange={(e) => setChoice(e.target.value as ThemeChoice)} optionType="button" aria-label={t('me.theme')}>
            <Radio.Button value="system">{t('me.themeSystem')}</Radio.Button>
            <Radio.Button value="light">{t('me.themeLight')}</Radio.Button>
            <Radio.Button value="dark">{t('me.themeDark')}</Radio.Button>
          </Radio.Group>
        </div>
      </div>
      <Button danger onClick={logout} loading={leaving} disabled={leaving} data-testid="logout">
        {t('me.logout')}
      </Button>
    </div>
  );
}
