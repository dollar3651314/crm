import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';

/**
 * 后台「风控 › 限制出金」（B4-2 实现；B4-1 先给列表入口，接口和查询参数先登记）。
 * 新增 / 解除限制在后续块；这里只读。
 */
interface Row {
  id: number;
  customerNo: string;
  customerName: string | null;
  status: string;
  reason: string;
  createdAt: string;
  liftedAt: string | null;
}

interface Page {
  items: Row[];
  total: number;
  size: number;
  next: string | null;
}

export function RiskPage() {
  const { t } = useTranslation();
  const me = useMe();
  const canView = can(me, 'FK-01') || can(me, 'FK-02');
  const [rows, setRows] = useState<Row[]>([]);
  const [total, setTotal] = useState(0);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');

  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      if (after) qs.set('after', after);
      const p = await api<Page>(`/api/admin/risk/restrictions?${qs.toString()}`);
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setTotal(p.total);
      setNext(p.next);
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setLoading(false);
    }
  }, [t, canView]);

  useEffect(() => { void load(); }, [load]);
  if (!canView) return <Alert type="warning" showIcon message={t('risk.noPerm')} />;

  return (
    <>
      <h1>{t('menu.risk')}</h1>
      <h2>{t('risk.listTitle')}</h2>
      {error && <Alert type="error" showIcon message={error} />}
      <Table<Row> rowKey="id" size="small" loading={loading} dataSource={rows} pagination={false}
        columns={[
          { title: t('risk.customer'), key: 'cust', render: (_: unknown, r: Row) => `${r.customerNo}${r.customerName ? ` · ${r.customerName}` : ''}` },
          { title: t('risk.status'), key: 'status', render: (_: unknown, r: Row) => <Tag>{r.status}</Tag> },
          { title: t('risk.reason'), dataIndex: 'reason', key: 'reason' },
          { title: t('risk.createdAt'), dataIndex: 'createdAt', key: 'createdAt' },
        ]} />
      <div className="dl-foot">
        <span>{t('funds.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading}>{t('funds.more')}</Button>}
      </div>
    </>
  );
}
