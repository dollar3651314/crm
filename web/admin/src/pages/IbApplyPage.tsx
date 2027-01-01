import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Checkbox, Descriptions, Input, Select, Space, Steps, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { ApiError, api, errorText } from '../api';
import { can, useMe, type Me } from '../auth/me';
import { NoPermission } from './StaffPage';
import { DEFAULT_SPAN, ListEmpty, RangeHint, RangeTooLong, SpanFilter, explicitSpanParams, rangeTooLong, spanFiltered, useSpanState } from '../components/ListFilters';
import { PageHead } from '../components/PageHead';
import { Kpis } from '../components/ListBits';
import { useLatestRequest } from '../useLatestRequest';

/**
 * IB 申请（第 5 批 B5-6；说明书 07 ⑦-1～⑦-18，原型 截图-后台-升级为IB / 销售发起升级 / IB邀请申请单）：
 * <ul>
 *   <li>客户档案"升级为 IB"按钮（{@link IbApplyButton}，KH-14）：没认证灰"先完成认证"、已有在审"申请审核中"、发起人在没人领取时能撤回；</li>
 *   <li>三步向导（{@link IbApplyWizard}，/customers/:id/ib-apply）：① 上级（默认客户现在的上级，可改、可选"无"成为顶级；超过 5 级拦）
 *       ② 方案（有上级 = 上级的方案只读；顶级 = 选一个）③ 链路额度（顶级 → 新 IB，每格合计 ≤ 上限，超了标红）+ 原因；</li>
 *   <li>审批单详情里的三步（{@link IbApplyReviewBlock}）：领取人能改三步、保存；"通过"灰不灰看 blockers（后端通过时再判一次）；</li>
 *   <li>IB 申请列表（{@link IbAppsPage}，菜单 ibapps，SP-08）。</li>
 * </ul>
 * 上级 IB 一律显示客户号（不给内部 id，PR #43 审查）。后端每次保存、通过都再校验，这里的标红只是提示。
 */

export interface IbView {
  ibNo: string;
  name: string;
  level: number;
}

export interface RowView {
  key: string;
  group: string;
  symbolGroup: string;
  symbol: string;
  label: string;
  cap: string | null;
  values: (string | null)[];
  sum: string | null;
  over: boolean;
}

interface Account {
  login: number;
  group: string | null;
  follows: boolean;
  owner: string | null;
}

interface PlanOpt {
  id: number;
  name: string;
}

interface Pending {
  no: string;
  status: string;
  approvalId: number | null;
  initiatorStaffId: number | null;
}

export interface Preview {
  customer: { no: string; name: string };
  verified: boolean;
  isIb: boolean;
  pending: Pending | null;
  defaultParent: IbView | null;
  parent: IbView | null;
  tooDeep: boolean;
  level: number;
  plans?: PlanOpt[];
  plan?: PlanOpt | null;
  members?: IbView[];
  rows?: RowView[];
  accounts?: Account[];
  parentChanged?: boolean;
  uncoveredGroups?: string[];
}

export interface Detail extends Omit<Preview, 'isIb' | 'pending' | 'tooDeep'> {
  no: string;
  customerId: number;
  status: string;
  approvalStatus: string | null;
  approvalId: number | null;
  claimedByName: string | null;
  editable: boolean;
  rev: number;
  source: 'ADMIN' | 'INVITE';
  inviter: IbView | null;
  /** AC-01-09：邀请链接注册时推广码一栏改填的码（没改为空） */
  typedPromoCode?: string | null;
  reason: string | null;
  rejectReason: string | null;
  ib: IbView | null;
  effectiveServer: string | null;
  blockers: { code: string; orderNo?: string }[];
  rejectedBefore: { no: string; reason: string | null; at: string | null; by: string | null }[];
}

/** 一格的输入：每层一个字符串（空 = 没填） */
type Values = Record<string, string[]>;

function toValues(rows: RowView[] | undefined): Values {
  const v: Values = {};
  for (const r of rows ?? []) v[r.key] = r.values.map((x) => x ?? '');
  return v;
}

function n(s: string): number {
  const x = Number(s);
  return Number.isFinite(x) ? x : 0;
}

/** 这一行：都没填 / 填了一部分 / 合计超上限 / 正常 */
export function rowCheck(vals: string[], cap: string | null): 'EMPTY' | 'PARTIAL' | 'OVER' | 'OK' {
  const filled = vals.filter((x) => x.trim() !== '');
  if (filled.length === 0) return 'EMPTY';
  if (filled.length < vals.length) return 'PARTIAL';
  const sum = vals.reduce((a, x) => a + n(x), 0);
  if (cap !== null && sum > n(cap) + 1e-9) return 'OVER';
  return 'OK';
}

function sumOf(vals: string[]): string {
  return vals.reduce((a, x) => a + n(x), 0).toFixed(2);
}

function ibText(v: IbView | null | undefined, none: string): string {
  return v ? `${v.name || v.ibNo}（${v.ibNo}）` : none;
}

function rowsBody(rows: RowView[] | undefined, v: Values) {
  return (rows ?? []).map((r) => ({ group: r.group, symbolGroup: r.symbolGroup, symbol: r.symbol, values: (v[r.key] ?? []).map((x) => x.trim()) }));
}

/** 第 3 步：行 = 方案的每个格子，列 = 顶级 → 新 IB（最后一列"本人"），合计和上限 */
export function QuotaTable({ members, rows, values, onChange, newName }: {
  members: IbView[];
  rows: RowView[];
  values: Values;
  onChange?: (v: Values) => void;
  newName: string;
}) {
  const { t } = useTranslation();
  const cols = [...members.map((m) => m.name || m.ibNo), newName];
  return (
    <table className="quota-table" data-testid="ib-quota">
      <thead>
        <tr>
          <th>{t('ibapp.cell')}</th>
          {cols.map((c, i) => <th key={i}>{c}</th>)}
          <th>{t('ibapp.sum')}</th>
          <th>{t('ibapp.cap')}</th>
        </tr>
      </thead>
      <tbody>
        {rows.map((r) => {
          const vals = values[r.key] ?? r.values.map(() => '');
          const st = rowCheck(vals, r.cap);
          return (
            <tr key={r.key} className={st === 'OVER' || st === 'PARTIAL' ? 'row-over' : undefined} data-testid={`row-${st}`}>
              <td>{r.label}</td>
              {vals.map((x, i) => (
                <td key={i}>
                  {onChange ? (
                    <Input size="small" aria-label={`${r.label} ${cols[i]}`} value={x} style={{ width: 80 }}
                      onChange={(e) => onChange({ ...values, [r.key]: vals.map((y, j) => (j === i ? e.target.value : y)) })} />
                  ) : (
                    <span className="mono">{x || '—'}</span>
                  )}
                </td>
              ))}
              <td className="mono">{st === 'EMPTY' ? '—' : sumOf(vals)}</td>
              <td className="mono">{r.cap ?? '—'}</td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}

function blockedByRows(rows: RowView[] | undefined, v: Values): boolean {
  return (rows ?? []).some((r) => ['OVER', 'PARTIAL'].includes(rowCheck(v[r.key] ?? [], r.cap)));
}

/** 黄条：所选上级和客户现在的默认上级不同 → 跟着客户的账号一起改；单独挂靠到别处的不动（R-07-08、AC-07-15、AC-07-53） */
function ParentChangeWarn({ p }: { p: Pick<Preview, 'parentChanged' | 'accounts' | 'uncoveredGroups'> }) {
  const { t } = useTranslation();
  const me = useMe();
  // KH-15（看客户的交易账号）：没有就不列登录号（接口本来也不回 accounts）
  const alone = can(me, 'KH-15') ? (p.accounts ?? []).filter((a) => !a.follows) : [];
  return (
    <>
      {p.parentChanged && (
        <Alert type="warning" showIcon style={{ marginTop: 8 }} data-testid="parent-changed" message={t('ibapp.parentChanged')}
          description={alone.length > 0 ? t('ibapp.alone', { list: alone.map((a) => `${a.login}（${a.owner ?? t('ibapp.noParent')}）`).join('、') }) : undefined} />
      )}
      {(p.uncoveredGroups ?? []).length > 0 && (
        <Alert type="warning" showIcon style={{ marginTop: 8 }} data-testid="uncovered" message={t('ibapp.uncovered', { groups: (p.uncoveredGroups ?? []).join('、') })} />
      )}
    </>
  );
}

// ------------------------------------------------------------------ 客户档案的按钮

/** 客户档案"升级为 IB"：KH-14；客户已经是 IB 不显示 */
export function IbApplyButton({ customerId, me, onChanged }: { customerId: number; me: Me | null; onChanged?: () => void }) {
  const { t } = useTranslation();
  const [p, setP] = useState<Preview | null>(null);
  const [error, setError] = useState('');
  // crm-latest-request#2：换了客户时，上一次的回应后回来不盖掉这一次的
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    api<Preview>(`/api/admin/ib/apply/preview?customerId=${customerId}`)
      .then((v) => { if (live()) setP(v); })
      .catch((e: unknown) => { if (live()) setError(errorText(t, e)); });
  }, [customerId, t, latest]);
  useEffect(() => {
    if (can(me, 'KH-14')) load();
  }, [me, load]);
  if (!can(me, 'KH-14') || !p || p.isIb) return error ? <span className="subtle">{error}</span> : null;
  const withdraw = async () => {
    if (!p.pending?.approvalId) return;
    try {
      await api(`/api/admin/approvals/${p.pending.approvalId}/withdraw`, {});
      load();
      onChanged?.();
    } catch (e) {
      setError(errorText(t, e));
    }
  };
  if (p.pending) {
    const mine = me && p.pending.initiatorStaffId === me.staffId && p.pending.status === 'PENDING';
    return (
      <Space>
        <Button disabled data-testid="ib-apply-pending">{t('ibapp.pending')}</Button>
        {mine && <Button onClick={() => void withdraw()} data-testid="ib-apply-withdraw">{t('ibapp.withdraw')}</Button>}
        {error && <span className="err">{error}</span>}
      </Space>
    );
  }
  if (!p.verified) return <Button disabled title={t('ibapp.needKyc')} data-testid="ib-apply-btn">{t('ibapp.needKyc')}</Button>;
  return <Link to={`/customers/${customerId}/ib-apply`} className="ant-btn" data-testid="ib-apply-btn">{t('ibapp.upgrade')}</Link>;
}

// ------------------------------------------------------------------ 三步向导

/** 上级输入：IB 的客户号或推广码；勾"无"= 成为顶级 */
function ParentPicker({ value, top, onChange }: { value: string; top: boolean; onChange: (v: string, top: boolean) => void }) {
  const { t } = useTranslation();
  return (
    <Space wrap>
      <Input aria-label={t('ibapp.parent')} placeholder={t('ibapp.parentPh')} maxLength={32} value={value} disabled={top} style={{ width: 240 }}
        onChange={(e) => onChange(e.target.value, false)} data-testid="parent-input" />
      <Checkbox checked={top} onChange={(e) => onChange(value, e.target.checked)} data-testid="parent-none">{t('ibapp.none')}</Checkbox>
    </Space>
  );
}

/** 上级参数的值：null = 不传（客户现在的默认上级）；"" = 无（成为顶级）；否则客户号 / 推广码 */
function parentArg(ref: string, top: boolean): string | null {
  if (top) return '';
  return ref.trim() ? encodeURIComponent(ref.trim()) : null;
}

export function IbApplyWizard() {
  const { t } = useTranslation();
  const me = useMe();
  const { id } = useParams();
  const navigate = useNavigate();
  const [step, setStep] = useState(0);
  const [p, setP] = useState<Preview | null>(null);
  const [ref, setRef] = useState('');
  const [top, setTop] = useState(false);
  const [planId, setPlanId] = useState<number | undefined>();
  const [values, setValues] = useState<Values>({});
  const [reason, setReason] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [requestId] = useState(() => (globalThis.crypto?.randomUUID ? globalThis.crypto.randomUUID() : `${Date.now()}-${Math.random()}`));
  const latest = useLatestRequest();
  const load = useCallback(async (r: string, tp: boolean, plan?: number, first?: boolean) => {
    const live = latest.begin();
    setError('');
    try {
      const pa = first ? null : parentArg(r, tp);
      const x = await api<Preview>(`/api/admin/ib/apply/preview?customerId=${id}${pa === null ? '' : `&parent=${pa}`}${plan ? `&planId=${plan}` : ''}`);
      if (!live()) return null;
      setP(x);
      setValues(toValues(x.rows));
      if (first && x.parent) setRef(x.parent.ibNo);
      if (first && !x.parent) setTop(true);
      return x;
    } catch (e) {
      if (!live()) return null;
      setError(errorText(t, e));
      return null;
    }
  }, [id, t, latest]);
  useEffect(() => {
    void load('', false, undefined, true);
  }, [load]);
  if (!can(me, 'KH-14')) return <NoPermission />;
  const submit = async () => {
    setBusy(true);
    setError('');
    try {
      await api('/api/admin/ib/apply', {
        customerId: Number(id), parent: top ? '' : ref.trim(), planId: top ? planId : null, rows: rowsBody(p?.rows, values), reason, requestId,
      });
      navigate(`/customers/${id}`);
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  const blockedStep1 = !p || p.tooDeep || (top && !planId && step > 1);
  const rowsBad = blockedByRows(p?.rows, values);
  const newName = p?.customer.name || p?.customer.no || '';
  return (
    <>
      <PageHead className="ph">
        <h1><Link to={`/customers/${id}`}>{newName}</Link> / {t('ibapp.upgrade')}</h1>
        <p className="muted">{t('ibapp.wizardSub')}</p>
      </PageHead>
      {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 12 }} data-testid="error" />}
      {p && !p.verified && <Alert type="error" showIcon message={t('ibapp.needKyc')} style={{ marginBottom: 12 }} />}
      {p?.pending && <Alert type="info" showIcon message={t('ibapp.pending')} style={{ marginBottom: 12 }} />}
      <Steps current={step} size="small" style={{ marginBottom: 16 }} items={[{ title: t('ibapp.step1') }, { title: t('ibapp.step2') }, { title: t('ibapp.step3') }]} />
      <div className="card">
        {step === 0 && (
          <>
            <p>{t('ibapp.defaultParent')}：{ibText(p?.defaultParent, t('ibapp.noParent'))}</p>
            <ParentPicker value={ref} top={top} onChange={(v, tp) => {
              setRef(v);
              setTop(tp);
            }} />
            <Space style={{ marginLeft: 8 }}>
              <Button onClick={() => void load(ref, top, planId)} data-testid="parent-check">{t('ibapp.check')}</Button>
            </Space>
            {p && <p style={{ marginTop: 8 }}>{t('ibapp.levelIs', { level: p.level })}</p>}
            {p?.tooDeep && <Alert type="error" showIcon message={t('ibapp.tooDeep')} data-testid="too-deep" />}
            {p && <ParentChangeWarn p={p} />}
          </>
        )}
        {step === 1 && p && (
          <>
            {p.parent ? (
              <p data-testid="plan-ro">{t('ibapp.planOfParent', { plan: p.plan?.name ?? '—' })}</p>
            ) : (
              <Select aria-label={t('ibapp.plan')} style={{ width: 280 }} placeholder={t('ibapp.pickPlan')} value={planId}
                options={(p.plans ?? []).map((x) => ({ value: x.id, label: x.name }))}
                onChange={(v: number) => {
                  setPlanId(v);
                  void load(ref, top, v);
                }} data-testid="plan-pick" />
            )}
            <ParentChangeWarn p={{ uncoveredGroups: p.uncoveredGroups }} />
          </>
        )}
        {step === 2 && p && (
          <>
            <QuotaTable members={p.members ?? []} rows={p.rows ?? []} values={values} onChange={setValues} newName={newName} />
            {rowsBad && <Alert type="error" showIcon style={{ marginTop: 8 }} message={t('ibapp.rowsBad')} data-testid="rows-bad" />}
            <label className="field" style={{ marginTop: 12 }}>
              <span className="field-label">{t('ibapp.reason')}</span>
              <Input.TextArea aria-label={t('ibapp.reason')} rows={2} maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} />
            </label>
          </>
        )}
        <Space style={{ marginTop: 16 }}>
          {step > 0 && <Button onClick={() => setStep(step - 1)}>{t('ibapp.prev')}</Button>}
          {step < 2 && (
            <Button type="primary" disabled={blockedStep1 || (step === 1 && !p?.plan)} onClick={async () => {
              if (step === 0) {
                const x = await load(ref, top, planId);
                if (!x || x.tooDeep) return;
              }
              setStep(step + 1);
            }} data-testid="next">{t('ibapp.next')}</Button>
          )}
          {step === 2 && (
            <Button type="primary" disabled={busy || rowsBad || !reason.trim() || !p?.verified || !!p?.pending} onClick={() => void submit()} data-testid="submit">
              {t('ibapp.submit')}
            </Button>
          )}
        </Space>
      </div>
    </>
  );
}

// ------------------------------------------------------------------ 审批单详情里的三步

const BLOCK_KEYS = ['NOT_VERIFIED', 'OVER_CAP', 'CAP_CHANGED', 'STRUCTURE_CHANGED', 'REVIEW_CONFLICT'];

export function IbApplyReviewBlock({ no, reload, onBlocked }: { no: string; reload?: number; onBlocked?: (blocked: boolean) => void }) {
  const { t } = useTranslation();
  const [d, setD] = useState<Detail | null>(null);
  const [error, setError] = useState('');
  const [saved, setSaved] = useState('');
  const [editing, setEditing] = useState(false);
  const [ref, setRef] = useState('');
  const [top, setTop] = useState(false);
  const [planId, setPlanId] = useState<number | undefined>();
  const [values, setValues] = useState<Values>({});
  const [busy, setBusy] = useState(false);
  const apply = useCallback((x: Detail) => {
    setD(x);
    setRef(x.parent?.ibNo ?? '');
    setTop(!x.parent);
    setPlanId(x.plan?.id);
    setValues(toValues(x.rows));
  }, []);
  // crm-latest-request#2：换了申请单（no 变了）或重新加载时，上一次的回应后回来不盖掉这一次的
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    setError('');
    api<Detail>(`/api/admin/ib/applications/${encodeURIComponent(no)}`)
      .then((x) => { if (live()) apply(x); })
      .catch((e: unknown) => { if (live()) setError(errorText(t, e)); });
  }, [no, t, apply, latest]);
  useEffect(load, [load, reload]);
  const dirty = editing;
  const blocked = !d || d.blockers.length > 0 || dirty || blockedByRows(d.rows, values);
  useEffect(() => {
    onBlocked?.(blocked);
  }, [blocked, onBlocked]);
  if (error && !d) return <Alert type="error" showIcon message={error} style={{ marginTop: 12 }} />;
  if (!d) return null;
  const save = async () => {
    setBusy(true);
    setError('');
    setSaved('');
    try {
      const x = await api<Detail>(`/api/admin/ib/applications/${encodeURIComponent(no)}/draft`,
        { parent: top ? '' : ref.trim(), planId: top ? planId : null, rows: rowsBody(d.rows, values), rev: d.rev }, 'PUT');
      apply(x);
      setEditing(false);
      setSaved(t('ibapp.saved'));
    } catch (e) {
      // 改上级：页面按新上级重取预填（成员、格子变了，额度要重填）
      if (e instanceof ApiError && e.code === 'ROW_PARTIAL') setError(t('ibapp.rowsBad'));
      else setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  /** 领取人改了上级 / 方案：按新的取预填（成员、层级、格子跟着变，额度重填） */
  const refill = async () => {
    setError('');
    try {
      const pa = parentArg(ref, top);
      const x = await api<Preview>(`/api/admin/ib/apply/preview?customerId=${d.customerId}${pa === null ? '' : `&parent=${pa}`}${top && planId ? `&planId=${planId}` : ''}`);
      if (x.tooDeep) {
        setError(t('ibapp.tooDeep'));
        return;
      }
      setD({ ...d, parent: x.parent, level: x.level, members: x.members, rows: x.rows, plan: x.plan ?? null, plans: x.plans, parentChanged: x.parentChanged,
        accounts: x.accounts, uncoveredGroups: x.uncoveredGroups });
      setValues(toValues(x.rows));
    } catch (e) {
      setError(errorText(t, e));
    }
  };
  const newName = d.customer.name || d.customer.no;
  return (
    <div className="card" style={{ marginTop: 12 }} data-testid="ib-apply-review">
      <h3>{t('ibapp.reviewTitle', { name: newName })}</h3>
      <Descriptions size="small" column={{ xs: 1, md: 2 }} bordered>
        <Descriptions.Item label={t('ibapp.source')}>{t(`ibapp.src.${d.source}`)}{d.inviter ? ` · ${ibText(d.inviter, '')}` : ''}{d.typedPromoCode ? <div className="subtle">{t('ibapp.typedPromo', { code: d.typedPromoCode })}</div> : null}</Descriptions.Item>
        <Descriptions.Item label={t('ibapp.kyc')}>{d.verified ? <Tag color="green">{t('ibapp.verified')}</Tag> : <Tag color="red">{t('ibapp.notVerified')}</Tag>}</Descriptions.Item>
        <Descriptions.Item label={t('ibapp.reason')}>{d.reason || '—'}</Descriptions.Item>
        <Descriptions.Item label={t('ibapp.defaultParent')}>{ibText(d.defaultParent, t('ibapp.noParent'))}</Descriptions.Item>
        {d.ib && <Descriptions.Item label={t('ibapp.becameIb')}>{ibText(d.ib, '')}{d.effectiveServer ? ` · ${d.effectiveServer}` : ''}</Descriptions.Item>}
      </Descriptions>
      {d.rejectedBefore.length > 0 && (
        <Alert type="info" showIcon style={{ marginTop: 8 }} data-testid="rejected-before"
          message={d.rejectedBefore.map((r) => t('ibapp.rejectedBefore', { reason: r.reason ?? '', by: r.by ?? '', at: r.at ?? '' })).join('；')} />
      )}
      {d.blockers.map((b) => (
        <Alert key={b.code} type="error" showIcon style={{ marginTop: 8 }} data-testid={`blocker-${b.code}`}
          message={BLOCK_KEYS.includes(b.code) ? t(`ibapp.block.${b.code}`, { no: b.orderNo ?? '' }) : b.code} />
      ))}
      <h4 style={{ marginTop: 12 }}>① {t('ibapp.step1')}</h4>
      {editing ? (
        <Space wrap>
          <ParentPicker value={ref} top={top} onChange={(v, tp) => {
            setRef(v);
            setTop(tp);
          }} />
          <Button onClick={() => void refill()} data-testid="ib-refill">{t('ibapp.check')}</Button>
        </Space>
      ) : (
        <p data-testid="review-parent">{ibText(d.parent, t('ibapp.noParent'))} · {t('ibapp.levelIs', { level: d.level })}</p>
      )}
      <ParentChangeWarn p={d} />
      <h4 style={{ marginTop: 12 }}>② {t('ibapp.step2')}</h4>
      {editing && top ? (
        <Select aria-label={t('ibapp.plan')} style={{ width: 280 }} value={planId} options={(d.plans ?? []).map((x) => ({ value: x.id, label: x.name }))}
          onChange={(v: number) => setPlanId(v)} />
      ) : (
        <p>{d.plan?.name ?? '—'}</p>
      )}
      <h4 style={{ marginTop: 12 }}>③ {t('ibapp.step3')}</h4>
      <QuotaTable members={d.members ?? []} rows={d.rows ?? []} values={values} onChange={editing ? setValues : undefined} newName={newName} />
      {error && <Alert type="error" showIcon message={error} style={{ marginTop: 8 }} data-testid="ib-review-error" />}
      {saved && <Alert type="success" showIcon message={saved} style={{ marginTop: 8 }} />}
      {d.editable && (
        <Space style={{ marginTop: 12 }}>
          {!editing && <Button onClick={() => setEditing(true)} data-testid="ib-edit">{t('ibapp.edit')}</Button>}
          {editing && <Button type="primary" disabled={busy} onClick={() => void save()} data-testid="ib-save">{t('ibapp.save')}</Button>}
          {editing && <Button onClick={() => { apply(d); setEditing(false); }}>{t('ibapp.cancel')}</Button>}
          {editing && <span className="subtle">{t('ibapp.editHint')}</span>}
        </Space>
      )}
      {!d.editable && d.approvalStatus === 'CLAIMED' && d.claimedByName && <p className="subtle" style={{ marginTop: 8 }}>{t('ibapp.claimedBy', { name: d.claimedByName })}</p>}
    </div>
  );
}

// ------------------------------------------------------------------ IB 申请列表（SP-08）

interface ListRow {
  no: string;
  status: string;
  approvalStatus: string | null;
  approvalId: number | null;
  claimedByName: string | null;
  source: 'ADMIN' | 'INVITE';
  customerNo: string;
  customerName: string | null;
  initiator: string | null;
  parentNo: string | null;
  parentName: string | null;
  inviterNo: string | null;
  createdAt: string;
}

interface Page<T> {
  items: T[];
  total: number;
  next: string | null;
  /** crm-proto-gap-2 H11：申请 / 待审 / 已通过 / 已驳回 / 已撤回，按当前筛选的全部（不只这一页） */
  stats?: { from?: string | null; to?: string; total?: number; pending?: number; approved?: number; rejected?: number; withdrawn?: number };
}

function StatusTag({ r }: { r: Pick<ListRow, 'status' | 'approvalStatus'> }) {
  const { t } = useTranslation();
  const v = r.status === 'PENDING' ? r.approvalStatus ?? 'PENDING' : r.status;
  const color = v === 'APPROVED' ? 'green' : v === 'REJECTED' ? 'red' : v === 'WITHDRAWN' ? 'default' : 'orange';
  return <Tag color={color}>{t(`ibapp.st.${v}`, { defaultValue: v })}</Tag>;
}

export function IbAppsPage() {
  const { t } = useTranslation();
  const me = useMe();
  const { no } = useParams();
  const [rows, setRows] = useState<ListRow[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [total, setTotal] = useState(0);
  const [status, setStatus] = useState<string | undefined>();
  const [source, setSource] = useState<string | undefined>();
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const [range, setRange] = useState<{ from: string | null; to: string } | null>(null);
  const [stats, setStats] = useState<Page<ListRow>['stats'] | null>(null);
  // 第 6 批 B6-9d LB-2（AC-35-06 L8）：按发起时间，默认近 30 天、前端显式发（后端不带时间参数不筛）；记 sessionStorage（LB-6）
  const [span, setSpan] = useSpanState('ibapps');
  const tooLong = rangeTooLong(span);
  const clearRows = () => { setRows([]); setNext(null); setTotal(0); setRange(null); setStats(null); };
  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    const live = after ? latest.join() : latest.begin();
    // 自定义超过 12 个月：前端拦，不发请求，不留上一次的行
    if (tooLong) {
      clearRows();
      setLoading(false); // 在途的旧请求作废了，它的 finally 不再清 loading，这里清
      return;
    }
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      const sp = explicitSpanParams(span);
      for (const k of ['span', 'from', 'to'] as const) {
        const v = sp[k];
        if (v) qs.set(k, v);
      }
      if (status) qs.set('status', status);
      if (source) qs.set('source', source);
      if (after) qs.set('after', after);
      const p = await api<Page<ListRow>>(`/api/admin/ib/applications?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setNext(p.next);
      setTotal(p.total);
      setRange(p.stats?.to ? { from: p.stats.from ?? null, to: p.stats.to } : null);
      setStats(p.stats ?? null);
    } catch (e) {
      // 第一页出错不留上一次的行和范围提示；"加载更多"出错保留已经显示的
      if (!live()) return;
      if (!after) clearRows();
      setError(errorText(t, e));
    } finally {
      if (live()) setLoading(false);
    }
    // span 是对象，按里面的值比
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [t, status, source, span.span, span.from, span.to, tooLong, latest]);
  useEffect(() => {
    if (can(me, 'SP-08') && !no) void load();
  }, [me, load, no]);
  // 单张：审核人（SP-08）或发起人（KH-14，站内信点进来；后端只给发起人看自己发起的）；列表只给 SP-08（R-31-01 无权限页同款）
  if (no ? !can(me, 'SP-08') && !can(me, 'KH-14') : !can(me, 'SP-08')) return <NoPermission />;
  if (no) {
    return (
      <>
        <PageHead className="ph"><h1><Link to="/ibapps">{t('ibapp.listTitle')}</Link> / {no}</h1></PageHead>
        <IbApplyReviewBlock no={no} />
      </>
    );
  }
  // 清除筛选：状态、来源和时间段一起回默认
  const clearFilters = () => { setStatus(undefined); setSource(undefined); setSpan({}); };
  const filtered = !!(status || source) || spanFiltered(span);
  return (
    <>
      <PageHead className="ph">
        <h1>{t('ibapp.listTitle')}</h1>
        <p className="muted">{t('ibapp.listSub')}</p>
      </PageHead>
      <Space wrap style={{ marginBottom: 12 }}>
        <SpanFilter value={span} fallback={DEFAULT_SPAN} onChange={setSpan} />
        <Select allowClear aria-label={t('ibapp.status')} placeholder={t('ibapp.status')} style={{ width: 160 }} value={status} onChange={setStatus}
          options={['PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN'].map((v) => ({ value: v, label: t(`ibapp.st.${v}`) }))} />
        <Select allowClear aria-label={t('ibapp.source')} placeholder={t('ibapp.source')} style={{ width: 160 }} value={source} onChange={setSource}
          options={['ADMIN', 'INVITE'].map((v) => ({ value: v, label: t(`ibapp.src.${v}`) }))} />
      </Space>
      {tooLong && <RangeTooLong />}
      {range && !tooLong && <RangeHint {...range} />}
      {stats && stats.total !== undefined && !tooLong && (
        <Kpis items={[
          { id: 'ia-total', k: t('ibapp.kpiTotal'), v: stats.total ?? 0 },
          { id: 'ia-pending', k: t('ibapp.kpiPending'), v: stats.pending ?? 0 },
          { id: 'ia-approved', k: t('ibapp.st.APPROVED'), v: stats.approved ?? 0 },
          { id: 'ia-rejected', k: t('ibapp.st.REJECTED'), v: stats.rejected ?? 0, d: t('ibapp.kpiRejectedD') },
          { id: 'ia-withdrawn', k: t('ibapp.st.WITHDRAWN'), v: stats.withdrawn ?? 0 },
        ]} />
      )}
      {error && <Alert type="error" showIcon message={error} />}
      <Table<ListRow>
        rowKey="no"
        size="small"
        loading={loading}
        dataSource={rows}
        pagination={false}
        // 窄屏表格横向滚动：不然 390 宽英文下表格比屏宽，空状态说明跟着表格宽度居中、跑到屏外（B6-9d e2e 量出来的）
        scroll={{ x: true }}
        locale={{ emptyText: <ListEmpty filtered={filtered} title={t('ibapp.empty')} desc="" onClear={clearFilters} timed /> }}
        columns={[
          { title: t('ibapp.no'), key: 'no', render: (_: unknown, r) => (r.approvalId ? <Link to={`/approvals/${r.approvalId}`}>{r.no}</Link> : <Link to={`/ibapps/${r.no}`}>{r.no}</Link>) },
          { title: t('ibapp.customer'), key: 'c', render: (_: unknown, r) => `${r.customerName || ''} ${r.customerNo}` },
          { title: t('ibapp.source'), key: 's', responsive: ['md'], render: (_: unknown, r) => t(`ibapp.src.${r.source}`) },
          { title: t('ibapp.initiator'), key: 'i', responsive: ['md'], render: (_: unknown, r) => (r.source === 'INVITE' ? t('ibapp.system') : r.initiator ?? '—') },
          { title: t('ibapp.parent'), key: 'p', responsive: ['md'], render: (_: unknown, r) => (r.parentNo ? `${r.parentName || ''} ${r.parentNo}` : t('ibapp.noParent')) },
          { title: t('ibapp.status'), key: 'st', render: (_: unknown, r) => <Space size={4}><StatusTag r={r} />{r.claimedByName && r.approvalStatus === 'CLAIMED' && <span className="subtle">{r.claimedByName}</span>}</Space> },
          { title: t('ibapp.createdAt'), key: 'at', responsive: ['md'], render: (_: unknown, r) => r.createdAt },
        ]}
      />
      <div className="dl-foot">
        <span>{t('ibapp.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('ibapp.more')}</Button>}
      </div>
    </>
  );
}
