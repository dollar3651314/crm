import { Button, DatePicker, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';

/**
 * 门户列表的时间段（第 6 批 B6-9g LB-2 / AC-35-06：L18 佣金明细，L17 名下客户也用）。写法同管理后台 components/ListFilters.tsx：
 * 快捷选项发 span，自定义发 from / to；"前端显式发"——没选或自定义两端都空时发页面默认的 span，不发不带时间的请求（后端不带时间参数就不筛）。
 * 门户没有 sessionStorage 记时间段（管理后台 LB-6 那条），进《待统一修复清单》。
 */
export type Span = 'all' | 'today' | '7d' | '30d' | 'custom';
export const SPANS: Span[] = ['all', 'today', '7d', '30d', 'custom'];
export interface SpanValue {
  span?: Span;
  from?: string;
  to?: string;
}

/** 默认"全部"的目录类列表（L17）：快捷给 span，自定义给 from / to；"全部"和自定义两端都空时调用方不发（= 不筛） */
export function spanParams(v: SpanValue): { span?: string; from?: string; to?: string } {
  if (v.span === 'custom') return { from: v.from, to: v.to };
  return { span: v.span };
}

export function explicitSpanParams(v: SpanValue, fallback: Span): { span?: string; from?: string; to?: string } {
  const empty = !v.span || (v.span === 'custom' && !v.from && !v.to);
  const x = empty ? { span: fallback } : v;
  return x.span === 'custom' ? { from: x.from, to: x.to } : { span: x.span };
}

/** 自定义超过 12 个月（同后端 DayRange）：前端拦，不发请求 */
export function rangeTooLong(f: SpanValue): boolean {
  if (f.span !== 'custom' || !f.from || !f.to) return false;
  return dayjs(f.from).isBefore(dayjs(f.to).subtract(12, 'month'), 'day');
}

/** allLabel：后端"全部"受 12 个月上限的写"全部（最近 12 个月）" */
export function SpanFilter({ value, fallback, allLabel, onChange }: { value: SpanValue; fallback: Span; allLabel?: string; onChange: (v: SpanValue) => void }) {
  const { t } = useTranslation();
  const span = value.span ?? fallback;
  return (
    <>
      <Select aria-label={t('list.range')} value={span} style={{ width: 170 }} data-testid="span"
        onChange={(v: Span) => onChange(v === 'custom' ? { span: v, from: value.from, to: value.to } : { span: v })}
        options={SPANS.map((s) => ({ value: s, label: s === 'all' && allLabel ? allLabel : t(`list.span.${s}`) }))} />
      {span === 'custom' && (
        <DatePicker.RangePicker allowEmpty={[true, true]} aria-label={t('list.range')} placeholder={[t('list.from'), t('list.to')]}
          value={[value.from ? dayjs(value.from) : null, value.to ? dayjs(value.to) : null]}
          onChange={(v) => onChange({ span: 'custom', from: v?.[0]?.format('YYYY-MM-DD'), to: v?.[1]?.format('YYYY-MM-DD') })} />
      )}
    </>
  );
}

export function RangeTooLong() {
  const { t } = useTranslation();
  return <p className="field-error" role="alert" data-testid="range-err">{t('list.rangeTooLong')}</p>;
}

/** 后端回的起止（服务器日期）；不限时间时 from 是 null */
export function RangeHint({ from, to }: { from: string | null; to: string }) {
  const { t } = useTranslation();
  return <p className="muted" data-testid="range-hint">{from ? t('list.spanRange', { from, to }) : t('list.allRange', { to })}</p>;
}

/** 空状态：改过筛选 → "没有符合筛选条件的结果" + 清除筛选；没改 → 页面自己的说明 + "只显示所选时间段" */
export function ListEmpty({ filtered, title, onClear }: { filtered: boolean; title: string; onClear: () => void }) {
  const { t } = useTranslation();
  if (filtered) {
    return (
      <div data-testid="empty-filtered">
        <b>{t('list.noMatch')}</b>
        <div><Button size="small" style={{ marginTop: 8 }} onClick={onClear} data-testid="clear-filters">{t('list.clear')}</Button></div>
      </div>
    );
  }
  return (
    <div data-testid="empty-never">
      <b>{title}</b>
      <div className="muted" data-testid="empty-span">{t('list.emptySpan')}</div>
    </div>
  );
}
