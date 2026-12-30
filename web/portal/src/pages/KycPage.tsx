import { Alert, Button, Checkbox, Form, Input, Progress, Radio, Select, Skeleton, Steps } from 'antd';
import { useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useLocation, useNavigate } from 'react-router-dom';
import { ApiError, api, errorText } from '../api';
import { FILE_FIELD, KYC_ITEMS, KYC_REASONS, PROFILE, filesFor, itemsFor, label, type DocType } from '../config/kycItems';
import {
  KYC_ADDRESS_MAX,
  KYC_DOC_NO_MAX,
  KYC_FILE_MAX_MB,
  KYC_LOCK_AFTER,
  KYC_MIN_AGE,
  KYC_NAME_MAX,
  KYC_PHONE_MAX,
  KYC_TOTAL_MAX_MB,
  KYC_UPLOAD_MAX_SECONDS,
  SUPPORT_EMAIL,
} from '../config/limits';
import { kycState, useKyc, type KycView } from '../kyc';
import { UPLOAD_ABORTED, UPLOAD_DROPPED, checkFile, mb, uploadKyc, type FileProblem, type Upload, type UploadProgress } from '../kycUpload';
import { countryOptions } from '../lib/countries';
import { useSession } from '../session';
import { LoadError, Wrap } from './common';
import { PageHead } from '../components/PageHead';

interface Ping {
  serverDay?: string;
  serverOffsetHours?: number;
}

interface Profile {
  fullName: string;
  birthDate: string;
  nationality?: string;
  country?: string;
  address: string;
  phone: string;
  docType: DocType;
  docNo: string;
  expiry: string;
}

type Errors = Partial<Record<keyof Profile, string>>;

const PHONE_RE = /^\+?[0-9][0-9 -]*[0-9]$/;
const cp = (s: string) => [...s].length;

/** UTC 的 "2026-12-14T08:20:18" → 服务器时间 "2026-12-14 10:20"（取不到偏移就写 UTC） */
export function serverTimeText(utc: string | null | undefined, offset: number | null): string {
  if (!utc) return '—';
  const d = new Date(`${utc.replace(' ', 'T')}${/Z|[+-]\d\d:?\d\d$/.test(utc) ? '' : 'Z'}`);
  if (Number.isNaN(d.getTime())) return utc;
  if (offset === null) return `${d.toISOString().slice(0, 16).replace('T', ' ')} UTC`;
  return new Date(d.getTime() + offset * 3600_000).toISOString().slice(0, 16).replace('T', ' ');
}

/** 满 18 岁（按服务器日；和后端 b.plusYears(18).isAfter(today) 一样） */
export function isAdult(birth: string, serverDay: string): boolean {
  const [y, m, d] = birth.split('-').map(Number);
  const [ty, tm, td] = serverDay.split('-').map(Number);
  if (!y || !ty) return true;
  const age = ty - y - (tm < m || (tm === m && td < d) ? 1 : 0);
  return age >= KYC_MIN_AGE;
}

/** 认证页（方案 3.4，第 2 批 F2）：未提交 / 已撤销 → 4 步提交；审核中只读；被驳回只开放被驳回的项；已锁联系客服；已认证 */
export function KycPage() {
  const { t } = useTranslation();
  const { state } = useSession();
  const { view, error, reload } = useKyc();
  const [ping, setPing] = useState<Ping>({});
  useEffect(() => {
    api<Ping>('/api/ping').then(setPing, () => setPing({}));
  }, []);
  if (state.kind !== 'in') return null;
  if (error) return <LoadError error={error} onRetry={reload} />;
  if (!view) return <Skeleton active />;
  const s = kycState(view, state.me.kycLocked);
  const offset = Number.isInteger(ping.serverOffsetHours) ? (ping.serverOffsetHours as number) : null;
  return (
    <div className="kyc-page">
      <PageHead><h1>{t('kyc.title')}</h1></PageHead>
      {s === 'pending' && <Pending view={view} offset={offset} />}
      {s === 'approved' && (
        <Alert type="success" showIcon message={t('kyc.approvedAt', { time: serverTimeText(view.decidedAtUtc, offset) })} data-testid="kyc-approved" />
      )}
      {s === 'locked' && (
        <Alert type="error" showIcon message={t('kyc.locked', { lockAfter: KYC_LOCK_AFTER, supportEmail: SUPPORT_EMAIL })} data-testid="kyc-locked" />
      )}
      {(s === 'none' || s === 'revoked' || s === 'rejected') && view.canEdit && (
        <KycForm view={view} revoked={s === 'revoked'} serverDay={ping.serverDay ?? null} defaultCountry={state.me.country} onDone={reload} />
      )}
    </div>
  );
}

function Pending({ view, offset }: { view: KycView; offset: number | null }) {
  const { t } = useTranslation();
  return (
    <div data-testid="kyc-pending">
      <Alert type="info" showIcon message={t('kyc.pendingMsg')} />
      <Steps
        className="kyc-steps"
        current={1}
        items={[
          { title: t('kyc.pendingSubmitted', { time: serverTimeText(view.submittedAtUtc, offset) }) },
          { title: t('kyc.pendingReview') },
          { title: t('kyc.pendingDone') },
        ]}
      />
    </div>
  );
}

type StepKey = 'profile' | 'agree' | 'files' | 'confirm';

function KycForm({
  view,
  revoked,
  serverDay,
  defaultCountry,
  onDone,
}: {
  view: KycView;
  revoked: boolean;
  serverDay: string | null;
  defaultCountry: string;
  onDone: () => void;
}) {
  const { t, i18n } = useTranslation();
  const lang = i18n.language;
  const rework = view.status === 'REJECTED';
  const [profile, setProfile] = useState<Profile>({
    fullName: '',
    birthDate: '',
    nationality: undefined,
    country: defaultCountry || undefined,
    address: '',
    phone: '',
    docType: (rework && view.docType === 'PASSPORT' ? 'PASSPORT' : 'ID_CARD') as DocType,
    docNo: '',
    expiry: '',
  });
  const docType: DocType = rework ? ((view.docType as DocType) ?? 'ID_CARD') : profile.docType;
  const open = useMemo(() => (rework ? (view.openItems ?? []) : itemsFor(docType)), [rework, view.openItems, docType]);
  const profileOpen = open.includes(PROFILE);
  const slots = filesFor(docType).filter((k) => open.includes(k));
  const agreeNeeded = view.agreementsNeeded !== false;
  const steps: StepKey[] = [...(profileOpen ? (['profile'] as const) : []), ...(agreeNeeded ? (['agree'] as const) : []), ...(slots.length ? (['files'] as const) : []), 'confirm'];
  // 步骤进浏览器历史（crm-regression-fix-b#1 第 9 项，测试经理回归 M 第 2 轮 🟡9）：下一步 = 压一条 history（state.kycStep），
  // 上一步 / 浏览器后退 = 回上一条，填过的资料还在（都在本组件的 state 里）；浏览器前进也能回到后面的步骤。
  // reached = 这次打开后校验通过、走到过的最远一步：刷新后资料没了，历史里的 kycStep 再大也从第 1 步开始；
  // 回到前面的步骤改了内容，reached 退回当前步，浏览器"前进"不能跳过重新校验。
  const location = useLocation();
  const navigate = useNavigate();
  const histStep = Number((location.state as { kycStep?: unknown } | null)?.kycStep) || 0;
  const [reached, setReached] = useState(0);
  const step = Math.max(0, Math.min(histStep, reached, steps.length - 1));
  const key = steps[step];
  const goStep = (n: number) => navigate(`${location.pathname}${location.search}`, { state: { ...(location.state as object | null), kycStep: n } });
  const back = () => navigate(-1);
  const [dirty, setDirty] = useState(false);
  const touch = () => {
    setDirty(true);
    setReached((r) => Math.min(r, step));
  };
  useEffect(() => {
    // 刚打开（含刷新）时历史里停在后面的步骤：资料已经没了，把这一条改回第 1 步
    if (histStep > 0) navigate(`${location.pathname}${location.search}`, { replace: true, state: { ...(location.state as object | null), kycStep: 0 } });
    // eslint-disable-next-line react-hooks/exhaustive-deps -- 只在打开时做一次
  }, []);
  useEffect(() => {
    // 填了没提交就刷新 / 关页：浏览器自己的"离开此页？"提示
    if (!dirty) return;
    const warn = (e: BeforeUnloadEvent) => {
      e.preventDefault();
      e.returnValue = '';
    };
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [dirty]);

  const [excluded, setExcluded] = useState<string[]>([]);
  useEffect(() => {
    api<{ excludedCountries: string[] }>('/api/portal/auth/config').then((c) => setExcluded(c.excludedCountries ?? []), () => setExcluded([]));
  }, []);

  const [errors, setErrors] = useState<Errors>({});
  const [agree, setAgree] = useState({ terms: false, risk: false });
  const [agreeErr, setAgreeErr] = useState(false);
  const [files, setFiles] = useState<Record<string, File | undefined>>({});
  const [fileErr, setFileErr] = useState<Record<string, FileProblem | 'missing' | undefined>>({});
  const [progress, setProgress] = useState<UploadProgress | null>(null);
  const [submitErr, setSubmitErr] = useState<string | null>(null);
  const busy = useRef(false);
  const [uploading, setUploading] = useState(false);
  const upload = useRef<Upload | null>(null);
  useEffect(() => () => upload.current?.cancel(), []);

  const set = (p: Partial<Profile>) => {
    touch();
    setProfile((x) => ({ ...x, ...p }));
  };
  const countries = useMemo(() => countryOptions(lang), [lang]);
  const countryExcluded = !!profile.country && excluded.includes(profile.country);

  function validateProfile(): boolean {
    const e: Errors = {};
    const req = t('kyc.v.required');
    if (!profile.fullName.trim()) e.fullName = req;
    else if (cp(profile.fullName.trim()) > KYC_NAME_MAX) e.fullName = t('kyc.v.tooLong', { max: KYC_NAME_MAX });
    if (!profile.birthDate) e.birthDate = req;
    else if (serverDay && (profile.birthDate > serverDay || !isAdult(profile.birthDate, serverDay))) e.birthDate = t('err.UNDER_18', { min: KYC_MIN_AGE });
    if (!profile.nationality) e.nationality = req;
    if (!profile.country) e.country = req;
    else if (countryExcluded) e.country = t('err.COUNTRY_EXCLUDED');
    if (!profile.address.trim()) e.address = req;
    else if (cp(profile.address.trim()) > KYC_ADDRESS_MAX) e.address = t('kyc.v.tooLong', { max: KYC_ADDRESS_MAX });
    const ph = profile.phone.trim();
    const digits = ph.replace(/[ -]/g, '').replace(/^\+/, '');
    if (!ph) e.phone = req;
    else if (ph.length > KYC_PHONE_MAX || !PHONE_RE.test(ph) || digits.length < 6 || digits.length > 20) e.phone = t('err.PHONE_INVALID');
    const no = profile.docNo.replace(/[\s-]/g, '');
    if (!no) e.docNo = req;
    else if (no.length < 5 || cp(no) > KYC_DOC_NO_MAX) e.docNo = t('err.DOC_NO_INVALID');
    if (!profile.expiry) e.expiry = req;
    else if (serverDay && profile.expiry < serverDay) e.expiry = t('err.DOC_EXPIRED');
    setErrors(e);
    return Object.keys(e).length === 0;
  }

  function validateFiles(): boolean {
    const e: typeof fileErr = {};
    for (const k of slots) if (!files[k]) e[k] = 'missing';
    for (const k of slots) if (fileErr[k] && fileErr[k] !== 'missing') e[k] = fileErr[k];
    setFileErr(e);
    return Object.keys(e).length === 0 && totalBytes() <= KYC_TOTAL_MAX_MB * 1024 * 1024;
  }

  const totalBytes = () => slots.reduce((n, k) => n + (files[k]?.size ?? 0), 0);

  function next() {
    if (key === 'profile' && !validateProfile()) return;
    if (key === 'agree' && !(agree.terms && agree.risk)) {
      setAgreeErr(true);
      return;
    }
    if (key === 'files' && !validateFiles()) return;
    setReached((r) => Math.max(r, step + 1));
    goStep(step + 1);
  }

  async function pick(k: string, f: File | undefined) {
    touch();
    setFiles((x) => ({ ...x, [k]: f }));
    setFileErr((x) => ({ ...x, [k]: undefined }));
    if (!f) return;
    const p = await checkFile(f);
    if (p) setFileErr((x) => ({ ...x, [k]: p }));
  }

  async function submit() {
    if (busy.current) return; // 双击只发一个请求（AC-02-58）
    busy.current = true;
    setUploading(true);
    setSubmitErr(null);
    setProgress({ pct: 0, secondsLeft: null, slow: false });
    const form = new FormData();
    if (profileOpen) {
      form.append('fullName', profile.fullName.trim());
      form.append('birthDate', profile.birthDate);
      form.append('nationality', profile.nationality ?? '');
      form.append('country', profile.country ?? '');
      form.append('address', profile.address.trim());
      form.append('phone', profile.phone.trim());
      form.append('docType', docType);
      form.append('docNo', profile.docNo.trim());
      form.append('expiry', profile.expiry);
    }
    if (agreeNeeded) {
      form.append('terms', view.agreementVersions?.TERMS ?? '');
      form.append('risk', view.agreementVersions?.RISK ?? '');
    }
    for (const k of slots) {
      const f = files[k];
      if (f) form.append(FILE_FIELD[k], f, f.name);
    }
    try {
      upload.current = uploadKyc(form, setProgress);
      await upload.current.done;
      setDirty(false);
      onDone();
    } catch (e) {
      setProgress(null);
      setSubmitErr(submitText(e));
      if (e instanceof ApiError && e.code === 'KYC_PENDING') onDone();
    } finally {
      upload.current = null;
      busy.current = false;
      setUploading(false);
    }
  }

  function submitText(e: unknown): string {
    if (e instanceof ApiError) {
      if (e.code === UPLOAD_ABORTED) return t('kyc.up.cancelled');
      if (e.code === UPLOAD_DROPPED || e.status === 408) return t('kyc.up.dropped', { maxSeconds: KYC_UPLOAD_MAX_SECONDS });
      if (e.status === 413 || e.code === 'DOC_TOO_LARGE') return t('kyc.up.tooLarge', { maxMb: KYC_FILE_MAX_MB, totalMb: KYC_TOTAL_MAX_MB });
      const item = typeof e.extra.item === 'string' ? label(KYC_ITEMS, e.extra.item, lang) : '';
      if (i18n.exists(`kyc.err.${e.code}`)) return t(`kyc.err.${e.code}`, { item, supportEmail: SUPPORT_EMAIL, lockAfter: KYC_LOCK_AFTER });
    }
    return errorText(t, e, 'submit');
  }

  const accepted = itemsFor(docType).filter((k) => !open.includes(k));
  const fileText = (p: FileProblem | 'missing', f?: File) =>
    p === 'tooBig' ? t('kyc.file.tooBig', { size: f ? mb(f.size) : '', maxMb: KYC_FILE_MAX_MB }) : t(`kyc.file.${p}`);

  return (
    <div className="kyc-form" data-testid="kyc-form">
      {revoked && <Alert type="warning" showIcon message={t('home.kyc_revoked')} />}
      {rework && (
        <Alert
          type="warning"
          showIcon
          data-testid="kyc-rejected"
          message={t('kyc.rejectedTitle')}
          description={
            <div>
              <ul className="kyc-reasons" data-testid="kyc-reasons">
                {(view.rejectItems ?? []).map((r) => (
                  <li key={r.item}>
                    <Wrap>
                      {t('kyc.rejectLine', { item: label(KYC_ITEMS, r.item, lang), reason: label(KYC_REASONS, r.reasonCode, lang) })}
                      {r.reasonText ? ` · ${r.reasonText}` : ''}
                    </Wrap>
                  </li>
                ))}
              </ul>
              {accepted.length > 0 && (
                <div className="kyc-accepted" data-testid="kyc-accepted">
                  {t('kyc.accepted', { items: accepted.map((k) => label(KYC_ITEMS, k, lang)).join(lang.startsWith('en') ? ', ' : '、') })}
                </div>
              )}
            </div>
          }
        />
      )}
      <Steps className="kyc-steps" size="small" current={step} items={steps.map((k) => ({ title: t(`kyc.s.${k}`) }))} responsive={false} />

      {key === 'profile' && (
        <Form layout="vertical" className="kyc-section" noValidate data-testid="step-profile" onFinish={next}>
          <Form.Item label={t('kyc.f.fullName')} validateStatus={errors.fullName ? 'error' : undefined} help={errors.fullName ?? t('kyc.f.fullNameHint')}>
            <Input aria-label={t('kyc.f.fullName')} value={profile.fullName} maxLength={KYC_NAME_MAX} onChange={(e) => set({ fullName: e.target.value })} autoComplete="name" />
          </Form.Item>
          <Form.Item label={t('kyc.f.birthDate')} validateStatus={errors.birthDate ? 'error' : undefined} help={errors.birthDate}>
            <Input aria-label={t('kyc.f.birthDate')} type="date" value={profile.birthDate} max={serverDay ?? undefined} onChange={(e) => set({ birthDate: e.target.value })} autoComplete="bday" />
          </Form.Item>
          <Form.Item label={t('kyc.f.nationality')} validateStatus={errors.nationality ? 'error' : undefined} help={errors.nationality}>
            <Select aria-label={t('kyc.f.nationality')} showSearch optionFilterProp="label" options={countries} value={profile.nationality} onChange={(v) => set({ nationality: v })} />
          </Form.Item>
          <Form.Item label={t('kyc.f.country')} validateStatus={errors.country || countryExcluded ? 'error' : undefined} help={countryExcluded ? t('err.COUNTRY_EXCLUDED') : errors.country}>
            <Select aria-label={t('kyc.f.country')} showSearch optionFilterProp="label" options={countries} value={profile.country} onChange={(v) => set({ country: v })} />
          </Form.Item>
          <Form.Item label={t('kyc.f.address')} validateStatus={errors.address ? 'error' : undefined} help={errors.address}>
            <Input aria-label={t('kyc.f.address')} value={profile.address} maxLength={KYC_ADDRESS_MAX} onChange={(e) => set({ address: e.target.value })} autoComplete="street-address" />
          </Form.Item>
          <Form.Item label={t('kyc.f.phone')} validateStatus={errors.phone ? 'error' : undefined} help={errors.phone}>
            <Input aria-label={t('kyc.f.phone')} type="tel" value={profile.phone} maxLength={KYC_PHONE_MAX} onChange={(e) => set({ phone: e.target.value })} autoComplete="tel" />
          </Form.Item>
          <Form.Item label={t('kyc.f.docType')}>
            <Radio.Group
              value={docType}
              disabled={rework}
              onChange={(e) => {
                set({ docType: e.target.value as DocType });
                setFiles({});
                setFileErr({});
              }}
              options={[
                { value: 'ID_CARD', label: t('kyc.docType.ID_CARD') },
                { value: 'PASSPORT', label: t('kyc.docType.PASSPORT') },
              ]}
            />
          </Form.Item>
          <Form.Item label={t('kyc.f.docNo')} validateStatus={errors.docNo ? 'error' : undefined} help={errors.docNo}>
            <Input aria-label={t('kyc.f.docNo')} value={profile.docNo} maxLength={KYC_DOC_NO_MAX} onChange={(e) => set({ docNo: e.target.value })} autoComplete="off" />
          </Form.Item>
          <Form.Item label={t('kyc.f.expiry')} validateStatus={errors.expiry ? 'error' : undefined} help={errors.expiry}>
            <Input aria-label={t('kyc.f.expiry')} type="date" value={profile.expiry} min={serverDay ?? undefined} onChange={(e) => set({ expiry: e.target.value })} />
          </Form.Item>
          <Nav step={step} onBack={back} nextDisabled={countryExcluded} />
        </Form>
      )}

      {key === 'agree' && (
        <Form layout="vertical" className="kyc-section" noValidate data-testid="step-agree" onFinish={next}>
          <p>{t('kyc.agreeIntro')}</p>
          <Checkbox checked={agree.terms} onChange={(e) => {
            touch();
            setAgree((a) => ({ ...a, terms: e.target.checked }));
          }}>
            {t('kyc.agreeTerms', { v: view.agreementVersions?.TERMS ?? '' })}
          </Checkbox>
          <Checkbox checked={agree.risk} onChange={(e) => {
            touch();
            setAgree((a) => ({ ...a, risk: e.target.checked }));
          }}>
            {t('kyc.agreeRisk', { v: view.agreementVersions?.RISK ?? '' })}
          </Checkbox>
          {agreeErr && !(agree.terms && agree.risk) && <Alert type="error" showIcon message={t('err.AGREEMENT_REQUIRED')} data-testid="agree-error" />}
          <Nav step={step} onBack={back} />
        </Form>
      )}

      {key === 'files' && (
        <Form layout="vertical" className="kyc-section" noValidate data-testid="step-files" onFinish={next}>
          <p className="kyc-hint">{t('kyc.file.rules', { maxMb: KYC_FILE_MAX_MB, totalMb: KYC_TOTAL_MAX_MB })}</p>
          {slots.map((k) => (
            <Form.Item
              key={k}
              label={label(KYC_ITEMS, k, lang)}
              extra={t(`kyc.slot.${k}`)}
              validateStatus={fileErr[k] ? 'error' : undefined}
              help={fileErr[k] ? fileText(fileErr[k]!, files[k]) : files[k] ? `${files[k]!.name} · ${mb(files[k]!.size)} MB` : undefined}
            >
              <input
                type="file"
                className="kyc-file"
                data-testid={`file-${k}`}
                aria-label={label(KYC_ITEMS, k, lang)}
                accept=".jpg,.jpeg,.png,.pdf,image/jpeg,image/png,application/pdf"
                onChange={(e) => void pick(k, e.target.files?.[0])}
              />
            </Form.Item>
          ))}
          {totalBytes() > KYC_TOTAL_MAX_MB * 1024 * 1024 && (
            <Alert type="error" showIcon message={t('kyc.up.tooLarge', { maxMb: KYC_FILE_MAX_MB, totalMb: KYC_TOTAL_MAX_MB })} />
          )}
          <Nav step={step} onBack={back} />
        </Form>
      )}

      {key === 'confirm' && (
        <div className="kyc-section" data-testid="step-confirm">
          <p>{t(rework ? 'kyc.confirmRework' : 'kyc.confirmIntro')}</p>
          <ul className="kyc-summary">
            {profileOpen && (
              <li>
                <Wrap>
                  {label(KYC_ITEMS, PROFILE, lang)}：{profile.fullName} · {t(`kyc.docType.${docType}`)} ****{profile.docNo.replace(/[\s-]/g, '').slice(-4)}
                </Wrap>
              </li>
            )}
            {slots.map((k) => (
              <li key={k}>
                <Wrap>
                  {label(KYC_ITEMS, k, lang)}：{files[k]?.name}
                </Wrap>
              </li>
            ))}
          </ul>
          {progress && (
            <div className="kyc-progress" data-testid="upload-progress">
              <Progress percent={progress.pct} size="small" />
              <span>
                {progress.secondsLeft === null ? t('kyc.up.starting', { pct: progress.pct }) : t('kyc.up.progress', { pct: progress.pct, sec: progress.secondsLeft })}
              </span>
              {progress.slow && <Alert type="warning" showIcon message={t('kyc.up.slow', { maxSeconds: KYC_UPLOAD_MAX_SECONDS })} data-testid="upload-slow" />}
            </div>
          )}
          {submitErr && <Alert type="error" showIcon message={submitErr} data-testid="submit-error" />}
          <div className="kyc-nav">
            {uploading ? (
              <Button onClick={() => upload.current?.cancel()}>{t('kyc.up.cancel')}</Button>
            ) : (
              step > 0 && <Button onClick={back}>{t('kyc.back')}</Button>
            )}
            <Button type="primary" loading={uploading} disabled={uploading} onClick={() => void submit()} data-testid="kyc-submit">
              {t(submitErr ? 'kyc.resubmit' : 'kyc.submit')}
            </Button>
          </div>
        </div>
      )}
    </div>
  );
}

function Nav({ step, onBack, nextDisabled }: { step: number; onBack: () => void; nextDisabled?: boolean }) {
  const { t } = useTranslation();
  return (
    <div className="kyc-nav">
      {step > 0 && <Button onClick={onBack}>{t('kyc.back')}</Button>}
      <Button type="primary" htmlType="submit" disabled={nextDisabled}>
        {t('kyc.next')}
      </Button>
    </div>
  );
}
