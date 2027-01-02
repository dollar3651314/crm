import { useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Alert, Button, Skeleton } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { Bidi } from '../safeText';
import { APPROVAL_VIEW_PERM, APPROVALS_CHANGED_EVENT } from './ApprovalPage';
import { HOME_REFRESH_EVENT, hoursLeft, refreshHome, safeLink, useTodos, type Todo } from './homeTodos';
import { PageHead } from '../components/PageHead';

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

interface DashCard {
  key: string;
  titleZh: string;
  titleEn: string;
  /** 今天的数：金额是两位小数的字符串，注册是整数字符串 */
  value: string | null;
  /** 近 7 天合计 */
  sum7?: string | null;
  /** 注册卡：近 7 天认证数 */
  kyc7?: string | null;
}

interface DashDay {
  serverDay: string;
  deposit: string;
  withdrawal: string;
  netDeposit: string;
}

interface Dashboard {
  ready: boolean;
  snapshotAt: string | null;
  cards: DashCard[];
  days?: DashDay[];
}

/** 金额千分位两位小数（"-1234.5" → "-1,234.50"）；不是数字原样给 */
export function money(v: string | null | undefined): string {
  if (v === null || v === undefined || v === '') return '—';
  const n = Number(v);
  if (!Number.isFinite(n)) return v;
  return n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

/** 纵轴上限：最大值向上取到 5,000 的倍数（原型 homeDash），全是 0 时 5,000 */
export function chartMax(days: DashDay[]): number {
  const m = Math.max(0, ...days.map((d) => Math.max(Number(d.deposit) || 0, Number(d.withdrawal) || 0)));
  return Math.ceil(m / 5000) * 5000 || 5000;
}

/**
 * 近 7 天入金 / 出金折线图（原型 homeDash 的 chart-card，手写 SVG）：图形随卡片拉伸，刻度、日期、圆点用 HTML 叠在上面不变形；
 * 每天一个透明的悬停区，title 写当天入金、出金、净入金。手机宽度日期隔一个显示一个（.alt 藏起来，7 天时留 4 个，不挤在一起）。
 * 手机上没有悬停、SVG 的 title 也不弹（crm-regression-fix-b#1 第 7 项）：点按某天选中它，图下方的提示条（aria-live）写当天的数字，再点一次取消。
 */
function DashChart({ days }: { days: DashDay[] }) {
  const { t } = useTranslation();
  const [pick, setPick] = useState<string | null>(null);
  if (days.length < 2) return null;
  const tip = (d: DashDay) => t('home.chartTip', { day: d.serverDay, d: money(d.deposit), w: money(d.withdrawal), n: money(d.netDeposit) });
  const picked = days.find((d) => d.serverDay === pick);
  const mx = chartMax(days);
  const n1 = days.length - 1;
  const X = (i: number) => (100 * i) / n1;
  const Y = (v: string) => 100 - (100 * Math.max(0, Number(v) || 0)) / mx;
  const line = (k: 'deposit' | 'withdrawal') => days.map((d, i) => `${i ? 'L' : 'M'}${X(i).toFixed(2)},${Y(d[k]).toFixed(2)}`).join('');
  const ticks = [0, 1, 2, 3, 4, 5].map((i) => (mx * i) / 5);
  const tick = (v: number) => (v ? `${v / 1000}k` : '0');
  return (
    <div className="card chart-card" data-testid="dash-chart">
      <div className="card-h">
        <div>
          <h2>{t('home.chartTitle')}</h2>
          <div className="subtle">{t('home.chartNote')}</div>
        </div>
        <div className="legend">
          <span><i className="sw s1" />{t('home.chartDeposit')}</span>
          <span><i className="sw s2" />{t('home.chartWithdrawal')}</span>
        </div>
      </div>
      <div className="chart">
        <div className="plot">
          {ticks.map((v) => (
            <span className="yl" key={`y${v}`} style={{ top: `${(100 - (100 * v) / mx).toFixed(2)}%` }}>{tick(v)}</span>
          ))}
          <svg viewBox="0 0 100 100" preserveAspectRatio="none" role="img" aria-label={t('home.chartAria')}>
            {ticks.map((v) => {
              const y = (100 - (100 * v) / mx).toFixed(2);
              return <line className="gl" key={`g${v}`} x1="0" x2="100" y1={y} y2={y} />;
            })}
            <path className="a1" d={`${line('deposit')}L100,100L0,100Z`} />
            <path className="a2" d={`${line('withdrawal')}L100,100L0,100Z`} />
            <path className="l1" d={line('deposit')} />
            <path className="l2" d={line('withdrawal')} />
            {days.map((d, i) => {
              const x0 = Math.max(0, X(i) - 50 / n1);
              const x1 = Math.min(100, X(i) + 50 / n1);
              return (
                <rect className={`hit${pick === d.serverDay ? ' on' : ''}`} key={`h${d.serverDay}`} x={x0.toFixed(2)} y="0" width={(x1 - x0).toFixed(2)} height="100"
                  data-testid="dash-day" onClick={() => setPick((p) => (p === d.serverDay ? null : d.serverDay))}>
                  <title>{tip(d)}</title>
                </rect>
              );
            })}
          </svg>
          {days.map((d, i) => (
            <span key={`p${d.serverDay}`}>
              <i className="dot d1" style={{ left: `${X(i).toFixed(2)}%`, top: `${Y(d.deposit).toFixed(2)}%` }} />
              <i className="dot d2" style={{ left: `${X(i).toFixed(2)}%`, top: `${Y(d.withdrawal).toFixed(2)}%` }} />
              <span className={`xl${i === n1 ? ' end' : i ? '' : ' start'}${i % 2 && i !== n1 ? ' alt' : ''}`} style={{ left: `${X(i).toFixed(2)}%` }}>{d.serverDay.slice(5)}</span>
            </span>
          ))}
        </div>
      </div>
      <div className="chart-tip subtle" aria-live="polite" data-testid="dash-tip">{picked ? tip(picked) : t('home.chartTapHint')}</div>
    </div>
  );
}

/**
 * 经营看板（原型 homeDash；第 1 批 D4-b 做框架，crm-proto-gap#1 第 3 项接上日报）：只给有 ZJ-02 的人。
 * 4 张卡是今天的入金、出金、净入金、新注册，下面一行"近 7 天"合计（注册卡另带近 7 天认证数）；再下面近 7 天入金 / 出金折线图。
 * 数字和"日报"页同一口径、同一数据范围。原型右边"需要关注的资金单"这次没做（见项目索引第 9 节）。
 */
/** 统计卡里的迷你趋势（界面改版 PR1b，需求说明前端页第 4 节看板 2"迷你趋势单独一行"）：用看板接口现有的近 7 天每日数；新注册没有每日数，不画（说明行照旧） */
export const SPARK_KEYS: Record<string, keyof Omit<DashDay, 'serverDay'>> = { deposit: 'deposit', withdrawal: 'withdrawal', netDeposit: 'netDeposit' };

export function sparkPath(vals: number[]): string {
  if (vals.length < 2) return '';
  const lo = Math.min(...vals);
  const hi = Math.max(...vals);
  const span = hi - lo || 1;
  return vals.map((v, i) => `${i ? 'L' : 'M'}${((100 * i) / (vals.length - 1)).toFixed(2)},${(26 - (24 * (v - lo)) / span).toFixed(2)}`).join('');
}

function Spark({ days, k }: { days: DashDay[]; k: string }) {
  const f = SPARK_KEYS[k];
  if (!f || days.length < 2) return null;
  const d = sparkPath(days.map((x) => Number(x[f]) || 0));
  return (
    <svg className={`spark spark-${k}`} viewBox="0 0 100 28" preserveAspectRatio="none" aria-hidden="true" data-testid={`dash-${k}-spark`}>
      <path d={d} />
    </svg>
  );
}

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
  const people = (key: string) => key === 'registrations';
  const unit = (key: string) => (people(key) ? t('home.unitPeople') : t('home.unitUsd'));
  const num = (c: DashCard, v: string | null | undefined) => (v === null || v === undefined ? '—' : people(c.key) ? Number(v).toLocaleString('en-US') : money(v));
  const sub = (c: DashCard) => {
    if (!d?.ready) return t('home.dashWaiting');
    if (c.sum7 === undefined || c.sum7 === null) return '';
    return c.kyc7 !== undefined && c.kyc7 !== null ? t('home.dash7Kyc', { v: num(c, c.sum7), k: Number(c.kyc7).toLocaleString('en-US') }) : t('home.dash7', { v: num(c, c.sum7) });
  };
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
        <>
          <div className="kpis">
            {(d?.cards ?? []).map((c) => (
              <div className="kpi" key={c.key} data-testid={`dash-${c.key}`}>
                <div className="k">{zh ? c.titleZh : c.titleEn}</div>
                <div className="v">
                  {d?.ready ? num(c, c.value) : '—'}
                  <small>{unit(c.key)}</small>
                </div>
                <div className="d" data-testid={`dash-${c.key}-7d`}>{sub(c)}</div>
                {d?.ready && d.days && <Spark days={d.days} k={c.key} />}
              </div>
            ))}
          </div>
          {d?.ready && d.days && <DashChart days={d.days} />}
        </>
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
    <PageHead className="ph">
      <h1>{t('menu.home')}</h1>
      <p className="hint" style={{ margin: '4px 0 0' }}>{t('home.sub')}</p>
    </PageHead>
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
