import { useCallback, useEffect, useState } from 'react';
import { Alert, Select, Skeleton, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api } from '../api';
import { LoadError } from './common';
import { ListEmpty, RangeHint, RangeTooLong, SpanFilter, rangeTooLong, spanParams, type SpanValue } from './listSpan';
import { PageHead } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/** GET /api/portal/ib/customers 一行（客户只给打码；没有手机、证件、金额、客户号；账号类型给我方的类型名，不给组名） */
export interface IbClientRow {
  account: number | null;
  client: string;
  email: string;
  kyc: 'VERIFIED' | 'NOT_VERIFIED';
  typeCode?: string | null;
  typeZh: string | null;
  typeEn: string | null;
  /** 本月手数（crm-proto-gap-2 H2；两位小数的字符串，没开户的行为空） */
  lots?: string | null;
  source: 'DIRECT' | 'MOVED' | 'SUB';
  via: string | null;
  openedAt: string | null;
}

interface IbClients {
  items: IbClientRow[];
  stats: { accounts: number; direct: number; viaSub: number; lots?: string; from?: string | null; to?: string };
  /** 用户组下拉的选项（时间段里出现过的账号类型，不受来源 / 用户组筛选影响） */
  types?: { code: string; zh: string; en: string }[];
}

const SOURCES = ['DIRECT', 'MOVED', 'SUB'] as const;

const SOURCE_COLOR: Record<string, string> = { DIRECT: 'green', MOVED: 'gold', SUB: 'blue' };

/**
 * IB 门户 › 名下客户（第 5 批 B5-10；R-07-16、AC-36-03、AC-02-57、AC-17-53；原型 外部门户 ibclients）：按交易账号列，
 * 客户打码（R**、r***@example.com）、认证只写已认证 / 未认证、来源（直属 / 单独挂到你名下 / 经某下级）。不是 IB 看到"这个页面只对 IB 开放"。
 * crm-proto-gap-2 H2：加"本月手数"列和统计、来源 / 用户组筛选（后端筛、统计跟着筛）；"用户组"列显示我方账号类型名（门户不给 MT5 组名）。
 */
export function IbClientsPage() {
  const { t, i18n } = useTranslation();
  const en = i18n.language.startsWith('en');
  const [data, setData] = useState<IbClients | null>(null);
  const [notIb, setNotIb] = useState(false);
  const [error, setError] = useState<unknown>(null);
  // 第 6 批 B6-9g（AC-35-06 L17）：按开户时间；名下客户是 IB 自己的客户目录，默认"全部"（LB-2 例外，同管理后台 L11 员工，主会话 12-22 定、报 Amos 作默认），
  // 选了时间段才带参数（只列开户时间在里面的账号，没开户的不列）
  const [span, setSpan] = useState<SpanValue>({});
  const tooLong = rangeTooLong(span);
  const spanOn = !!span.span && span.span !== 'all';
  const [source, setSource] = useState<string | undefined>();
  const [group, setGroup] = useState<string | undefined>();
  const [types, setTypes] = useState<NonNullable<IbClients['types']>>([]);
  const filterOn = spanOn || !!source || !!group;

  const latest = useLatestRequest();
  const load = useCallback(async () => {
    const live = latest.begin();
    setError(null);
    // 自定义超过 12 个月：前端拦，不发请求，不留上一次的行
    if (tooLong) {
      setData((d) => (d ? { items: [], stats: { accounts: 0, direct: 0, viaSub: 0 } } : d));
      return;
    }
    const qs = new URLSearchParams();
    const sp = spanParams(span);
    for (const k of ['span', 'from', 'to'] as const) {
      const v = sp[k];
      if (v && v !== 'all') qs.set(k, v);
    }
    if (source) qs.set('source', source);
    if (group) qs.set('type', group);
    const q = qs.toString();
    try {
      const v = await api<IbClients>(`/api/portal/ib/customers${q ? `?${q}` : ''}`);
      if (!live()) return;
      setData(v);
      // 选项只增不减：筛到没有某类时下拉里仍留着它，能切回来
      if (v.types) setTypes((old) => [...old, ...v.types!.filter((x) => !old.some((o) => o.code === x.code))]);
    } catch (e) {
      if (!live()) return;
      if (e instanceof ApiError && e.code === 'NOT_IB') setNotIb(true);
      else { setData(null); setError(e); }
    }
  }, [span, tooLong, source, group, latest]);
  useEffect(() => { void load(); }, [load]);

  if (notIb) return <Alert type="info" showIcon message={t('ibPortal.notIb')} />;
  if (error) return <LoadError error={error} onRetry={() => void load()} />;
  if (data === null) return <Skeleton active />;

  const cols = [
    { title: t('ibPortal.account'), key: 'account', className: 'dl-nowrap', render: (_: unknown, r: IbClientRow) => (r.account === null ? <span className="muted">{t('ibPortal.noAccount')}</span> : <span className="mono">{r.account}</span>) },
    { title: t('ibPortal.client'), dataIndex: 'client', key: 'client' },
    { title: t('ibPortal.email'), dataIndex: 'email', key: 'email' },
    { title: t('ibPortal.kyc'), key: 'kyc', className: 'dl-nowrap', render: (_: unknown, r: IbClientRow) => t(`ibPortal.kycs.${r.kyc}`) },
    { title: t('ibPortal.group'), key: 'type', render: (_: unknown, r: IbClientRow) => (en ? r.typeEn : r.typeZh) ?? '—' },
    { title: t('ibPortal.source'), key: 'source', className: 'dl-nowrap', render: (_: unknown, r: IbClientRow) => (
      <Tag color={SOURCE_COLOR[r.source]}>{r.source === 'SUB' ? t('ibPortal.sources.SUB', { via: r.via ?? '—' }) : t(`ibPortal.sources.${r.source}`)}</Tag>
    ) },
    { title: t('ibPortal.lots'), key: 'lots', className: 'num dl-nowrap', render: (_: unknown, r: IbClientRow) => (r.account === null ? '—' : <span data-testid="ib-client-lots">{r.lots ?? '0.00'}</span>) },
    { title: t('ibPortal.openedAt'), key: 'openedAt', className: 'dl-nowrap', render: (_: unknown, r: IbClientRow) => r.openedAt ?? '—' },
  ];
  return (
    <>
      <PageHead><h1>{t('ibPortal.clientsTitle')}</h1></PageHead>
      <p className="muted">{t('ibPortal.clientsSub')}</p>
      <Space wrap style={{ marginBottom: 8 }}>
        <SpanFilter value={span} fallback="all" allLabel={t('list.spanAllAny')} onChange={setSpan} />
        <Select aria-label={t('ibPortal.sourceLabel')} allowClear placeholder={t('ibPortal.allSources')} value={source} onChange={setSource} style={{ width: 160 }}
          data-testid="ib-clients-source" options={SOURCES.map((v) => ({ value: v, label: t(`ibPortal.sourceOpts.${v}`) }))} />
        <Select aria-label={t('ibPortal.groupLabel')} allowClear placeholder={t('ibPortal.allGroups')} value={group} onChange={setGroup} style={{ width: 160 }}
          data-testid="ib-clients-group" options={types.map((x) => ({ value: x.code, label: en ? x.en : x.zh }))} />
      </Space>
      {data.stats.to && <RangeHint from={data.stats.from ?? null} to={data.stats.to} />}
      {tooLong && <RangeTooLong />}
      <p data-testid="ib-clients-stats">{t('ibPortal.stats', { ...data.stats, lots: data.stats.lots ?? '0.00' })}</p>
      <Table<IbClientRow & { k: number }> rowKey="k" size="small" dataSource={data.items.map((r, i) => ({ ...r, k: i }))} columns={cols}
        pagination={false} scroll={{ x: true }}
        locale={{ emptyText: filterOn || tooLong ? <ListEmpty filtered title="" onClear={() => { setSpan({}); setSource(undefined); setGroup(undefined); }} /> : t('ibPortal.clientsEmpty') }} />
      <p className="muted">{t('ibPortal.clientsNote')}</p>
      <p className="muted">{t('ibPortal.lotsNote')}</p>
    </>
  );
}
