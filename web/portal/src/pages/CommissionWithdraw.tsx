import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Card, Input, Space, Table, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api, errorText } from '../api';
import { money } from './CommissionPage';
import { sysText } from '../lib/sysText';

/**
 * 门户 › 佣金 › 提佣（第 5 批 B5-4；接口写死 GET / POST /api/portal/ib/withdrawals、POST /{requestId}/cancel）：
 * 提到自己的 crm 主钱包，金额 ≤ 可提；请求编号打开页面时生成（双击、重试都只算一张）。佣金被冻结时按钮灰、写"请联系客服"（R-11-09）。
 * 记录里只用请求编号认单，不显示提佣单号、自增 id（C162）。
 */
export interface WdRow {
  /** 请求编号（提交时门户生成的那个；回应里叫 ref，键名不带 id） */
  ref: string;
  amount: string;
  status: 'PENDING' | 'APPROVED_WAITING' | 'DONE' | 'REJECTED' | 'WITHDRAWN'; // APPROVED_WAITING：第 7 批 B7-2 ④（crm-batch-b#5）
  cancellable: boolean;
  processing: boolean;
  reason?: string;
  createdAt: string;
}

function newRequestId(): string {
  try {
    return crypto.randomUUID();
  } catch {
    return `cwd-${Date.now()}-${Math.random().toString(36).slice(2)}`;
  }
}

const COLOR: Record<WdRow['status'], string> = { PENDING: 'gold', APPROVED_WAITING: 'blue', DONE: 'green', REJECTED: 'red', WITHDRAWN: 'default' };

export function CommissionWithdraw({ available, frozenByRisk, onChanged }: { available: string; frozenByRisk: boolean; onChanged: () => void }) {
  const { t, i18n } = useTranslation();
  const [amount, setAmount] = useState('');
  const [requestId, setRequestId] = useState(newRequestId);
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<{ type: 'success' | 'error'; text: string } | null>(null);
  const [rows, setRows] = useState<WdRow[]>([]);

  const errText = useCallback((e: unknown) => {
    if (e instanceof ApiError && ['COMMISSION_OVER_AVAILABLE', 'COMMISSION_FROZEN', 'NOT_WITHDRAWABLE', 'AMOUNT_INVALID', 'REQUEST_ID_USED'].includes(e.code ?? '')) {
      return t(`commission.wd.err.${e.code}`, { available: money(String(e.extra.available ?? available)) });
    }
    return errorText(t, e, 'submit');
  }, [t, available]);

  const load = useCallback(async () => {
    try {
      setRows((await api<{ items: WdRow[] }>('/api/portal/ib/withdrawals')).items);
    } catch (e) {
      setMsg({ type: 'error', text: errText(e) });
    }
  }, [errText]);

  useEffect(() => { void load(); }, [load]);

  const valid = /^\d+(\.\d{1,2})?$/.test(amount.trim()) && Number(amount) > 0;

  const submit = async () => {
    setBusy(true);
    setMsg(null);
    try {
      await api('/api/portal/ib/withdrawals', { amount: amount.trim(), requestId });
      setMsg({ type: 'success', text: t('commission.wd.submitted', { amount: money(amount.trim()) }) });
      setAmount('');
      setRequestId(newRequestId());
      onChanged();
      await load();
    } catch (e) {
      setMsg({ type: 'error', text: errText(e) });
    } finally {
      setBusy(false);
    }
  };

  const cancel = async (r: WdRow) => {
    setMsg(null);
    try {
      await api(`/api/portal/ib/withdrawals/${encodeURIComponent(r.ref)}/cancel`, {});
      setMsg({ type: 'success', text: t('commission.wd.cancelled') });
      onChanged();
      await load();
    } catch (e) {
      setMsg({ type: 'error', text: errText(e) });
      await load();
    }
  };

  const cols = [
    { title: t('commission.wd.colTime'), key: 't', className: 'dl-nowrap', render: (_: unknown, r: WdRow) => r.createdAt.replace('T', ' ').slice(0, 19) },
    { title: t('commission.wd.colAmount'), key: 'a', className: 'num dl-nowrap', render: (_: unknown, r: WdRow) => money(r.amount) },
    { title: t('commission.wd.colTo'), key: 'to', render: () => t('commission.wd.toMain') },
    { title: t('commission.wd.colStatus'), key: 's', render: (_: unknown, r: WdRow) => (
      <>
        <Tag color={COLOR[r.status]}>{t(`commission.wd.st.${r.status}`)}</Tag>
        {r.reason && <Typography.Text type="secondary">{sysText(r.reason, i18n.language)}</Typography.Text>}
      </>
    ) },
    { title: '', key: 'op', render: (_: unknown, r: WdRow) => r.status === 'PENDING' && (
      r.cancellable ? <Button size="small" onClick={() => void cancel(r)} data-testid="wd-cancel">{t('commission.wd.cancel')}</Button>
        : <Button size="small" disabled title={t('commission.wd.processing')}>{t('commission.wd.processing')}</Button>
    ) },
  ];

  return (
    <Card size="small" title={t('commission.wd.title')} style={{ marginBottom: 16 }} data-testid="cwd">
      <Space direction="vertical" style={{ width: '100%' }}>
        <Typography.Text type="secondary">{t('commission.wd.hint')}</Typography.Text>
        {frozenByRisk && <Alert type="warning" showIcon message={t('commission.wd.frozen')} />}
        <Space wrap>
          <Input style={{ width: 180 }} inputMode="decimal" placeholder={t('commission.wd.placeholder', { available: money(available) })} value={amount}
            onChange={(e) => setAmount(e.target.value)} disabled={frozenByRisk} data-testid="wd-amount" />
          <Button type="primary" onClick={() => void submit()} loading={busy} disabled={busy || (frozenByRisk || !valid)} data-testid="wd-submit">
            {t('commission.wd.submit')}
          </Button>
        </Space>
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>{t('commission.wd.max', { available: money(available) })}</Typography.Text>
        {msg && <Alert type={msg.type} showIcon message={msg.text} data-testid="wd-msg" />}
        <Table<WdRow> rowKey="ref" size="small" dataSource={rows} columns={cols} pagination={false} scroll={{ x: true }}
          locale={{ emptyText: t('commission.wd.empty') }} />
      </Space>
    </Card>
  );
}
