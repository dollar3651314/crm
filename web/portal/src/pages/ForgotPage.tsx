import { useEffect, useState } from 'react';
import { Alert, Button, Form, Input, Result } from 'antd';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { ApiError, api, cooldownSeconds, errorText, waitMinutes } from '../api';
import { CODE_EXPIRE_MINUTES, CODE_INPUT_MAX, EMAIL_MAX, PASSWORD_MAX, PASSWORD_MIN, RESEND_SECONDS } from '../config/limits';
import { EMAIL_RE, passwordOk } from '../lib/validate';
import { Wrap } from './common';

/** 找回密码（方案 3.3、界面清单 P7）：邮箱 → 验证码 + 新密码 → "已退出所有设备"。发码后不论邮箱在不在都是同一句（不暴露是否注册） */
export function ForgotPage() {
  const { t } = useTranslation();
  const nav = useNavigate();
  const [email, setEmail] = useState('');
  const [code, setCode] = useState('');
  const [password, setPassword] = useState('');
  const [sent, setSent] = useState(false);
  const [left, setLeft] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [done, setDone] = useState(false);
  useEffect(() => {
    if (left <= 0) return;
    const id = setTimeout(() => setLeft((n) => n - 1), 1000);
    return () => clearTimeout(id);
  }, [left]);

  async function send() {
    setError(null);
    if (!EMAIL_RE.test(email.trim())) return setError(t('reg.emailBad'));
    setBusy(true);
    try {
      await api('/api/portal/auth/code', { email: email.trim(), purpose: 'reset' });
      setSent(true);
      setLeft(RESEND_SECONDS);
    } catch (e) {
      const wait = cooldownSeconds(e);
      if (wait > 0) setLeft(wait);
      setError(errorText(t, e, 'code'));
    } finally {
      setBusy(false);
    }
  }

  async function submit() {
    setError(null);
    if (!passwordOk(password)) return setError(t('reg.passwordWeak', { min: PASSWORD_MIN }));
    setBusy(true);
    try {
      await api('/api/portal/auth/reset-password', { email: email.trim(), code: code.trim(), password });
      setDone(true);
    } catch (e) {
      setError(e instanceof ApiError && e.code === 'PASSWORD_WEAK' ? t('reg.passwordWeak', { min: PASSWORD_MIN }) : errorText(t, e, 'submit'));
    } finally {
      setBusy(false);
    }
  }

  if (done) {
    return (
      <div className="auth-card">
        <Result
          status="success"
          title={t('forgot.done')}
          extra={
            <Button type="primary" onClick={() => nav(`/login?email=${encodeURIComponent(email.trim())}`)}>
              {t('forgot.goLogin')}
            </Button>
          }
        />
      </div>
    );
  }

  return (
    <div className="auth-card">
      <h1>{t('forgot.title')}</h1>
      <Form layout="vertical" className="auth-form" onFinish={sent ? submit : send} requiredMark={false} noValidate>
        <Form.Item label={t('login.email')}>
          <div className="code-row">
            <Input type="email" value={email} maxLength={EMAIL_MAX} onChange={(e) => setEmail(e.target.value)} aria-label={t('login.email')} />
            <Button onClick={send} disabled={(busy && !sent) || left > 0} loading={busy && !sent}>
              {left > 0 ? (waitMinutes(left) ? t('reg.resendInMin', { m: waitMinutes(left) }) : t('reg.resendIn', { s: left })) : sent ? t('reg.resend') : t('reg.sendCode')}
            </Button>
          </div>
        </Form.Item>
        {sent && <Alert type="success" showIcon message={<Wrap>{t('forgot.sent', { expireMinutes: CODE_EXPIRE_MINUTES })}</Wrap>} data-testid="reset-sent" />}
        {sent && (
          <>
            <Form.Item label={t('reg.code')}>
              <Input inputMode="numeric" value={code} maxLength={CODE_INPUT_MAX} onChange={(e) => setCode(e.target.value)} aria-label={t('reg.code')} />
            </Form.Item>
            <Form.Item label={t('forgot.newPassword')} help={t('reg.passwordHint', { min: PASSWORD_MIN })}>
              <Input.Password
                autoComplete="new-password"
                value={password}
                maxLength={PASSWORD_MAX}
                onChange={(e) => setPassword(e.target.value)}
                aria-label={t('forgot.newPassword')}
              />
            </Form.Item>
          </>
        )}
        {error && <Alert type="error" showIcon message={error} data-testid="forgot-error" />}
        {sent && (
          <div className="sticky-actions">
            <Button type="primary" htmlType="submit" block loading={busy} disabled={busy}>
              {t('forgot.submit')}
            </Button>
          </div>
        )}
      </Form>
    </div>
  );
}
