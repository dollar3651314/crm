import { useCallback, useEffect, useState } from 'react';
import { Alert, Skeleton, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api } from '../api';
import { LoadError } from './common';

/** GET /api/portal/ib/customers 一行（客户只给打码；没有手机、证件、金额、客户号；账号类型给我方的类型名，不给组名） */
export interface IbClientRow {
  account: number | null;
  client: string;
  email: string;
  kyc: 'VERIFIED' | 'NOT_VERIFIED';
  typeZh: string | null;
  typeEn: string | null;
  source: 'DIRECT' | 'MOVED' | 'SUB';
  via: string | null;
  openedAt: string | null;
}

interface IbClients {
  items: IbClientRow[];
  stats: { accounts: number; direct: number; viaSub: number };
}

const SOURCE_COLOR: Record<string, string> = { DIRECT: 'green', MOVED: 'gold', SUB: 'blue' };

/**
 * IB 门户 › 名下客户（第 5 批 B5-10；R-07-16、AC-36-03、AC-02-57、AC-17-53；原型 外部门户 ibclients）：按交易账号列，
 * 客户打码（R**、r***@example.com）、认证只写已认证 / 未认证、来源（直属 / 单独挂到你名下 / 经某下级）。不是 IB 看到"这个页面只对 IB 开放"。
 */
export function IbClientsPage() {
  const { t, i18n } = useTranslation();
  const en = i18n.language.startsWith('en');
  const [data, setData] = useState<IbClients | null>(null);
  const [notIb, setNotIb] = useState(false);
  const [error, setError] = useState<unknown>(null);

  const load = useCallback(async () => {
    setError(null);
    try {
      setData(await api<IbClients>('/api/portal/ib/customers'));
    } catch (e) {
      if (e instanceof ApiError && e.code === 'NOT_IB') setNotIb(true);
      else setError(e);
    }
  }, []);
  useEffect(() => { void load(); }, [load]);

  if (notIb) return <Alert type="info" showIcon message={t('ibPortal.notIb')} />;
  if (error) return <LoadError error={error} onRetry={() => void load()} />;
  if (data === null) return <Skeleton active />;

  const cols = [
    { title: t('ibPortal.account'), key: 'account', className: 'dl-nowrap', render: (_: unknown, r: IbClientRow) => (r.account === null ? <span className="muted">{t('ibPortal.noAccount')}</span> : <span className="mono">{r.account}</span>) },
    { title: t('ibPortal.client'), dataIndex: 'client', key: 'client' },
    { title: t('ibPortal.email'), dataIndex: 'email', key: 'email' },
    { title: t('ibPortal.kyc'), key: 'kyc', className: 'dl-nowrap', render: (_: unknown, r: IbClientRow) => t(`ibPortal.kycs.${r.kyc}`) },
    { title: t('ibPortal.type'), key: 'type', render: (_: unknown, r: IbClientRow) => (en ? r.typeEn : r.typeZh) ?? '—' },
    { title: t('ibPortal.source'), key: 'source', className: 'dl-nowrap', render: (_: unknown, r: IbClientRow) => (
      <Tag color={SOURCE_COLOR[r.source]}>{r.source === 'SUB' ? t('ibPortal.sources.SUB', { via: r.via ?? '—' }) : t(`ibPortal.sources.${r.source}`)}</Tag>
    ) },
    { title: t('ibPortal.openedAt'), key: 'openedAt', className: 'dl-nowrap', render: (_: unknown, r: IbClientRow) => r.openedAt ?? '—' },
  ];
  return (
    <>
      <h1>{t('ibPortal.clientsTitle')}</h1>
      <p className="muted">{t('ibPortal.clientsSub')}</p>
      <p data-testid="ib-clients-stats">{t('ibPortal.stats', data.stats)}</p>
      <Table<IbClientRow & { k: number }> rowKey="k" size="small" dataSource={data.items.map((r, i) => ({ ...r, k: i }))} columns={cols}
        pagination={false} scroll={{ x: true }} locale={{ emptyText: t('ibPortal.clientsEmpty') }} />
      <p className="muted">{t('ibPortal.clientsNote')}</p>
    </>
  );
}
