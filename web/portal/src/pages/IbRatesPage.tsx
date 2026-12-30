import { useCallback, useEffect, useState } from 'react';
import { Alert, Skeleton, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api } from '../api';
import { LoadError } from './common';
import { PageHead } from '../components/PageHead';

/** GET /api/portal/ib/rates：只有自己每手拿多少；栏 = 直属客户 + 每个直属下级（只给打码名）；一格没填为 null */
interface IbRates {
  plan: string | null;
  version: { chainVersion: number; effectiveFrom: string | null } | null;
  columns: { kind: 'DIRECT' | 'VIA'; via: string | null }[];
  rows: { typeZh: string | null; typeEn: string | null; product: string; single: boolean; rates: (string | null)[] }[];
}

type Row = IbRates['rows'][number] & { k: number };

/**
 * IB 门户 › 我每手拿多少（第 5 批 B5-10；R-07-16、FL-Q2、AC-07-57、AC-17-53；原型 外部门户 ibtree 的上半）：
 * 只显示你自己每手拿多少（USDT），分"直属客户""经某下级的客户"两类栏；不显示上级、下级拿多少，也不显示下级被冻结。
 */
export function IbRatesPage() {
  const { t, i18n } = useTranslation();
  const en = i18n.language.startsWith('en');
  const [data, setData] = useState<IbRates | null>(null);
  const [notIb, setNotIb] = useState(false);
  const [error, setError] = useState<unknown>(null);

  const load = useCallback(async () => {
    setError(null);
    try {
      setData(await api<IbRates>('/api/portal/ib/rates'));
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
    { title: t('ibPortal.type'), key: 'type', render: (_: unknown, r: Row) => (en ? r.typeEn : r.typeZh) ?? '—' },
    { title: t('ibPortal.product'), key: 'product', render: (_: unknown, r: Row) => <span className={r.single ? 'mono' : undefined}>{r.product}</span> },
    ...data.columns.map((c, i) => ({
      title: c.kind === 'DIRECT' ? t('ibPortal.direct') : t('ibPortal.via', { via: c.via ?? '—' }),
      key: `c${i}`,
      align: 'right' as const,
      className: 'dl-nowrap',
      render: (_: unknown, r: Row) => (r.rates[i] === null ? <Tag color="warning">{t('ibPortal.notSet')}</Tag> : r.rates[i]),
    })),
  ];
  return (
    <>
      <PageHead><h1>{t('ibPortal.ratesTitle')}</h1></PageHead>
      <p className="muted">{t('ibPortal.ratesSub')}</p>
      {data.version && (
        <p className="muted" data-testid="ib-rates-version">
          {t('ibPortal.version', { plan: data.plan ?? '—', v: data.version.chainVersion, from: data.version.effectiveFrom ?? '—' })}
        </p>
      )}
      <Table<Row> rowKey="k" size="small" dataSource={data.rows.map((r, i) => ({ ...r, k: i }))} columns={cols} pagination={false}
        scroll={{ x: true }} locale={{ emptyText: t('ibPortal.ratesEmpty') }} />
    </>
  );
}
