import { useCallback, useEffect, useMemo, useState } from 'react';
import { Alert, Button, Empty, Input, InputNumber, Select, Space, Table, Tabs, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { ApiError, api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { ListEmpty, RangeHint, RangeTooLong, SpanFilter, rangeTooLong, spanParams, useSpanState } from '../components/ListFilters';
import { PageHead, subNavTabBar } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 后台「返佣 › 返佣方案」（第 5 批 B5-1；原型 内部后台.html 的 plans / qedit 页，说明书 09 ⑨-1～⑨-10）。
 * 列表 → 方案（方案设置 / 使用这个方案的 IB 链）→ 新建方案、改上限、只提交方案复核、应用到 IB（每条链一张表，上限按新方案预填）、改一条链的额度。
 * 复核走审批中心（审批单详情里的 RebateReviewBlock 显示改前改后）。
 * 权限：方案 FY-01、链路额度 FY-02、应用到 IB FY-03；后端每次保存、复核通过都再校验，这里的标红只是提示。
 */

export interface CellView {
  key: string;
  group: string;
  symbolGroup: string;
  symbol: string;
  label: string;
  cap: string;
  invalid?: boolean;
  rates?: Record<string, string>;
  filled?: boolean;
  sum?: string | null;
}

interface VersionView {
  id: number;
  no: number;
  status: string;
  approvalNo: string | null;
  effectiveFrom: string | null;
  cells: CellView[];
}

interface PlanDetail {
  id: number;
  name: string;
  status: string;
  active: VersionView | null;
  open: VersionView | null;
  chainCount: number;
}

export interface ChainView {
  bottomIbId: number;
  versionNo: number | null;
  effectiveFrom: string | null;
  members: { id: number; name: string }[];
  cells: CellView[];
  status: string;
  pendingNo: string | null;
}

interface Page<T> {
  items: T[];
  total: number;
  next: string | null;
  stats: Record<string, number>;
}

/** 链列表的 stats：几个计数，带了时间参数时还有起止（服务器日期） */
type ChainStats = Record<string, number> & { from?: string | null; to?: string };

interface Options {
  groups: string[];
  symbolGroups: string[];
  symbols: string[];
  tops: { id: number; name: string; planId: number | null }[];
}

interface Preview {
  plan: { id: number; name: string; draft: boolean };
  top: { id: number; name: string };
  ibCount: number;
  cells: CellView[];
  chains: ChainView[];
  blocked: string | null;
  /** 子树里压着的在审单号：红条用统一的"有在审的单（单号），先等它处理完"（AC-09-09 / 59） */
  blockedOrderNo?: string | null;
}

/** 编辑中的一格上限 */
interface CapRow {
  group?: string;
  kind: 'G' | 'S';
  target?: string;
  cap: number | null;
}

/** 编辑中的一条链：格子 key → (IB → 额度文字，空串 = 没填) */
type Rates = Record<string, Record<number, string>>;

function num(s: string | null | undefined): number {
  const v = Number(s);
  return Number.isFinite(v) ? v : 0;
}

/** 一行的状态：都空 = 没填；部分空 = 要么都填要么都不填；合计 > 上限 = 超上限 */
export function rowState(row: Record<number, string> | undefined, members: number[], cap: string): 'EMPTY' | 'PARTIAL' | 'OVER' | 'OK' {
  const vals = members.map((m) => (row?.[m] ?? '').trim());
  const filled = vals.filter((v) => v !== '').length;
  if (filled === 0) return 'EMPTY';
  if (filled < members.length) return 'PARTIAL';
  const sum = vals.reduce((s, v) => s + num(v), 0);
  return Math.round(sum * 100) > Math.round(num(cap) * 100) ? 'OVER' : 'OK';
}

function rowSum(row: Record<number, string> | undefined, members: number[]): string {
  return members.reduce((s, m) => s + num(row?.[m]), 0).toFixed(2);
}

function ratesOf(c: ChainView): Rates {
  const r: Rates = {};
  for (const cell of c.cells) {
    r[cell.key] = {};
    for (const m of c.members) r[cell.key][m.id] = cell.rates?.[String(m.id)] ?? '';
  }
  return r;
}

function ratesBody(c: ChainView, r: Rates) {
  const out: { group: string; symbolGroup: string; symbol: string; ib: number; rate: string | null }[] = [];
  for (const cell of c.cells) {
    for (const m of c.members) {
      const v = (r[cell.key]?.[m.id] ?? '').trim();
      out.push({ group: cell.group, symbolGroup: cell.symbolGroup, symbol: cell.symbol, ib: m.id, rate: v === '' ? null : v });
    }
  }
  return out;
}

/** 一条链一张表：行 = 格子，列 = 链上每个人（顶级 → 链底）+ 合计 / 上限 */
export function ChainTable({ chain, rates, onChange, readOnly }: { chain: ChainView; rates: Rates; onChange?: (r: Rates) => void; readOnly?: boolean }) {
  const { t } = useTranslation();
  const ids = chain.members.map((m) => m.id);
  const cols = [
    { title: t('plans.cell'), key: 'cell', render: (_: unknown, c: CellView) => <span>{c.label}{c.invalid && <Tag color="red" style={{ marginLeft: 6 }}>{t('plans.invalid')}</Tag>}</span> },
    ...chain.members.map((m) => ({
      title: m.name,
      key: `m${m.id}`,
      render: (_: unknown, c: CellView) => readOnly
        ? (rates[c.key]?.[m.id] || '—')
        : (
          <Input
            size="small"
            style={{ width: 80 }}
            inputMode="decimal"
            aria-label={`${chain.members.map((x) => x.name).join('→')} ${c.label} ${m.name}`}
            value={rates[c.key]?.[m.id] ?? ''}
            onChange={(e) => onChange?.({ ...rates, [c.key]: { ...rates[c.key], [m.id]: e.target.value } })}
          />
        ),
    })),
    {
      title: t('plans.sumCap'),
      key: 'sum',
      render: (_: unknown, c: CellView) => {
        const st = rowState(rates[c.key], ids, c.cap);
        if (st === 'EMPTY') return <span className="muted">{t('plans.notFilled')} / {c.cap}</span>;
        return (
          <span>
            <b className={st === 'OVER' || st === 'PARTIAL' ? 'text-danger' : undefined}>{st === 'PARTIAL' ? '—' : rowSum(rates[c.key], ids)}</b> / {c.cap}
            {st === 'OVER' && <Tag color="red" style={{ marginLeft: 6 }}>{t('plans.over')}</Tag>}
            {st === 'PARTIAL' && <Tag color="red" style={{ marginLeft: 6 }}>{t('plans.partial')}</Tag>}
          </span>
        );
      },
    },
  ];
  return (
    <Table<CellView>
      rowKey="key"
      size="small"
      pagination={false}
      dataSource={chain.cells}
      columns={cols}
      rowClassName={(c) => (['OVER', 'PARTIAL'].includes(rowState(rates[c.key], ids, c.cap)) ? 'row-danger' : '')}
    />
  );
}

function chainName(c: ChainView): string {
  return c.members.map((m) => m.name).join(' → ');
}

function chainProblems(c: ChainView, r: Rates): number {
  const ids = c.members.map((m) => m.id);
  return c.cells.filter((cell) => ['OVER', 'PARTIAL'].includes(rowState(r[cell.key], ids, cell.cap))).length;
}

function StatusTag({ v }: { v: string }) {
  const { t } = useTranslation();
  const color = v === 'ACTIVE' ? 'green' : v === 'PENDING' ? 'orange' : v === 'OVER' ? 'red' : 'default';
  return <Tag color={color}>{t(`plans.st.${v}`, { defaultValue: v })}</Tag>;
}

// ------------------------------------------------------------------ 列表

function PlanList() {
  const { t } = useTranslation();
  const me = useMe();
  const [rows, setRows] = useState<PlanDetail[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [total, setTotal] = useState(0);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const load = useCallback(async (after?: string) => {
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      if (after) qs.set('after', after);
      const p = await api<Page<PlanDetail>>(`/api/admin/rebate/plans?${qs.toString()}`);
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setNext(p.next);
      setTotal(p.total);
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setLoading(false);
    }
  }, [t]);
  useEffect(() => { void load(); }, [load]);
  return (
    <>
      <PageHead className="ph-row">
        <div>
          <h1>{t('plans.title')}</h1>
          <p className="muted">{t('plans.sub')}</p>
        </div>
        {can(me, 'FY-01') && <Link to="/plans/new"><Button type="primary">{t('plans.new')}</Button></Link>}
      </PageHead>
      {error && <Alert type="error" showIcon message={error} />}
      <Table<PlanDetail>
        rowKey="id"
        size="small"
        loading={loading}
        dataSource={rows}
        pagination={false}
        locale={{ emptyText: t('plans.emptyList') }}
        columns={[
          { title: t('plans.name'), key: 'name', render: (_: unknown, p) => <Link to={`/plans/${p.id}`}>{p.name}</Link> },
          { title: t('plans.version'), key: 'ver', render: (_: unknown, p) => (p.active ? `v${p.active.no}` : '—') },
          { title: t('plans.status'), key: 'st', render: (_: unknown, p) => <Space size={4}><StatusTag v={p.status === 'ACTIVE' ? 'ACTIVE' : 'DRAFT'} />{p.open?.status === 'PENDING' && <StatusTag v="PENDING" />}</Space> },
          { title: t('plans.effectiveFrom'), key: 'from', render: (_: unknown, p) => p.active?.effectiveFrom ?? '—' },
          { title: t('plans.chains'), key: 'n', render: (_: unknown, p) => p.chainCount },
        ]}
      />
      <div className="dl-foot">
        <span>{t('plans.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('plans.more')}</Button>}
      </div>
    </>
  );
}

// ------------------------------------------------------------------ 格子编辑（新建 / 改上限）

function useOptions() {
  const { t } = useTranslation();
  const [o, setO] = useState<Options | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    api<Options>(`/api/admin/rebate/options`).then(setO).catch((e: unknown) => setError(errorText(t, e)));
  }, [t]);
  return { o, error };
}

function toRows(cells: CellView[]): CapRow[] {
  return cells.map((c) => ({ group: c.group, kind: c.symbol ? 'S' : 'G', target: c.symbol || c.symbolGroup, cap: num(c.cap) }));
}

function capsBody(rows: CapRow[]) {
  return rows.map((r) => ({
    group: r.group ?? '',
    symbolGroup: r.kind === 'G' ? r.target ?? '' : '',
    symbol: r.kind === 'S' ? r.target ?? '' : '',
    cap: r.cap === null ? null : r.cap.toFixed(2),
  }));
}

function CapEditor({ rows, onChange, o }: { rows: CapRow[]; onChange: (r: CapRow[]) => void; o: Options }) {
  const { t } = useTranslation();
  const set = (i: number, patch: Partial<CapRow>) => onChange(rows.map((r, k) => (k === i ? { ...r, ...patch } : r)));
  return (
    <>
      <Table<CapRow & { i: number }>
        rowKey="i"
        size="small"
        pagination={false}
        dataSource={rows.map((r, i) => ({ ...r, i }))}
        columns={[
          {
            title: t('plans.group'), key: 'g', render: (_: unknown, r) => (
              <Select aria-label={t('plans.group')} style={{ minWidth: 140 }} value={r.group} onChange={(v) => set(r.i, { group: v })}
                options={o.groups.map((g) => ({ value: g, label: g }))} />
            ),
          },
          {
            title: t('plans.kind'), key: 'k', render: (_: unknown, r) => (
              <Select aria-label={t('plans.kind')} style={{ minWidth: 120 }} value={r.kind} onChange={(v) => set(r.i, { kind: v, target: undefined })}
                options={[{ value: 'G', label: t('plans.kindG') }, { value: 'S', label: t('plans.kindS') }]} />
            ),
          },
          {
            title: t('plans.target'), key: 't', render: (_: unknown, r) => (
              <Select aria-label={t('plans.target')} style={{ minWidth: 140 }} showSearch value={r.target} onChange={(v) => set(r.i, { target: v })}
                options={(r.kind === 'G' ? o.symbolGroups : o.symbols).map((x) => ({ value: x, label: x }))} />
            ),
          },
          {
            title: t('plans.cap'), key: 'c', render: (_: unknown, r) => (
              <InputNumber aria-label={t('plans.cap')} min={0} step={0.5} precision={2} value={r.cap} onChange={(v) => set(r.i, { cap: v })} />
            ),
          },
          { title: '', key: 'x', render: (_: unknown, r) => <Button size="small" type="link" danger onClick={() => onChange(rows.filter((_x, k) => k !== r.i))}>{t('plans.removeCell')}</Button> },
        ]}
      />
      <Button style={{ marginTop: 8 }} onClick={() => onChange([...rows, { kind: 'G', cap: null }])}>{t('plans.addCell')}</Button>
    </>
  );
}

function PlanNew() {
  const { t } = useTranslation();
  const nav = useNavigate();
  const { o, error: optErr } = useOptions();
  const [name, setName] = useState('');
  const [rows, setRows] = useState<CapRow[]>([{ kind: 'G', cap: null }]);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const save = async () => {
    if (!name.trim()) return setError(t('plans.nameRequired'));
    setBusy(true);
    setError('');
    try {
      const p = await api<PlanDetail>(`/api/admin/rebate/plans`, { name: name.trim(), cells: capsBody(rows) });
      nav(`/plans/${p.id}`);
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <PageHead><h1>{t('plans.new')}</h1></PageHead>
      <p className="muted">{t('plans.newSub')}</p>
      {(error || optErr) && <Alert type="error" showIcon message={error || optErr} style={{ marginBottom: 12 }} />}
      <div className="card">
        <label className="field">
          <span className="field-label">{t('plans.name')}</span>
          <Input aria-label={t('plans.name')} value={name} maxLength={64} onChange={(e) => setName(e.target.value)} />
        </label>
        <h3>{t('plans.caps')}</h3>
        {o && <CapEditor rows={rows} onChange={setRows} o={o} />}
        <Space style={{ marginTop: 12 }}>
          <Link to="/plans"><Button>{t('plans.cancel')}</Button></Link>
          <Button type="primary" loading={busy} disabled={busy} onClick={() => void save()}>{t('plans.saveDraft')}</Button>
        </Space>
      </div>
    </>
  );
}

// ------------------------------------------------------------------ 方案页

function ReasonBox({ value, onChange }: { value: string; onChange: (v: string) => void }) {
  const { t } = useTranslation();
  return (
    <label className="field" style={{ marginTop: 12 }}>
      <span className="field-label">{t('plans.reason')}</span>
      <Input.TextArea aria-label={t('plans.reason')} rows={2} maxLength={500} value={value} onChange={(e) => onChange(e.target.value)} />
    </label>
  );
}

function CapsTable({ v }: { v: VersionView }) {
  const { t } = useTranslation();
  return (
    <Table<CellView>
      rowKey="key"
      size="small"
      pagination={false}
      dataSource={v.cells}
      columns={[
        { title: t('plans.group'), dataIndex: 'group', key: 'g' },
        { title: t('plans.target'), key: 't', render: (_: unknown, c) => <span>{c.symbol || c.symbolGroup}{c.symbol && <Tag style={{ marginLeft: 6 }}>{t('plans.kindS')}</Tag>}{c.invalid && <Tag color="red" style={{ marginLeft: 6 }}>{t('plans.invalid')}</Tag>}</span> },
        { title: t('plans.cap'), dataIndex: 'cap', key: 'c' },
      ]}
    />
  );
}

function PlanSettings({ p, reload }: { p: PlanDetail; reload: () => void }) {
  const { t } = useTranslation();
  const me = useMe();
  const nav = useNavigate();
  const { o } = useOptions();
  const [editing, setEditing] = useState(false);
  const [rows, setRows] = useState<CapRow[]>([]);
  const [reason, setReason] = useState('');
  const [top, setTop] = useState<number | undefined>();
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [busy, setBusy] = useState(false);
  /** 调低上限时超额的链（AC-09-06）：同一页一起改，上限按改后的预填；null = 没有要一起改的 */
  const [over, setOver] = useState<ChainView[] | null>(null);
  const [overRates, setOverRates] = useState<Record<number, Rates>>({});
  const pending = p.open?.status === 'PENDING' ? p.open : null;
  const draft = p.open?.status === 'DRAFT' ? p.open : null;
  const shown = p.active ?? p.open;
  const overLeft = over ? over.filter((c) => chainProblems(c, overRates[c.bottomIbId] ?? {}) > 0).length : 0;
  const stopEditing = () => {
    setEditing(false);
    setOver(null);
  };
  /** 后端说还有超额的链：把这些链取来（链列表翻到底），上限换成改后的 */
  const loadOver = async (bottoms: number[], cells: ReturnType<typeof capsBody>) => {
    const want = new Set(bottoms);
    const found: ChainView[] = [];
    let after: string | null = null;
    do {
      const qs = new URLSearchParams({ size: '50' });
      if (after) qs.set('after', after);
      const r: Page<ChainView> = await api<Page<ChainView>>(`/api/admin/rebate/plans/${p.id}/chains?${qs.toString()}`);
      found.push(...r.items.filter((c) => want.has(c.bottomIbId)));
      after = r.next;
    } while (after && found.length < want.size);
    const capOf = (c: CellView) => cells.find((x) => x.group === c.group && x.symbolGroup === c.symbolGroup && x.symbol === c.symbol)?.cap ?? null;
    const list = found.map((c) => ({
      ...c,
      cells: c.cells.filter((x) => capOf(x) !== null).map((x) => ({ ...x, cap: capOf(x) ?? x.cap })),
    }));
    setOver(list);
    setOverRates(Object.fromEntries(list.map((c) => [c.bottomIbId, ratesOf(c)])));
  };
  const chainsBody = () => (over ?? []).map((c) => ({ bottomIbId: c.bottomIbId, rates: ratesBody(c, overRates[c.bottomIbId] ?? {}) }));
  /** cells：这次提交的上限（后端说有超额的链时，按它预填那些链的上限）；只存草稿时不传 */
  const run = async (f: () => Promise<{ approvalNo?: string }>, cells?: ReturnType<typeof capsBody>) => {
    setBusy(true);
    setError('');
    try {
      const r = await f();
      setDone(r.approvalNo ? t('plans.submitted', { no: r.approvalNo }) : t('plans.saved'));
      stopEditing();
      reload();
    } catch (e) {
      if (e instanceof ApiError && e.code === 'OVER_CHAINS' && cells !== undefined) {
        const list = (e.extra.chains as { bottomIbId: number }[] | undefined) ?? [];
        try {
          await loadOver([...new Set([...(over ?? []).map((c) => c.bottomIbId), ...list.map((c) => c.bottomIbId)])], cells);
          if (!editing) {
            // 从"只提交方案复核"来的：进编辑，上限是草稿的，和超额的链一起改
            setRows(toRows(draft?.cells ?? []));
            setEditing(true);
          }
        } catch (e2) {
          setError(errorText(t, e2));
        }
      } else {
        setError(errorText(t, e));
      }
    } finally {
      setBusy(false);
    }
  };
  return (
    <div className="card">
      {done && <Alert type="success" showIcon message={done} style={{ marginBottom: 12 }} />}
      {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 12 }} />}
      {pending && (
        <Alert type="warning" showIcon style={{ marginBottom: 12 }}
          message={<span>{t('plans.pendingHint')} <Link to="/approvals">{pending.approvalNo}</Link></span>} />
      )}
      <div className="row between">
        <h2 style={{ margin: 0 }}>{p.name}{shown ? ` · v${shown.no}` : ''}</h2>
        <span className="muted">{p.active ? t('plans.activeSince', { at: p.active.effectiveFrom }) : t('plans.draftNotActive')}</span>
      </div>
      {!editing && shown && <CapsTable v={shown} />}
      {editing && o && <CapEditor rows={rows} onChange={(r) => { setRows(r); setOver(null); }} o={o} />}
      {editing && over && over.length > 0 && (
        <div data-testid="over-chains" style={{ marginTop: 12 }}>
          <h3>{t('plans.overTitle', { n: over.length })}</h3>
          <p className="muted">{t('plans.overSub')}</p>
          {over.map((c) => (
            <div key={c.bottomIbId} className="chain-box" data-testid={`over-chain-${c.bottomIbId}`}>
              <b>{chainName(c)}</b>
              <ChainTable chain={c} rates={overRates[c.bottomIbId] ?? {}} onChange={(r) => setOverRates({ ...overRates, [c.bottomIbId]: r })} />
            </div>
          ))}
          {overLeft > 0 && <Alert type="error" showIcon message={t('plans.overLeft', { n: overLeft })} />}
        </div>
      )}
      {editing && <ReasonBox value={reason} onChange={setReason} />}
      {!pending && can(me, 'FY-01') && (
        <Space style={{ marginTop: 12 }} wrap>
          {!editing && <Button onClick={() => { setRows(toRows((draft ?? shown)?.cells ?? [])); setOver(null); setEditing(true); }}>{t('plans.editCaps')}</Button>}
          {editing && <Button onClick={stopEditing}>{t('plans.cancel')}</Button>}
          {editing && <Button loading={busy} disabled={busy} onClick={() => void run(async () => { await api(`/api/admin/rebate/plans/${p.id}/draft`, { cells: capsBody(rows) }, 'PUT'); return {}; })}>{t('plans.saveDraft')}</Button>}
          {editing && (
            <Button type="primary" loading={busy} disabled={busy || (!reason.trim() || overLeft > 0)}
              onClick={() => void run(() => api(`/api/admin/rebate/plans/${p.id}/submit`, { cells: capsBody(rows), reason, chains: chainsBody() }), capsBody(rows))}>{t('plans.submit')}</Button>
          )}
          {!editing && draft && (
            <>
              <Input aria-label={t('plans.reason')} placeholder={t('plans.reason')} style={{ width: 220 }} value={reason} onChange={(e) => setReason(e.target.value)} />
              <Button loading={busy} disabled={busy || !reason.trim()} onClick={() => void run(() => api(`/api/admin/rebate/plans/${p.id}/submit`, { cells: null, reason, chains: [] }), capsBody(toRows(draft.cells)))}>{t('plans.submitOnly')}</Button>
            </>
          )}
        </Space>
      )}
      {!pending && can(me, 'FY-03') && o && (
        <Space style={{ marginTop: 12, display: 'flex' }} wrap>
          <Select aria-label={t('plans.pickTop')} placeholder={t('plans.pickTop')} style={{ minWidth: 200 }} value={top} onChange={setTop}
            options={o.tops.map((x) => ({ value: x.id, label: `${x.name}（${x.id}）` }))} />
          <Button type="primary" disabled={!top} onClick={() => nav(`/plans/${p.id}/apply/${top}`)}>{t('plans.apply')}</Button>
        </Space>
      )}
    </div>
  );
}

function PlanChains({ p }: { p: PlanDetail }) {
  const { t } = useTranslation();
  const me = useMe();
  const nav = useNavigate();
  const [q, setQ] = useState('');
  const [query, setQuery] = useState('');
  const [rows, setRows] = useState<ChainView[]>([]);
  const [stats, setStats] = useState<ChainStats>({});
  const [next, setNext] = useState<string | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  // 第 6 批 B6-9g（AC-35-06 L21）：按额度生效时间；"谁在用这个方案"是目录，默认"全部"（LB-2 例外，同 L11 员工，主会话 12-22 定、报 Amos 作默认），选了时间段才带参数
  const [span, setSpan] = useSpanState('plans.chains');
  const tooLong = rangeTooLong(span);
  const spanOn = !!span.span && span.span !== 'all';
  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    // 自定义超过 12 个月：前端拦，不发请求，不留上一次的链
    const live = after ? latest.join() : latest.begin();
    if (tooLong) {
      setRows([]); setStats({}); setNext(null);
      setLoading(false); // 在途的旧请求作废了，它的 finally 不再清 loading，这里清
      return;
    }
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      const sp = spanParams(span);
      for (const k of ['span', 'from', 'to'] as const) {
        const v = sp[k];
        if (v && v !== 'all') qs.set(k, v);
      }
      if (after) qs.set('after', after);
      if (query) qs.set('q', query);
      const r = await api<Page<ChainView>>(`/api/admin/rebate/plans/${p.id}/chains?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...r.items] : r.items));
      setStats(r.stats);
      setNext(r.next);
    } catch (e) {
      // 第一页出错不留上一次的链（不然看着像这个时间段的结果）；"加载更多"出错保留已经显示的
      if (!live()) return;
      if (!after) { setRows([]); setStats({}); setNext(null); }
      setError(errorText(t, e));
    } finally {
      if (live()) setLoading(false);
    }
  }, [p.id, query, t, span, tooLong, latest]);
  useEffect(() => { void load(); }, [load]);
  if (!loading && !error && !query && !spanOn && !tooLong && rows.length === 0) {
    return <div className="card"><Empty description={t('plans.noChains')} /></div>;
  }
  return (
    <div className="card">
      {error && <Alert type="error" showIcon message={error} />}
      <Space style={{ marginBottom: 12 }} wrap>
        <SpanFilter value={span} fallback="all" allLabel={t('staff.spanAll')} onChange={setSpan} />
        <Input.Search aria-label={t('plans.searchIb')} placeholder={t('plans.searchIb')} value={q} onChange={(e) => setQ(e.target.value)} onSearch={(v) => setQuery(v.trim())} allowClear />
        <span className="muted">{t('plans.chainStats', { n: stats.chains ?? 0, a: stats.active ?? 0, p: stats.pending ?? 0, o: stats.over ?? 0 })}</span>
      </Space>
      {stats.to && <RangeHint from={stats.from ?? null} to={stats.to} />}
      {tooLong && <RangeTooLong />}
      {!loading && !error && rows.length === 0 && (
        <ListEmpty filtered title="" desc="" onClear={() => { setSpan({}); setQ(''); setQuery(''); }} />
      )}
      {rows.map((c) => (
        <div key={c.bottomIbId} className="chain-box" data-testid={`chain-${c.bottomIbId}`}>
          <div className="row between">
            <b>{chainName(c)}</b>
            <Space>
              <StatusTag v={c.status} />
              {c.pendingNo && <span className="muted">{c.pendingNo}</span>}
              {can(me, 'FY-02') && !c.pendingNo && <Button size="small" onClick={() => nav(`/plans/${p.id}/quota/${c.bottomIbId}`)}>{t('plans.editQuota')}</Button>}
            </Space>
          </div>
          <ChainTable chain={c} rates={ratesOf(c)} readOnly />
        </div>
      ))}
      {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('plans.more')}</Button>}
    </div>
  );
}

function PlanPage() {
  const { t } = useTranslation();
  const { id, tab } = useParams();
  const nav = useNavigate();
  const [p, setP] = useState<PlanDetail | null>(null);
  const [error, setError] = useState('');
  const [key, setKey] = useState(0);
  useEffect(() => {
    // crm-latest-request#2：依赖变了（换了单 / 客户 / 参数）时，上一次的回应后回来不写（清理时作废）
    let live = true;
    api<PlanDetail>(`/api/admin/rebate/plans/${id}`).then((v) => { if (live) setP(v); }).catch((e: unknown) => { if (live) setError(errorText(t, e)); });
    return () => { live = false; };
  }, [id, t, key]);
  if (error) return <Alert type="error" showIcon message={error} />;
  if (!p) return null;
  return (
    <>
      <PageHead className="ph-row">
        <div>
          <h1>{p.name}</h1>
          <p className="muted"><Link to="/plans">{t('plans.title')}</Link></p>
        </div>
      </PageHead>
      <Tabs
        renderTabBar={subNavTabBar}
        activeKey={tab === 'chains' ? 'chains' : 'set'}
        onChange={(k) => nav(k === 'chains' ? `/plans/${p.id}/chains` : `/plans/${p.id}`)}
        items={[
          { key: 'set', label: t('plans.tabSet'), children: <PlanSettings p={p} reload={() => setKey((k) => k + 1)} /> },
          { key: 'chains', label: t('plans.tabChains', { n: p.chainCount }), children: <PlanChains p={p} /> },
        ]}
      />
    </>
  );
}

// ------------------------------------------------------------------ 应用到 IB

function ApplyPage() {
  const { t } = useTranslation();
  const { id, top } = useParams();
  const nav = useNavigate();
  const [pre, setPre] = useState<Preview | null>(null);
  const [rates, setRates] = useState<Record<number, Rates>>({});
  const [reason, setReason] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    // crm-latest-request#2：依赖变了（换了单 / 客户 / 参数）时，上一次的回应后回来不写（清理时作废）
    let live = true;
    api<Preview>(`/api/admin/rebate/plans/${id}/apply-preview?topIbId=${top}`)
      .then((r) => {
        if (!live) return;
        setPre(r);
        setRates(Object.fromEntries(r.chains.map((c) => [c.bottomIbId, ratesOf(c)])));
      })
      .catch((e: unknown) => { if (live) setError(errorText(t, e)); });
    return () => { live = false; };
  }, [id, top, t]);
  const bad = useMemo(() => (pre ? pre.chains.filter((c) => chainProblems(c, rates[c.bottomIbId] ?? {}) > 0).length : 0), [pre, rates]);
  const submit = async () => {
    if (!pre) return;
    setBusy(true);
    setError('');
    try {
      const r = await api<{ approvalNo: string }>(`/api/admin/rebate/plans/${id}/apply`, {
        topIbId: pre.top.id,
        reason,
        chains: pre.chains.map((c) => ({ bottomIbId: c.bottomIbId, rates: ratesBody(c, rates[c.bottomIbId] ?? {}) })),
      });
      nav(`/plans/${id}`, { state: { submitted: r.approvalNo } });
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  if (error && !pre) return <Alert type="error" showIcon message={error} />;
  if (!pre) return null;
  return (
    <>
      <PageHead><h1>{t('plans.applyTitle', { plan: pre.plan.name, top: pre.top.name })}</h1></PageHead>
      <p className="muted">{t('plans.applySub')}</p>
      {pre.blocked && (
        <Alert type="error" showIcon style={{ marginBottom: 12 }}
          message={pre.blockedOrderNo ? t('err.REVIEW_CONFLICT', { orderNo: pre.blockedOrderNo }) : pre.blocked} />
      )}
      {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 12 }} />}
      <div className="card">
        <p>{t('plans.applyInfo', { n: pre.ibCount, c: pre.chains.length })}{pre.plan.draft && <Tag color="orange" style={{ marginLeft: 6 }}>{t('plans.draftBundle')}</Tag>}</p>
        {pre.chains.map((c) => (
          <div key={c.bottomIbId} className="chain-box" data-testid={`apply-chain-${c.bottomIbId}`}>
            <b>{chainName(c)}</b>
            <ChainTable chain={c} rates={rates[c.bottomIbId] ?? {}} onChange={(r) => setRates({ ...rates, [c.bottomIbId]: r })} />
          </div>
        ))}
        {bad > 0 && <Alert type="error" showIcon message={t('plans.badChains', { n: bad })} />}
        <ReasonBox value={reason} onChange={setReason} />
        <Space style={{ marginTop: 12 }}>
          <Link to={`/plans/${id}`}><Button>{t('plans.cancel')}</Button></Link>
          <Button type="primary" loading={busy} disabled={busy || (!!pre.blocked || bad > 0 || !reason.trim())} onClick={() => void submit()}>{t('plans.submit')}</Button>
        </Space>
      </div>
    </>
  );
}

// ------------------------------------------------------------------ 改一条链的额度

function QuotaPage() {
  const { t } = useTranslation();
  const { id, bottom } = useParams();
  const nav = useNavigate();
  const [chain, setChain] = useState<ChainView | null>(null);
  const [rates, setRates] = useState<Rates>({});
  const [reason, setReason] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    // crm-latest-request#2：依赖变了（换了单 / 客户 / 参数）时，上一次的回应后回来不写（清理时作废）
    let live = true;
    api<Page<ChainView>>(`/api/admin/rebate/plans/${id}/chains?size=50&q=${bottom}`)
      .then((r) => {
        if (!live) return;
        const c = r.items.find((x) => String(x.bottomIbId) === bottom) ?? null;
        setChain(c);
        if (c) setRates(ratesOf(c));
        else setError(t('plans.chainNotFound'));
      })
      .catch((e: unknown) => { if (live) setError(errorText(t, e)); });
    return () => { live = false; };
  }, [id, bottom, t]);
  const bad = chain ? chainProblems(chain, rates) : 0;
  const submit = async () => {
    if (!chain) return;
    setBusy(true);
    setError('');
    try {
      await api(`/api/admin/rebate/chains/${chain.bottomIbId}/quota`, { reason, rates: ratesBody(chain, rates) });
      nav(`/plans/${id}/chains`);
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <PageHead><h1>{t('plans.quotaTitle')}</h1></PageHead>
      {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 12 }} />}
      {chain && (
        <div className="card">
          <b>{chainName(chain)}</b>
          <ChainTable chain={chain} rates={rates} onChange={setRates} />
          {bad > 0 && <Alert type="error" showIcon message={t('plans.partialHint')} />}
          <ReasonBox value={reason} onChange={setReason} />
          <Space style={{ marginTop: 12 }}>
            <Link to={`/plans/${id}/chains`}><Button>{t('plans.cancel')}</Button></Link>
            <Button type="primary" loading={busy} disabled={busy || (bad > 0 || !reason.trim())} onClick={() => void submit()}>{t('plans.submit')}</Button>
          </Space>
        </div>
      )}
    </>
  );
}

// ------------------------------------------------------------------ 审批单详情里的改前改后（R-09-14）

interface ReviewData {
  plan: { id: number; name: string };
  planBefore?: VersionView | null;
  planAfter?: VersionView | null;
  chains: { before: ChainView | null; after: ChainView }[];
}

export function RebateReviewBlock({ no }: { no: string }) {
  const { t } = useTranslation();
  const [d, setD] = useState<ReviewData | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    // crm-latest-request#2：依赖变了（换了单 / 客户 / 参数）时，上一次的回应后回来不写（清理时作废）
    let live = true;
    api<ReviewData>(`/api/admin/rebate/reviews/${encodeURIComponent(no)}`).then((v) => { if (live) setD(v); }).catch((e: unknown) => { if (live) setError(errorText(t, e)); });
    return () => { live = false; };
  }, [no, t]);
  if (error) return <Alert type="error" showIcon message={error} style={{ marginTop: 12 }} />;
  if (!d) return null;
  return (
    <div className="card" style={{ marginTop: 12 }} data-testid="rebate-review">
      <h3>{t('plans.reviewPlan', { name: d.plan.name })}</h3>
      {d.planAfter && (
        <div className="grid-2">
          <div><h4>{t('plans.before')}</h4>{d.planBefore ? <CapsTable v={d.planBefore} /> : <span className="muted">{t('plans.none')}</span>}</div>
          <div><h4>{t('plans.after')}</h4><CapsTable v={d.planAfter} /></div>
        </div>
      )}
      {d.chains.map((c) => (
        <div key={c.after.bottomIbId} className="chain-box">
          <b>{chainName(c.after)}</b>
          <div className="grid-2">
            <div><h4>{t('plans.before')}</h4>{c.before ? <ChainTable chain={c.before} rates={ratesOf(c.before)} readOnly /> : <span className="muted">{t('plans.none')}</span>}</div>
            <div><h4>{t('plans.after')}</h4><ChainTable chain={c.after} rates={ratesOf(c.after)} readOnly /></div>
          </div>
        </div>
      ))}
    </div>
  );
}

/** 路由入口：/plans、/plans/new、/plans/:id、/plans/:id/chains、/plans/:id/apply/:top、/plans/:id/quota/:bottom */
export function PlansPage({ view }: { view: 'list' | 'new' | 'plan' | 'apply' | 'quota' }) {
  const { t } = useTranslation();
  const me = useMe();
  if (!['FY-01', 'FY-02', 'FY-03', 'FY-04'].some((x) => can(me, x))) return <Alert type="error" showIcon message={t('err.NO_PERMISSION')} />;
  if (view === 'new') return <PlanNew />;
  if (view === 'plan') return <PlanPage />;
  if (view === 'apply') return <ApplyPage />;
  if (view === 'quota') return <QuotaPage />;
  return <PlanList />;
}
