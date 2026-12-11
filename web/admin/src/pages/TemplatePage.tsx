import { useCallback, useEffect, useRef, useState } from 'react';
import { Link, Navigate, useLocation, useNavigate, useParams } from 'react-router-dom';
import { Alert, Button, Checkbox, Input, Space, Spin, Table, Tag, Tooltip } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { REASON_COUNT, codePoints } from '../config/limits';
import { useNarrow } from '../hooks';
import { Bidi } from '../safeText';
import { NoPermission } from './StaffPage';
import { PlaceholderPage } from './PlaceholderPage';

/**
 * 设置 › 通知模板（原型 v6 settings 页的 tpl 标签；说明书 32 的 TZ-3、TZ-4，技术方案 9.2；第 1 批 D3b）。要 XT-06。
 * 列表：10 个模板（通知 / 发给谁 / 中文主题 / English / 版本）；点"编辑"进编辑页：中文、English 两个标签页，主题、正文、变量块（点一下插到光标处），
 * 右边实时预览（调预览接口，用样例值渲染整封信；有问题就近显示在字段下面）、原因必填 + 二次确认；别人同时改过（409）给"重新载入"。
 * 设置页现在只有"通知模板"和"审计日志"（跳到 系统 › 审计日志，同一页）；提醒邮箱、账户类型等在后续批次。
 */

export interface TemplateRow {
  key: string;
  nameZh: string;
  nameEn: string;
  audience: 'STAFF' | 'SECURITY';
  version?: number;
  changed?: boolean;
  updatedAt?: string | null;
  updatedBy?: string | null;
  zhSubject: string | null;
  enSubject: string | null;
}

interface Draft {
  subject: string;
  body: string;
}

interface TemplateDetail extends TemplateRow {
  version: number;
  zh: Draft;
  en: Draft;
  required: string[];
  optional: string[];
  samples: Record<string, [string, string]>;
  subjectMax: number;
  bodyMax: number;
}

interface Preview {
  subject: string;
  body: string;
}

/** 字段 → 问题（后端 TemplateText.Problem）；字段是 zh.subject、zh.body、en.subject、en.body */
type Problems = Record<string, { code: string; detail?: string }>;

type Lang = 'zh' | 'en';
type Part = 'subject' | 'body';

/** 设置页的标签（现在做好的两个）：通知模板要 XT-06，审计日志要 XT-08（跳到审计日志页） */
export function SettingsTabs({ tab }: { tab: 'tpl' }) {
  const { t } = useTranslation();
  const me = useMe();
  return (
    <div className="tabs" role="tablist">
      {can(me, 'XT-06') && (
        <Link to="/settings/templates" role="tab" aria-selected={tab === 'tpl'} className={tab === 'tpl' ? 'on' : ''}>
          {t('tpl.tab')}
        </Link>
      )}
      {can(me, 'XT-08') && (
        <Link to="/audit" role="tab" aria-selected={false}>
          {t('menu.audit')}
        </Link>
      )}
    </div>
  );
}

/** /settings：有 XT-06 就进通知模板；没有的（只有别的设置权限点）看占位页 */
export function SettingsIndex() {
  const me = useMe();
  if (can(me, 'XT-06')) return <Navigate to="/settings/templates" replace />;
  return <PlaceholderPage menuKey="settings" batch={1} />;
}

export function useTemplateName() {
  const { i18n } = useTranslation();
  return (r: { nameZh: string; nameEn: string }) => (i18n.language.startsWith('zh') ? r.nameZh : r.nameEn);
}

export function TemplateListPage() {
  const me = useMe();
  if (!can(me, 'XT-06')) return <NoPermission />;
  return <TemplateList />;
}

function TemplateList() {
  const { t } = useTranslation();
  const narrow = useNarrow();
  const name = useTemplateName();
  const location = useLocation();
  const done = (location.state as { saved?: { name: string; version: number } } | null)?.saved;
  const [rows, setRows] = useState<TemplateRow[] | null>(null);
  const [error, setError] = useState('');
  const [tries, setTries] = useState(0);
  useEffect(() => {
    let live = true;
    setError('');
    api<{ items: TemplateRow[] }>('/api/admin/mail-templates')
      .then((r) => live && setRows(r.items))
      .catch((e: unknown) => live && setError(errorText(t, e)));
    return () => {
      live = false;
    };
  }, [t, tries]);
  const who = (r: TemplateRow) => (r.audience === 'STAFF' ? t('tpl.toStaff') : t('tpl.toSecurity'));
  const ver = (r: TemplateRow) => (
    <span data-testid={`ver-${r.key}`}>
      {t('tpl.version', { n: r.version ?? 1 })}
      {r.changed && (
        <Tag className="tpl-changed" color="blue">
          {t('tpl.changed')}
        </Tag>
      )}
    </span>
  );
  const edit = (r: TemplateRow) => (
    <Link to={`/settings/templates/${r.key}`} data-testid={`edit-${r.key}`}>
      {t('tpl.edit')}
    </Link>
  );
  return (
    <>
      <div className="ph">
        <h1>{t('menu.settings')}</h1>
        <p className="hint" style={{ margin: "4px 0 0" }}>{t('tpl.sub')}</p>
      </div>
      <SettingsTabs tab="tpl" />
      {done && <Alert type="success" showIcon message={t('tpl.saved', { name: done.name, n: done.version })} style={{ marginBottom: 12 }} data-testid="done" />}
      <p className="hint">{t('tpl.listHint')}</p>
      {error && (
        <Alert
          type="error"
          showIcon
          role="alert"
          message={error}
          style={{ marginBottom: 12 }}
          action={
            <Button size="small" onClick={() => setTries((n) => n + 1)}>
              {t('list.retry')}
            </Button>
          }
        />
      )}
      {!rows && !error && <Spin />}
      {rows && narrow && (
        <div className="tpl-cards" data-testid="tpl-cards">
          {rows.map((r) => (
            <div className="tpl-card" key={r.key} data-testid={`card-${r.key}`}>
              <div className="tpl-card-h">
                <b>{name(r)}</b> {edit(r)}
              </div>
              <div className="tpl-card-who">
                {who(r)} · {ver(r)}
              </div>
              <div className="tpl-card-s">
                <span className="tpl-lang">中</span> <Bidi text={r.zhSubject} />
              </div>
              <div className="tpl-card-s">
                <span className="tpl-lang">EN</span> <Bidi text={r.enSubject} />
              </div>
            </div>
          ))}
        </div>
      )}
      {rows && !narrow && (
        <div className="tbl-wrap">
          {/* 主题列按剩下的宽度分、长英文在格子里换行，表格不横滑（templates-layout e2e 在 1440 宽抓到过撑出 140～270 像素） */}
          <Table<TemplateRow>
            className="tpl-table"
            rowKey="key"
            dataSource={rows}
            pagination={false}
            tableLayout="fixed"
            columns={[
              { title: t('tpl.colName'), key: 'name', width: 170, render: (_, r) => <b>{name(r)}</b> },
              { title: t('tpl.colTo'), key: 'to', width: 130, render: (_, r) => who(r) },
              { title: t('tpl.colZh'), key: 'zh', render: (_, r) => <Bidi text={r.zhSubject} /> },
              { title: 'English', key: 'en', render: (_, r) => <Bidi text={r.enSubject} /> },
              { title: t('tpl.colVersion'), key: 'v', width: 130, render: (_, r) => ver(r) },
              { title: '', key: 'op', width: 80, render: (_, r) => edit(r) },
            ]}
          />
        </div>
      )}
    </>
  );
}

/** 主题、正文的计数：按字（码点）数，和后端一样；超了不截（让人看见超了多少，保存时后端报 TOO_LONG） */
const count = (max: number) => ({ show: true, max, strategy: codePoints });

export function TemplateEditPage() {
  const me = useMe();
  if (!can(me, 'XT-06')) return <NoPermission />;
  return <TemplateEdit />;
}

function TemplateEdit() {
  const { t } = useTranslation();
  const name = useTemplateName();
  const navigate = useNavigate();
  const { key = '' } = useParams();
  const [src, setSrc] = useState<TemplateDetail | null>(null);
  const [draft, setDraft] = useState<Record<Lang, Draft> | null>(null);
  const [lang, setLang] = useState<Lang>('zh');
  const [preview, setPreview] = useState<Preview | null>(null);
  const [previewing, setPreviewing] = useState(false);
  const [problems, setProblems] = useState<Problems>({});
  const [reason, setReason] = useState('');
  const [confirmed, setConfirmed] = useState(false);
  const [error, setError] = useState('');
  const [loadError, setLoadError] = useState('');
  const [stale, setStale] = useState<number | null>(null);
  const [busy, setBusy] = useState(false);
  /** 最后一次光标在哪个字段、哪个位置（点变量块时插到这里） */
  const caret = useRef<{ part: Part; pos: number }>({ part: 'body', pos: -1 });
  const seq = useRef(0);

  const load = useCallback(() => {
    setLoadError('');
    setError('');
    setStale(null);
    setProblems({});
    api<TemplateDetail>(`/api/admin/mail-templates/${encodeURIComponent(key)}`)
      .then((d) => {
        setSrc(d);
        setDraft({ zh: { ...d.zh }, en: { ...d.en } });
      })
      .catch((e: unknown) => setLoadError(errorText(t, e)));
  }, [key, t]);
  useEffect(load, [load]);

  // 实时预览：停手 400 毫秒后调预览接口；只认最后一次的结果
  useEffect(() => {
    if (!draft) return;
    const my = ++seq.current;
    setPreviewing(true);
    const timer = setTimeout(() => {
      api<Preview>(`/api/admin/mail-templates/${encodeURIComponent(key)}/preview`, { zh: draft.zh, en: draft.en })
        .then((p) => {
          if (my !== seq.current) return;
          setPreview(p);
          setProblems({});
        })
        .catch((e: unknown) => {
          if (my !== seq.current) return;
          setPreview(null);
          if (e instanceof ApiError && e.code === 'TEMPLATE_INVALID' && e.extra.fields) setProblems(e.extra.fields as Problems);
          else setProblems({ _: { code: 'PREVIEW_FAILED', detail: errorText(t, e) } });
        })
        .finally(() => my === seq.current && setPreviewing(false));
    }, 400);
    return () => clearTimeout(timer);
  }, [draft, key, t]);

  if (loadError) return <Alert type="error" showIcon role="alert" message={loadError} />;
  if (!src || !draft) return <Spin />;

  const set = (l: Lang, part: Part, v: string) => setDraft((d) => (d ? { ...d, [l]: { ...d[l], [part]: v } } : d));
  const track = (part: Part) => (e: React.SyntheticEvent<HTMLInputElement | HTMLTextAreaElement>) => {
    caret.current = { part, pos: e.currentTarget.selectionStart ?? -1 };
  };
  const insert = (v: string) => {
    const { part, pos } = caret.current;
    const cur = draft[lang][part];
    const at = pos < 0 || pos > cur.length ? cur.length : pos;
    set(lang, part, cur.slice(0, at) + `{${v}}` + cur.slice(at));
    caret.current = { part, pos: at + v.length + 2 };
  };
  const problemText = (field: string) => {
    const p = problems[field];
    if (!p) return null;
    return (
      <span className="field-error" data-testid={`err-${field}`}>
        {t([`tpl.err.${p.code}`, 'tpl.err.generic'], { detail: p.detail ?? '' })}
      </span>
    );
  };
  const changed = (['zh', 'en'] as Lang[]).some((l) => draft[l].subject !== src[l].subject || draft[l].body !== src[l].body);
  const hasProblem = Object.keys(problems).length > 0;
  const tabHas = (l: Lang) => !!problems[`${l}.subject`] || !!problems[`${l}.body`];

  const save = async () => {
    setError('');
    if (!changed) return setError(t('err.NO_CHANGE'));
    if (!reason.trim()) return setError(t('staff.reasonRequired'));
    if (!confirmed) return setError(t('staff.confirmRequired'));
    setBusy(true);
    try {
      const r = await api<{ version: number }>(`/api/admin/mail-templates/${encodeURIComponent(key)}`, {
        zh: draft.zh,
        en: draft.en,
        baseVersion: src.version,
        reason: reason.trim(),
        confirm: true,
      });
      navigate('/settings/templates', { replace: true, state: { saved: { name: name(src), version: r.version } } });
    } catch (e) {
      if (e instanceof ApiError && e.code === 'TEMPLATE_CHANGED') setStale(typeof e.extra.version === 'number' ? e.extra.version : src.version + 1);
      if (e instanceof ApiError && e.code === 'TEMPLATE_INVALID' && e.extra.fields) setProblems(e.extra.fields as Problems);
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };

  const vars = [...src.required.map((v) => ({ v, req: true })), ...src.optional.map((v) => ({ v, req: false }))];
  return (
    <>
      <div className="ph">
        <h1>
          <Link to="/settings/templates">{t('tpl.tab')}</Link> / {name(src)}
        </h1>
        <p className="hint" style={{ margin: "4px 0 0" }}>
          {src.audience === 'STAFF' ? t('tpl.toStaff') : t('tpl.toSecurity')} · {t('tpl.version', { n: src.version })}
          {src.updatedBy && src.updatedAt && (
            <>
              {' · '}
              {t('tpl.lastBy', { at: src.updatedAt.replace('T', ' ').slice(0, 16) })} <Bidi text={src.updatedBy} />
            </>
          )}
        </p>
      </div>
      <Alert type="info" showIcon message={t('tpl.rules')} style={{ marginBottom: 12 }} />
      <div className="tpl-edit">
        <div className="tpl-form">
          <div className="tabs" role="tablist">
            {(['zh', 'en'] as Lang[]).map((l) => (
              <button
                type="button"
                key={l}
                role="tab"
                aria-selected={lang === l}
                className={lang === l ? 'on' : ''}
                onClick={() => setLang(l)}
                data-testid={`tab-${l}`}
              >
                {l === 'zh' ? t('tpl.langZh') : 'English'}
                {tabHas(l) && <span className="tab-dot" aria-label={t('tpl.tabHasError')} />}
              </button>
            ))}
          </div>
          <label className="field">
            <span className="field-label">{t('tpl.subject')}</span>
            <Input
              aria-label={t('tpl.subject')}
              value={draft[lang].subject}
              count={count(src.subjectMax)}
              status={problems[`${lang}.subject`] ? 'error' : undefined}
              onChange={(e) => set(lang, 'subject', e.target.value)}
              onSelect={track('subject')}
              onFocus={track('subject')}
            />
            {problemText(`${lang}.subject`)}
          </label>
          <label className="field">
            <span className="field-label">{t('tpl.body')}</span>
            <Input.TextArea
              aria-label={t('tpl.body')}
              rows={9}
              value={draft[lang].body}
              count={count(src.bodyMax)}
              status={problems[`${lang}.body`] ? 'error' : undefined}
              onChange={(e) => set(lang, 'body', e.target.value)}
              onSelect={track('body')}
              onFocus={track('body')}
            />
            {problemText(`${lang}.body`)}
          </label>
          <div className="tpl-vars" data-testid="tpl-vars">
            <span className="field-label">{t('tpl.vars')}</span>
            {vars.length === 0 && <span className="hint-inline">{t('tpl.noVars')}</span>}
            {vars.map(({ v, req }) => (
              <Tooltip key={v} title={t('tpl.sample', { v: src.samples[v]?.[lang === 'zh' ? 0 : 1] ?? '' })}>
                <Button size="small" className={req ? 'tpl-var req' : 'tpl-var'} onClick={() => insert(v)} data-testid={`var-${v}`}>
                  {`{${v}}`}
                  {req && <span className="tpl-req">{t('tpl.required')}</span>}
                </Button>
              </Tooltip>
            ))}
          </div>
        </div>
        <div className="tpl-preview" aria-live="polite" data-testid="tpl-preview">
          <div className="tpl-preview-h">
            <b>{t('tpl.preview')}</b> {previewing && <Spin size="small" />}
          </div>
          <p className="hint">{t('tpl.previewHint')}</p>
          {problems._ && <Alert type="error" message={problems._.detail} />}
          {hasProblem && !problems._ && <Alert type="warning" showIcon message={t('tpl.previewBlocked')} data-testid="preview-blocked" />}
          {preview && !hasProblem && (
            <>
              <div className="tpl-preview-subject" data-testid="preview-subject">
                <bdi>{preview.subject}</bdi>
              </div>
              <pre className="tpl-preview-body" data-testid="preview-body">
                <bdi>{preview.body}</bdi>
              </pre>
            </>
          )}
        </div>
      </div>
      <label className="field">
        <span className="field-label">{t('staff.reason')}</span>
        <Input.TextArea rows={2} aria-label={t('staff.reason')} count={REASON_COUNT} value={reason} onChange={(e) => setReason(e.target.value)} />
      </label>
      <Checkbox checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)}>
        {t('tpl.confirm')}
      </Checkbox>
      <div className="sticky-actions" data-testid="tpl-actions">
        {error && (
          <Alert
            type="error"
            role="alert"
            data-testid="form-error"
            message={stale ? t('tpl.stale', { n: stale }) : error}
            style={{ marginBottom: 8 }}
            action={
              stale ? (
                <Button size="small" onClick={load} data-testid="reload">
                  {t('role.reload')}
                </Button>
              ) : undefined
            }
          />
        )}
        <Space>
          <Link to="/settings/templates">{t('staff.cancel')}</Link>
          <Button type="primary" loading={busy} onClick={() => void save()} data-testid="save">
            {t('staff.save')}
          </Button>
        </Space>
      </div>
    </>
  );
}
