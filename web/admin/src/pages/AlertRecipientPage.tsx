import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Input, Modal, Skeleton, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import type { TFunction } from 'i18next';
import { ApiError, api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { Bidi } from '../safeText';
import { NoPermission } from './StaffPage';
import { SettingsTabs } from './TemplatePage';
import { ALERTS_CHANGED_EVENT } from './homeTodos';
import { PageHead } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 设置 › 提醒邮箱（原型 v6 settings 页的 mail 标签 recipEditor；需求 08 的 R-08-12、AC-08-56，32 的 E-32；第 1 批 D4-c）。要 XT-04（★）。
 * 6 类固定顺序，每类一行：类别名、已填的邮箱（小块，带测试邮件状态、× 删除），右边"加一个邮箱"。
 *   - 格式不对当场提示（和后端同一条规则：去首尾空格后 ≤ 254 个字符、可见 ASCII、本地部分最多 64 个、域名带点），不发请求；
 *   - 添加后后端发一封测试邮件"已加入 crm 提醒"，状态取发件箱那封信的最终结果：发送中 / 已发 / 发送失败（发送中时每 5 秒重取一次，最多 2 分钟）；
 *     发送失败的邮箱照样保存，旁边有"重发测试邮件"；
 *   - 删除先二次确认；每类至少留 1 个（只剩 1 个时不发请求，直接提示；并发时后端 409 LAST_ONE，同一句提示）；
 *   - 一类都没填时标"还没填，这类提醒发不出去"（允许空着上线，首页另有一条待办）；
 *   - 安全类提醒不在这里配：写明固定发给 SECURITY_ALERT_EMAILS 里的地址（后端 securityEmails，只读）。
 * 改了以后发 ALERTS_CHANGED_EVENT，首页待办和角标跟着重取。
 */

export type TestStatus = 'NONE' | 'PENDING' | 'SENT' | 'FAILED';

export interface AlertEmail {
  id: number;
  email: string;
  testStatus: TestStatus;
}

export interface AlertCategoryRow {
  key: string;
  nameZh: string;
  nameEn: string;
  emails: AlertEmail[];
}

export interface AlertView {
  categories: AlertCategoryRow[];
  securityEmails: string[];
  emailMax: number;
}

const URL = '/api/admin/alert-recipients';
/** 和后端 AlertRecipientService.EMAIL 同一条规则 */
const EMAIL = /^[!-?A-~]{1,64}@[!-?A-~]+\.[!-?A-~]+$/;
/** 测试邮件还在发送中时多久重取一次、最多重取几次 */
export const POLL_MS = 5_000;
export const POLL_MAX = 24;

/** 前端先查一遍（和后端同一条规则）：返回错误文字，没问题是 null。按字符算长度（和后端 String.length 一样，邮箱只许 ASCII） */
export function checkEmail(t: TFunction, raw: string, max: number, existing: string[]): string | null {
  const e = raw.trim();
  if (!e) return t('alert.err.EMPTY');
  if (e.length > max) return t('alert.err.TOO_LONG', { max, n: e.length });
  if (!EMAIL.test(e)) return t('alert.err.FORMAT');
  if (existing.includes(e.toLowerCase())) return t('alert.err.EXISTS');
  return null;
}

function alertErr(t: TFunction, e: unknown): string {
  if (e instanceof ApiError && ['LAST_ONE', 'DUPLICATE', 'NOT_FOUND', 'NOT_FAILED', 'EMAIL_INVALID'].includes(e.code)) {
    // 一律走 i18n，不直接显示后端的中文 message（D4-3 第 2 轮 🟢7：英文界面会冒出中文）。EMAIL_INVALID 到这里时前端已经查过空的、太长、格式，
    // 只剩前后端规则对不上的情况，统一说"邮箱格式不对"
    return t(`alert.err.${e.code}`);
  }
  return errorText(t, e);
}

function StatusTag({ s }: { s: TestStatus }) {
  const { t } = useTranslation();
  if (s === 'NONE') return null;
  const color = s === 'FAILED' ? 'error' : s === 'SENT' ? 'success' : 'processing';
  return (
    <Tag color={color} data-testid="test-status" data-status={s}>
      {t(`alert.st.${s}`)}
    </Tag>
  );
}

export function AlertRecipientPage() {
  const me = useMe();
  if (!can(me, 'XT-04')) return <NoPermission />;
  return <AlertRecipients />;
}

function AlertRecipients() {
  const { t, i18n } = useTranslation();
  const zh = i18n.language.startsWith('zh');
  const [v, setV] = useState<AlertView | null>(null);
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [drafts, setDrafts] = useState<Record<string, string>>({});
  const [fieldErr, setFieldErr] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState('');
  const polls = useRef(0);

  // crm-latest-request#2：刷新连着发时（操作后刷新、轮询）只认最后一次
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    return api<AlertView>(URL)
      .then((x) => {
        if (!live()) return x;
        setV(x);
        setError('');
        return x;
      })
      .catch((e: unknown) => {
        if (!live()) return null;
        setError(errorText(t, e));
        return null;
      });
  }, [t, latest]);

  useEffect(() => {
    void load();
  }, [load]);

  // 测试邮件还在发送中：隔 5 秒重取，直到没有发送中的（最多 2 分钟；发件箱一般几秒内就有结果）
  const pending = !!v?.categories.some((c) => c.emails.some((m) => m.testStatus === 'PENDING'));
  useEffect(() => {
    if (!pending || polls.current >= POLL_MAX) return;
    const timer = setTimeout(() => {
      polls.current += 1;
      void load();
    }, POLL_MS);
    return () => clearTimeout(timer);
  }, [pending, v, load]);

  const name = (c: AlertCategoryRow) => (zh ? c.nameZh : c.nameEn);
  const changed = () => window.dispatchEvent(new CustomEvent(ALERTS_CHANGED_EVENT));

  const add = async (c: AlertCategoryRow) => {
    if (!v) return;
    const raw = drafts[c.key] ?? '';
    const bad = checkEmail(t, raw, v.emailMax, c.emails.map((m) => m.email));
    setDone('');
    if (bad) {
      setFieldErr((f) => ({ ...f, [c.key]: bad }));
      return;
    }
    const email = raw.trim();
    setBusy(`add-${c.key}`);
    try {
      await api(URL, { category: c.key, email });
      setFieldErr((f) => ({ ...f, [c.key]: '' }));
      setDrafts((d) => ({ ...d, [c.key]: '' }));
      setDone(t('alert.added', { email: email.toLowerCase() }));
      polls.current = 0;
      changed();
      await load();
    } catch (e) {
      setFieldErr((f) => ({ ...f, [c.key]: alertErr(t, e) }));
    } finally {
      setBusy('');
    }
  };

  const del = (c: AlertCategoryRow, m: AlertEmail) => {
    setDone('');
    if (c.emails.length <= 1) {
      // AC-08-56：只剩 1 个时不让删（后端同样 409 LAST_ONE，这里不发请求）
      setFieldErr((f) => ({ ...f, [c.key]: t('alert.err.LAST_ONE') }));
      return;
    }
    Modal.confirm({
      title: t('alert.delTitle'),
      content: <p>{t('alert.delBody', { email: m.email, name: name(c) })}</p>,
      okText: t('alert.delOk'),
      okButtonProps: { danger: true },
      cancelText: t('alert.cancel'),
      onOk: async () => {
        try {
          await api(`${URL}/${m.id}`, undefined, 'DELETE');
          setFieldErr((f) => ({ ...f, [c.key]: '' }));
          setDone(t('alert.deleted', { email: m.email }));
          changed();
        } catch (e) {
          setFieldErr((f) => ({ ...f, [c.key]: alertErr(t, e) }));
        }
        await load();
      },
    });
  };

  const retry = async (c: AlertCategoryRow, m: AlertEmail) => {
    setDone('');
    setBusy(`retry-${m.id}`);
    try {
      await api(`${URL}/${m.id}/retry`, {});
      setDone(t('alert.retried', { email: m.email }));
      polls.current = 0;
    } catch (e) {
      setFieldErr((f) => ({ ...f, [c.key]: alertErr(t, e) }));
    } finally {
      setBusy('');
    }
    await load();
  };

  return (
    <>
      <PageHead className="ph">
        <h1>{t('menu.settings')}</h1>
        <p className="hint" style={{ margin: '4px 0 0' }}>{t('alert.sub')}</p>
      </PageHead>
      <SettingsTabs tab="mail" />
      {done && <Alert type="success" showIcon message={done} style={{ marginBottom: 12 }} data-testid="alert-done" closable onClose={() => setDone('')} />}
      {error && !v && (
        <Alert type="error" showIcon message={`${t('alert.loadFailed')}：${error}`} action={<Button size="small" onClick={() => void load()}>{t('alert.reload')}</Button>} />
      )}
      {!v && !error && <Skeleton active paragraph={{ rows: 6 }} />}
      {v && (
        <div className="card" data-testid="alert-card">
          <h2 style={{ fontSize: 15, margin: '0 0 4px' }}>{t('alert.title')}</h2>
          <p className="subtle ar-sec">{t('alert.intro')}</p>
          <p className="subtle ar-sec" data-testid="alert-security">
            {v.securityEmails.length ? t('alert.security', { list: v.securityEmails.join(zh ? '、' : ', ') }) : t('alert.securityNone')}
          </p>
          {v.categories.map((c) => (
            <div className="ar-row" key={c.key} data-testid={`ar-${c.key}`}>
              <div className="ar-main">
                <span className="ar-name">{name(c)}</span>
                {c.emails.length === 0 && (
                  <Tag color="error" className="ar-empty" data-testid="ar-empty">
                    {t('alert.empty')}
                  </Tag>
                )}
                {c.emails.length > 0 && (
                  <div className="chips">
                    {c.emails.map((m) => (
                      <span className="chip" key={m.id} data-testid="ar-chip">
                        <Bidi text={m.email} />
                        <StatusTag s={m.testStatus} />
                        {m.testStatus === 'FAILED' && (
                          <Button size="small" loading={busy === `retry-${m.id}`} disabled={busy === `retry-${m.id}`} onClick={() => void retry(c, m)}>
                            {t('alert.retry')}
                          </Button>
                        )}
                        <button type="button" className="chip-x" aria-label={t('alert.del', { email: m.email })} onClick={() => del(c, m)}>
                          ×
                        </button>
                      </span>
                    ))}
                  </div>
                )}
              </div>
              <div className="ar-add-wrap">
                <div className="ar-add">
                  <Input
                    className="ar-input"
                    type="email"
                    placeholder={t('alert.placeholder')}
                    aria-label={t('alert.inputLabel', { name: name(c) })}
                    value={drafts[c.key] ?? ''}
                    status={fieldErr[c.key] ? 'error' : undefined}
                    onChange={(e) => {
                      const val = e.target.value;
                      setDrafts((d) => ({ ...d, [c.key]: val }));
                    }}
                    onPressEnter={() => void add(c)}
                  />
                  <Button loading={busy === `add-${c.key}`} disabled={busy === `add-${c.key}`} onClick={() => void add(c)}>
                    {t('alert.add')}
                  </Button>
                </div>
                {fieldErr[c.key] && (
                  <span className="field-error" role="alert" data-testid={`ar-err-${c.key}`}>
                    {fieldErr[c.key]}
                  </span>
                )}
              </div>
            </div>
          ))}
        </div>
      )}
    </>
  );
}
