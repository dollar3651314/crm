import { useEffect, useState, type FormEvent } from 'react';
import { clearListState } from '../listState';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { Alert, Button, Card, Input, Space, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import QRCode from 'qrcode';
import { adminName } from '../config/names';
import { api, ApiError, errorText } from '../api';
import { safeBack } from '../auth/me';
import { PrefsBar } from '../components/Prefs';

/** 密码对了以后的下一步；REBIND 时带打码的邮箱（验证码发到哪）和绑定截止时刻（服务器时间，yyyy-MM-dd HH:mm） */
type Step = { next: 'TOTP' | 'REBIND'; ticket: string; maskedEmail?: string | null; rebindDeadline?: string | null };
type Secret = { otpauthUri: string; manualKey: string };

const SIX = /^\d{6}$/;

/**
 * 登录页（原型 v6 ⑭-3）：邮箱 + 密码 →「下一步」→ 2FA 6 位码 →「登录」。
 * 2FA 被超管重置过的员工：密码对了以后只能进"绑定 2FA"——先发邮箱验证码并验过，才给新的二维码；输对新 2FA 的 6 位码才算绑好，
 * 然后回到输 2FA 那一步正常登录（AC-14-63、66）。二维码在验过邮箱后才出现（比原型多一道：没验邮箱拿不到新密钥）。
 * 登录后回到 back 指的原页（AC-14-56）；错误按错误码显示（白名单外、锁定剩余时间、太频繁、重置已过期……）。
 * 右上角有语言、主题切换（PR #8 产品复审 🟡1）。
 */
export function LoginPage() {
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const [params] = useSearchParams();
  const back = safeBack(params.get('back'));
  const reason = params.get('reason');
  const [step, setStep] = useState<'password' | 'totp' | 'rebind'>('password');
  const [ticket, setTicket] = useState('');
  const [rebind, setRebind] = useState<{ email: string; deadline: string } | null>(null);
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [code, setCode] = useState('');
  const [mailCode, setMailCode] = useState('');
  const [secret, setSecret] = useState<Secret | null>(null);
  const [qr, setQr] = useState('');
  const [newCode, setNewCode] = useState('');
  const [error, setError] = useState('');
  const [info, setInfo] = useState(reason ? t([`auth.reason.${reason}`, 'auth.reason.default']) : '');
  const [busy, setBusy] = useState(false);
  const [cooldown, setCooldown] = useState(0);

  // 回到登录页（退出、会话过期、被踢）就清掉列表记住的筛选：换人登录不能带上一位的筛选（说明书 35 的 LB-6；Q8）
  useEffect(clearListState, []);
  useEffect(() => {
    if (cooldown <= 0) return;
    const id = setTimeout(() => setCooldown(cooldown - 1), 1000);
    return () => clearTimeout(id);
  }, [cooldown]);
  useEffect(() => {
    if (!secret) return;
    let alive = true;
    QRCode.toDataURL(secret.otpauthUri, { margin: 1, width: 180 })
      .then((u) => alive && setQr(u))
      .catch(() => alive && setQr(''));
    return () => {
      alive = false;
    };
  }, [secret]);

  const run = async (fn: () => Promise<void>) => {
    setBusy(true);
    setError('');
    try {
      await fn();
    } catch (e) {
      setError(errorText(t, e));
      // 登录票据过期（10 分钟）就回到第一步重新输密码
      if (e instanceof ApiError && e.code === 'TICKET_INVALID') {
        setStep('password');
        setSecret(null);
      }
    } finally {
      setBusy(false);
    }
  };
  const goStep = (s: Step) => {
    setTicket(s.ticket);
    setCode('');
    if (s.next === 'REBIND') setRebind({ email: s.maskedEmail ?? '', deadline: s.rebindDeadline ?? '' });
    setStep(s.next === 'REBIND' ? 'rebind' : 'totp');
  };
  const onPassword = (e: FormEvent) => {
    e.preventDefault();
    void run(async () => {
      setInfo('');
      goStep(await api<Step>('/api/admin/auth/login', { email, password }));
      setPassword('');
    });
  };
  const onTotp = (e: FormEvent) => {
    e.preventDefault();
    if (!SIX.test(code)) return setError(t('login.needSix'));
    void run(async () => {
      await api('/api/admin/auth/totp', { ticket, code });
      navigate(back, { replace: true });
    });
  };
  const sendMail = () =>
    void run(async () => {
      await api('/api/admin/auth/rebind/send-code', { ticket });
      setCooldown(60);
      setInfo(t('login.mailSent'));
    });
  const verifyMail = () => {
    if (!SIX.test(mailCode)) return setError(t('login.needSix'));
    void run(async () => {
      setSecret(await api<Secret>('/api/admin/auth/rebind/verify-code', { ticket, code: mailCode }));
      setInfo('');
    });
  };
  const onBind = (e: FormEvent) => {
    e.preventDefault();
    if (!SIX.test(newCode)) return setError(t('login.needSix'));
    void run(async () => {
      goStep(await api<Step>('/api/admin/auth/rebind/confirm', { ticket, code: newCode }));
      setSecret(null);
      setInfo(t('login.bound'));
    });
  };
  const backToPassword = () => {
    setStep('password');
    setSecret(null);
    setError('');
    setInfo('');
  };

  return (
    <div className="login-wrap">
      <PrefsBar />
      <Card className="login-card" title={<h1 className="login-title">{t('login.title', { admin: adminName(i18n.language) })}</h1>}>
        {info && <Alert type="info" showIcon message={info} style={{ marginBottom: 12 }} />}
        {step === 'password' && (
          <form onSubmit={onPassword} aria-label={t('login.title', { admin: adminName(i18n.language) })}>
            <label className="field">
              <span className="field-label">{t('login.email')}</span>
              <Input type="email" autoComplete="username" value={email} onChange={(e) => setEmail(e.target.value)} required />
            </label>
            <label className="field">
              <span className="field-label">{t('login.password')}</span>
              <Input.Password autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} required />
            </label>
            {error && <Alert type="error" role="alert" data-testid="login-error" message={error} style={{ marginBottom: 12 }} />}
            <Button type="primary" htmlType="submit" loading={busy} disabled={busy} block>
              {t('login.next')}
            </Button>
          </form>
        )}
        {step === 'totp' && (
          <form onSubmit={onTotp}>
            <p>{t('login.totpHint')}</p>
            <label className="field">
              <span className="field-label">{t('login.code')}</span>
              <Input inputMode="numeric" autoComplete="one-time-code" maxLength={6} placeholder="123456" value={code} onChange={(e) => setCode(e.target.value.trim())} autoFocus />
            </label>
            {error && <Alert type="error" role="alert" data-testid="login-error" message={error} style={{ marginBottom: 12 }} />}
            <Space>
              <Button onClick={backToPassword}>{t('login.back')}</Button>
              <Button type="primary" htmlType="submit" loading={busy} disabled={busy}>
                {t('login.submit')}
              </Button>
            </Space>
          </form>
        )}
        {step === 'rebind' && (
          <form onSubmit={onBind}>
            <Alert
              type="warning"
              showIcon
              message={t('login.rebindHint')}
              description={rebind && rebind.email && rebind.deadline ? <span data-testid="rebind-where">{t('login.rebindWhere', rebind)}</span> : undefined}
              style={{ marginBottom: 12 }}
            />
            <label className="field">
              <span className="field-label">{t('login.mailCode')}</span>
              <Space.Compact style={{ width: '100%' }}>
                <Input inputMode="numeric" maxLength={6} placeholder={t('login.sixDigits')} value={mailCode} onChange={(e) => setMailCode(e.target.value.trim())} disabled={!!secret} />
                <Button onClick={sendMail} disabled={busy || cooldown > 0 || !!secret}>
                  {cooldown > 0 ? t('login.resendIn', { s: cooldown }) : t('login.sendMail')}
                </Button>
                <Button onClick={verifyMail} disabled={busy || !!secret}>
                  {t('login.verifyMail')}
                </Button>
              </Space.Compact>
            </label>
            {secret && (
              <>
                <div className="login-qr">
                  {qr ? <img src={qr} width={180} height={180} alt={t('login.qrAlt')} /> : null}
                  <Typography.Paragraph>
                    {t('login.manualKey')} <Typography.Text code copyable data-testid="manual-key">{secret.manualKey}</Typography.Text>
                  </Typography.Paragraph>
                </div>
                <label className="field">
                  <span className="field-label">{t('login.newCode')}</span>
                  <Input inputMode="numeric" maxLength={6} placeholder="123456" value={newCode} onChange={(e) => setNewCode(e.target.value.trim())} />
                </label>
              </>
            )}
            {error && <Alert type="error" role="alert" data-testid="login-error" message={error} style={{ marginBottom: 12 }} />}
            <Space>
              <Button onClick={backToPassword}>{t('login.back')}</Button>
              <Button type="primary" htmlType="submit" loading={busy} disabled={busy || !secret}>
                {t('login.bind')}
              </Button>
            </Space>
          </form>
        )}
      </Card>
    </div>
  );
}
