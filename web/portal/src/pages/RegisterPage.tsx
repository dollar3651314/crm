import { useEffect, useMemo, useState } from 'react';
import { Alert, Button, Form, Input, Result, Select, Steps } from 'antd';
import { Trans, useTranslation } from 'react-i18next';
import { Link, useLocation, useNavigate } from 'react-router-dom';
import { ApiError, api, cooldownSeconds, errorText, waitMinutes } from '../api';
import { CODE_EXPIRE_MINUTES, CODE_INPUT_MAX, EMAIL_MAX, PASSWORD_MAX, PASSWORD_MIN, RESEND_SECONDS } from '../config/limits';
import { countryOptions } from '../lib/countries';
import { EMAIL_RE, passwordOk } from '../lib/validate';
import { useSession } from '../session';
import { Wrap } from './common';

interface Referrer {
  referrer: string | null;
  promoCode: string | null;
}
interface Config {
  excludedCountries: string[];
  codeExpireMinutes: number;
  resendSeconds: number;
  /** AC-01-06：后台 设置 › 应急开关 关了注册时是超管写的原因，开着是空串 */
  registerPausedReason?: string | null;
}
type FieldErrors = Partial<Record<'country' | 'email' | 'code' | 'password', string>>;


/** 注册页（方案 3.1、界面清单 P1、P2、P4、P5）：居住国家第一项 → 邮箱 + 发码 → 验证码 → 密码 → 推广码（选填） */
export function RegisterPage() {
  const { t, i18n } = useTranslation();
  const nav = useNavigate();
  const loc = useLocation();
  const { refresh } = useSession();
  const linkCode = (loc.state as { linkCode?: string } | null)?.linkCode ?? null;
  const [config, setConfig] = useState<Config | null>(null);
  const [ref, setRef] = useState<Referrer>({ referrer: null, promoCode: null });
  const [country, setCountry] = useState<string | undefined>();
  const [email, setEmail] = useState('');
  const [code, setCode] = useState('');
  const [password, setPassword] = useState('');
  const [promo, setPromo] = useState(linkCode ?? '');
  const [promoTouched, setPromoTouched] = useState(false);
  const [sentTo, setSentTo] = useState<string | null>(null);
  const [left, setLeft] = useState(0);
  const [sending, setSending] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [errors, setErrors] = useState<FieldErrors>({});
  const [formError, setFormError] = useState<string | null>(null);
  const [taken, setTaken] = useState(false);
  /** 发码 / 提交时后端才说注册关了（页面打开后才关）：用它的原因 */
  const [pausedNow, setPausedNow] = useState<string | null>(null);

  useEffect(() => {
    // crm-latest-request#2：重跑时上一次的回应后回来不写
    let live = true;
    api<Config>('/api/portal/auth/config').then((v) => { if (live) setConfig(v); }, () => { if (live) setConfig(null); });
    // 推荐人条（G1）：按 Cookie 回打码名和推广码；失败、没有都不提示
    api<Referrer>('/api/portal/auth/referrer').then(
      (r) => {
        if (!live) return;
        setRef(r);
        if (r.promoCode && !linkCode) setPromo(r.promoCode);
      },
      () => {},
    );
    return () => { live = false; };
  }, [linkCode]);
  useEffect(() => {
    if (left <= 0) return;
    const id = setTimeout(() => setLeft((n) => n - 1), 1000);
    return () => clearTimeout(id);
  }, [left]);

  const excluded = !!country && !!config?.excludedCountries.includes(country);
  // 后端开着时回空串（不是 null）：空串也算开着
  const paused = pausedNow ?? (config?.registerPausedReason || null);
  const locked = !country || excluded || paused !== null;
  const options = useMemo(() => countryOptions(i18n.language), [i18n.language]);
  const expireMinutes = config?.codeExpireMinutes ?? CODE_EXPIRE_MINUTES;
  const resendSeconds = config?.resendSeconds ?? RESEND_SECONDS;
  const n = Object.values(errors).filter(Boolean).length;
  const changedPromo = promoTouched && promo.trim() !== (ref.promoCode ?? linkCode ?? '');

  function fail(e: unknown, scene: 'code' | 'submit') {
    if (e instanceof ApiError) {
      if (e.code === 'EMAIL_TAKEN') return setTaken(true);
      if (e.code === 'REGISTER_PAUSED') return setPausedNow(e.message || t('reg.pausedNoWhy'));
      if (e.code === 'COUNTRY_EXCLUDED' || e.code === 'COUNTRY_INVALID') return setErrors((x) => ({ ...x, country: errorText(t, e) }));
      if (e.code === 'EMAIL_INVALID') return setErrors((x) => ({ ...x, email: t('reg.emailBad') }));
      if (e.code === 'CODE_INVALID') return setErrors((x) => ({ ...x, code: errorText(t, e) }));
      if (e.code === 'PASSWORD_WEAK') return setErrors((x) => ({ ...x, password: t('reg.passwordWeak', { min: PASSWORD_MIN }) }));
    }
    setFormError(errorText(t, e, scene));
  }

  async function sendCode() {
    setFormError(null);
    setTaken(false);
    if (!EMAIL_RE.test(email.trim())) return setErrors((x) => ({ ...x, email: t('reg.emailBad') }));
    setSending(true);
    try {
      await api('/api/portal/auth/code', { email: email.trim(), purpose: 'register', country });
      setSentTo(email.trim());
      setLeft(resendSeconds);
    } catch (e) {
      const wait = cooldownSeconds(e);
      if (wait > 0) setLeft(wait);
      fail(e, 'code');
    } finally {
      setSending(false);
    }
  }

  async function submit() {
    setFormError(null);
    setTaken(false);
    const next: FieldErrors = {};
    if (!country) next.country = t('reg.countryRequired');
    if (!EMAIL_RE.test(email.trim())) next.email = t('reg.emailBad');
    if (!code.trim()) next.code = t('reg.codeRequired');
    if (!passwordOk(password)) next.password = t('reg.passwordWeak', { min: PASSWORD_MIN });
    setErrors(next);
    if (Object.keys(next).length > 0 || excluded || paused !== null) return;
    // 推广码只有客户自己改过才提交（P2）；/promo 没记上时网址里的码当"推广链接"带上（promoVia: LINK）
    const body: Record<string, unknown> = { email: email.trim(), code: code.trim(), password, country, lang: i18n.language.startsWith('zh') ? 'zh' : 'en' };
    if (changedPromo) {
      if (promo.trim()) body.promoCode = promo.trim();
    } else if (linkCode) {
      body.promoCode = linkCode;
      body.promoVia = 'LINK';
    }
    setSubmitting(true);
    try {
      await api('/api/portal/auth/register', body);
      // 注册成功即登录：读到会话后换到成功页（/welcome 要登录才能看）
      await refresh('signin');
      nav('/welcome', { replace: true });
    } catch (e) {
      fail(e, 'submit');
    } finally {
      setSubmitting(false);
    }
  }

  const referrerBar = changedPromo || linkCode ? (
    <Alert type="info" showIcon message={t('reg.refYours')} data-testid="referrer-bar" />
  ) : ref.referrer ? (
    <Alert type="info" showIcon message={<Wrap>{t('reg.refBy', { name: ref.referrer })}</Wrap>} description={t('reg.refFilled')} data-testid="referrer-bar" />
  ) : (
    <Alert type="info" showIcon message={t('reg.refNone')} data-testid="referrer-bar" />
  );

  return (
    <div className="auth-card">
      <h1>{t('reg.title')}</h1>
      {paused !== null && <Alert type="error" showIcon message={t('reg.paused')} description={<Wrap>{paused}</Wrap>} data-testid="register-paused" />}
      {referrerBar}
      <Form layout="vertical" className="auth-form" onFinish={submit} requiredMark={false} noValidate>
        <Form.Item label={t('reg.country')} validateStatus={errors.country || excluded ? 'error' : undefined} help={excluded ? t('err.COUNTRY_EXCLUDED') : errors.country}>
          <Select
            showSearch
            optionFilterProp="label"
            value={country}
            onChange={(v) => {
              setCountry(v);
              setErrors((x) => ({ ...x, country: undefined }));
            }}
            options={options}
            placeholder={t('reg.countryPh')}
            aria-label={t('reg.country')}
            data-testid="country"
          />
        </Form.Item>
        <Form.Item label={t('reg.email')} validateStatus={errors.email ? 'error' : undefined} help={errors.email}>
          <div className="code-row">
            <Input
              type="email"
              autoComplete="email"
              value={email}
              maxLength={EMAIL_MAX}
              disabled={locked}
              onChange={(e) => {
                setEmail(e.target.value);
                setErrors((x) => ({ ...x, email: undefined }));
              }}
              aria-label={t('reg.email')}
            />
            <Button onClick={sendCode} disabled={sending || (locked || left > 0)} loading={sending}>
              {left > 0 ? (waitMinutes(left) ? t('reg.resendInMin', { m: waitMinutes(left) }) : t('reg.resendIn', { s: left })) : sentTo ? t('reg.resend') : t('reg.sendCode')}
            </Button>
          </div>
        </Form.Item>
        {sentTo && (
          <Alert
            type="success"
            showIcon
            className="code-sent"
            message={<Wrap>{t('reg.codeSent', { email: sentTo, expireMinutes, resendSeconds })}</Wrap>}
            data-testid="code-sent"
          />
        )}
        {taken && (
          <Alert
            type="warning"
            showIcon
            data-testid="email-taken"
            message={
              <Trans i18nKey="reg.taken" components={{ a: <Link to={`/login?email=${encodeURIComponent(email.trim())}`} /> }} />
            }
          />
        )}
        <Form.Item label={t('reg.code')} validateStatus={errors.code ? 'error' : undefined} help={errors.code}>
          <Input
            inputMode="numeric"
            autoComplete="one-time-code"
            value={code}
            maxLength={CODE_INPUT_MAX}
            disabled={locked}
            onChange={(e) => {
              setCode(e.target.value);
              setErrors((x) => ({ ...x, code: undefined }));
            }}
            aria-label={t('reg.code')}
          />
        </Form.Item>
        <Form.Item label={t('reg.password')} validateStatus={errors.password ? 'error' : undefined} help={errors.password ?? t('reg.passwordHint', { min: PASSWORD_MIN })}>
          <Input.Password
            autoComplete="new-password"
            value={password}
            maxLength={PASSWORD_MAX}
            disabled={locked}
            onChange={(e) => {
              setPassword(e.target.value);
              setErrors((x) => ({ ...x, password: undefined }));
            }}
            aria-label={t('reg.password')}
          />
        </Form.Item>
        <Form.Item label={t('reg.promo')}>
          <Input
            value={promo}
            maxLength={24}
            disabled={locked}
            onChange={(e) => {
              setPromo(e.target.value);
              setPromoTouched(true);
            }}
            aria-label={t('reg.promo')}
          />
        </Form.Item>
        {formError && <Alert type="error" showIcon message={formError} data-testid="form-error" />}
        <div className="sticky-actions">
          {n > 0 && <div className="fix-count">{t('reg.fixCount', { count: n })}</div>}
          <Button type="primary" htmlType="submit" block loading={submitting} disabled={submitting || (excluded || paused !== null)}>
            {t('reg.submit')}
          </Button>
          <div className="auth-links">
            <Trans i18nKey="reg.haveAccount" components={{ a: <Link to="/login" /> }} />
          </div>
        </div>
      </Form>
    </div>
  );
}

/** 注册成功页（界面清单 P5）：去认证 / 跳过；下面是新手 4 步（引导弹窗没做，见 PR"待统一修复"） */
export function RegisterDone() {
  const { t } = useTranslation();
  const nav = useNavigate();
  return (
    <div className="auth-card" data-testid="register-done">
      <Result
        status="success"
        title={t('reg.doneTitle')}
        subTitle={t('reg.doneDesc')}
        extra={[
          <Button type="primary" key="kyc" onClick={() => nav('/kyc')}>
            {t('reg.goKyc')}
          </Button>,
          <Button key="home" onClick={() => nav('/')}>
            {t('reg.skip')}
          </Button>,
        ]}
      />
      <Steps
        direction="vertical"
        size="small"
        current={0}
        items={[1, 2, 3, 4].map((i) => ({ title: t(`reg.guide${i}`), description: t(`reg.guide${i}Desc`) }))}
      />
    </div>
  );
}
