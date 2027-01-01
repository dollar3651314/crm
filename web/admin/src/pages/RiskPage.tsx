import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Input, Select, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { DEFAULT_SPAN, ListEmpty, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, spanFiltered, useSpanState } from '../components/ListFilters';
import { can, useMe } from '../auth/me';
import { at } from './CustomerPage';
import { ReasonModal } from './StaffPage';
import { PageHead } from '../components/PageHead';
import { Kpis } from '../components/ListBits';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 后台「风控 › 客户限制」（B4-2）。本批只做限制出金：
 * 加限制要客户号 + 原因 + 二次确认；解除要原因 + 二次确认。
 * 列表看要 FK-02；加 / 解除要 FK-01（★）。
 * B5-8：加「冻结佣金」（只认 FY-06 加 / 解除；限制出金仍要 FK-01；只有 FY-06 的只看到冻结佣金这一种，后端过滤）。
 */
interface Row {
  id: number;
  customerId: number;
  customerNo: string;
  customerName: string | null;
  type: string;
  status: string;
  reason: string;
  addedByName: string | null;
  addedAt: string;
  releasedByName: string | null;
  releasedAt: string | null;
  releaseReason: string | null;
}

interface Page {
  items: Row[];
  total: number;
  size: number;
  next: string | null;
  stats?: { from?: string | null; to?: string; olderActive?: number; cards?: Cards };
}

/** 统计卡（原型 4 张；验收清单 N1.8 / N3.9）：现在生效中的条数，按看的人的数据范围和能看的种类算，不跟筛选走 */
interface Cards {
  active: number;
  WITHDRAWAL: number;
  COMMISSION_FREEZE: number;
  OPEN_ACCOUNT_BAN: number;
}

const URL = '/api/admin/risk/restrictions';
/** B5-8：冻结佣金的加 / 解除单独一个路径（FY-06），写接口一个路径只标一个权限点 */
const FREEZE_URL = '/api/admin/risk/commission-freezes';

export function RiskPage() {
  const { t } = useTranslation();
  const me = useMe();
  const [rows, setRows] = useState<Row[]>([]);
  const [total, setTotal] = useState(0);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [status, setStatus] = useState<string | undefined>('ACTIVE');
  // 第 6 批 B6-9g LB-2（AC-35-06 L14）：按加的时间，默认近 30 天、前端显式发；时间段记 sessionStorage（LB-6）
  const [span, setSpan] = useSpanState('risk.restrictions');
  const [range, setRange] = useState<{ from: string | null; to: string } | null>(null);
  // 生效中的限制早于所选时间段的条数（同 MT5 待处理提醒，#135 审查 🔴1 方案 A）：上方"另有 N 条"、一键看全部
  const [older, setOlder] = useState(0);
  const [cards, setCards] = useState<Cards | null>(null);
  const [addOpen, setAddOpen] = useState(false);
  const [customerNo, setCustomerNo] = useState('');
  const [releaseRow, setReleaseRow] = useState<Row | null>(null);

  const fk = can(me, 'FK-01');
  const fy = can(me, 'FY-06');
  const canView = can(me, 'FK-02') || fy;
  const canWrite = fk || fy;
  const addTypes = [...(fk ? ['WITHDRAWAL', 'OPEN_ACCOUNT_BAN'] : []), ...(fy ? ['COMMISSION_FREEZE'] : [])];
  const [type, setType] = useState('WITHDRAWAL');
  const canRelease = (r: Row) => (r.type === 'COMMISSION_FREEZE' ? fy : fk);

  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    const live = after ? latest.join() : latest.begin();
    // 自定义超过 12 个月：前端拦，不发请求，不留上一次的行和范围提示
    if (rangeTooLong(span)) {
      setRows([]); setRange(null); setTotal(0); setNext(null); setOlder(0);
      setLoading(false); // 在途的旧请求作废了，它的 finally 不再清 loading，这里清
      return;
    }
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      const sp = explicitSpanParams(span);
      for (const k of ['span', 'from', 'to'] as const) {
        const v = sp[k];
        if (v) qs.set(k, v);
      }
      if (after) qs.set('after', after);
      if (status) qs.set('status', status);
      const p = await api<Page>(`/api/admin/risk/restrictions?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setRange(p.stats?.to ? { from: p.stats.from ?? null, to: p.stats.to } : null);
      setOlder(p.stats?.olderActive ?? 0);
      if (!after) setCards(p.stats?.cards ?? null);
      setTotal(p.total);
      setNext(p.next);
    } catch (e) {
      // 第一页出错不留上一次的行和范围提示（不然看着像这个时间段的结果）；"加载更多"出错保留已经显示的
      if (!live()) return;
      if (!after) { setRows([]); setRange(null); setTotal(0); setNext(null); setOlder(0); setCards(null); }
      setError(errorText(t, e));
    } finally {
      if (live()) setLoading(false);
    }
  }, [canView, status, span, t, latest]);

  useEffect(() => { void load(); }, [load]);

  const doAdd = async (reason: string) => {
    const kind = addTypes.includes(type) ? type : addTypes[0];
    if (kind === 'COMMISSION_FREEZE') await api(FREEZE_URL, { customerNo: customerNo.trim(), reason, confirm: true });
    else await api(URL, { customerNo: customerNo.trim(), type: kind, reason, confirm: true });
    setAddOpen(false);
    setCustomerNo('');
    await load();
  };

  const doRelease = async (reason: string) => {
    if (!releaseRow) return;
    await api(`${releaseRow.type === 'COMMISSION_FREEZE' ? FREEZE_URL : URL}/${releaseRow.id}/release`, { reason, confirm: true });
    setReleaseRow(null);
    await load();
  };

  const cols = [
    {
      title: t('risk.customer'), key: 'cust',
      render: (_: unknown, r: Row) => `${r.customerNo}${r.customerName ? ` · ${r.customerName}` : ''}`,
    },
    { title: t('risk.type'), key: 'type', render: (_: unknown, r: Row) => t(`risk.types.${r.type}`, { defaultValue: r.type }) },
    { title: t('risk.status'), key: 'status', render: (_: unknown, r: Row) => (
      <Tag color={r.status === 'ACTIVE' ? 'red' : 'default'}>{t(`risk.statuses.${r.status}`, { defaultValue: r.status })}</Tag>
    ) },
    { title: t('risk.reason'), dataIndex: 'reason', key: 'reason' },
    { title: t('risk.addedBy'), key: 'addedBy', render: (_: unknown, r: Row) => `${r.addedByName ?? '—'} · ${at(r.addedAt)}` },
    { title: t('risk.releasedBy'), key: 'releasedBy', render: (_: unknown, r: Row) => r.releasedAt
      ? `${r.releasedByName ?? '—'} · ${at(r.releasedAt)}` : '—' },
    { title: '', key: 'act', render: (_: unknown, r: Row) => (
      canRelease(r) && r.status === 'ACTIVE'
        ? <Button size="small" type="link" danger onClick={() => setReleaseRow(r)}>{t('risk.release')}</Button>
        : null
    ) },
  ];

  if (!canView) return <Alert type="error" showIcon message={t('err.NO_PERMISSION')} />;

  return (
    <>
      <PageHead><h1>{t('risk.title')}</h1></PageHead>
      <p className="muted">{t('risk.sub')}</p>
      {error && <Alert type="error" showIcon message={error} />}
      {cards && (
        <Kpis items={[
          { id: 'active', k: t('risk.cards.active'), v: cards.active },
          // 只有 FY-06（冻结佣金）的看不到别的种类，只给这一张
          ...(can(me, 'FK-02') ? [
            { id: 'withdrawal', k: t('risk.types.WITHDRAWAL'), v: cards.WITHDRAWAL },
          ] : []),
          { id: 'freeze', k: t('risk.types.COMMISSION_FREEZE'), v: cards.COMMISSION_FREEZE },
          ...(can(me, 'FK-02') ? [
            { id: 'ban', k: t('risk.types.OPEN_ACCOUNT_BAN'), v: cards.OPEN_ACCOUNT_BAN },
          ] : []),
        ]} />
      )}
      <Space style={{ marginBottom: 12 }} wrap>
        <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />
        <Select
          aria-label={t('risk.status')}
          value={status}
          allowClear
          style={{ width: 160 }}
          placeholder={t('risk.status')}
          onChange={setStatus}
          options={[
            { value: 'ACTIVE', label: t('risk.statuses.ACTIVE') },
            { value: 'RELEASED', label: t('risk.statuses.RELEASED') },
          ]}
        />
        {canWrite && <Button type="primary" danger onClick={() => setAddOpen(true)}>{t('risk.add')}</Button>}
      </Space>
      {range && <RangeHint {...range} />}
      {rangeTooLong(span) && <RangeTooLong />}
      {status === 'ACTIVE' && span.span !== 'all' && !rangeTooLong(span) && older > 0 && (
        <Alert type="warning" showIcon data-testid="older-active" style={{ marginBottom: 12 }} message={t('risk.older', { n: older })}
          action={<Button size="small" onClick={() => setSpan({ span: 'all' })} data-testid="older-active-all">{t('risk.olderAll')}</Button>} />
      )}
      {/* B6-9g e2e：390 宽英文没数据时，空表按列宽撑开、空状态说明横出屏（CI 实测 453 > 390）；同资金页：表格内横滑、没数据不显示表头 */}
      <Table<Row> rowKey="id" size="small" loading={loading} dataSource={rows} columns={cols} pagination={false}
        scroll={{ x: 'max-content' }} showHeader={rows.length > 0}
        locale={{ emptyText: <ListEmpty filtered={spanFiltered(span) || status !== 'ACTIVE'} title={t('risk.empty')} desc=""
          onClear={() => { setSpan({}); setStatus('ACTIVE'); }} timed /> }} />
      <div className="dl-foot">
        <span>{t('risk.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('risk.more')}</Button>}
      </div>

      <ReasonModal
        open={addOpen}
        title={t('risk.addTitle')}
        warn={t(({ COMMISSION_FREEZE: 'risk.freezeWarn', OPEN_ACCOUNT_BAN: 'risk.banWarn' } as Record<string, string>)[addTypes.includes(type) ? type : addTypes[0]] ?? 'risk.addWarn')}
        okText={t('risk.add')}
        onCancel={() => setAddOpen(false)}
        onOk={doAdd}
        check={() => customerNo.trim() ? '' : t('risk.needCustomer')}
      >
        <label className="field">
          <span className="field-label">{t('risk.customerNo')}</span>
          <Input aria-label={t('risk.customerNo')} placeholder={t('risk.customerPlaceholder')} value={customerNo}
            onChange={(e) => setCustomerNo(e.target.value)} />
        </label>
        <label className="field">
          <span className="field-label">{t('risk.type')}</span>
          <Select aria-label={t('risk.type')} value={addTypes.includes(type) ? type : addTypes[0]} onChange={setType}
            style={{ width: '100%' }} options={addTypes.map((v) => ({ value: v, label: t(`risk.types.${v}`) }))} />
        </label>
      </ReasonModal>

      <ReasonModal
        open={!!releaseRow}
        title={t('risk.releaseTitle')}
        warn={t(({ COMMISSION_FREEZE: 'risk.unfreezeWarn', OPEN_ACCOUNT_BAN: 'risk.unbanWarn' } as Record<string, string>)[releaseRow?.type ?? ''] ?? 'risk.releaseWarn')}
        okText={t('risk.release')}
        onCancel={() => setReleaseRow(null)}
        onOk={doRelease}
        danger
      />
    </>
  );
}
