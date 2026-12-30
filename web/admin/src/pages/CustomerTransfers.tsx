import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Empty, Skeleton, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { api, errorText } from '../api';
import { DEFAULT_SPAN, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, useSpanState } from '../components/ListFilters';
import { sysText } from '../lib/sysText';

/**
 * 客户档案"划转 / 互转"块（B6-11c，KH-17；说明书 06-划转与互转-3 的 R-06-21～30，原型 内部后台.html 客户档案第 5 个标签 xferBlock）。
 * 这位客户的钱包 ↔ MT5 划转和账号互转父单，默认近 30 天、新 → 旧；点单号在块内展开详情（互转列两张子单），不跳页；只看不处理。
 * 详情底部"复制单号"人人有；有 ZJ-01 多一个"在资金管理打开这张单"，没有的写"把单号发给财务"。
 * 原型是档案页的标签；现在的档案页是一列卡片（同 B6-11a / b），做成卡片，没有 KH-17 的不显示（父组件按 can 判断）。
 */

interface Row {
  id: number;
  txNo: string;
  type: 'WALLET_TO_MT5' | 'MT5_TO_WALLET' | 'TRANSFER_PARENT' | 'TRANSFER_CHILD';
  status: string;
  login: number | null;
  toLogin: number | null;
  leg: number | null;
  amount: number | string;
  mt5Deal: string | null;
  reason: string | null;
  at: string;
  children?: Row[];
}

interface Stats {
  count: number;
  amount: number | string;
  running: number;
  failed: number;
  /** 早于所选时间段、还没结束的单（处理中 / 状态不明 / 待人工）；卡片上方提示"另有 N 条"，一键看全部（#148 审查，同 #135） */
  olderOpen?: number;
  from?: string | null;
  to?: string;
}

interface PageOf {
  items: Row[];
  total: number;
  next: string | null;
  stats: Stats;
}

const RUNNING = ['PENDING', 'PROCESSING', 'UNKNOWN', 'MANUAL'];

/** 转出 → 转入（R-06-24）：互转写"A → B（经钱包，两段）" */
/** 没有 KH-15 时后端不回登录号（null），显示"—" */
const acc = (n: number | null) => <span className="mono">{n ?? '—'}</span>;

function Path({ r }: { r: Row }) {
  const { t } = useTranslation();
  const w = t('cust.xfer.wallet');
  if (r.type === 'TRANSFER_PARENT') return <span>{acc(r.login)} → {acc(r.toLogin)} <span className="subtle">{t('cust.xfer.viaWallet')}</span></span>;
  if (r.type === 'WALLET_TO_MT5' || (r.type === 'TRANSFER_CHILD' && r.leg === 2)) return <span>{w} → {acc(r.toLogin ?? r.login)}</span>;
  return <span>{acc(r.login)} → {w}</span>;
}

/** 一句"钱现在在哪"（06-3 的 6.11） */
function where(t: (k: string, o?: Record<string, unknown>) => string, r: Row): string {
  const acc = r.type === 'TRANSFER_PARENT';
  const k = acc ? `parent.${r.status}` : `${r.type === 'MT5_TO_WALLET' ? 'm2w' : 'w2m'}.${r.status}`;
  return t(`cust.xfer.where.${k}`, { defaultValue: '', login: (r.type === 'MT5_TO_WALLET' ? r.login : r.toLogin ?? r.login) ?? '—', b: r.toLogin ?? '—' });
}

function StatusTag({ s }: { s: string }) {
  const { t } = useTranslation();
  const color = s === 'DONE' ? 'green' : RUNNING.includes(s) ? 'gold' : 'red';
  return <Tag color={color}>{t(`funds.status.${s}`, { defaultValue: s })}</Tag>;
}

function Detail({ customerId, id, canFunds, onClose }: { customerId: number; id: number; canFunds: boolean; onClose: () => void }) {
  const { t, i18n } = useTranslation();
  const [d, setD] = useState<Row | null>(null);
  const [error, setError] = useState('');
  const [copied, setCopied] = useState(false);
  useEffect(() => {
    let live = true;
    setD(null); setError(''); setCopied(false);
    api<Row>(`/api/admin/customers/${customerId}/transfers/${id}`).then((r) => { if (live) setD(r); }).catch((e) => { if (live) setError(errorText(t, e)); });
    return () => { live = false; };
  }, [customerId, id, t]);
  if (error) return <Alert type="error" showIcon message={error} />;
  if (!d) return null;
  const portal = RUNNING.includes(d.status) ? 'processing' : d.status === 'DONE' ? 'done' : d.status.startsWith('PARTIAL') ? 'partial' : 'failed';
  const copy = async () => {
    try { await navigator.clipboard?.writeText(d.txNo); } catch { /* 浏览器不给剪贴板也照样显示单号，员工可以手抄 */ }
    setCopied(true);
  };
  return (
    <div className="card xf-det" data-testid="xf-detail">
      <div className="row between">
        <h3 style={{ margin: 0 }}>{t('cust.xfer.order')} <span className="mono">{d.txNo}</span> <StatusTag s={d.status} /></h3>
        <Button size="small" onClick={onClose}>{t('cust.xfer.close')}</Button>
      </div>
      <p><b>{t('cust.xfer.whereLabel')}</b>{where(t, d)}</p>
      <dl className="kv">
        <dt>{t('cust.xfer.type')}</dt><dd>{t(`funds.type.${d.type}`, { defaultValue: d.type })}</dd>
        <dt>{t('cust.xfer.path')}</dt><dd><Path r={d} /></dd>
        <dt>{t('cust.xfer.amount')}</dt><dd>{d.amount}</dd>
        <dt>{t('cust.xfer.submitted')}</dt><dd>{d.at}</dd>
        <dt>{t('cust.xfer.comment')}</dt><dd className="mono">CRM#{d.txNo}</dd>
        {d.type !== 'TRANSFER_PARENT' && <><dt>MT5 deal</dt><dd className="mono">{d.mt5Deal ?? '—'}</dd></>}
        <dt>{t('cust.xfer.portal')}</dt><dd>{t(`cust.xfer.portalStatus.${portal}`)}</dd>
        {d.reason && <><dt>{t('cust.xfer.note')}</dt><dd>{sysText(d.reason, i18n.language)}</dd></>}
      </dl>
      {d.children && (
        <>
          <h4>{t('cust.xfer.legs')}</h4>
          <Table<Row> size="small" rowKey="id" pagination={false} dataSource={d.children} data-testid="xf-legs"
            columns={[
              { title: t('cust.xfer.leg'), dataIndex: 'leg' },
              { title: t('cust.xfer.legNo'), dataIndex: 'txNo', render: (v: string) => <span className="mono">{v}</span> },
              { title: t('cust.xfer.path'), key: 'path', render: (_: unknown, r) => <Path r={r} /> },
              { title: t('cust.xfer.status'), dataIndex: 'status', render: (v: string) => <StatusTag s={v} /> },
              { title: 'MT5 deal', dataIndex: 'mt5Deal', render: (v: string | null) => <span className="mono">{v ?? '—'}</span> },
            ]} />
        </>
      )}
      <Space wrap style={{ marginTop: 12 }}>
        <Button size="small" onClick={() => void copy()} data-testid="xf-copy">{copied ? t('cust.xfer.copied') : t('cust.xfer.copy')}</Button>
        {canFunds
          ? <Link to="/funds" data-testid="xf-go">{t('cust.xfer.openFunds')}</Link>
          : <span className="subtle" data-testid="xf-nozj">{t('cust.xfer.noZj')}</span>}
      </Space>
    </div>
  );
}

export function TransferCard({ customerId, canFunds }: { customerId: number; canFunds: boolean }) {
  const { t } = useTranslation();
  const [span, setSpan] = useSpanState('customer.transfers');
  const [items, setItems] = useState<Row[]>([]);
  const [stats, setStats] = useState<Stats | null>(null);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [open, setOpen] = useState<number | null>(null);

  const load = useCallback(async (after: string | null) => {
    if (rangeTooLong(span)) { setItems([]); setStats(null); setNext(null); setLoading(false); return; }
    setLoading(true); setError('');
    try {
      const qs = new URLSearchParams(); qs.set('size', '20');
      // LB-2：默认近 30 天（后端没给时间也按近 30 天；这里照样显式发）
      const sp = explicitSpanParams(span);
      for (const k of ['span', 'from', 'to'] as const) {
        const v = sp[k];
        if (v) qs.set(k, v);
      }
      if (after) qs.set('after', after);
      const p = await api<PageOf>(`/api/admin/customers/${customerId}/transfers?${qs.toString()}`);
      setItems((old) => (after ? [...old, ...p.items] : p.items));
      setStats(p.stats); setNext(p.next);
    } catch (e) {
      if (!after) { setItems([]); setStats(null); setNext(null); }
      setError(errorText(t, e));
    } finally { setLoading(false); }
  }, [customerId, span, t]);
  useEffect(() => { setOpen(null); void load(null); }, [load]);

  const filtered = !!span.span && span.span !== DEFAULT_SPAN;
  return (
    <div className="card cust-wide" data-testid="cust-transfers">
      <h2>{t('cust.xfer.title')}</h2>
      <p className="subtle">{t('cust.xfer.hint')}</p>
      <Space wrap style={{ marginBottom: 8 }}>
        <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />
      </Space>
      {stats && stats.to && <RangeHint from={stats.from ?? null} to={stats.to} />}
      {rangeTooLong(span) && <RangeTooLong />}
      {!!stats?.olderOpen && (
        <Alert type="warning" showIcon data-testid="xf-older" style={{ marginBottom: 8 }} message={t('cust.xfer.olderOpen', { n: stats.olderOpen })}
          action={<Button size="small" onClick={() => setSpan({ span: 'all' })}>{t('cust.xfer.showAll')}</Button>} />
      )}
      {stats && (
        <div className="row" data-testid="xf-stats" style={{ gap: 16, marginBottom: 8 }}>
          <span>{t('cust.xfer.statCount', { n: stats.count })}</span>
          <span>{t('cust.xfer.statAmount', { v: stats.amount })}</span>
          <span>{t('cust.xfer.statRunning', { n: stats.running })}</span>
          <span>{t('cust.xfer.statFailed', { n: stats.failed })}</span>
        </div>
      )}
      {open != null && <Detail customerId={customerId} id={open} canFunds={canFunds} onClose={() => setOpen(null)} />}
      {error && <Alert type="error" showIcon message={error} action={<Button size="small" onClick={() => void load(null)}>{t('cust.xfer.reload')}</Button>} />}
      {/* 第一次加载、还没有任何行：显示骨架，不渲染只有表头的空表（#171 e2e：加载中的空表在 390 宽下每列表头只有 44px，被排版检查量到）；已有行时翻页照旧在表上转圈 */}
      {!error && items.length === 0 && loading && <div data-testid="xf-loading"><Skeleton active title={false} paragraph={{ rows: 2 }} /></div>}
      {!error && (items.length === 0 ? (loading ? null :
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={filtered ? t('cust.xfer.emptyFiltered') : t('cust.xfer.empty')}>
          {filtered && <Button size="small" onClick={() => setSpan({})}>{t('cust.xfer.clear')}</Button>}
        </Empty>
      ) : (
        <Table<Row> size="small" rowKey="id" pagination={false} loading={loading} dataSource={items} scroll={{ x: 'max-content' }}
          columns={[
            { title: t('cust.xfer.order'), dataIndex: 'txNo', render: (v: string, r) => <Button type="link" size="small" className="mono" onClick={() => setOpen(r.id)}>{v}</Button> },
            { title: t('cust.xfer.type'), dataIndex: 'type', render: (v: string) => t(`funds.type.${v}`, { defaultValue: v }) },
            { title: t('cust.xfer.path'), key: 'path', render: (_: unknown, r) => <Path r={r} /> },
            { title: t('cust.xfer.amountUsd'), dataIndex: 'amount' },
            { title: t('cust.xfer.status'), dataIndex: 'status', render: (v: string, r) => <><StatusTag s={v} /><div className="subtle">{where(t, r)}</div></> },
            { title: t('cust.xfer.at'), dataIndex: 'at' },
          ]} />
      ))}
      {next && <Button size="small" loading={loading} disabled={loading} onClick={() => void load(next)} style={{ marginTop: 8 }}>{t('cust.xfer.more')}</Button>}
    </div>
  );
}
