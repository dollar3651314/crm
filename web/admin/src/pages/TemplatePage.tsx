import { useCallback, useEffect, useRef, useState } from 'react';
import { Link, Navigate, useLocation, useNavigate, useParams } from 'react-router-dom';
import { Alert, Button, Checkbox, Input, Modal, Space, Spin, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api, errorText } from '../api';
import { can, useMe, type Me } from '../auth/me';
import { REASON_COUNT, codePoints } from '../config/limits';
import { useNarrow } from '../hooks';
import { Bidi } from '../safeText';
import { NoPermission } from './StaffPage';
import { PlaceholderPage } from './PlaceholderPage';
import { PageHead, SubNav } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 设置 › 通知模板（原型 v6 settings 页的 tpl 标签；说明书 32 的 TZ-3、TZ-4，技术方案 9.2；第 1 批 D3b）。要 XT-06。
 * 列表：10 个模板（通知 / 发给谁 / 中文主题 / English / 版本）；点"编辑"进编辑页：中文、English 两个标签页，主题、正文、变量块（点一下插到光标处），
 * 右边实时预览（调预览接口，用样例值渲染整封信；有问题就近显示在字段下面）、原因必填 + 二次确认。
 * PR #19 产品审查第 2 轮：变量块旁写中文 / 英文短名、样例值直接写在块下面（不靠鼠标悬停）；"查看修改记录"跳审计日志（只看这个模板）；
 * 有没保存的修改时点取消、点菜单或别的站内链接先问一句（关标签页、刷新由浏览器问；浏览器的"后退"键拦不住，BrowserRouter 没有 useBlocker）；
 * 别人同时改过（409）：留住你的草稿，基础版本换成最新的，右边并排显示对方的版本，你对照后再保存，或者点"放弃我的修改"载入新版本。
 * 设置页现在有"提醒邮箱"（第 1 批 D4-c，AlertRecipientPage）、"通知模板"和"审计日志"（跳到 系统 › 审计日志，同一页）；账户类型等在后续批次。
 */

export interface TemplateRow {
  key: string;
  nameZh: string;
  nameEn: string;
  audience: 'STAFF' | 'CUSTOMER' | 'SECURITY';
  /** 真实收件人（第 1 批 D4-3）：audience 之外还有 ALERT_NEW（刚加的提醒邮箱）、SECURITY_AND_ALERT（安全提醒邮箱 + 这一类原来的收件人） */
  recipients?: string;
  /** 发给安全提醒邮箱的是 false：只能查看、预览，不能保存（运维安全审查 🟡2，Amos 12-11 定） */
  editable?: boolean;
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
  /** 正文后面固定加的一句（改不了）；没有是 null */
  fixedTail?: Record<Lang, string | null>;
}

interface Preview {
  subject: string;
  body: string;
  zh?: { tail?: string | null };
  en?: { tail?: string | null };
  /** 固定结尾在 body 里的位置 [开始, 结束)：中文那段末尾、整封信末尾（后端按发信同一段代码算的） */
  tailAt?: [number, number][];
}

/** 整封信里的固定结尾灰着显示：按后端给的位置（中文那段末尾、整封信末尾），不按文字找——管理员自己写了同一句话不会被灰掉（PR #19 第 3 轮复审 🟢7） */
function withGreyTail(body: string, at: [number, number][] | undefined) {
  const ok = (at ?? []).filter(([a, b]) => Number.isInteger(a) && Number.isInteger(b) && a >= 0 && a < b && b <= body.length).sort((x, y) => x[0] - y[0]);
  if (ok.length === 0) return body;
  const out: React.ReactNode[] = [];
  let pos = 0;
  ok.forEach(([a, b], n) => {
    if (a < pos) return;
    out.push(body.slice(pos, a));
    out.push(
      <span className="tpl-tail-text" key={n} data-testid="preview-tail">
        {body.slice(a, b)}
      </span>,
    );
    pos = b;
  });
  out.push(body.slice(pos));
  return out;
}

/** 字段 → 问题（后端 TemplateText.Problem）；字段是 zh.subject、zh.body、en.subject、en.body */
type Problems = Record<string, { code: string; detail?: string }>;

type Lang = 'zh' | 'en';
type Part = 'subject' | 'body';

/**
 * 设置页的标签（现在做好的三个，顺序照原型 v6：提醒邮箱、……、通知模板、审计日志）：提醒邮箱要 XT-04（第 1 批 D4-c），
 * 通知模板要 XT-06，审计日志要 XT-08（跳到审计日志页）。没有对应权限点的标签不显示。
 */

/**
 * 预览、保存被 web 的 Nginx 以 413 REQUEST_TOO_LARGE 挡下时，模板页自己的提示（PR #29 第 5 轮产品审查 🟡1）：
 * 全局的 err.REQUEST_TOO_LARGE 只说"超过系统上限"，这里说清"正文每种语言最多 N 字"；N 用页面计数器同一个 bodyMax 插值，不写死（C140）。
 */
function tooLargeText(t: (k: string, o?: Record<string, unknown>) => string, e: unknown, bodyMax: number | undefined) {
  return e instanceof ApiError && e.code === 'REQUEST_TOO_LARGE' && bodyMax ? t('tpl.tooLarge', { max: bodyMax }) : undefined;
}
/** 系统参数页：XT-03 而且是超管（#225 审查 🔴1：XT-03 不是 ★、能分给自定义角色，后端另判超管，前端同口径不给入口） */
export function canParams(me: Me | null | undefined): boolean {
  return !!me?.superAdmin && can(me, 'XT-03');
}

export function SettingsTabs({ tab }: { tab: 'tpl' | 'mail' | 'types' | 'switch' | 'params' }) {
  const { t } = useTranslation();
  const me = useMe();
  // 顺序照原型 v6：提醒邮箱、账户类型、应急开关、系统参数（crm-proto-gap#1 第 4 项，XT-03）、……、通知模板、审计日志（账户类型、应急开关第 2 批收尾从 MT5 页挪来）
  return (
    <SubNav>
      <div className="tabs" role="tablist">
        {can(me, 'XT-04') && (
          <Link to="/settings/alert-recipients" role="tab" aria-selected={tab === 'mail'} className={tab === 'mail' ? 'on' : ''}>
            {t('alert.tab')}
          </Link>
        )}
        {can(me, 'XT-02') && (
          <Link to="/settings/account-types" role="tab" aria-selected={tab === 'types'} className={tab === 'types' ? 'on' : ''}>
            {t('sw.typesTab')}
          </Link>
        )}
        {can(me, 'XT-05') && (
          <Link to="/settings/switches" role="tab" aria-selected={tab === 'switch'} className={tab === 'switch' ? 'on' : ''}>
            {t('sw.tab')}
          </Link>
        )}
        {canParams(me) && (
          <Link to="/settings/params" role="tab" aria-selected={tab === 'params'} className={tab === 'params' ? 'on' : ''}>
            {t('param.tab')}
          </Link>
        )}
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
    </SubNav>
  );
}

/** /settings：进第一个看得到的标签——有 XT-04 进提醒邮箱（原型默认标签），否则按 账户类型（XT-02）、应急开关（XT-05）、系统参数（XT-03）、通知模板（XT-06）的顺序；都没有的（只有别的设置权限点）看占位页 */
export function SettingsIndex() {
  const me = useMe();
  if (can(me, 'XT-04')) return <Navigate to="/settings/alert-recipients" replace />;
  if (can(me, 'XT-02')) return <Navigate to="/settings/account-types" replace />;
  if (can(me, 'XT-05')) return <Navigate to="/settings/switches" replace />;
  if (canParams(me)) return <Navigate to="/settings/params" replace />;
  if (can(me, 'XT-06')) return <Navigate to="/settings/templates" replace />;
  return <PlaceholderPage menuKey="settings" batch={1} />;
}

/**
 * 发给谁：员工本人、客户本人（第 2 批 PR-③ 起有客户模板，第 2 轮 🟡6）、安全提醒邮箱；认不得的值原样显示，不冒充成别的。
 * 第 1 批 D4-3：提醒邮箱的两个模板按后端的 recipients 写真实收件人——测试邮件发给刚加的提醒邮箱（ALERT_NEW），
 * "提醒收件人被改"发给安全提醒邮箱 + 这一类原来的收件人（SECURITY_AND_ALERT）；以前都按 audience 写成"安全提醒邮箱"（D4-1 研发自查）。
 * B147：时钟告警发给提醒邮箱"MT5 异常"那一类现在的收件人（ALERT_LIST）。
 * B6-6：E-44 只发客户站内信、不发邮件（CUSTOMER_NOTICE）。
 * #225 审查 🟡1："系统参数被改"发给安全提醒邮箱 + 全部在职超管（SECURITY_AND_SA）。
 * crm-batch-b#1（遗留 通知 B2）：运行监控按提醒项发给提醒邮箱对应那一类，部分再加安全提醒邮箱（MONITOR_ROUTE）。
 */
export function audienceText(t: (k: string) => string, audience: string): string {
  if (audience === 'STAFF') return t('tpl.toStaff');
  if (audience === 'CUSTOMER') return t('tpl.toCustomer');
  if (audience === 'SECURITY') return t('tpl.toSecurity');
  if (audience === 'ALERT_NEW') return t('tpl.toAlertNew');
  if (audience === 'SECURITY_AND_ALERT') return t('tpl.toSecurityAndAlert');
  if (audience === 'SECURITY_AND_SA') return t('tpl.toSecurityAndSa');
  if (audience === 'ALERT_LIST') return t('tpl.toAlertList');
  if (audience === 'CUSTOMER_NOTICE') return t('tpl.toCustomerNotice');
  if (audience === 'MONITOR_ROUTE') return t('tpl.toMonitorRoute');
  return audience;
}

/** 一个模板的真实收件人（后端 recipients；老接口没有这个字段时按 audience） */
export const recipientsOf = (r: { audience: string; recipients?: string }) => r.recipients ?? r.audience;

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
  const who = (r: TemplateRow) => audienceText(t, recipientsOf(r));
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
      {r.editable === false ? t('tpl.view') : t('tpl.edit')}
    </Link>
  );
  /** 只读的标签 + 一句理由（发给安全提醒邮箱的模板） */
  const lock = (r: TemplateRow) =>
    r.editable === false && (
      <span className="tpl-locked" data-testid={`locked-${r.key}`}>
        <Tag>{t('tpl.locked')}</Tag>
        <span className="hint-inline">{t(recipientsOf(r) === 'ALERT_NEW' ? 'tpl.lockedReasonAlert' : 'tpl.lockedReason')}</span>
      </span>
    );
  return (
    <>
      <PageHead className="ph">
        <h1>{t('menu.settings')}</h1>
        <p className="hint" style={{ margin: "4px 0 0" }}>{t('tpl.sub')}</p>
      </PageHead>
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
              {lock(r)}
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
              {
                title: t('tpl.colName'),
                key: 'name',
                width: 190,
                render: (_, r) => (
                  <>
                    <b>{name(r)}</b>
                    {lock(r)}
                  </>
                ),
              },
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
  const narrow = useNarrow();
  const name = useTemplateName();
  const navigate = useNavigate();
  const { key = '' } = useParams();
  const [src, setSrc] = useState<TemplateDetail | null>(null);
  const bodyMax = src?.bodyMax;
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
  /** 409 后取到的最新版本（对方的文字），并排给你对照；src 也换成它，所以再保存时基础版本是最新的 */
  const [theirs, setTheirs] = useState<TemplateDetail | null>(null);
  const [busy, setBusy] = useState(false);
  /** 有没保存的修改时点了站内链接：先停住，问一句；确认离开就放行再点一次 */
  const [leaving, setLeaving] = useState<HTMLAnchorElement | null>(null);
  const letGo = useRef(false);
  /** 最后一次光标在哪个字段、哪个位置（点变量块时插到这里） */
  const caret = useRef<{ part: Part; pos: number }>({ part: 'body', pos: -1 });

  // crm-latest-request#2：换了模板（key 变了）时，上一次的回应后回来不盖掉这一次的
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    setLoadError('');
    setError('');
    setStale(null);
    setTheirs(null);
    setProblems({});
    api<TemplateDetail>(`/api/admin/mail-templates/${encodeURIComponent(key)}`)
      .then((d) => {
        if (!live()) return;
        setSrc(d);
        setDraft({ zh: { ...d.zh }, en: { ...d.en } });
      })
      .catch((e: unknown) => { if (live()) setLoadError(errorText(t, e)); });
  }, [key, t, latest]);
  useEffect(load, [load]);

  // 实时预览：停手 400 毫秒后调预览接口；只认最后一次的结果
  useEffect(() => {
    if (!draft) return;
    // crm-latest-request#2：原来自己的序号换成"清理时作废"（改了草稿重跑这里，上一次的预览后回来不写）
    let live = true;
    setPreviewing(true);
    const timer = setTimeout(() => {
      api<Preview>(`/api/admin/mail-templates/${encodeURIComponent(key)}/preview`, { zh: draft.zh, en: draft.en })
        .then((p) => {
          if (!live) return;
          setPreview(p);
          setProblems({});
        })
        .catch((e: unknown) => {
          if (!live) return;
          setPreview(null);
          if (e instanceof ApiError && e.code === 'TEMPLATE_INVALID' && e.extra.fields) setProblems(e.extra.fields as Problems);
          else setProblems({ _: { code: 'PREVIEW_FAILED', detail: tooLargeText(t, e, bodyMax) ?? errorText(t, e) } });
        })
        .finally(() => live && setPreviewing(false));
    }, 400);
    return () => {
      live = false;
      clearTimeout(timer);
    };
  }, [draft, key, t, bodyMax]);

  const dirty = !!src && !!draft && (['zh', 'en'] as Lang[]).some((l) => draft[l].subject !== src[l].subject || draft[l].body !== src[l].body);

  // 关标签页、刷新：浏览器自己弹"离开此网站？"
  useEffect(() => {
    if (!dirty) return;
    const h = (e: BeforeUnloadEvent) => {
      e.preventDefault();
      e.returnValue = '';
    };
    window.addEventListener('beforeunload', h);
    return () => window.removeEventListener('beforeunload', h);
  }, [dirty]);

  // 站内链接（取消、菜单、铃铛、面包屑、查看修改记录）：在捕获阶段先拦住，问过再放行
  useEffect(() => {
    if (!dirty) return;
    const h = (e: MouseEvent) => {
      if (letGo.current) return;
      if (e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
      const a = e.target instanceof Element ? e.target.closest('a[href]') : null;
      if (!(a instanceof HTMLAnchorElement) || (a.target && a.target !== '_self')) return;
      if (a.origin !== window.location.origin) return;
      e.preventDefault();
      e.stopPropagation();
      setLeaving(a);
    };
    document.addEventListener('click', h, true);
    return () => document.removeEventListener('click', h, true);
  }, [dirty]);
  const leave = () => {
    const a = leaving;
    setLeaving(null);
    if (!a) return;
    letGo.current = true;
    try {
      a.click();
    } finally {
      letGo.current = false;
    }
  };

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
  const changed = dirty;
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
      if (e instanceof ApiError && e.code === 'TEMPLATE_CHANGED') {
        setStale(typeof e.extra.version === 'number' ? e.extra.version : src.version + 1);
        // 不覆盖草稿：只取最新版本，换掉基础版本，并排显示对方的文字（取不到就只能"放弃我的修改"重新载入）
        try {
          const latest = await api<TemplateDetail>(`/api/admin/mail-templates/${encodeURIComponent(key)}`);
          setSrc(latest);
          setTheirs(latest);
          setStale(latest.version);
        } catch {
          setTheirs(null);
        }
      }
      if (e instanceof ApiError && e.code === 'TEMPLATE_INVALID' && e.extra.fields) setProblems(e.extra.fields as Problems);
      setError(tooLargeText(t, e, src?.bodyMax) ?? errorText(t, e));
    } finally {
      setBusy(false);
    }
  };

  const discard = (
    <Button size="small" onClick={load} data-testid="reload">
      {t('tpl.discard')}
    </Button>
  );
  const vars = [...src.required.map((v) => ({ v, req: true })), ...src.optional.map((v) => ({ v, req: false }))];
  const locked = src.editable === false;
  const tail = src.fixedTail?.[lang] ?? null;
  return (
    <>
      <PageHead className="ph">
        <h1>
          <Link to="/settings/templates">{t('tpl.tab')}</Link> / {name(src)}
        </h1>
        <p className="hint" style={{ margin: "4px 0 0" }}>
          {audienceText(t, recipientsOf(src))} · {t('tpl.version', { n: src.version })}
          {' · '}
          <Link to="/audit" state={{ auditFilter: { objectType: 'template', objectId: src.key } }} data-testid="history">
            {t('tpl.history')}
          </Link>
          {src.updatedBy && src.updatedAt && (
            <>
              {' · '}
              {t('tpl.lastBy', { at: src.updatedAt.replace('T', ' ').slice(0, 16) })} <Bidi text={src.updatedBy} />
            </>
          )}
        </p>
      </PageHead>
      {locked ? (
        <Alert type="warning" showIcon message={t('tpl.lockedHint', { who: audienceText(t, recipientsOf(src)) })} style={{ marginBottom: 12 }} data-testid="locked-hint" />
      ) : (
        <Alert type="info" showIcon message={t('tpl.rules')} style={{ marginBottom: 12 }} />
      )}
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
              count={locked ? undefined : count(src.subjectMax)}
              status={problems[`${lang}.subject`] ? 'error' : undefined}
              readOnly={locked}
              className={locked ? 'tpl-ro' : undefined}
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
              count={locked ? undefined : count(src.bodyMax)}
              status={problems[`${lang}.body`] ? 'error' : undefined}
              readOnly={locked}
              className={locked ? 'tpl-ro' : undefined}
              onChange={(e) => set(lang, 'body', e.target.value)}
              onSelect={track('body')}
              onFocus={track('body')}
            />
            {problemText(`${lang}.body`)}
          </label>
          {tail && (
            <div className="tpl-tail" data-testid="tpl-tail">
              <span className="field-label">{t('tpl.tail')}</span>
              <div className="tpl-tail-text" aria-readonly="true">
                {tail}
              </div>
            </div>
          )}
          <div className="tpl-vars" data-testid="tpl-vars">
            <span className="field-label">{t(locked ? 'tpl.varsLocked' : 'tpl.vars')}</span>
            {vars.length === 0 && <span className="hint-inline">{t('tpl.noVars')}</span>}
            {/* 变量名旁写短名，样例值直接写在下面（手机上没有悬停；PR #19 产品审查 🟡1） */}
            {vars.map(({ v, req }) => (
              <div className="tpl-var-item" key={v}>
                <Button size="small" className={(req ? 'tpl-var req' : 'tpl-var') + (locked ? ' tpl-var-ro' : '')} disabled={locked} onClick={() => insert(v)} data-testid={`var-${v}`}>
                  {`{${v}}`}
                  <span className="tpl-var-name">{t(`tpl.v.${v}`, { defaultValue: '' })}</span>
                  {req && <span className="tpl-req">{t('tpl.required')}</span>}
                </Button>
                <span className="tpl-var-sample" data-testid={`sample-${v}`}>
                  {t('tpl.sample', { v: src.samples[v]?.[lang === 'zh' ? 0 : 1] ?? '' })}
                </span>
              </div>
            ))}
          </div>
        </div>
        <div className="tpl-preview" aria-live="polite" data-testid="tpl-preview">
          {theirs && (
            <div className="tpl-theirs" data-testid="theirs">
              <b>{t('tpl.theirs', { n: theirs.version, lang: lang === 'zh' ? t('tpl.langZh') : 'English' })}</b>
              <div className="tpl-preview-subject">
                <bdi>{theirs[lang].subject}</bdi>
              </div>
              <pre className="tpl-preview-body">
                <bdi>{theirs[lang].body}</bdi>
              </pre>
            </div>
          )}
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
                <bdi>{withGreyTail(preview.body, preview.tailAt)}</bdi>
              </pre>
            </>
          )}
        </div>
      </div>
      {!locked && (
        <>
          <label className="field">
            <span className="field-label">{t('staff.reason')}</span>
            <Input.TextArea rows={2} aria-label={t('staff.reason')} count={REASON_COUNT} value={reason} onChange={(e) => setReason(e.target.value)} />
          </label>
          <Checkbox checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)}>
            {t('tpl.confirm')}
          </Checkbox>
        </>
      )}
      <div className="sticky-actions" data-testid="tpl-actions">
        {error && (
          <Alert
            type="error"
            role="alert"
            data-testid="form-error"
            message={stale ? t(theirs ? 'tpl.stale' : 'tpl.staleNoLatest', { n: stale }) : error}
            style={{ marginBottom: 8 }}
            // 手机宽：按钮放到文字下面（放右边会把文字挤成一个字一行，截图里看到的）
            description={stale && narrow ? discard : undefined}
            action={stale && !narrow ? discard : undefined}
          />
        )}
        {locked ? (
          <Link to="/settings/templates" data-testid="back">
            {t('tpl.back')}
          </Link>
        ) : (
          <Space>
            <Link to="/settings/templates">{t('staff.cancel')}</Link>
            <Button type="primary" loading={busy} disabled={busy} onClick={() => void save()} data-testid="save">
              {t('staff.save')}
            </Button>
          </Space>
        )}
      </div>
      <Modal
        open={!!leaving}
        title={t('tpl.leaveTitle')}
        onCancel={() => setLeaving(null)}
        onOk={leave}
        okText={t('tpl.leaveOk')}
        okButtonProps={{ danger: true }}
        cancelText={t('tpl.leaveStay')}
        destroyOnHidden
      >
        {t('tpl.leaveBody')}
      </Modal>
    </>
  );
}
