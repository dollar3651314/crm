import type { ReactNode } from 'react';
import { Alert, Button, DatePicker, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { useListState } from '../listState';

/** 快捷时间（说明书 35 的 LB-2；PR #18 产品审查 🟡3）：按服务器日算，后端参数 span；custom 时发 from / to */
export type Span = 'all' | 'today' | '7d' | '30d' | 'custom';
export const SPANS: Span[] = ['all', 'today', '7d', '30d', 'custom'];
/** 列表没选时间时的默认（LB-2 近 30 天）：筛选下拉显示的、"前端显式发"发出去的都用它，只写这一处（#123 审查） */
export const DEFAULT_SPAN: Span = '30d';

export interface SpanValue {
  span?: Span;
  from?: string;
  to?: string;
}

/**
 * 列表请求里的时间参数：快捷选项给 span，自定义给 from / to；没选（用页面默认）都是 undefined。
 * 调用方自己按名字 set（for (const k of ['span', 'from', 'to'] as const) …），机器检查 M7 才看得到这个页面发了哪些参数。
 */
export function spanParams(v: SpanValue): { span?: string; from?: string; to?: string } {
  if (v.span === 'custom') return { from: v.from, to: v.to };
  return { span: v.span };
}

/**
 * 第 6 批 B6-9（LB-2 / AC-35-06）"前端显式发"约定：后端接口没给时间参数就不按时间筛（同一个接口还有别的页面在用，不能悄悄变成近 30 天），
 * 所以列表页没选时也把默认的 span 发出去（默认 30d）。审计日志、日报那种"后端默认 30 天"的仍用 {@link spanParams}。
 */
export function explicitSpanParams(v: SpanValue, fallback: Span = DEFAULT_SPAN): { span?: string; from?: string; to?: string } {
  // 没选，或选了"自定义"却两端都没填（RangePicker 清空）：发默认 span，不能发出不带时间的请求——后端会不筛、返回全部历史（#123 审查 🔴1）
  const empty = !v.span || (v.span === 'custom' && !v.from && !v.to);
  return spanParams(empty ? { span: fallback } : v);
}

/**
 * 时间筛选：一个下拉（全部 / 今天 / 近 7 天 / 近 30 天 / 自定义），选"自定义"才出现日期范围。
 * allLabel：审计日志的"全部"是最近 12 个月（受 12 个月上限），通知中心是真的全部。
 */
export function SpanFilter({ value, fallback, allLabel, onChange }: { value: SpanValue; fallback: Span; allLabel?: string; onChange: (v: SpanValue) => void }) {
  const { t } = useTranslation();
  const span = value.span ?? fallback;
  return (
    <>
      <Select aria-label={t('list.range')} value={span} className="f-sel f-span" data-testid="span"
        onChange={(v: Span) => onChange(v === 'custom' ? { span: v, from: value.from, to: value.to } : { span: v, from: undefined, to: undefined })}
        options={SPANS.map((s) => ({ value: s, label: s === 'all' && allLabel ? allLabel : t(`list.span.${s}`) }))} />
      {span === 'custom' && (
        <DatePicker.RangePicker className="f-range" allowEmpty={[true, true]} aria-label={t('list.range')}
          placeholder={[t('list.from'), t('list.to')]}
          value={[value.from ? dayjs(value.from) : null, value.to ? dayjs(value.to) : null]}
          onChange={(v) => onChange({ span: 'custom', from: v?.[0]?.format('YYYY-MM-DD'), to: v?.[1]?.format('YYYY-MM-DD') })} />
      )}
    </>
  );
}

const MAX_MONTHS = 12;

/** 自定义时间超过 12 个月（同后端 DayRange：开始日早于"结束日往前推 12 个月"就超了）；DataList 和不用 DataList 的列表页共用这一处 */
export function rangeTooLong(f: SpanValue): boolean {
  if (f.span !== 'custom' || !f.from || !f.to) return false;
  return dayjs(f.from).isBefore(dayjs(f.to).subtract(MAX_MONTHS, 'month'), 'day');
}

/**
 * 不用 DataList 的列表页记住时间段（第 6 批 B6-9b，LB-6 / AC-35-05：和 DataList 一样存 sessionStorage，退出登录清掉）。
 * key 每个列表一个（例如 "funds.transfers"）；记的是下拉选的值，没选过就是空（= 默认 {@link DEFAULT_SPAN}）。
 */
export function useSpanState(key: string): [SpanValue, (v: SpanValue) => void] {
  const [v, set] = useListState<SpanValue>(`span.${key}`, {});
  return [v, (n) => set({ span: n.span, from: n.from, to: n.to })];
}

/** 时间段算不算"改过的筛选"（空状态分"从来没有"和"筛选后没有"用）：选了默认以外的才算 */
export function spanFiltered(v: SpanValue): boolean {
  return !!v.span && v.span !== DEFAULT_SPAN;
}

/** 自定义超过 12 个月时的提示（这时不发请求），文字和 DataList 的同一条 */
export function RangeTooLong() {
  const { t } = useTranslation();
  return <p className="field-error" role="alert" data-testid="range-err">{t('dl.rangeTooLong')}</p>;
}

/** 时间范围提示：后端回的服务器日期；不限时间时 from 是 null */
export function RangeHint({ from, to }: { from: string | null; to: string }) {
  const { t } = useTranslation();
  return <p className="hint-inline range-hint" data-testid="range-hint">{from ? t('list.spanRange', { from, to }) : t('list.allRange', { to })}</p>;
}

/**
 * 空状态（LB-8；🟡4）：没有筛选 → "从来没有数据"那一种（页面自己的说明，可带"去做"的按钮 action，第 1 批 D4-2）；有筛选 → "没有符合筛选的结果" + "清除筛选"按钮。
 */
export function ListEmpty({ filtered, title, desc, onClear, action, timed }: { filtered: boolean; title: string; desc: string; onClear: () => void; action?: ReactNode; timed?: boolean }) {
  const { t } = useTranslation();
  if (filtered) {
    return (
      <div className="empty" data-testid="empty-filtered">
        <b>{t('list.noMatch')}</b>
        <div className="subtle">{t('list.noMatchD')}</div>
        <Button size="small" style={{ marginTop: 8 }} onClick={onClear} data-testid="clear-filters">{t('list.clear')}</Button>
      </div>
    );
  }
  return (
    <div className="empty" data-testid="empty-never">
      <b>{title}</b>
      <div className="subtle">{desc}</div>
      {timed && <div className="subtle" data-testid="empty-span">{t('list.emptySpan')}</div>}
      {action && <div style={{ marginTop: 8 }}>{action}</div>}
    </div>
  );
}

/** 出错提示 + "重试"（LB-8） */
export function ErrorRetry({ message, onRetry, id }: { message: string; onRetry: () => void; id?: string }) {
  const { t } = useTranslation();
  return (
    <Alert type="error" message={message} style={{ marginBottom: 12 }} data-testid={id ?? 'error'}
      action={<Button size="small" onClick={onRetry} data-testid={id ? `${id}-retry` : 'retry'}>{t('list.retry')}</Button>} />
  );
}

/**
 * 分页条（LB-5；游标翻页，PR #18 测试审查 🟡2）："共 N 条 · 第 x / y 页"、上一页、下一页、每页 10 / 20 / 50。
 * 只能一页一页翻（下一页从这一页最后一行之后接着取），所以没有页码按钮。
 */
export function ListPager({ total, page, size, hasNext, onFirst, onPrev, onNext, onSize, className }: {
  total: number;
  page: number;
  size: number;
  hasNext: boolean;
  /** 回第 1 页（第 3 页起才显示：第 2 页点"上一页"就是第 1 页；PR #18 复审 🟡1） */
  onFirst: () => void;
  onPrev: () => void;
  onNext: () => void;
  onSize: (size: number) => void;
  className?: string;
}) {
  const { t } = useTranslation();
  const pages = Math.max(1, Math.ceil(total / size));
  return (
    <div className={className ? `list-pager ${className}` : 'list-pager'} data-testid="pager">
      <span className="subtle" data-testid="pager-total">{t('list.total', { total, page, pages })}</span>
      {page >= 3 && <Button size="small" onClick={onFirst} data-testid="pager-first">{t('list.firstPage')}</Button>}
      <Button size="small" onClick={onPrev} disabled={page <= 1} data-testid="pager-prev">{t('list.prevPage')}</Button>
      <Button size="small" onClick={onNext} disabled={!hasNext} data-testid="pager-next">{t('list.nextPage')}</Button>
      <Select size="small" value={size} aria-label={t('list.pageSize')} data-testid="pager-size" onChange={onSize}
        options={[10, 20, 50].map((n) => ({ value: n, label: `${n} ${t('list.perPage')}` }))} />
    </div>
  );
}
