import { Alert, Button, DatePicker, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';

/** 快捷时间（说明书 35 的 LB-2；PR #18 产品审查 🟡3）：按服务器日算，后端参数 span；custom 时发 from / to */
export type Span = 'all' | 'today' | '7d' | '30d' | 'custom';
export const SPANS: Span[] = ['all', 'today', '7d', '30d', 'custom'];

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

/** 时间范围提示：后端回的服务器日期；不限时间时 from 是 null */
export function RangeHint({ from, to }: { from: string | null; to: string }) {
  const { t } = useTranslation();
  return <p className="hint-inline range-hint" data-testid="range-hint">{from ? t('list.spanRange', { from, to }) : t('list.allRange', { to })}</p>;
}

/**
 * 空状态（LB-8；🟡4）：没有筛选 → "从来没有数据"那一种（页面自己的说明）；有筛选 → "没有符合筛选的结果" + "清除筛选"按钮。
 */
export function ListEmpty({ filtered, title, desc, onClear }: { filtered: boolean; title: string; desc: string; onClear: () => void }) {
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
    </div>
  );
}

/** 出错提示 + "重试"（LB-8） */
export function ErrorRetry({ message, onRetry }: { message: string; onRetry: () => void }) {
  const { t } = useTranslation();
  return (
    <Alert type="error" message={message} style={{ marginBottom: 12 }} data-testid="error"
      action={<Button size="small" onClick={onRetry} data-testid="retry">{t('list.retry')}</Button>} />
  );
}
