import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Modal, Select, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { ReasonModal } from './StaffPage';
import { at } from './CustomerPage';

/**
 * 后台「资金 › 划转记录」（B3-5；原型 v6 funds 页的划转列表）。看要 KH-17；
 * 财务标完成 / 标失败要 ZJ-04（★），只能对待人工的单做，原因必填。
 */
interface Row {
  id: number;
  txNo: string;
  type: string;
  status: string;
  customerId: number;
  customerNo: string;
  customerName: string | null;
  login: number | null;
  toLogin?: number | null;
  leg?: number | null;
  amount: string;
  mt5Deal: string | null;
  reason: string | null;
  createdAt: string;
  updatedAt: string;
}

interface Page {
  items: Row[];
  total: number;
  size: number;
  next: string | null;
}

const URL = '/api/admin/funds/transfers';

interface WdRow {
  id: number;
  txNo: string;
  customerNo: string;
  customerName: string | null;
  status: string;
  amount: string;
  chain: string;
  address: string;
  payoutNo: string | null;
  txHash: string | null;
  createdAt: string;
}

/** 资金管理 › 出金（B4-1）：列表 + 详情；审批在审批中心做，这里只读。 */
function Withdrawals({ canView }: { canView: boolean }) {
  const { t } = useTranslation();
  const [rows, setRows] = useState<WdRow[]>([]);
  const [total, setTotal] = useState(0);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [detail, setDetail] = useState<Record<string, unknown> | null>(null);
  const [status, setStatus] = useState<string | undefined>();
  const [chain, setChain] = useState<string | undefined>();

  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      if (after) qs.set('after', after);
      if (status) qs.set('status', status);
      if (chain) qs.set('chain', chain);
      const p = await api<Page>(`/api/admin/funds/withdrawals?${qs.toString()}`);
      setRows((old) => (after ? [...old, ...(p.items as unknown as WdRow[])] : (p.items as unknown as WdRow[])));
      setTotal(p.total);
      setNext(p.next);
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setLoading(false);
    }
  }, [t, canView, status, chain]);

  useEffect(() => { void load(); }, [load]);

  const open = async (r: WdRow) => {
    try {
      setDetail(await api<Record<string, unknown>>(`/api/admin/funds/withdrawals/${r.id}`));
    } catch (e) {
      setError(errorText(t, e));
    }
  };

  const mask = (v: string) => (v && v.length > 14 ? `${v.slice(0, 7)}…${v.slice(-6)}` : v || '—');
  const cols = [
    { title: t('funds.txNo'), dataIndex: 'txNo', key: 'txNo' },
    { title: t('funds.customer'), key: 'cust', render: (_: unknown, r: WdRow) => `${r.customerNo}${r.customerName ? ` · ${r.customerName}` : ''}` },
    { title: t('funds.chain'), dataIndex: 'chain', key: 'chain' },
    { title: t('funds.address'), key: 'address', render: (_: unknown, r: WdRow) => <span title={r.address}>{mask(r.address)}</span> },
    { title: t('funds.amount'), dataIndex: 'amount', key: 'amount' },
    { title: t('funds.statusLabel'), key: 'status', render: (_: unknown, r: WdRow) => <Tag>{t(`funds.wdStatus.${r.status}`, { defaultValue: r.status })}</Tag> },
    { title: t('funds.payoutNo'), key: 'payoutNo', render: (_: unknown, r: WdRow) => r.payoutNo ?? '—' },
    { title: t('funds.createdAt'), key: 'createdAt', render: (_: unknown, r: WdRow) => at(r.createdAt) },
    { title: '', key: 'act', render: (_: unknown, r: WdRow) => <Button size="small" type="link" onClick={() => void open(r)}>{t('funds.detail')}</Button> },
  ];

  if (!canView) return null;
  return (
    <>
      <h2>{t('funds.withdrawTitle')}</h2>
      <Space wrap style={{ marginBottom: 12 }}>
        <Select allowClear placeholder={t('funds.statusLabel')} value={status} onChange={setStatus} style={{ width: 160 }}
          options={['PENDING', 'PAYING', 'PAYOUT_UNKNOWN', 'DONE', 'REJECTED', 'WITHDRAWN'].map((v) => ({ value: v, label: t(`funds.wdStatus.${v}`, { defaultValue: v }) }))} />
        <Select allowClear placeholder={t('funds.chain')} value={chain} onChange={setChain} style={{ width: 140 }}
          options={['TRC20', 'ERC20', 'BSC'].map((v) => ({ value: v, label: v }))} />
      </Space>
      {error && <Alert type="error" showIcon message={error} />}
      <Table<WdRow> rowKey="id" size="small" loading={loading} dataSource={rows} columns={cols} pagination={false} scroll={{ x: 1100 }} />
      <div className="dl-foot">
        <span>{t('funds.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading}>{t('funds.more')}</Button>}
      </div>
      <Modal open={!!detail} title={t('funds.withdrawDetail')} footer={null} width={720} onCancel={() => setDetail(null)}>
        {detail && <pre data-testid="withdraw-detail">{JSON.stringify(detail, null, 2)}</pre>}
      </Modal>
    </>
  );
}

/** 资金管理 › 调账单（B4-3）：B4-1 先留只读列表入口，接口和查询参数先登记，后续块补发起 / 审批。 */
function Adjustments({ canView }: { canView: boolean }) {
  const { t } = useTranslation();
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
      const p = await api<Page>(`/api/admin/funds/adjustments?${qs.toString()}`);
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
  if (!canView) return null;
  return (
    <>
      <h2>{t('funds.adjustTitle')}</h2>
      {error && <Alert type="error" showIcon message={error} />}
      <Table rowKey="id" size="small" loading={loading} dataSource={rows} pagination={false}
        columns={[{ title: t('funds.customer'), dataIndex: 'customerNo', key: 'customerNo' },
          { title: t('funds.amount'), dataIndex: 'amount', key: 'amount' },
          { title: t('funds.statusLabel'), dataIndex: 'status', key: 'status' },
          { title: t('funds.createdAt'), dataIndex: 'createdAt', key: 'createdAt' }]} />
      <div className="dl-foot">
        <span>{t('funds.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading}>{t('funds.more')}</Button>}
      </div>
    </>
  );
}

export function FundsPage() {
  const me = useMe();
  return <><Funds canView={can(me, 'KH-17')} /><Withdrawals canView={can(me, 'KH-17')} /><Adjustments canView={can(me, 'ZJ-07')} /></>;
}

function Funds({ canView }: { canView: boolean }) {
  const { t } = useTranslation();
  const me = useMe();
  const [rows, setRows] = useState<Row[]>([]);
  const [total, setTotal] = useState(0);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [detail, setDetail] = useState<Row | null>(null);
  const [mark, setMark] = useState<{ row: Row; done: boolean } | null>(null);

  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      if (after) qs.set('after', after);
      const q = `/api/admin/funds/transfers?${qs.toString()}`;
      const p = await api<Page>(q);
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

  const open = async (r: Row) => {
    try {
      setDetail(await api<Row>(`${URL}/${r.id}`));
    } catch (e) {
      setError(errorText(t, e));
    }
  };

  const doMark = async (reason: string) => {
    if (!mark) return;
    const path = `${URL}/${mark.row.id}/${mark.done ? 'mark-done' : 'mark-failed'}`;
    await api(path, { reason, confirm: true });
    setMark(null);
    await load();
  };

  const cols = [
    { title: t('funds.customer'), key: 'cust', render: (_: unknown, r: Row) => `${r.customerNo}${r.customerName ? ` · ${r.customerName}` : ''}` },
    { title: t('funds.typeLabel'), key: 'type', render: (_: unknown, r: Row) => t(`funds.type.${r.type}`, { defaultValue: r.type }) },
    { title: t('funds.amount'), dataIndex: 'amount', key: 'amount' },
    { title: t('funds.login'), dataIndex: 'login', key: 'login' },
    { title: t('funds.toLogin'), key: 'toLogin', render: (_: unknown, r: Row) => r.toLogin ?? '—' },
    { title: t('funds.statusLabel'), key: 'status', render: (_: unknown, r: Row) => <Tag>{t(`funds.status.${r.status}`, { defaultValue: r.status })}</Tag> },
    { title: t('funds.createdAt'), key: 'createdAt', render: (_: unknown, r: Row) => at(r.createdAt) },
    { title: '', key: 'act', render: (_: unknown, r: Row) => (
      <span>
        <Button size="small" type="link" onClick={() => void open(r)}>{t('funds.detail')}</Button>
        {can(me, 'ZJ-04') && r.status === 'MANUAL' && (r.type === 'WALLET_TO_MT5' || r.type === 'MT5_TO_WALLET') && (
          <>
            <Button size="small" type="link" onClick={() => setMark({ row: r, done: true })}>{t('funds.markDone')}</Button>
            <Button size="small" type="link" danger onClick={() => setMark({ row: r, done: false })}>{t('funds.markFailed')}</Button>
          </>
        )}
      </span>
    ) },
  ];

  return (
    <>
      <h1>{t('funds.title')}</h1>
      <h2>{t('funds.listTitle')}</h2>
      {error && <Alert type="error" showIcon message={error} />}
      <Table<Row> rowKey="id" size="small" loading={loading} dataSource={rows} columns={cols} pagination={false} />
      <div className="dl-foot">
        <span>{t('funds.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading}>{t('funds.more')}</Button>}
      </div>
      <Modal open={!!detail} title={t('funds.detail')} footer={null} onCancel={() => setDetail(null)}>
        {detail && <pre data-testid="fund-detail">{JSON.stringify(detail, null, 2)}</pre>}
      </Modal>
      <ReasonModal
        open={!!mark}
        title={mark?.done ? t('funds.markDone') : t('funds.markFailed')}
        warn={mark?.done ? t('funds.warnDone') : t('funds.warnFailed')}
        okText={t('funds.confirm')}
        onCancel={() => setMark(null)}
        onOk={doMark}
        danger={!mark?.done}
      />
    </>
  );
}
