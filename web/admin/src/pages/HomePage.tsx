import { useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Alert, Button, Skeleton } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { Bidi } from '../safeText';
import { APPROVAL_VIEW_PERM, APPROVALS_CHANGED_EVENT } from './ApprovalPage';
import { HOME_REFRESH_EVENT, hoursLeft, refreshHome, safeLink, useTodos, type Todo } from './homeTodos';

/**
 * 待领取的审批单数（能审的类型、不是自己发起的；后端 /api/admin/approvals/badge），菜单"审批中心"的角标。没有 SP-01 或取不到时是 undefined。
 * 什么时候重取：审批操作之后、首页待办重取的同一时刻（HOME_REFRESH_EVENT：打开首页、外壳每分钟一次；第 1 批 D4-b"角标和待办一起刷新"）。
 */
export function useApprovalBadge(): number | undefined {
  const me = useMe();
  const allowed = can(me, APPROVAL_VIEW_PERM);
  const [n, setN] = useState<number | undefined>();
  useEffect(() => {
    if (!allowed) {
      setN(undefined);
      return;
    }
    let live = true;
    const load = () =>
      api<{ n: number }>('/api/admin/approvals/badge')
        .then((b) => live && setN(b.n))
        .catch(() => live && setN(undefined));
    void load();
    window.addEventListener(APPROVALS_CHANGED_EVENT, load);
    window.addEventListener(HOME_REFRESH_EVENT, load);
    return () => {
      live = false;
      window.removeEventListener(APPROVALS_CHANGED_EVENT, load);
      window.removeEventListener(HOME_REFRESH_EVENT, load);
    };
  }, [allowed]);
  return n;
}

/** 日报的权限点：看板只给它（说明书 31 的 ZJ-02；后端 /api/admin/home/dashboard 同样要它） */
export const DASHBOARD_PERM = 'ZJ-02';

/** 截止的说法（原型 dueText）：已超时红、24 小时内橙、更远灰；超时由服务器判（overdue），小时数按服务器给的 now 算，不用本机时钟 */
function Due({ item, now }: { item: Todo; now: string }) {
  const { t } = useTranslation();
  const h = hoursLeft(item.dueAt, now);
  if (h === null) return <span className="home-due muted" data-testid="todo-due">{t('home.dueNone')}</span>;
  const a = Math.abs(h);
  const text = (pre: 'over' | 'left') =>
    a >= 24 ? t(`home.${pre}D`, { n: Math.round(a / 24) }) : a < 1 ? t(`home.${pre}Min`, { n: Math.max(1, Math.round(a * 60)) }) : t(`home.${pre}H`, { n: Math.round(a) });
  if (item.overdue || h < 0) return <span className="home-due red" data-testid="todo-due" data-overdue="1">{text('over')}</span>;
  return <span className={`home-due ${h < 24 ? 'orange' : 'muted'}`} data-testid="todo-due">{text('left')}</span>;
}

function useTodoText() {
  const { t, i18n } = useTranslation();
  const zh = i18n.language.startsWith('zh');
  return {
    title: (x: Todo) => (zh ? x.titleZh : x.titleEn),
    action: (x: Todo) => (zh ? x.actionZh : x.actionEn) || t('home.go'),
  };
}

/** 去处理的按钮：后端给的站内链接（不是站内路径就不给按钮） */
function GoButton({ item, big }: { item: Todo; big?: boolean }) {
  const navigate = useNavigate();
  const { action } = useTodoText();
  const to = safeLink(item.link);
  if (!to) return null;
  return (
    <Button type="primary" size={big ? 'large' : 'small'} className={big ? 'hero-btn' : 'todo-btn'} onClick={() => navigate(to)}>
      {action(item)}
    </Button>
  );
}

interface Dashboard {
  ready: boolean;
  snapshotAt: string | null;
  cards: { key: string; titleZh: string; titleEn: string; value: number | null }[];
}

/**
 * 经营看板框架（原型 homeDash；第 1 批 D4-b 只做框架）：只给有 ZJ-02 的人。卡片位置、"数字来自日报快照"的说明照原型，
 * 日报还没上线（后端 ready = false、数字都是 null）时每张卡写"日报上线后显示"。原型里的 7 天折线图、"需要关注的资金单"在日报 / 资金批次做。
 */
function DashboardFrame() {
  const { t, i18n } = useTranslation();
  const zh = i18n.language.startsWith('zh');
  const [d, setD] = useState<Dashboard | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    let live = true;
    api<Dashboard>('/api/admin/home/dashboard')
      .then((x) => live && setD(x))
      .catch((e: unknown) => live && setError(errorText(t, e)));
    return () => {
      live = false;
    };
  }, [t]);
  const unit = (key: string) => (key === 'registrations' ? t('home.unitPeople') : t('home.unitUsd'));
  return (
    <section className="dash" aria-label={t('home.dash')} data-testid="home-dash">
      <div className="dash-h">
        <h2>{t('home.dash')}</h2>
        <span className="subtle">
          {d?.ready && d.snapshotAt ? `${t('home.dashAsOf', { at: d.snapshotAt })} · ` : ''}
          {t('home.dashNote')}
        </span>
      </div>
      {error ? (
        <Alert type="error" showIcon message={`${t('home.dashFailed')}：${error}`} />
      ) : (
        <div className="kpis">
          {(d?.cards ?? []).map((c) => (
            <div className="kpi" key={c.key} data-testid={`dash-${c.key}`}>
              <div className="k">{zh ? c.titleZh : c.titleEn}</div>
              <div className="v">
                {d?.ready && c.value !== null ? c.value.toLocaleString('en-US', c.key === 'registrations' ? {} : { minimumFractionDigits: 2, maximumFractionDigits: 2 }) : '—'}
                <small>{unit(c.key)}</small>
              </div>
              <div className="d">{d?.ready ? '' : t('home.dashWaiting')}</div>
            </div>
          ))}
        </div>
      )}
    </section>
  );
}

/**
 * 首页待办（原型 v6 的 home 页；第 1 批 D4-b）：后端 /api/admin/home/todos 把各模块的待办合起来、按截止排好、判好超时，
 * 这里只显示：最上面一条"现在最该做的事"配大按钮，下面"其余待办（N）"；没有待办用原型的空状态文字。
 * 有 ZJ-02 的人在"最该做的事"下面看到经营看板框架（原型的位置）。菜单"首页待办"的角标和这里是同一份数据（AppLayout 取、Context 给），一起刷新。
 */
export function HomePage() {
  const { t } = useTranslation();
  const me = useMe();
  const { data, error, reload } = useTodos();
  const { title } = useTodoText();
  // 打开首页时待办和两个角标一起重取（任务书"角标和待办一起刷新"）
  useEffect(() => {
    refreshHome();
  }, []);
  const dash = can(me, DASHBOARD_PERM) ? <DashboardFrame /> : null;
  const head = (
    <div className="ph">
      <h1>{t('menu.home')}</h1>
      <p className="hint" style={{ margin: '4px 0 0' }}>{t('home.sub')}</p>
    </div>
  );
  if (error && !data) {
    return (
      <>
        {head}
        <Alert type="error" showIcon message={`${t('home.loadFailed')}：${errorText(t, error)}`}
          action={<Button size="small" onClick={reload}>{t('home.retry')}</Button>} data-testid="home-error" />
        {dash}
      </>
    );
  }
  if (!data) {
    return (
      <>
        {head}
        <Skeleton active paragraph={{ rows: 3 }} />
      </>
    );
  }
  const [first, ...rest] = data.items;
  return (
    <>
      {head}
      {!first ? (
        <div className="card">
          <div className="home-empty" data-testid="home-empty">
            <div className="icon">✓</div>
            <h2>{t('home.nothing')}</h2>
            <p>{t('home.nothingDesc')}</p>
          </div>
        </div>
      ) : (
        <section className="hero" data-testid="home-hero" aria-label={t('home.first')}>
          <div className="hero-main">
            <div className="subtle">{t('home.first')}</div>
            <div className="t" data-testid="hero-title"><Bidi text={title(first)} /></div>
            <Due item={first} now={data.now} />
          </div>
          <GoButton item={first} big />
        </section>
      )}
      {dash}
      {rest.length > 0 && (
        <div className="card home-rest" data-testid="home-rest">
          <h2>{t('home.rest', { n: rest.length })}</h2>
          {rest.map((x, i) => (
            <div className="todo" key={`${x.source}-${x.link}-${i}`} data-testid="todo-row">
              <div className="tmain"><Bidi text={title(x)} /></div>
              <Due item={x} now={data.now} />
              {/* ≤ 860 宽按钮固定换到下一行（原型 390 的样子）；不加的话放得下的行按钮跟在截止后面，一行一个样 */}
              <span className="todo-break" aria-hidden="true" />
              <GoButton item={x} />
            </div>
          ))}
        </div>
      )}
    </>
  );
}
