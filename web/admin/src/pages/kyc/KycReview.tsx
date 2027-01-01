/**
 * 审批详情里的 KYC 审核块（第 2 批 F3，PR-③ 方案 3.8、界面清单 A1～A3）：资料、证件位（点开才取、每次记审计）、大图弹层（水印、无下载、PDF 只画 canvas）、
 * 按项驳回框（驳回项、原因码取后端定死的清单，必填）。接口：GET /api/admin/kyc/{refId}（SP-02）、GET …/doc/{docId}（KH-03）、
 * POST /api/admin/kyc/approvals/{approvalId}/reject。通过、领取、放弃走审批中心原来的接口。
 */
import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Checkbox, Descriptions, Input, Modal, Select, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import type { TFunction } from 'i18next';
import { ApiError, api } from '../../api';
import { can, useMe } from '../../auth/me';
import { Bidi } from '../../safeText';
import { KYC_DOC_TYPES, KYC_REASON_OTHER, KYC_REASON_TEXT_MAX, KYC_REJECT_ITEMS, KYC_REJECT_REASONS, kycItemsFor, kycLabel } from '../../config/kycReject';
import { renderPdf } from './pdfRender';

export interface KycDoc {
  docId: number;
  kind: string;
  contentType: string;
  size: number;
}

export interface KycReviewData {
  applicationId: number;
  customerNo: string;
  customerName: string | null;
  version: number;
  status: string;
  docType: string;
  last4: string;
  expiry: string | null;
  residenceCountry: string | null;
  nationality: string | null;
  rejectItems: { item: string; reasonCode: string; reasonText: string | null }[];
  duplicateSuspected: boolean;
  duplicateCustomerNo: string | null;
  nationalityExcluded: string | null;
  fullName: string | null;
  address: string | null;
  phone: string | null;
  docs: KycDoc[];
  rejectCount: number;
}

/** 看证件要 KH-03；审核块要 SP-02 */
export const KYC_REVIEW_PERM = 'SP-02';
export const KYC_DOC_PERM = 'KH-03';
/** 累计驳回这么多次锁补件（后端 KycApprovalHandler，满 3 次） */
export const KYC_LOCK_AFTER = 3;

/** 客户号分段显示（新格式 12 位按 4-4-4，旧格式原样；同后端 CustomerNo.display） */
export const displayCustomerNo = (no: string) => (/^[0-9A-Z]{12}$/.test(no) ? `${no.slice(0, 4)} ${no.slice(4, 8)} ${no.slice(8)}` : no);

function kycError(t: TFunction, e: unknown): string {
  if (e instanceof ApiError) {
    if (e.status === 403) return t('kyc.err.FORBIDDEN');
    const keys = [`kyc.err.${e.code}`, `apr.err.${e.code}`];
    if (keys.some((k) => t(k, { defaultValue: '' }) !== '')) return t(keys, { ...e.extra });
    if (e.status >= 500 || e.status === 404) return t('kyc.err.unreadable');
    return e.message || t('err.generic');
  }
  return t('err.network');
}

/** 大图弹层：打开才取文件（fetch → Blob，类型只认白名单），关掉就中止下载、revoke 地址；没有下载按钮、有水印 */
export function DocViewer({ appId, doc, onClose }: { appId: number; doc: KycDoc | null; onClose: () => void }) {
  const { t, i18n } = useTranslation();
  const me = useMe();
  const [url, setUrl] = useState<string | null>(null);
  const [pdf, setPdf] = useState<ArrayBuffer | null>(null);
  const [error, setError] = useState('');
  const [openedAt, setOpenedAt] = useState('');
  const pdfBox = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!doc) return;
    const ctl = new AbortController();
    // crm-latest-request#2：除了取消请求，回来写状态前也核一下（换了证件 / 关掉后，读到一半的正文不再写）
    let live = true;
    let objectUrl: string | null = null;
    setUrl(null);
    setPdf(null);
    setError('');
    setOpenedAt(new Date().toISOString().slice(0, 16).replace('T', ' '));
    fetch(`/api/admin/kyc/${appId}/doc/${doc.docId}`, { credentials: 'same-origin', signal: ctl.signal })
      .then(async (res) => {
        if (!res.ok) {
          let body: Record<string, unknown> = {};
          try {
            body = await res.json();
          } catch {
            /* 没有正文 */
          }
          throw new ApiError(res.status, typeof body.code === 'string' ? body.code : `HTTP_${res.status}`, '', { traceId: body.traceId ?? '—' });
        }
        const blob = await res.blob();
        const type = (res.headers.get('Content-Type') ?? blob.type).split(';')[0].trim().toLowerCase();
        if (!(KYC_DOC_TYPES as readonly string[]).includes(type)) throw new ApiError(415, 'TYPE_NOT_ALLOWED', '');
        if (type === 'application/pdf') {
          const buf = await blob.arrayBuffer();
          if (!live) return;
          setPdf(buf);
        } else {
          if (!live) return;
          objectUrl = URL.createObjectURL(new Blob([blob], { type }));
          setUrl(objectUrl);
        }
      })
      .catch((e: unknown) => {
        if (!live || ctl.signal.aborted) return;
        if (e instanceof ApiError && e.code === 'TYPE_NOT_ALLOWED') setError(t('kyc.err.typeNotAllowed'));
        else if (e instanceof ApiError && e.status === 403) setError(t('kyc.err.FORBIDDEN'));
        else if (e instanceof ApiError) setError(t('kyc.err.unreadableTrace', { traceId: String(e.extra.traceId ?? '—') }));
        else setError(t('err.network'));
      });
    return () => {
      live = false;
      ctl.abort();
      if (objectUrl) URL.revokeObjectURL(objectUrl);
    };
  }, [appId, doc, t]);
  useEffect(() => {
    if (!pdf || !pdfBox.current) return;
    const box = pdfBox.current;
    box.replaceChildren();
    const stop = renderPdf(pdf, box, () => setError(t('kyc.err.unreadableTrace', { traceId: '—' })));
    return () => {
      stop();
      box.replaceChildren();
    };
  }, [pdf, t]);
  return (
    <Modal open={!!doc} title={doc ? kycLabel(KYC_REJECT_ITEMS, doc.kind, i18n.language) : ''} onCancel={onClose} footer={null} width={880} destroyOnHidden>
      <div className="kyc-viewer" data-testid="doc-viewer" onContextMenu={(e) => e.preventDefault()}>
        {error && <Alert type="error" showIcon message={error} data-testid="doc-error" />}
        {!error && !url && !pdf && <Spin />}
        {url && <img src={url} alt={doc ? kycLabel(KYC_REJECT_ITEMS, doc.kind, i18n.language) : ''} draggable={false} data-testid="doc-img" />}
        {pdf && <div ref={pdfBox} className="kyc-pdf" data-testid="doc-pdf" />}
        {(url || pdf) && (
          <div className="kyc-watermark" aria-hidden data-testid="watermark">
            {Array.from({ length: 12 }, (_, k) => (
              <span key={k}>{t('kyc.watermark', { name: me?.name ?? '', time: openedAt })}</span>
            ))}
          </div>
        )}
      </div>
    </Modal>
  );
}

interface Pick {
  checked: boolean;
  reason?: string;
  text: string;
}

/** 按项驳回框：至少勾一项、每项都要选原因、选了"其他"要写说明（一次列全）；结果由后端生成总原因 */
export function KycRejectModal({
  open,
  approvalId,
  docType,
  rejectCount,
  onClose,
  onDone,
  onStale,
}: {
  open: boolean;
  approvalId: number;
  docType: string;
  rejectCount: number;
  onClose: () => void;
  onDone: () => void;
  onStale: () => void;
}) {
  const { t, i18n } = useTranslation();
  const items = kycItemsFor(docType);
  const [picks, setPicks] = useState<Record<string, Pick>>({});
  // 校验错误按当前勾选实时算（crm-regression-fix-b#1 第 9 项：以前点"驳回"时算一次存起来，勾上以后"至少勾一项"还挂着）；
  // tried = 点过一次"驳回"才显示（打开弹窗时不先报错）；服务器回的错误单独存，改了勾选就清掉
  const [tried, setTried] = useState(false);
  const [serverError, setServerError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    if (open) {
      setPicks({});
      setTried(false);
      setServerError(null);
    }
  }, [open]);
  const chosen = items.filter((i) => picks[i.code]?.checked);
  const invalid: string[] = [];
  if (chosen.length === 0) invalid.push(t('kyc.rej.pickOne'));
  if (chosen.some((i) => !picks[i.code].reason)) invalid.push(t('kyc.rej.pickReason'));
  if (chosen.some((i) => picks[i.code].reason === KYC_REASON_OTHER && !picks[i.code].text.trim())) invalid.push(t('kyc.rej.otherText'));
  const errors = [...(tried ? invalid : []), ...(serverError ? [serverError] : [])];
  const set = (code: string, p: Partial<Pick>) => {
    setServerError(null);
    setPicks((x) => ({ ...x, [code]: { ...{ checked: false, text: '' }, ...x[code], ...p } }));
  };
  const submit = async () => {
    setTried(true);
    setServerError(null);
    if (invalid.length > 0) return;
    setBusy(true);
    try {
      await api(`/api/admin/kyc/approvals/${approvalId}/reject`, {
        items: chosen.map((i) => ({ item: i.code, reasonCode: picks[i.code].reason, reasonText: picks[i.code].text.trim() || null })),
      });
      onDone();
    } catch (e) {
      setServerError(kycError(t, e));
      // 领取过期、别人改过：页面同时刷新成最新状态（写了一半的不保留）
      if (e instanceof ApiError && e.status === 409) onStale();
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal
      open={open}
      title={t('kyc.rej.title')}
      onCancel={onClose}
      onOk={() => void submit()}
      okText={t('kyc.rej.ok')}
      okButtonProps={{ danger: true, loading: busy, disabled: busy }}
      cancelText={t('staff.cancel')}
      width={640}
      destroyOnHidden
    >
      {rejectCount >= KYC_LOCK_AFTER - 1 && <Alert type="warning" showIcon message={t('kyc.lockWarn', { n: rejectCount })} style={{ marginBottom: 12 }} data-testid="lock-warn" />}
      <div className="kyc-rej" data-testid="reject-items">
        {items.map((i) => {
          const p = picks[i.code];
          return (
            <div key={i.code} className="kyc-rej-row" data-testid={`rej-${i.code}`}>
              <Checkbox checked={!!p?.checked} onChange={(e) => set(i.code, { checked: e.target.checked })}>
                {i18n.language.startsWith('en') ? i.en : i.zh}
              </Checkbox>
              {p?.checked && (
                <>
                  <Select
                    className="kyc-rej-reason"
                    placeholder={t('kyc.rej.reasonPh')}
                    value={p.reason}
                    onChange={(v) => set(i.code, { reason: v })}
                    options={KYC_REJECT_REASONS.map((r) => ({ value: r.code, label: i18n.language.startsWith('en') ? r.en : r.zh }))}
                    aria-label={t('kyc.rej.reasonOf', { item: i18n.language.startsWith('en') ? i.en : i.zh })}
                  />
                  <Input.TextArea
                    className="kyc-rej-text"
                    rows={1}
                    autoSize={{ minRows: 1, maxRows: 4 }}
                    value={p.text}
                    count={{ show: true, max: KYC_REASON_TEXT_MAX, strategy: (s) => [...s].length, exceedFormatter: (s, { max }) => [...s].slice(0, max).join('') }}
                    placeholder={p.reason === KYC_REASON_OTHER ? t('kyc.rej.textRequired') : t('kyc.rej.textPh')}
                    onChange={(e) => set(i.code, { text: e.target.value })}
                    aria-label={t('kyc.rej.textOf', { item: i18n.language.startsWith('en') ? i.en : i.zh })}
                  />
                </>
              )}
            </div>
          );
        })}
      </div>
      {errors.length > 0 && (
        <Alert
          type="error"
          showIcon
          style={{ marginTop: 12 }}
          data-testid="reject-error"
          message={
            <ul className="kyc-rej-errs">
              {errors.map((e) => (
                <li key={e}>{e}</li>
              ))}
            </ul>
          }
        />
      )}
    </Modal>
  );
}

/** KYC 审核块（审批详情里，type = KYC 时） */
export function KycReviewBlock({ refId, reload = 0, onData }: { refId: string; reload?: number; onData?: (d: KycReviewData) => void }) {
  const { t, i18n } = useTranslation();
  const me = useMe();
  const [d, setD] = useState<KycReviewData | null>(null);
  const [error, setError] = useState('');
  const [viewing, setViewing] = useState<KycDoc | null>(null);
  useEffect(() => {
    if (!can(me, KYC_REVIEW_PERM)) return;
    // crm-latest-request#2：换了申请单 / 重新加载时，上一次的回应后回来不写
    let live = true;
    api<KycReviewData>(`/api/admin/kyc/${refId}`)
      .then((r) => {
        if (!live) return;
        setD(r);
        onData?.(r);
      })
      .catch((e: unknown) => { if (live) setError(kycError(t, e)); });
    // 领取、通过、驳回之后 reload 变：重新取（旧的先留着，不闪）
    return () => { live = false; };
  }, [refId, reload, me, t, onData]);
  if (!can(me, KYC_REVIEW_PERM)) return <Alert type="warning" showIcon message={t('kyc.noReviewPerm')} style={{ marginTop: 12 }} data-testid="kyc-no-perm" />;
  if (error) return <Alert type="error" showIcon message={error} style={{ marginTop: 12 }} data-testid="kyc-error" />;
  if (!d) return <Spin style={{ marginTop: 12 }} />;
  const country = (c: string | null) => c ?? '—';
  const canDoc = can(me, KYC_DOC_PERM);
  return (
    <div className="kyc-block" data-testid="kyc-block">
      <h2 className="kyc-title">{t('kyc.title')}</h2>
      {d.duplicateSuspected && <Alert type="error" showIcon message={t('kyc.duplicate', { no: displayCustomerNo(d.duplicateCustomerNo ?? '') })} style={{ marginBottom: 8 }} data-testid="kyc-dup" />}
      {d.nationalityExcluded && <Alert type="error" showIcon message={t('kyc.natExcluded', { country: d.nationalityExcluded })} style={{ marginBottom: 8 }} data-testid="kyc-nat" />}
      {d.rejectCount >= KYC_LOCK_AFTER - 1 && <Alert type="warning" showIcon message={t('kyc.lockWarn', { n: d.rejectCount })} style={{ marginBottom: 8 }} />}
      <Descriptions size="small" bordered column={{ xs: 1, md: 2 }} className="kyc-info">
        <Descriptions.Item label={t('kyc.f.customerNo')}>
          <span className="mono" data-testid="kyc-customer-no">
            {displayCustomerNo(d.customerNo)}
          </span>
        </Descriptions.Item>
        <Descriptions.Item label={t('kyc.f.fullName')}>{d.fullName ? <Bidi text={d.fullName} /> : '—'}</Descriptions.Item>
        <Descriptions.Item label={t('kyc.f.version')}>{t('kyc.versionN', { version: d.version, n: d.rejectCount })}</Descriptions.Item>
        <Descriptions.Item label={t('kyc.f.docType')}>{t(`kyc.docType.${d.docType}`, { defaultValue: d.docType })}</Descriptions.Item>
        <Descriptions.Item label={t('kyc.f.docNo')}>
          <span className="mono" data-testid="kyc-last4">
            ****{d.last4}
          </span>
        </Descriptions.Item>
        <Descriptions.Item label={t('kyc.f.expiry')}>{d.expiry ?? '—'}</Descriptions.Item>
        <Descriptions.Item label={t('kyc.f.nationality')}>{country(d.nationality)}</Descriptions.Item>
        <Descriptions.Item label={t('kyc.f.residence')}>{country(d.residenceCountry)}</Descriptions.Item>
        <Descriptions.Item label={t('kyc.f.address')}>{d.address ? <Bidi multiline text={d.address} /> : '—'}</Descriptions.Item>
        <Descriptions.Item label={t('kyc.f.phone')}>{d.phone ? <Bidi text={d.phone} /> : '—'}</Descriptions.Item>
      </Descriptions>
      <div className="kyc-docs" data-testid="kyc-docs">
        {d.docs.map((doc) => (
          <Button key={doc.docId} onClick={() => setViewing(doc)} disabled={!canDoc} data-testid={`doc-${doc.kind}`}>
            {kycLabel(KYC_REJECT_ITEMS, doc.kind, i18n.language)}
          </Button>
        ))}
        <span className="subtle">{canDoc ? t('kyc.docHint') : t('kyc.err.FORBIDDEN')}</span>
      </div>
      {d.rejectItems.length > 0 && (
        <Alert
          type="info"
          showIcon
          style={{ marginTop: 8 }}
          data-testid="kyc-reject-items"
          message={t('kyc.lastRejected')}
          description={
            <ul>
              {d.rejectItems.map((r) => (
                <li key={r.item}>
                  {kycLabel(KYC_REJECT_ITEMS, r.item, i18n.language)}：{kycLabel(KYC_REJECT_REASONS, r.reasonCode, i18n.language)}
                  {r.reasonText && (
                    <>
                      {' · '}
                      <Bidi text={r.reasonText} />
                    </>
                  )}
                </li>
              ))}
            </ul>
          }
        />
      )}
      <DocViewer appId={d.applicationId} doc={viewing} onClose={() => setViewing(null)} />
    </div>
  );
}
