import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Empty, Input, Select, Skeleton, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import { api, errorText } from '../api';
import { DEFAULT_SPAN, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, useSpanState } from '../components/ListFilters';
import { sysText } from '../lib/sysText';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 客户档案"划转 / 互转"块（B6-11c，KH-17；说明书 06-划转与互转-3 的 R-06-21～30，原型 内部后台.html 客户档案第 5 个标签 xferBlock）。
 * 这位客户的钱包 ↔ MT5 划转和账号互转父单，默认近 30 天、新 → 旧；点单号在块内展开详情（互转列两张子单），不跳页；只看不处理。
 * 详情底部"复制单号"人人有；有 ZJ-01 多一个"在资金管理打开这张单"，没有的写"把单号发给财务"。
 * 原型是档案页的标签；现在的档案页是一列卡片（同 B6-11a / b），做成卡片，没有 KH-17 的不显示（父组件按 can 判断）。
 * crm-a-batch#2（遗留资金 B6-11c ①～③⑥⑦）：类型、状态筛选和关键字（单号、子单号、MT5 登录号），每页 10 / 20 / 50；
 * 打开的详情记在网址 ?xfer=单号（可以发给同事，按单号取详情，子单号打开父单）；详情列人工处理人和原因；"在资金管理打开这张单"跳过去按单号搜好；
 * 互转"已归还欠款"写出还了多少；时间悬停看本地时间。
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
  /** 建单时刻 UTC（悬停换成浏览器本地时间） */
  atUtc?: string | null;
  /** 互转"部分完成·已归还欠款"时第 1 段先还掉的欠款 */
  debtRepaid?: number | string;
  /** 财务最近一次人工标完成 / 标失败（详情里才有） */
  manual?: { at: string; actorName: string; reason: string | null; action: 'DONE' | 'FAILED' } | null;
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
const TYPES = ['WALLET_TO_MT5', 'MT5_TO_WALLET', 'TRANSFER_PARENT'];
const STATUSES = ['PENDING', 'PROCESSING', 'UNKNOWN', 'MANUAL', 'DONE', 'FAILED', 'FAILED_VOID', 'PARTIAL', 'PARTIAL_DEBT_REPAID'];
const SIZES = [10, 20, 50];

/** 服务器时间，悬停看浏览器本地时间（R-06-24、LB-12） */
function At({ r }: { r: Row }) {
  const { t } = useTranslation();
  const local = r.atUtc ? new Date(r.atUtc).toLocaleString() : '';
  return <span title={local ? t('cust.xfer.localTime', { t: local }) : undefined} data-testid="xf-at">{r.at}</span>;
}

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
  return t(`cust.xfer.where.${k}`, { defaultValue: '', login: (r.type === 'MT5_TO_WALLET' ? r.login : r.toLogin ?? r.login) ?? '—', b: r.toLogin ?? '—',
    y: r.debtRepaid ?? '—' });
}

function StatusTag({ s }: { s: string }) {
  const { t } = useTranslation();
  const color = s === 'DONE' ? 'green' : RUNNING.includes(s) ? 'gold' : 'red';
  return <Tag color={color}>{t(`funds.status.${s}`, { defaultValue: s })}</Tag>;
}

/** id：在列表里点的单号带着 id，按 id 取；从网址 ?xfer=单号 打开的没有 id，按单号取（子单号打开父单） */
function Detail({ customerId, no, id, canFunds, onClose }: { customerId: number; no: string; id?: number; canFunds: boolean; onClose: () => void }) {
  const { t, i18n } = useTranslation();
  const [d, setD] = useState<Row | null>(null);
  const [error, setError] = useState('');
  const [copied, setCopied] = useState(false);
  useEffect(() => {
    let live = true;
    setD(null); setError(''); setCopied(false);
    const url = id != null ? `/api/admin/customers/${customerId}/transfers/${id}` : `/api/admin/customers/${customerId}/transfers/no/${encodeURIComponent(no)}`;
    api<Row>(url).then((r) => { if (live) setD(r); }).catch((e) => { if (live) setError(errorText(t, e, 'funds')); });
    return () => { live = false; };
  }, [customerId, no, id, t]);
  if (error) return <Alert type="error" showIcon message={error} action={<Button size="small" onClick={onClose}>{t('cust.xfer.close')}</Button>} />;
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
        <dt>{t('cust.xfer.submitted')}</dt><dd><At r={d} /></dd>
        <dt>{t('cust.xfer.comment')}</dt><dd className="mono">CRM#{d.txNo}</dd>
        {d.type !== 'TRANSFER_PARENT' && <><dt>MT5 deal</dt><dd className="mono">{d.mt5Deal ?? '—'}</dd></>}
        <dt>{t('cust.xfer.portal')}</dt><dd>{t(`cust.xfer.portalStatus.${portal}`)}</dd>
        <dt>{t('cust.xfer.manual')}</dt><dd data-testid="xf-manual"><Manual m={d.manual} /></dd>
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
              { title: t('cust.xfer.manual'), key: 'manual', render: (_: unknown, r) => <Manual m={r.manual} /> },
            ]} />
        </>
      )}
      <Space wrap style={{ marginTop: 12 }}>
        <Button size="small" onClick={() => void copy()} data-testid="xf-copy">{copied ? t('cust.xfer.copied') : t('cust.xfer.copy')}</Button>
        {canFunds
          ? <Link to={`/funds?tab=transfer&no=${encodeURIComponent(d.txNo)}`} data-testid="xf-go">{t('cust.xfer.openFunds')}</Link>
          : <span className="subtle" data-testid="xf-nozj">{t('cust.xfer.noZj')}</span>}
      </Space>
    </div>
  );
}

/** 人工处理人和原因（R-06-26）：没人工处理过写"—" */
function Manual({ m }: { m?: Row['manual'] }) {
  const { t } = useTranslation();
  if (!m) return <>—</>;
  return <span>{t(`cust.xfer.manualBy.${m.action}`, { who: m.actorName, at: m.at })}{m.reason ? `：${m.reason}` : ''}</span>;
}

export function TransferCard({ customerId, canFunds }: { customerId: number; canFunds: boolean }) {
  const { t } = useTranslation();
  const [span, setSpan] = useSpanState('customer.transfers');
  const [items, setItems] = useState<Row[]>([]);
  const [stats, setStats] = useState<Stats | null>(null);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  // 打开的详情记在网址 ?xfer=单号（R-06-26：可以发给同事）
  const [params, setParams] = useSearchParams();
  const open = params.get('xfer');
  // 在列表里点开的记下 id（按 id 取详情）；网址带来的、或网址里的单号和它对不上时按单号取
  const [openRow, setOpenRow] = useState<{ no: string; id: number } | null>(null);
  const setOpen = useCallback((no: string | null) => {
    setParams((old) => {
      const n = new URLSearchParams(old);
      if (no) n.set('xfer', no); else n.delete('xfer');
      return n;
    }, { replace: true });
  }, [setParams]);
  const [type, setType] = useState<string | undefined>();
  const [status, setStatus] = useState<string | undefined>();
  const [q, setQ] = useState('');
  const [size, setSize] = useState(20);

  const latest = useLatestRequest();
  const load = useCallback(async (after: string | null) => {
    const live = after ? latest.join() : latest.begin();
    if (rangeTooLong(span)) { setItems([]); setStats(null); setNext(null); setLoading(false); return; }
    setLoading(true); setError('');
    try {
      const qs = new URLSearchParams(); qs.set('size', String(size));
      if (type) qs.set('type', type);
      if (status) qs.set('status', status);
      if (q) qs.set('q', q);
      // LB-2：默认近 30 天（后端没给时间也按近 30 天；这里照样显式发）
      const sp = explicitSpanParams(span);
      for (const k of ['span', 'from', 'to'] as const) {
        const v = sp[k];
        if (v) qs.set(k, v);
      }
      if (after) qs.set('after', after);
      const p = await api<PageOf>(`/api/admin/customers/${customerId}/transfers?${qs.toString()}`);
      if (!live()) return;
      setItems((old) => (after ? [...old, ...p.items] : p.items));
      setStats(p.stats); setNext(p.next);
    } catch (e) {
      if (!live()) return;
      if (!after) { setItems([]); setStats(null); setNext(null); }
      setError(errorText(t, e, 'funds'));
    } finally { if (live()) setLoading(false); }
  }, [customerId, span, t, type, status, q, size, latest]);
  useEffect(() => { void load(null); }, [load]);

  const filtered = (!!span.span && span.span !== DEFAULT_SPAN) || !!type || !!status || !!q;
  const clear = () => { setSpan({}); setType(undefined); setStatus(undefined); setQ(''); };
  return (
    <div className="card cust-wide" data-testid="cust-transfers">
      <h2>{t('cust.xfer.title')}</h2>
      <p className="subtle">{t('cust.xfer.hint')}</p>
      <Space wrap style={{ marginBottom: 8 }}>
        <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />
        <Select<string> allowClear placeholder={t('cust.xfer.type')} aria-label={t('cust.xfer.type')} style={{ minWidth: 140 }} value={type} onChange={setType}
          data-testid="xf-type" options={TYPES.map((v) => ({ value: v, label: t(`funds.type.${v}`, { defaultValue: v }) }))} />
        <Select<string> allowClear placeholder={t('cust.xfer.status')} aria-label={t('cust.xfer.status')} style={{ minWidth: 140 }} value={status} onChange={setStatus}
          data-testid="xf-status" options={STATUSES.map((v) => ({ value: v, label: t(`funds.status.${v}`, { defaultValue: v }) }))} />
        <Input.Search allowClear placeholder={t('cust.xfer.searchHint')} aria-label={t('cust.xfer.searchHint')} style={{ width: 240 }} data-testid="xf-q"
          maxLength={64} onSearch={(v) => setQ(v.trim())} />
        <Select<number> aria-label={t('cust.xfer.pageSize')} value={size} onChange={setSize} data-testid="xf-size"
          options={SIZES.map((n) => ({ value: n, label: t('cust.xfer.perPage', { n }) }))} />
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
      {open && <Detail customerId={customerId} no={open} id={openRow?.no === open ? openRow.id : undefined} canFunds={canFunds} onClose={() => setOpen(null)} />}
      {error && <Alert type="error" showIcon message={error} action={<Button size="small" onClick={() => void load(null)}>{t('cust.xfer.reload')}</Button>} />}
      {/* 第一次加载、还没有任何行：显示骨架，不渲染只有表头的空表（#171 e2e：加载中的空表在 390 宽下每列表头只有 44px，被排版检查量到）；已有行时翻页照旧在表上转圈 */}
      {!error && items.length === 0 && loading && <div data-testid="xf-loading"><Skeleton active title={false} paragraph={{ rows: 2 }} /></div>}
      {!error && (items.length === 0 ? (loading ? null :
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={filtered ? t('cust.xfer.emptyFiltered') : t('cust.xfer.empty')}>
          {filtered && <Button size="small" onClick={clear}>{t('cust.xfer.clear')}</Button>}
        </Empty>
      ) : (
        <Table<Row> size="small" rowKey="id" pagination={false} loading={loading} dataSource={items} scroll={{ x: 'max-content' }}
          columns={[
            { title: t('cust.xfer.order'), dataIndex: 'txNo', render: (v: string, r) => <Button type="link" size="small" className="mono" onClick={() => { setOpenRow({ no: r.txNo, id: r.id }); setOpen(r.txNo); }}>{v}</Button> },
            { title: t('cust.xfer.type'), dataIndex: 'type', render: (v: string) => t(`funds.type.${v}`, { defaultValue: v }) },
            { title: t('cust.xfer.path'), key: 'path', render: (_: unknown, r) => <Path r={r} /> },
            { title: t('cust.xfer.amountUsd'), dataIndex: 'amount' },
            { title: t('cust.xfer.status'), dataIndex: 'status', render: (v: string, r) => <><StatusTag s={v} /><div className="subtle">{where(t, r)}</div></> },
            { title: t('cust.xfer.at'), dataIndex: 'at', render: (_: string, r) => <At r={r} /> },
          ]} />
      ))}
      {next && <Button size="small" loading={loading} disabled={loading} onClick={() => void load(next)} style={{ marginTop: 8 }}>{t('cust.xfer.moreN', { n: size })}</Button>}
    </div>
  );
}
