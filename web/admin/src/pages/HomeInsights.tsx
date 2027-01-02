import { Link } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { Bidi } from '../safeText';

/**
 * 首页经营看板的新增展示项（界面改版 PR2，《改版需求说明-后端展示项》第 1 节）：变化百分比、本月 Top 5 IB、待审批分布。
 * 数全部来自后端 /api/admin/home/dashboard（已按数据范围算好），这里只显示；字段没有（旧后端、e2e 的假数据）就不显示这一块。
 */

export interface TopIb {
  rank: number;
  ibNo: string;
  name: string;
  amount: string;
  sharePct: string | null;
}

export interface ApprovalSlice {
  type: string;
  zh: string;
  en: string;
  n: number;
}

export type Span = 'today' | '7d' | 'month';
export const SPANS: Span[] = ['today', '7d', 'month'];

/** 变化百分比那一行：▲ 正绿、▼ 负红、0 灰；上一段是 0（后端给 null）写"—"。后面跟"较昨日全天 / 较上一个 7 天 / 较上月同期" */
export function Change({ pct, span, testId }: { pct: string | null | undefined; span: Span; testId: string }) {
  const { t } = useTranslation();
  if (pct === undefined) return null;
  const n = pct === null ? NaN : Number(pct);
  const cls = !Number.isFinite(n) || n === 0 ? 'flat' : n > 0 ? 'up' : 'down';
  const text = !Number.isFinite(n) ? '—' : `${n > 0 ? '▲' : n < 0 ? '▼' : ''} ${Math.abs(n).toFixed(1)}%`.trim();
  return (
    <div className={`chg ${cls}`} data-testid={testId}>
      <b className="num">{text}</b> <span>{t(`home.vs.${span}`)}</span>
    </div>
  );
}

/** 本月 Top 5 IB：名次、IB 名字（点进 IB 详情）、本月佣金、占 Top 5 合计的比例条；没有返佣写空状态 */
export function TopIbCard({ rows }: { rows: TopIb[] }) {
  const { t } = useTranslation();
  return (
    <div className="card ins-card" data-testid="dash-topib">
      <div className="card-h">
        <div>
          <h2>{t('home.topIbTitle')}</h2>
          <div className="subtle">{t('home.topIbNote')}</div>
        </div>
      </div>
      {rows.length === 0 ? (
        <p className="subtle ins-empty">{t('home.topIbEmpty')}</p>
      ) : (
        <ol className="topib">
          {rows.map((r) => (
            <li key={r.ibNo} data-testid="topib-row">
              <span className="rk num">{r.rank}</span>
              <span className="nm">
                <Link to={`/ibtree/${encodeURIComponent(r.ibNo)}`}><Bidi text={r.name || r.ibNo} /></Link>
                <small className="subtle num">{r.ibNo}</small>
              </span>
              <span className="amt num">{money2(r.amount)}</span>
              <span className="bar" aria-hidden="true"><i style={{ width: `${Math.max(2, Math.min(100, Number(r.sharePct) || 0))}%` }} /></span>
              <span className="pct num subtle">{r.sharePct === null ? '—' : `${r.sharePct}%`}</span>
            </li>
          ))}
        </ol>
      )}
    </div>
  );
}

const MIX_COLORS = ['var(--c1)', 'var(--c2)', 'var(--ok)', 'var(--gold)', 'var(--warn)', 'var(--subtle)'];

/** 待审批分布：环形图 + 图例（类型、张数）；合计 = 审批中心角标（后端同一口径：能领取的） */
export function ApprovalMixCard({ rows, total }: { rows: ApprovalSlice[]; total: number }) {
  const { t, i18n } = useTranslation();
  const zh = i18n.language.startsWith('zh');
  const C = 2 * Math.PI * 15.9155;
  let at = 0;
  return (
    <div className="card ins-card" data-testid="dash-mix">
      <div className="card-h">
        <div>
          <h2>{t('home.mixTitle')}</h2>
          <div className="subtle">{t('home.mixNote')}</div>
        </div>
        <Link to="/approvals" className="subtle">{t('home.mixGo')}</Link>
      </div>
      {total === 0 ? (
        <p className="subtle ins-empty">{t('home.mixEmpty')}</p>
      ) : (
        <div className="mix">
          <svg viewBox="0 0 42 42" className="donut" role="img" aria-label={t('home.mixAria', { n: total })}>
            <circle cx="21" cy="21" r="15.9155" className="ring" />
            {rows.map((r, i) => {
              const len = (C * r.n) / total;
              const el = (
                <circle key={r.type} cx="21" cy="21" r="15.9155" fill="none" stroke={MIX_COLORS[i % MIX_COLORS.length]} strokeWidth="6"
                  strokeDasharray={`${len} ${C - len}`} strokeDashoffset={-at} transform="rotate(-90 21 21)" />
              );
              at += len;
              return el;
            })}
            <text x="21" y="23" textAnchor="middle" className="donut-n">{total}</text>
          </svg>
          <ul className="legend-list">
            {rows.map((r, i) => (
              <li key={r.type} data-testid="mix-row">
                <i className="sw" style={{ background: MIX_COLORS[i % MIX_COLORS.length] }} />
                <span>{zh ? r.zh : r.en}</span>
                <b className="num">{r.n}</b>
              </li>
            ))}
          </ul>
        </div>
      )}
    </div>
  );
}

function money2(v: string | null | undefined): string {
  if (v === null || v === undefined || v === '') return '—';
  const n = Number(v);
  return Number.isFinite(n) ? n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 }) : v;
}
