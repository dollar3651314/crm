import { useState } from 'react';
import { Alert, Button, Form, Input } from 'antd';
import { Trans, useTranslation } from 'react-i18next';
import { Link, useLocation, useNavigate, useSearchParams } from 'react-router-dom';
import { ApiError, api, errorText } from '../api';
import { EMAIL_MAX, PASSWORD_MAX, SUPPORT_EMAIL } from '../config/limits';
import { safeNext } from '../lib/safeNext';
import { useSession } from '../session';

/** 登录页（方案 3.2、界面清单 P8）：锁定和密码错同一句（D2）；成功回原页，只认站内相对路径 */
export function LoginPage() {
  const { t } = useTranslation();
  const nav = useNavigate();
  const [params] = useSearchParams();
  // 主动退出回来（守卫带 state.loggedOut，网址不带参数）：提示"已退出"（crm-portal-logout-race#1）
  const loggedOut = (useLocation().state as { loggedOut?: boolean } | null)?.loggedOut === true;
  const { refresh } = useSession();
  const [email, setEmail] = useState(params.get('email') ?? '');
  const [password, setPassword] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function submit() {
    if (busy) return;
    setError(null);
    setBusy(true);
    try {
      await api('/api/portal/auth/login', { email: email.trim(), password });
      await refresh('signin');
      nav(safeNext(params.get('next')), { replace: true });
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) setError(t('err.BAD_CREDENTIALS'));
      else if (e instanceof ApiError && e.code === 'CUSTOMER_DISABLED') setError(t('err.CUSTOMER_DISABLED', { supportEmail: SUPPORT_EMAIL }));
      else setError(errorText(t, e, 'submit'));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="auth-card">
      <h1>{t('login.title')}</h1>
      {loggedOut && !params.get('expired') && <Alert type="info" showIcon message={t('login.loggedOut')} data-testid="logged-out" />}
      {params.get('expired') && <Alert type="warning" showIcon message={t('login.expired')} data-testid="expired" />}
      {params.get('changed') && <Alert type="success" showIcon message={t('login.pwdChanged')} data-testid="pwd-changed" />}
      <Form layout="vertical" className="auth-form" onFinish={submit} requiredMark={false} noValidate>
        <Form.Item label={t('login.email')}>
          <Input type="email" autoComplete="email" value={email} maxLength={EMAIL_MAX} onChange={(e) => setEmail(e.target.value)} aria-label={t('login.email')} />
        </Form.Item>
        <Form.Item label={t('login.password')}>
          <Input.Password
            autoComplete="current-password"
            value={password}
            maxLength={PASSWORD_MAX}
            onChange={(e) => setPassword(e.target.value)}
            aria-label={t('login.password')}
          />
        </Form.Item>
        {error && <Alert type="error" showIcon message={error} data-testid="login-error" />}
        <div className="sticky-actions">
          <Button type="primary" htmlType="submit" block loading={busy} disabled={busy || (!email.trim() || !password)}>
            {t('login.submit')}
          </Button>
          <div className="auth-links">
            <Link to="/forgot">{t('login.forgot')}</Link>
            <span>
              <Trans i18nKey="login.noAccount" components={{ a: <Link to="/register" /> }} />
            </span>
          </div>
        </div>
      </Form>
    </div>
  );
}
