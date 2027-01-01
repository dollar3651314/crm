import { useEffect, useState } from 'react';
import { Alert, Descriptions, Radio, Skeleton, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';

/**
 * 审批单详情 › 提佣核对（第 5 批 B5-4；说明书 R-11-11、R-11-12，技术方案 6.10）：本次金额、佣金钱包余额和冻结、按日 / 客户 / 产品汇总、
 * 重算（手数 × 本人每手额度，和已记账的比）、异常提示、这个 IB 的提佣记录。有红色异常时顶部红条，"通过"要再确认并写说明（由上层的确认框做）。
 * 接口 GET /api/admin/commission/withdrawals/{refId}（SP-07）。
 */
interface Group { key: string; deals: number; lots: string; amount: string }
interface Cell { cell: string; planVersion: number | null; chainVersion: number | null; rate: string; lots: string; recomputed: string; booked: string }
interface Hist { txNo: string; amount: string; status: string; createdAt: string }
export interface CwdReview {
  txNo: string; customerNo: string; customerName: string; amount: string; balance: string; frozen: string; available: string; since: string | null;
  itemCount: number; itemTotal: string;
  byDay: Group[]; byCustomer: Group[]; byProduct: Group[];
  recompute: { status: 'SAME' | 'DIFF' | 'INCOMPLETE' | 'TOO_MANY'; incomplete?: number; booked?: string; recomputed?: string; diff?: string; cells?: Cell[] };
  anomalies: {
    shortHold: { short: number; total: number; pct: number; red: boolean };
    sameIp: { customers: string[]; red: boolean };
    ownAccount: { deals: number; lots: string; amount: string; yellow: boolean };
    hedged: { deals: number; yellow: boolean };
    commissionFrozen: { frozen: boolean; red: boolean };
    month: { thisMonth: string; lastMonth: string; pct: number | null; yellow: boolean };
  };
  red: string[]; yellow: string[]; history: Hist[];
}

const lvl = (red: boolean, yellow = false) => (red ? <Tag color="red">●</Tag> : yellow ? <Tag color="gold">●</Tag> : <Tag color="green">●</Tag>);

export function CommissionReviewBlock({ refId, onData }: { refId: string; onData?: (d: CwdReview) => void }) {
  const { t } = useTranslation();
  const [d, setD] = useState<CwdReview | null>(null);
  const [error, setError] = useState('');
  const [by, setBy] = useState<'byDay' | 'byCustomer' | 'byProduct'>('byDay');
  useEffect(() => {
    // crm-latest-request#2：依赖变了（换了单 / 客户 / 参数）时，上一次的回应后回来不写（清理时作废）
    let live = true;
    api<CwdReview>(`/api/admin/commission/withdrawals/${refId}`).then((x) => { if (!live) return; setD(x); onData?.(x); }).catch((e: unknown) => { if (live) setError(errorText(t, e)); });
    return () => { live = false; };
  }, [refId, t, onData]);
  if (error) return <Alert type="error" showIcon message={error} style={{ marginTop: 12 }} />;
  if (!d) return <Skeleton active paragraph={{ rows: 4 }} style={{ marginTop: 12 }} />;
  const a = d.anomalies;
  const rc = d.recompute;
  return (
    <div style={{ marginTop: 12 }} data-testid="cwd-review">
      {d.red.length > 0 && <Alert type="error" showIcon data-testid="cwd-red" message={t('cwd.redBar', { list: d.red.map((c) => t(`cwd.code.${c}`, { defaultValue: c })).join('、') })} style={{ marginBottom: 12 }} />}
      <Descriptions size="small" bordered column={{ xs: 1, md: 4 }}>
        <Descriptions.Item label={t('cwd.amount')}><b className="num">{d.amount}</b></Descriptions.Item>
        <Descriptions.Item label={t('cwd.balance')}><span className="num">{d.balance}</span></Descriptions.Item>
        <Descriptions.Item label={t('cwd.frozen')}><span className="num">{d.frozen}</span></Descriptions.Item>
        <Descriptions.Item label={t('cwd.check')}>
          <span data-testid="cwd-check">{t('cwd.checkText', { red: d.red.length, yellow: d.yellow.length })}</span>
        </Descriptions.Item>
      </Descriptions>
      <h3 style={{ marginTop: 16 }}>{t('cwd.anomalies')}</h3>
      <Table size="small" pagination={false} rowKey="k" data-testid="cwd-anomalies" dataSource={[
        { k: 'short', name: t('cwd.an.short'), v: t('cwd.an.shortV', { pct: a.shortHold.pct, short: a.shortHold.short, total: a.shortHold.total }), l: lvl(a.shortHold.red) },
        { k: 'ip', name: t('cwd.an.ip'), v: a.sameIp.customers.length ? t('cwd.an.ipV', { n: a.sameIp.customers.length, list: a.sameIp.customers.join('、') }) : t('cwd.none'), l: lvl(a.sameIp.red) },
        { k: 'own', name: t('cwd.an.own'), v: a.ownAccount.deals ? t('cwd.an.ownV', { n: a.ownAccount.deals, lots: a.ownAccount.lots, amount: a.ownAccount.amount }) : t('cwd.none'), l: lvl(false, a.ownAccount.yellow) },
        { k: 'hedge', name: t('cwd.an.hedge'), v: a.hedged.deals ? t('cwd.an.hedgeV', { n: a.hedged.deals }) : t('cwd.none'), l: lvl(false, a.hedged.yellow) },
        { k: 'frozen', name: t('cwd.an.frozen'), v: a.commissionFrozen.frozen ? t('cwd.an.frozenYes') : t('cwd.none'), l: lvl(a.commissionFrozen.red) },
        { k: 'month', name: t('cwd.an.month'), v: t('cwd.an.monthV', { last: a.month.lastMonth, cur: a.month.thisMonth, pct: a.month.pct == null ? '—' : `${a.month.pct}%` }), l: lvl(false, a.month.yellow) },
      ]} columns={[
        { title: t('cwd.an.item'), dataIndex: 'name', key: 'name' },
        { title: t('cwd.an.result'), dataIndex: 'v', key: 'v' },
        { title: '', dataIndex: 'l', key: 'l', width: 48 },
      ]} />
      <h3 style={{ marginTop: 16 }}>{t('cwd.source')}</h3>
      <p className="hint">{t('cwd.sourceHint', { since: d.since ? d.since.replace('T', ' ').slice(0, 19) : t('cwd.sinceStart'), n: d.itemCount, total: d.itemTotal })}</p>
      <Radio.Group size="small" value={by} onChange={(e) => setBy(e.target.value)} style={{ marginBottom: 8 }}>
        <Radio.Button value="byDay">{t('cwd.byDay')}</Radio.Button>
        <Radio.Button value="byCustomer">{t('cwd.byCustomer')}</Radio.Button>
        <Radio.Button value="byProduct">{t('cwd.byProduct')}</Radio.Button>
      </Radio.Group>
      <Table<Group> size="small" rowKey="key" pagination={false} dataSource={d[by]} columns={[
        { title: t(`cwd.${by}`), dataIndex: 'key', key: 'key' },
        { title: t('cwd.deals'), dataIndex: 'deals', key: 'deals', className: 'num' },
        { title: t('cwd.lots'), dataIndex: 'lots', key: 'lots', className: 'num' },
        { title: t('cwd.got'), dataIndex: 'amount', key: 'amount', className: 'num' },
      ]} />
      <h3 style={{ marginTop: 16 }}>{t('cwd.recompute')}</h3>
      {rc.status === 'TOO_MANY' ? <Alert type="error" showIcon message={t('cwd.tooMany')} /> : (
        <Table<Cell> size="small" rowKey={(c) => `${c.cell}|${c.planVersion}|${c.chainVersion}`} pagination={false} dataSource={rc.cells ?? []} data-testid="cwd-recompute"
          columns={[
            { title: t('cwd.cell'), dataIndex: 'cell', key: 'cell' },
            { title: t('cwd.version'), key: 'v', render: (_: unknown, c: Cell) => `v${c.planVersion ?? '—'} · ${t('cwd.chain')} v${c.chainVersion ?? '—'}` },
            { title: t('cwd.lots'), dataIndex: 'lots', key: 'lots', className: 'num' },
            { title: t('cwd.rate'), dataIndex: 'rate', key: 'rate', className: 'num' },
            { title: t('cwd.recomputed'), dataIndex: 'recomputed', key: 'r', className: 'num' },
            { title: t('cwd.booked'), dataIndex: 'booked', key: 'b', className: 'num' },
          ]}
          summary={() => (
            <Table.Summary.Row>
              <Table.Summary.Cell index={0} colSpan={4}>{t('cwd.total')}</Table.Summary.Cell>
              <Table.Summary.Cell index={1} className="num">{rc.recomputed}</Table.Summary.Cell>
              <Table.Summary.Cell index={2} className="num">
                {rc.booked}{' '}
                {rc.status === 'SAME' ? <Tag color="green">{t('cwd.same')}</Tag> : rc.status === 'INCOMPLETE' ? <Tag color="red" data-testid="cwd-incomplete">{t('cwd.incomplete', { n: rc.incomplete })}</Tag> : <Tag color="red" data-testid="cwd-diff">{t('cwd.diff', { x: rc.diff })}</Tag>}
              </Table.Summary.Cell>
            </Table.Summary.Row>
          )} />
      )}
      <h3 style={{ marginTop: 16 }}>{t('cwd.history')}</h3>
      <Table<Hist> size="small" rowKey="txNo" pagination={false} dataSource={d.history} locale={{ emptyText: t('cwd.none') }} columns={[
        { title: t('cwd.txNo'), dataIndex: 'txNo', key: 'txNo' },
        { title: t('cwd.amount'), dataIndex: 'amount', key: 'amount', className: 'num' },
        { title: t('cwd.status'), key: 's', render: (_: unknown, h: Hist) => t(`cwd.st.${h.status}`, { defaultValue: h.status }) },
        { title: t('cwd.at'), key: 'at', render: (_: unknown, h: Hist) => h.createdAt.replace('T', ' ').slice(0, 19) },
      ]} />
    </div>
  );
}
