import { useEffect, useState, type FormEvent } from 'react';
import { Link } from 'react-router-dom';
import { Alert, Button, Card, Input, Result, Spin, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import QRCode from 'qrcode';
import { adminName } from '../config/names';
import { api, ApiError, errorText } from '../api';
import { PrefsBar } from '../components/Prefs';

type Info = { maskedEmail: string; name: string; passwordSet: boolean };
type Secret = { otpauthUri: string; manualKey: string };

const SIX = /^\d{6}$/;
/** 密码规则（S-Q42，和后端一致）：8～64 位，同时有字母和数字 */
export const passwordOk = (p: string) => p.length >= 8 && p.length <= 64 && /\p{L}/u.test(p) && /\d/.test(p);

/** 链接里 # 后面的邀请令牌（浏览器不把 # 后面发给服务器，不进访问日志） */
function tokenFromHash(): string {
  const h = globalThis.location?.hash ?? '';
  return h.startsWith('#') ? h.slice(1) : h;
}

/**
 * 接受邀请（说明书 R-14-06、AC-14-54、55）：打开邀请链接 → 设密码 → 用 Authenticator 扫码 → 输 6 位码，绑好才变"在职"，然后去登录页登录。
 * 链接过期、已重发（旧链接作废）、已激活，按后端的错误码说明。不要会话，和登录页一样先过 IP 白名单。
 */
export function InvitePage() {
  const { t, i18n } = useTranslation();
  const [token] = useState(tokenFromHash);
  const [info, setInfo] = useState<Info | null>(null);
  const [fatal, setFatal] = useState<ApiError | null>(null);
  const [password, setPassword] = useState('');
  const [password2, setPassword2] = useState('');
  const [secret, setSecret] = useState<Secret | null>(null);
  const [qr, setQr] = useState('');
  const [code, setCode] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [done, setDone] = useState(false);

  useEffect(() => {
    if (!token) {
      setFatal(new ApiError(404, 'INVITE_INVALID', ''));
      return;
    }
    // crm-latest-request#2：token 变了时，上一个 token 的结果后回来不写
    let live = true;
    api<Info>('/api/admin/auth/invite/check', { token })
      .then((v) => { if (live) setInfo(v); })
      .catch((e: unknown) => { if (live) setFatal(e instanceof ApiError ? e : new ApiError(0, 'NETWORK', '')); });
    return () => { live = false; };
  }, [token]);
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
      if (e instanceof ApiError && ['INVITE_INVALID', 'INVITE_EXPIRED', 'INVITE_USED'].includes(e.code)) setFatal(e);
    } finally {
      setBusy(false);
    }
  };
  const onPassword = (e: FormEvent) => {
    e.preventDefault();
    if (!passwordOk(password)) return setError(t('invite.weak'));
    if (password !== password2) return setError(t('invite.mismatch'));
    void run(async () => {
      setSecret(await api<Secret>('/api/admin/auth/invite/password', { token, password }));
      setPassword('');
      setPassword2('');
    });
  };
  const onBind = (e: FormEvent) => {
    e.preventDefault();
    if (!SIX.test(code)) return setError(t('login.needSix'));
    void run(async () => {
      await api('/api/admin/auth/invite/confirm', { token, code });
      setDone(true);
    });
  };

  let body;
  if (done) {
    body = <Result status="success" title={t('invite.done')} extra={<Link to="/login">{t('invite.toLogin')}</Link>} />;
  } else if (fatal) {
    body = (
      <Result
        status={fatal.code === 'INVITE_USED' ? 'info' : 'error'}
        title={errorText(t, fatal)}
        extra={fatal.code === 'INVITE_USED' ? <Link to="/login">{t('invite.toLogin')}</Link> : undefined}
      />
    );
  } else if (!info) {
    body = <Spin style={{ display: 'block', margin: '24px auto' }} />;
  } else if (!secret) {
    body = (
      <form onSubmit={onPassword}>
        <p data-testid="invite-who">{t('invite.who', info)}</p>
        <label className="field">
          <span className="field-label">{t('invite.password')}</span>
          <Input.Password autoComplete="new-password" value={password} onChange={(e) => setPassword(e.target.value)} />
        </label>
        <label className="field">
          <span className="field-label">{t('invite.password2')}</span>
          <Input.Password autoComplete="new-password" value={password2} onChange={(e) => setPassword2(e.target.value)} />
        </label>
        <p className="hint">{t('invite.rule')}</p>
        {error && <Alert type="error" role="alert" data-testid="invite-error" message={error} style={{ marginBottom: 12 }} />}
        <Button type="primary" htmlType="submit" loading={busy} disabled={busy} block>
          {t('login.next')}
        </Button>
      </form>
    );
  } else {
    body = (
      <form onSubmit={onBind}>
        <Alert type="info" showIcon message={t('invite.scan')} style={{ marginBottom: 12 }} />
        <div className="login-qr">
          {qr ? <img src={qr} width={180} height={180} alt={t('login.qrAlt')} /> : null}
          <Typography.Paragraph>
            {t('login.manualKey')} <Typography.Text code copyable data-testid="manual-key">{secret.manualKey}</Typography.Text>
          </Typography.Paragraph>
        </div>
        <label className="field">
          <span className="field-label">{t('login.newCode')}</span>
          <Input inputMode="numeric" maxLength={6} placeholder="123456" value={code} onChange={(e) => setCode(e.target.value.trim())} />
        </label>
        {error && <Alert type="error" role="alert" data-testid="invite-error" message={error} style={{ marginBottom: 12 }} />}
        <Button type="primary" htmlType="submit" loading={busy} disabled={busy} block>
          {t('login.bind')}
        </Button>
      </form>
    );
  }
  return (
    <div className="login-wrap">
      <PrefsBar />
      <Card className="login-card" title={<h1 className="login-title">{t('invite.title', { admin: adminName(i18n.language) })}</h1>}>
        {body}
      </Card>
    </div>
  );
}
