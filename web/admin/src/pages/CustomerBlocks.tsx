import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Empty, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { actionLabel, categoryLabel, objectTypeLabel } from './auditText';
import { actorLabel } from './AuditPage';

/**
 * 客户档案的两块（B6-11a，流程 20 客户档案；原型 内部后台.html 第 1399、1403 行）：
 * - 登录记录（KH-08）：时间（服务器）、IP、国家 / 地区、设备、结果；下方"保留 180 天；连续输错 5 次锁 15 分钟"。国家 / 地区、设备后端没存，显示"—"。
 * - 操作记录（KH-09）：这位客户相关的审批、资金、改资料、改上级、看证件，来自审计日志和资金流水，按时间倒序；列 时间、经办人、类别、做了什么。
 * 原型是档案页的标签；现在的档案页是一列卡片（标签页还没做），两块照现有写法做成卡片，没权限的不显示（父组件按 can 判断）。
 * 每次取 20 条，"再看 20 条"带上一页的 next。
 */

interface PageOf<T> {
  items: T[];
  total: number;
  next: string | null;
}

/** fetchPage 自己写完整网址（带 size、after），M7 检查按每个请求的网址核对参数 */
function usePaged<T>(key: string, fetchPage: (after: string | null) => Promise<PageOf<T>>) {
  const { t } = useTranslation();
  // fetchPage 每次渲染都是新函数：放进 ref，按 key（哪位客户、哪一块）重取
  const fetchRef = useRef(fetchPage);
  fetchRef.current = fetchPage;
  const [items, setItems] = useState<T[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const load = useCallback(async (after: string | null) => {
    setLoading(true);
    setError('');
    try {
      const p = await fetchRef.current(after);
      setItems((old) => (after ? [...old, ...p.items] : p.items));
      setNext(p.next);
      setTotal(p.total);
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setLoading(false);
    }
  }, [t]);
  useEffect(() => {
    void load(null);
  }, [load, key]);
  return { items, next, total, loading, error, more: () => next && load(next) };
}

function More({ p }: { p: { next: string | null; loading: boolean; more: () => unknown } }) {
  const { t } = useTranslation();
  if (!p.next) return null;
  return <Button size="small" loading={p.loading} disabled={p.loading} onClick={() => p.more()} style={{ marginTop: 8 }}>{t('cust.blocks.more')}</Button>;
}

interface LoginRow {
  at: string;
  ip: string | null;
  country: string | null;
  device: string | null;
  ok: boolean;
  reason: string | null;
}

export function LoginLogCard({ customerId }: { customerId: number }) {
  const { t } = useTranslation();
  const p = usePaged<LoginRow>(`login-${customerId}`, (after) =>
    api<PageOf<LoginRow>>(`/api/admin/customers/${customerId}/login-logs?size=20${after ? `&after=${encodeURIComponent(after)}` : ''}`));
  return (
    <div className="card cust-wide" data-testid="cust-login-log">
      <h2>{t('cust.blocks.loginTitle')}</h2>
      {p.error && <Alert type="error" showIcon message={p.error} />}
      {!p.error && (p.items.length === 0 && !p.loading ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('cust.blocks.loginEmpty')} /> : (
        <Table<LoginRow> size="small" rowKey={(r, i) => `${r.at}-${i}`} pagination={false} loading={p.loading} dataSource={p.items} scroll={{ x: 'max-content' }}
          columns={[
            { title: t('cust.blocks.at'), dataIndex: 'at' },
            { title: 'IP', dataIndex: 'ip', render: (v: string | null) => <span className="mono">{v ?? '—'}</span> },
            { title: t('cust.blocks.country'), dataIndex: 'country', render: (v: string | null) => v ?? '—' },
            { title: t('cust.blocks.device'), dataIndex: 'device', render: (v: string | null) => v ?? '—' },
            {
              title: t('cust.blocks.result'), dataIndex: 'ok',
              render: (_: boolean, r) => r.ok ? <Tag color="green">{t('cust.blocks.ok')}</Tag>
                : <><Tag color="red">{t('cust.blocks.fail')}</Tag>{r.reason ? t(`cust.blocks.reason.${r.reason}`, { defaultValue: r.reason }) : ''}</>,
            },
          ]} />
      ))}
      <More p={p} />
      <p className="hint">{t('cust.blocks.loginHint')}</p>
    </div>
  );
}

interface ActivityRow {
  at: string;
  source: 'AUDIT' | 'FUND';
  actorName: string | null;
  /** 经办人类型（审计那半有；资金流水那半 null） */
  actorType?: string | null;
  category: string;
  action: string | null;
  objectType: string | null;
  objectId: string | null;
  txNo?: string;
  txType?: string;
  amount?: number | string | null;
  status?: string;
}

export function ActivityCard({ customerId }: { customerId: number }) {
  const { t, i18n } = useTranslation();
  const p = usePaged<ActivityRow>(`activity-${customerId}`, (after) =>
    api<PageOf<ActivityRow>>(`/api/admin/customers/${customerId}/activity?size=20${after ? `&after=${encodeURIComponent(after)}` : ''}`));
  const what = (r: ActivityRow) => {
    if (r.source === 'FUND') {
      return `${t(`funds.type.${r.txType}`, { defaultValue: r.txType ?? '' })} ${r.txNo ?? ''} ${r.amount ?? ''}（${t(`funds.status.${r.status}`, { defaultValue: r.status ?? '' })}）`;
    }
    const obj = r.objectType ? `${objectTypeLabel(i18n.language, r.objectType).text}${r.objectId ? ` #${r.objectId}` : ''}` : '';
    return `${actionLabel(i18n.language, r.action ?? '').text} ${obj}`.trim();
  };
  return (
    <div className="card cust-wide" data-testid="cust-activity">
      <h2>{t('cust.blocks.activityTitle')}</h2>
      <p className="subtle">{t('cust.blocks.activityHint')}</p>
      {p.error && <Alert type="error" showIcon message={p.error} />}
      {!p.error && (p.items.length === 0 && !p.loading ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('cust.blocks.activityEmpty')} /> : (
        <Table<ActivityRow> size="small" rowKey={(r, i) => `${r.at}-${i}`} pagination={false} loading={p.loading} dataSource={p.items} scroll={{ x: 'max-content' }}
          columns={[
            { title: t('cust.blocks.at'), dataIndex: 'at' },
            { title: t('cust.blocks.actor'), dataIndex: 'actorName', render: (v: string | null, r) =>
              v == null ? (r.source === 'FUND' ? t('cust.blocks.system') : '—') : r.actorType ? actorLabel(t, i18n.language, { actorType: r.actorType, actorName: v }) : v },
            { title: t('cust.blocks.category'), dataIndex: 'category', render: (v: string) => categoryLabel(i18n.language, v).text },
            { title: t('cust.blocks.what'), key: 'what', render: (_: unknown, r) => <bdi>{what(r)}</bdi> },
          ]} />
      ))}
      <More p={p} />
    </div>
  );
}
