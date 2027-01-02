import { useEffect, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Alert, Button, Skeleton } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { Bidi } from '../safeText';
import { APPROVAL_VIEW_PERM, APPROVALS_CHANGED_EVENT } from './ApprovalPage';
import { HOME_REFRESH_EVENT, hoursLeft, refreshHome, safeLink, useTodos, type Todo } from './homeTodos';
import { PageHead } from '../components/PageHead';
import { ApprovalMixCard, Change, SPANS, TopIbCard, type ApprovalSlice, type Span, type TopIb } from './HomeInsights';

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
  /** 界面改版 PR2：所选时间段（span）的数、上一段的数、变化百分比（上一段 0 → null） */
  cur?: string | null;
  prev?: string | null;
  changePct?: string | null;
}

interface DashDay {
  serverDay: string;
  deposit: string;
  withdrawal: string;
  netDeposit: string;
  /** 近 30 天趋势才有：当天首次入金人数 */
  firstDeposits?: number;
}

interface Dashboard {
  ready: boolean;
  snapshotAt: string | null;
  cards: DashCard[];
  days?: DashDay[];
  /** 以下界面改版 PR2 新增（没有就不显示那一块） */
  span?: Span;
  range?: { from: string; to: string };
  trend?: DashDay[];
  trendSum?: { deposit: string; withdrawal: string; netDeposit: string; firstDeposits: number };
  rebate?: { today: string; cur: string; prev: string; changePct: string | null };
  topIb?: TopIb[];
  approvalMix?: ApprovalSlice[];
  approvalTotal?: number;
}

/** 有数而且是 0（"0.00"、"0"）：卡片下面写"今天还没有 ×××"（需求说明后端展示项 0.7）；null / 取不到不算 */
const isZero = (v: string | null | undefined) => v !== null && v !== undefined && v !== '' && Number(v) === 0;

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
function DashChart({ days, sum }: { days: DashDay[]; sum?: Dashboard['trendSum'] }) {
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
  // 近 30 天：日期每 5 天标一个（最后一天总标），不挤在一起；7 天照旧每天标
  const many = days.length > 10;
  const skip = (i: number) => many && i !== n1 && (n1 - i) % 5 !== 0;
  return (
    <div className="card chart-card" data-testid="dash-chart">
      <div className="card-h">
        <div>
          <h2>{many ? t('home.chartTitle30', { n: days.length }) : t('home.chartTitle')}</h2>
          <div className="subtle">{t('home.chartNote')}</div>
        </div>
        <div className="legend">
          <span><i className="sw s1" />{t('home.chartDeposit')}</span>
          <span><i className="sw s2" />{t('home.chartWithdrawal')}</span>
        </div>
      </div>
      {sum && (
        <div className="chart-sum" data-testid="dash-trend-sum">
          <div><span className="subtle">{t('home.sumDeposit', { n: days.length })}</span><b className="num">{money(sum.deposit)}</b></div>
          <div><span className="subtle">{t('home.sumWithdrawal', { n: days.length })}</span><b className="num">{money(sum.withdrawal)}</b></div>
          <div><span className="subtle">{t('home.sumNet', { n: days.length })}</span><b className={`num ${Number(sum.netDeposit) < 0 ? 'neg' : 'pos'}`}>{money(sum.netDeposit)}</b></div>
          <div><span className="subtle">{t('home.sumFirst')}</span><b className="num">{Number(sum.firstDeposits).toLocaleString('en-US')}</b></div>
        </div>
      )}
      <div className="chart">
        <div className="plot">
          {ticks.map((v) => (
            <span className="yl" key={`y${v}`} style={{ top: `${(100 - (100 * v) / mx).toFixed(2)}%` }}>{tick(v)}</span>
          ))}
          <svg viewBox="0 0 100 100" preserveAspectRatio="none" role="img" aria-label={many ? t('home.chartAria30', { n: days.length }) : t('home.chartAria')}>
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
              <span className={`xl${i === n1 ? ' end' : i ? '' : ' start'}${many ? (skip(i) ? ' skip' : '') : i % 2 && i !== n1 ? ' alt' : ''}`} style={{ left: `${X(i).toFixed(2)}%` }}>{d.serverDay.slice(5)}</span>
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

/**
 * 界面改版 PR2（《改版需求说明-后端展示项》第 1 节）：右上角"今天 / 近 7 天 / 本月"切换（卡片的数和变化百分比跟着变，图固定近 30 天）、刷新按钮；
 * 首页开着时跟着外壳每分钟一次的 HOME_REFRESH_EVENT 重取（页面藏在后台时不取；刚取过 5 秒内不重取，避免打开首页时取两遍）。
 * 今日返佣卡、Top 5 IB、待审批分布只在后端给了这些字段时出现（旧后端、e2e 假数据仍是 4 张卡）。
 */
function DashboardFrame() {
  const { t, i18n } = useTranslation();
  const me = useMe();
  const zh = i18n.language.startsWith('zh');
  const [d, setD] = useState<Dashboard | null>(null);
  const [error, setError] = useState('');
  const [span, setSpan] = useState<Span>('today');
  const [tick, setTick] = useState(0);
  const last = useRef(0);
  useEffect(() => {
    let live = true;
    last.current = Date.now();
    api<Dashboard>(span === 'today' ? '/api/admin/home/dashboard' : `/api/admin/home/dashboard?span=${span}`)
      .then((x) => {
        if (!live) return;
        setD(x);
        setError('');
      })
      .catch((e: unknown) => live && setError(errorText(t, e)));
    return () => {
      live = false;
    };
  }, [t, span, tick]);
  useEffect(() => {
    const on = () => {
      if (document.hidden || Date.now() - last.current < 5000) return;
      setTick((x) => x + 1);
    };
    window.addEventListener(HOME_REFRESH_EVENT, on);
    return () => window.removeEventListener(HOME_REFRESH_EVENT, on);
  }, []);
  const people = (key: string) => key === 'registrations';
  const unit = (key: string) => (people(key) ? t('home.unitPeople') : t('home.unitUsd'));
  const num = (c: DashCard, v: string | null | undefined) => (v === null || v === undefined ? '—' : people(c.key) ? Number(v).toLocaleString('en-US') : money(v));
  const sub = (c: DashCard) => {
    if (!d?.ready) return t('home.dashWaiting');
    if (c.sum7 === undefined || c.sum7 === null) return '';
    return c.kyc7 !== undefined && c.kyc7 !== null ? t('home.dash7Kyc', { v: num(c, c.sum7), k: Number(c.kyc7).toLocaleString('en-US') }) : t('home.dash7', { v: num(c, c.sum7) });
  };
  // 后端认得时间段（给了 span）才用"近 7 天入金"这类标题和所选时间段的数；否则照旧今天
  const spanned = d?.span !== undefined;
  const title = (c: DashCard) => (spanned && span !== 'today' ? t(`home.cardT.${c.key}`, { s: t(`home.spanWord.${span}`) }) : zh ? c.titleZh : c.titleEn);
  const value = (c: DashCard) => (spanned && span !== 'today' && c.cur !== undefined ? c.cur : c.value);
  const ownOnly = !me?.superAdmin && me?.dataScope !== 'ALL';
  const chartDays = d?.trend && d.trend.length >= 2 ? d.trend : d?.days;
  return (
    <section className="dash" aria-label={t('home.dash')} data-testid="home-dash">
      <div className="dash-h">
        <h2>{t('home.dash')}</h2>
        <span className="subtle">
          {d?.ready && d.snapshotAt ? `${t('home.dashAsOf', { at: d.snapshotAt })} · ` : ''}
          {t('home.dashNote')}
        </span>
        <span className="dash-tools">
          {spanned && d?.range && (
            <span className="subtle" data-testid="range-hint">{d.range.from === d.range.to ? t('home.rangeDay', { d: d.range.from }) : t('home.rangeHint', { from: d.range.from, to: d.range.to })}</span>
          )}
          {(spanned || span !== 'today') && (
            <span className="seg" role="group" aria-label={t('home.spanAria')}>
              {SPANS.map((s) => (
                <button type="button" key={s} className={s === span ? 'on' : ''} aria-pressed={s === span} data-testid={`dash-span-${s}`} onClick={() => setSpan(s)}>
                  {t(`home.spanBtn.${s}`)}
                </button>
              ))}
            </span>
          )}
          <Button size="small" onClick={() => setTick((x) => x + 1)} data-testid="dash-refresh">{t('home.refresh')}</Button>
        </span>
      </div>
      {error ? (
        <Alert type="error" showIcon message={`${t('home.dashFailed')}：${error}`} description={t('home.dashRetry')} data-testid="dash-error" />
      ) : (
        <>
          <div className={`kpis${d?.rebate ? ' five' : ''}`}>
            {(d?.cards ?? []).map((c) => (
              <div className="kpi" key={c.key} data-testid={`dash-${c.key}`}>
                <div className="k">{title(c)}</div>
                <div className="v">
                  {d?.ready ? num(c, value(c)) : '—'}
                  <small>{unit(c.key)}</small>
                </div>
                {d?.ready && <Change pct={c.changePct} span={span} testId={`dash-${c.key}-chg`} />}
                {spanned && d?.ready && isZero(value(c)) && <div className="d" data-testid={`dash-${c.key}-none`}>{t(`home.none.${span}`, { what: t(`home.what.${c.key}`) })}</div>}
                <div className="d" data-testid={`dash-${c.key}-7d`}>{sub(c)}</div>
                {d?.ready && d.days && <Spark days={d.days} k={c.key} />}
              </div>
            ))}
            {d?.rebate && (
              <div className="kpi" key="rebate" data-testid="dash-rebate">
                <div className="k">{t('home.cardT.rebate', { s: t(`home.spanWord.${span}`) })}</div>
                <div className="v">
                  {money(span === 'today' ? d.rebate.today : d.rebate.cur)}
                  <small>{t('home.unitUsd')}</small>
                </div>
                <Change pct={d.rebate.changePct} span={span} testId="dash-rebate-chg" />
                {isZero(span === 'today' ? d.rebate.today : d.rebate.cur) && <div className="d" data-testid="dash-rebate-none">{t(`home.none.${span}`, { what: t('home.what.rebate') })}</div>}
                <div className="d">{t('home.rebateNote')}{ownOnly ? ` · ${t('home.scopeOwn')}` : ''}</div>
              </div>
            )}
          </div>
          {d?.ready && chartDays && <DashChart days={chartDays} sum={d.trend && d.trend.length >= 2 ? d.trendSum : undefined} />}
          {(d?.topIb || d?.approvalMix) && (
            <div className="ins-grid">
              {d.topIb && <TopIbCard rows={d.topIb} />}
              {d.approvalMix && <ApprovalMixCard rows={d.approvalMix} total={d.approvalTotal ?? 0} />}
            </div>
          )}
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
