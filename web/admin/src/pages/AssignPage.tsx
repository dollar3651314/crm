import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { Alert, Button, Checkbox, Input, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe, type Me } from '../auth/me';
import { REASON_COUNT } from '../config/limits';
import { DataList, type DataListHandle, type FilterDef, type ListState } from '../components/DataList';
import { NoPermission } from './StaffPage';
import { ParentIb, assignSales, at, sourceText, useAssignBatch, useSalesOptions, type CustomerRow } from './CustomerPage';

/**
 * 分配销售（原型 v6 assign 页；说明书 12 的 R-12-01～07）：待分配池（没有销售的客户，逐个或批量分，XS-04）、转移客户（选一位销售 → 勾他名下的客户 → 转给另一位，XS-04）、
 * 离职交接（XS-07 ★：选离职的人、接手人、核对名下客户数、原因 + 二次确认）。看这一页要 XS-04～07 任一个（menu.ts）。
 * 后端这一批没有的：分配规则的维护、团队内转移（XS-05 / XS-06，团队功能未上线）、夏令时切换那一小时禁分配（S-Q32）、交接时把离职的人一起禁用——这次不做（PR 里列了）。
 */
export function AssignPage() {
  const me = useMe();
  const perms = ['XS-04', 'XS-05', 'XS-06', 'XS-07'];
  if (!perms.some((p) => can(me, p))) return <NoPermission />;
  return <Assign me={me} />;
}

interface Filters extends ListState {
  q: string;
}
const DEFAULTS: Filters = { q: '', sort: 'desc', size: 10 };
const CLEARED: Partial<Filters> = { q: '' };

function Assign({ me }: { me: Me | null }) {
  const { t } = useTranslation();
  const sales = useSalesOptions();
  const canAssign = can(me, 'XS-04');
  const [done, setDone] = useState('');
  const poolRef = useRef<DataListHandle | null>(null);
  const xferRef = useRef<DataListHandle | null>(null);
  const [from, setFrom] = useState<string | undefined>();
  const assign = useAssignBatch(me, sales, t);
  const active = sales.filter((s) => s.status === 'ACTIVE');

  /** 待分配池：只列没有销售的客户（unassigned=true） */
  const poolUrl = (f: Filters, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size), unassigned: 'true' });
    if (f.q.trim()) ps.set('q', f.q.trim());
    if (after) ps.set('after', after);
    return `/api/admin/customers?${ps}`;
  };
  /** 转移客户：某位销售名下的客户（salesId） */
  const xferUrl = (f: Filters, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size), salesId: from ?? '' });
    if (f.q.trim()) ps.set('q', f.q.trim());
    if (after) ps.set('after', after);
    return `/api/admin/customers?${ps}`;
  };
  const filters: FilterDef<Filters>[] = [{ kind: 'search', key: 'q', label: t('cust.search') }];
  const after = (msg: string) => {
    setDone(msg);
    poolRef.current?.reload();
    xferRef.current?.reload();
  };
  const nameCol = {
    title: t('cust.col.customer'),
    key: 'customer',
    render: (_: unknown, r: CustomerRow) => (
      <div>
        <Link to={`/customers/${r.id}`}><b>{r.name || r.customerNo}</b></Link>
        <div className="subtle mono">{r.customerNo}</div>
      </div>
    ),
  };
  const card = (r: CustomerRow) => (
    <>
      <div><Link className="dl-card-title" to={`/customers/${r.id}`}>{r.name || r.customerNo}</Link> <span className="subtle mono">{r.customerNo}</span></div>
      <div className="subtle">{r.countryCode} · {sourceText(t, r.refSource)} · {at(r.createdAt)}</div>
      {canAssign && <RowAssign r={r} sales={active} onDone={after} />}
    </>
  );
  return (
    <>
      <div className="ph">
        <h1>{t('menu.assign')}</h1>
      </div>
      <p className="hint">{t('asg.sub')}</p>
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      <section className="card" data-testid="pool-card">
        <h2>{t('asg.pool')}</h2>
        <DataList<CustomerRow, object, Filters>
          id="assign-pool"
          url={poolUrl}
          defaults={DEFAULTS}
          cleared={CLEARED}
          filters={filters}
          handle={poolRef}
          rowKey={(r) => r.id}
          empty={{ title: t('asg.poolEmpty'), desc: t('asg.poolEmptyD') }}
          batch={assign ? [assign] : undefined}
          card={{ testId: 'pool-row', render: card }}
          columns={[
            nameCol,
            { title: t('cust.col.created'), dataIndex: 'createdAt', className: 'dl-nowrap', render: (v: string) => at(v) },
            { title: t('cust.col.country'), dataIndex: 'countryCode' },
            { title: t('cust.col.source'), dataIndex: 'refSource', render: (v: string | null) => sourceText(t, v) },
            { title: t('cust.col.parent'), key: 'parent', render: (_: unknown, r: CustomerRow) => <ParentIb r={r} /> },
            ...(canAssign ? [{ title: '', key: 'act', render: (_: unknown, r: CustomerRow) => <RowAssign r={r} sales={active} onDone={after} /> }] : []),
          ]}
        />
      </section>
      {canAssign && (
        <section className="card" data-testid="xfer-card">
          <h2>{t('asg.xfer')}</h2>
          <p className="hint">{t('asg.xferHint')}</p>
          <label className="field">
            <span className="field-label">{t('asg.from')}</span>
            <Select<string> aria-label={t('asg.from')} className="f-sel" value={from} onChange={setFrom} showSearch optionFilterProp="label" data-testid="xfer-from"
              options={sales.map((s) => ({ value: String(s.id), label: s.status === 'ACTIVE' ? s.name : `${s.name}${t('asg.disabledMark')}` }))} />
          </label>
          {from && (
            <DataList<CustomerRow, object, Filters>
              key={from}
              id="assign-xfer"
              url={xferUrl}
              defaults={DEFAULTS}
              cleared={CLEARED}
              filters={filters}
              handle={xferRef}
              rowKey={(r) => r.id}
              empty={{ title: t('asg.xferEmpty'), desc: '' }}
              batch={assign ? [{ ...assign, label: t('asg.xferBatch') }] : undefined}
              card={{ testId: 'xfer-row', render: (r) => <div><Link className="dl-card-title" to={`/customers/${r.id}`}>{r.name || r.customerNo}</Link> <span className="subtle mono">{r.customerNo}</span></div> }}
              columns={[nameCol, { title: t('cust.col.country'), dataIndex: 'countryCode' }, { title: t('cust.col.created'), dataIndex: 'createdAt', render: (v: string) => at(v) }]}
            />
          )}
        </section>
      )}
      {can(me, 'XS-07') && <Handover sales={sales} onDone={after} />}
    </>
  );
}

/** 池里一行的"选销售 + 分配"（XS-04） */
function RowAssign({ r, sales, onDone }: { r: CustomerRow; sales: { id: number; name: string }[]; onDone: (msg: string) => void }) {
  const { t } = useTranslation();
  const [to, setTo] = useState<number | undefined>();
  const [err, setErr] = useState('');
  const [busy, setBusy] = useState(false);
  const go = async () => {
    if (!to) return setErr(t('cust.pickSales'));
    setBusy(true);
    setErr('');
    try {
      await assignSales([r.id], to, '');
      onDone(t('asg.assigned', { name: r.name || r.customerNo, sales: sales.find((s) => s.id === to)?.name ?? '' }));
    } catch (e) {
      setErr(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <div className="asg-row" onClick={(e) => e.stopPropagation()}>
      <Select<number> size="small" aria-label={t('asg.pickFor', { name: r.name || r.customerNo })} placeholder={t('cust.assignTo')} className="asg-sel" value={to} onChange={setTo}
        options={sales.map((s) => ({ value: s.id, label: s.name }))} />
      <Button size="small" type="primary" loading={busy} onClick={() => void go()} data-testid={`assign-${r.id}`}>{t('asg.assign')}</Button>
      {err && <div className="field-error" role="alert">{err}</div>}
    </div>
  );
}

/** 离职交接（XS-07 ★）：离职的人可以是已禁用的；接手人只列在职的、不能是同一个人；先看名下客户数再确认 */
function Handover({ sales, onDone }: { sales: { id: number; name: string; status: string }[]; onDone: (msg: string) => void }) {
  const { t } = useTranslation();
  const [from, setFrom] = useState<number | undefined>();
  const [to, setTo] = useState<number | undefined>();
  const [n, setN] = useState<number | null>(null);
  const [reason, setReason] = useState('');
  const [ok, setOk] = useState(false);
  const [err, setErr] = useState('');
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    setN(null);
    if (!from) return;
    let live = true;
    api<{ total: number }>(`/api/admin/customers?${new URLSearchParams({ size: '10', salesId: String(from) })}`)
      .then((r) => live && setN(r.total))
      .catch((e: unknown) => live && setErr(errorText(t, e)));
    return () => {
      live = false;
    };
  }, [from, t]);
  const submit = async () => {
    if (!from || !to) return setErr(t('asg.hoPick'));
    if (from === to) return setErr(t('err.SAME_STAFF'));
    if (!reason.trim()) return setErr(t('staff.reasonRequired'));
    if (!ok) return setErr(t('staff.confirmRequired'));
    setBusy(true);
    setErr('');
    try {
      const r = await api<{ customers: number }>('/api/admin/customers/handover', { fromStaff: from, toStaff: to, reason: reason.trim() });
      const fromName = sales.find((s) => s.id === from)?.name ?? '';
      const toName = sales.find((s) => s.id === to)?.name ?? '';
      setFrom(undefined);
      setTo(undefined);
      setReason('');
      setOk(false);
      onDone(t('asg.hoDone', { from: fromName, to: toName, n: r.customers }));
    } catch (e) {
      setErr(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <section className="card" data-testid="handover-card">
      <h2>{t('asg.ho')}</h2>
      <p className="hint">{t('asg.hoHint')}</p>
      <div className="filters">
        <label className="field">
          <span className="field-label">{t('asg.hoFrom')}</span>
          <Select<number> aria-label={t('asg.hoFrom')} className="f-sel" value={from} onChange={setFrom} data-testid="ho-from"
            options={sales.map((s) => ({ value: s.id, label: s.status === 'ACTIVE' ? s.name : `${s.name}${t('asg.disabledMark')}` }))} />
        </label>
        <label className="field">
          <span className="field-label">{t('asg.hoTo')}</span>
          <Select<number> aria-label={t('asg.hoTo')} className="f-sel" value={to} onChange={setTo} data-testid="ho-to"
            options={sales.filter((s) => s.status === 'ACTIVE' && s.id !== from).map((s) => ({ value: s.id, label: s.name }))} />
        </label>
      </div>
      {from && <p data-testid="ho-count">{n === null ? '…' : t('asg.hoCount', { n })}</p>}
      <label className="field">
        <span className="field-label">{t('staff.reason')}</span>
        <Input.TextArea rows={2} aria-label={t('staff.reason')} count={REASON_COUNT} value={reason} onChange={(e) => setReason(e.target.value)} />
      </label>
      <Checkbox checked={ok} onChange={(e) => setOk(e.target.checked)}>{t('asg.hoCheck')}</Checkbox>
      {err && <Alert type="error" role="alert" message={err} style={{ marginTop: 8 }} data-testid="ho-error" />}
      <div style={{ marginTop: 8 }}>
        <Button danger type="primary" loading={busy} onClick={() => void submit()} data-testid="ho-submit">{t('asg.hoSubmit')}</Button>
      </div>
    </section>
  );
}
