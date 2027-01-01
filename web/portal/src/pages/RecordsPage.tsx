import { useCallback, useEffect, useState } from 'react';
import { Alert, Card, Input, Pagination, Select, Skeleton, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, errorText } from '../api';
import { FUND_KINDS, FUND_STATES, type FundRecord, type FundRecordsPage, atSecond, loadFundRecords, signedMoney } from '../fundRecords';
import { LoadError } from './common';
import { ListEmpty, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, type SpanValue } from './listSpan';
import { PageHead } from '../components/PageHead';
import { sysText } from '../lib/sysText';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 门户 › 资金记录（L16，原型"资金记录"页；crm-funds-list#1，AC-35-09）：本人的入金、出金、划转、人工调整，按时间新 → 旧。
 * 筛选：类型、状态、日期范围（默认近 30 天，"全部" = 最近 12 个月，LB-2）。上面四张统计卡（笔数、入金合计、出金合计、净入金）按筛选后的结果算。
 * 宽屏是表格，手机宽度（≤ 760px）每行一张卡片。不显示单号（C162：门户不露可推算的编号），与原型的"单号"列不同，见 PR 的"偏离原型"。
 * 后端一次最多回 500 行（truncated 时提示缩短时间段），前端分页，每页 20。
 * crm-proto-gap-2 H1：加搜索框（原型"搜单号"）。门户不给单号（C162），客户手里能拿来对的是链上交易哈希和 MT5 账号，所以搜这两样（后端筛，统计卡跟着搜到的行算）；
 * 入金、出金行的说明里带上交易哈希，搜到的和看到的是同一个号。
 */
const FALLBACK = '30d' as const;
const PAGE = 20;

const STATE_COLOR: Record<string, string> = { DONE: 'green', IN_PROGRESS: 'gold', PARTIAL: 'orange', FAILED: 'red', REJECTED: 'red', PAY_FAILED: 'red', CANCELLED: 'default', REVERSED: 'red' };

function useNarrow(): boolean {
  const q = '(max-width: 760px)';
  const [narrow, setNarrow] = useState(() => typeof window !== 'undefined' && !!window.matchMedia?.(q).matches);
  useEffect(() => {
    const m = window.matchMedia?.(q);
    if (!m) return;
    const on = () => setNarrow(m.matches);
    m.addEventListener?.('change', on);
    return () => m.removeEventListener?.('change', on);
  }, []);
  return narrow;
}

export function RecordsPage() {
  const { t, i18n } = useTranslation();
  const narrow = useNarrow();
  const [span, setSpan] = useState<SpanValue>({});
  const [kind, setKind] = useState<string | undefined>();
  const [state, setState] = useState<string | undefined>();
  const [q, setQ] = useState('');
  const [qInput, setQInput] = useState('');
  const [data, setData] = useState<FundRecordsPage | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [badFilter, setBadFilter] = useState<string | null>(null);
  const [page, setPage] = useState(1);
  const tooLong = rangeTooLong(span);

  // crm-latest-request#2（审查 #44 🟡1）：连着改类型 / 状态 / 搜索 / 时间段时只认最后一次请求（超 12 个月不发请求，也先作废在途的）
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    if (tooLong) return;
    setError(null);
    setBadFilter(null);
    setData(null);
    loadFundRecords({ ...explicitSpanParams(span, FALLBACK), kind, state, q: q.trim() || undefined })
      .then((v) => {
        if (!live()) return;
        setData(v);
        setPage(1);
      })
      .catch((e: unknown) => {
        if (!live()) return;
        if (e instanceof ApiError && e.status === 400) setBadFilter(errorText(t, e));
        else setError(e);
      });
  }, [span, kind, state, q, tooLong, t, latest]);

  useEffect(() => {
    load();
  }, [load]);

  const filtered = !!kind || !!state || !!q.trim() || (!!span.span && span.span !== FALLBACK);
  const clear = () => {
    setKind(undefined);
    setState(undefined);
    setSpan({});
    setQ('');
    setQInput('');
  };
  const label = (r: FundRecord) => t(`rec.type.${r.type}`, { defaultValue: r.type });
  const detail = (r: FundRecord) => {
    // 资金第 14 条（crm-batch-b#2）：互转第二段财务标失败、钱还冻着时带一句"正在核对"，和划转页最近记录同一句
    if (r.type === 'TRANSFER_PARENT') return [t('rec.loginTo', { from: r.login ?? '—', to: r.toLogin ?? '—' }), r.checking ? t('tr.checking') : null].filter(Boolean).join(' · ');
    if (r.type === 'WALLET_TO_MT5') return t('rec.toMt5', { login: r.login ?? '—' });
    if (r.type === 'MT5_TO_WALLET') return t('rec.fromMt5', { login: r.login ?? '—' });
    // crm-usdt-wording#1：入金实付和入账不一样（入账按两位小数）时附上实付，能和入金邮件、站内信对上
    const hash = r.txHash ? t('rec.txHash', { hash: r.txHash }) : null;
    if (r.kind === 'DEPOSIT' && r.paidAmount) return [r.chain, t('rec.paid', { v: r.paidAmount }), hash].filter(Boolean).join(' · ');
    if (r.kind === 'DEPOSIT' || r.kind === 'WITHDRAW') return [r.chain, hash].filter(Boolean).join(' · ');
    // crm-batch-b#1（遗留 资金 B11，Amos 01-01 定）：员工填的人工调整原因不给客户看（接口也不再回），说明一律写"人工调整"
    if (r.type === 'ADJUSTMENT') return t('rec.type.ADJUSTMENT');
    return sysText(r.note, i18n.language); // 英文界面系统说明翻成英文（crm-regression-fix-b#1 第 3 项）
  };
  const stateTag = (r: FundRecord) => <Tag color={STATE_COLOR[r.state]}>{t(`rec.state.${r.state}`, { defaultValue: r.state })}</Tag>;
  const items = data?.items ?? [];
  const shown = items.slice((page - 1) * PAGE, page * PAGE);

  return (
    <div className="records">
      <PageHead><h1>{t('rec.title')}</h1></PageHead>
      <p className="hint">{t('rec.sub')}</p>
      <Space wrap className="rec-filters">
        <Select aria-label={t('rec.kind')} allowClear placeholder={t('rec.allKinds')} value={kind} onChange={setKind} style={{ width: 140 }} data-testid="rec-kind"
          options={FUND_KINDS.map((k) => ({ value: k, label: t(`rec.kind_${k}`) }))} />
        <Select aria-label={t('rec.stateLabel')} allowClear placeholder={t('rec.allStates')} value={state} onChange={setState} style={{ width: 140 }} data-testid="rec-state"
          options={FUND_STATES.map((s) => ({ value: s, label: t(`rec.state.${s}`) }))} />
        <SpanFilter value={span} fallback={FALLBACK} allLabel={t('list.spanAll12')} onChange={setSpan} />
        <Input.Search aria-label={t('rec.searchLabel')} placeholder={t('rec.searchPh')} allowClear value={qInput} maxLength={128} style={{ width: 240 }}
          data-testid="rec-q" onChange={(e) => { setQInput(e.target.value); if (!e.target.value) setQ(''); }} onSearch={(v) => setQ(v)} />
      </Space>
      {tooLong && <RangeTooLong />}
      {badFilter && <Alert type="error" showIcon message={badFilter} />}
      {error != null && <LoadError error={error} onRetry={load} />}
      {!tooLong && !badFilter && error == null && !data && <Skeleton active paragraph={{ rows: 6 }} />}
      {data && (
        <>
          <RangeHint from={data.stats.from ?? null} to={data.stats.to ?? ''} />
          <div className="rec-stats" data-testid="rec-stats">
            <Card size="small"><div className="muted">{t('rec.count')}</div><div className="big-num" data-testid="rec-count">{data.stats.count}</div></Card>
            <Card size="small"><div className="muted">{t('rec.depositSum')}</div><div className="big-num" data-testid="rec-dep-sum">{signedMoney(data.stats.depositSum)}</div></Card>
            <Card size="small"><div className="muted">{t('rec.withdrawSum')}</div><div className="big-num" data-testid="rec-wd-sum">{signedMoney(data.stats.withdrawSum === '0.00' ? '0.00' : `-${data.stats.withdrawSum}`)}</div></Card>
            <Card size="small"><div className="muted">{t('rec.net')}</div><div className="big-num" data-testid="rec-net">{signedMoney(data.stats.net)}</div></Card>
          </div>
          <p className="muted rec-net-hint">{t('rec.netHint')}</p>
          {data.truncated && <Alert type="warning" showIcon message={t('rec.truncated', { n: items.length })} data-testid="rec-truncated" />}
          {items.length === 0 ? (
            <ListEmpty filtered={filtered} title={t('rec.empty')} onClear={clear} />
          ) : narrow ? (
            <div className="rec-cards" data-testid="rec-cards">
              {shown.map((r, i) => (
                <Card size="small" key={`${r.createdAt}-${i}`} data-testid="rec-card">
                  <div className="rec-card-top">
                    <b>{label(r)}</b>
                    <span className={`rec-amt${r.amount.startsWith('-') ? ' neg' : ''}`}>{signedMoney(r.amount)}</span>
                  </div>
                  <div className="rec-card-sub">
                    {stateTag(r)}
                    <span className="muted">{atSecond(r.createdAt)}</span>
                  </div>
                  {detail(r) && <div className="muted rec-detail wrap-any">{detail(r)}</div>}
                </Card>
              ))}
              {items.length > PAGE && <Pagination simple current={page} pageSize={PAGE} total={items.length} onChange={setPage} />}
            </div>
          ) : (
            <Table<FundRecord & { k: number }> size="small" data-testid="rec-table" rowKey="k" dataSource={items.map((r, k) => ({ ...r, k }))}
              pagination={{ pageSize: PAGE, current: page, onChange: setPage, showSizeChanger: false, hideOnSinglePage: true }}
              columns={[
                { title: t('rec.time'), dataIndex: 'createdAt', render: (v: string) => atSecond(v), width: 180 },
                { title: t('rec.kind'), key: 'type', render: (_: unknown, r) => label(r) },
                { title: t('rec.amount'), dataIndex: 'amount', align: 'right', render: (v: string) => <span className={`rec-amt${v.startsWith('-') ? ' neg' : ''}`}>{signedMoney(v)}</span> },
                { title: t('rec.stateLabel'), key: 'state', render: (_: unknown, r) => stateTag(r) },
                { title: t('rec.detail'), key: 'detail', render: (_: unknown, r) => <span className="wrap-any">{detail(r)}</span> },
              ]} />
          )}
        </>
      )}
    </div>
  );
}
