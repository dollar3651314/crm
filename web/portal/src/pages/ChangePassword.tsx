import { useEffect, useState } from 'react';
import { Alert, Button, Form, Input, Modal } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api, cooldownSeconds, errorText, waitMinutes } from '../api';
import { CODE_EXPIRE_MINUTES, CODE_INPUT_MAX, PASSWORD_MAX, PASSWORD_MIN, RESEND_SECONDS } from '../config/limits';
import { passwordOk } from '../lib/validate';
import { Wrap } from './common';

/**
 * 我的 › 安全 › 改登录密码（原型 me 页"安全"卡，crm-proto-gap#1 第 1 项）：复用找回密码那两个接口——
 * 验证码发到自己的邮箱（`/api/portal/auth/code` purpose=reset）→ 输验证码 + 新密码（`/api/portal/auth/reset-password`）。
 * 改成功后服务器撤销这个客户的所有会话（包括当前这个），所以 onDone 让页面退出并去登录页提示"用新密码登录"。
 */
export function ChangePassword({ email, onDone }: { email: string; onDone: () => void }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const [code, setCode] = useState('');
  const [password, setPassword] = useState('');
  const [confirm, setConfirm] = useState('');
  const [sent, setSent] = useState(false);
  const [left, setLeft] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    if (left <= 0) return;
    const id = setTimeout(() => setLeft((n) => n - 1), 1000);
    return () => clearTimeout(id);
  }, [left]);

  function close() {
    setOpen(false);
    setCode('');
    setPassword('');
    setConfirm('');
    setError(null);
  }

  async function send() {
    setError(null);
    setBusy(true);
    try {
      await api('/api/portal/auth/code', { email, purpose: 'reset' });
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
    if (!code.trim()) return setError(t('pwd.codeEmpty'));
    if (!passwordOk(password)) return setError(t('reg.passwordWeak', { min: PASSWORD_MIN }));
    if (password !== confirm) return setError(t('pwd.mismatch'));
    setBusy(true);
    try {
      await api('/api/portal/auth/reset-password', { email, code: code.trim(), password });
      close();
      onDone();
    } catch (e) {
      setError(e instanceof ApiError && e.code === 'PASSWORD_WEAK' ? t('reg.passwordWeak', { min: PASSWORD_MIN }) : errorText(t, e, 'submit'));
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <div className="sec-row">
        <div className="sec-main">
          <b>{t('pwd.title')}</b>
          <span className="muted">{t('pwd.rowHint')}</span>
        </div>
        <Button onClick={() => setOpen(true)} data-testid="pwd-open">
          {t('pwd.change')}
        </Button>
      </div>
      <Modal open={open} title={t('pwd.title')} onCancel={close} footer={null} destroyOnHidden width={460}>
        <Form layout="vertical" onFinish={sent ? submit : send} requiredMark={false} noValidate data-testid="pwd-form">
          <Alert type="info" showIcon message={<Wrap>{t('pwd.note', { email })}</Wrap>} style={{ marginBottom: 12 }} />
          <Form.Item label={t('reg.code')}>
            <div className="code-row">
              <Input inputMode="numeric" value={code} maxLength={CODE_INPUT_MAX} onChange={(e) => setCode(e.target.value)} aria-label={t('reg.code')} disabled={!sent} />
              <Button onClick={send} disabled={(busy && !sent) || left > 0} loading={busy && !sent} data-testid="pwd-send">
                {left > 0 ? (waitMinutes(left) ? t('reg.resendInMin', { m: waitMinutes(left) }) : t('reg.resendIn', { s: left })) : sent ? t('reg.resend') : t('reg.sendCode')}
              </Button>
            </div>
          </Form.Item>
          {sent && <Alert type="success" showIcon message={t('pwd.sent', { expireMinutes: CODE_EXPIRE_MINUTES })} data-testid="pwd-sent" style={{ marginBottom: 12 }} />}
          <Form.Item label={t('forgot.newPassword')} help={t('reg.passwordHint', { min: PASSWORD_MIN })}>
            <Input.Password autoComplete="new-password" value={password} maxLength={PASSWORD_MAX} onChange={(e) => setPassword(e.target.value)} aria-label={t('forgot.newPassword')} />
          </Form.Item>
          <Form.Item label={t('pwd.confirm')}>
            <Input.Password autoComplete="new-password" value={confirm} maxLength={PASSWORD_MAX} onChange={(e) => setConfirm(e.target.value)} aria-label={t('pwd.confirm')} />
          </Form.Item>
          {error && <Alert type="error" showIcon message={error} data-testid="pwd-error" style={{ marginBottom: 12 }} />}
          <Button type="primary" htmlType="submit" block loading={busy && sent} disabled={(busy && sent) || !sent} data-testid="pwd-submit">
            {t('pwd.submit')}
          </Button>
        </Form>
      </Modal>
    </>
  );
}
