import { useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { Alert, Button } from 'antd';
import { useTranslation } from 'react-i18next';
import { can, useMe, type Me } from '../auth/me';
import { DataList, type DataListHandle, type FilterDef, type ListState } from '../components/DataList';
import { NoPermission } from './StaffPage';
import { FollowUpModal, SalesCell, at, type CustomerRow } from './CustomerPage';
import { PageHead } from '../components/PageHead';

/**
 * 销售跟进（原型 v6 follow 页；说明书 12 的 R-12-02）：看这一页要 XS-02。按数据范围列客户（销售只看名下），每行最近一次跟进的内容和时间，可筛"有跟进 / 没有跟进"，
 * 每行"写跟进"（只追加、不能删；跟进记录在客户档案里也看得到）。
 * 原型里的"下次提醒""已超时 / 今天到期"统计和状态，后端跟进记录这一批没有提醒时间，这次不做（PR 里列了；AC-12-01、AC-12-63 仍标一半 / 没覆盖）。
 */
export function FollowPage() {
  const me = useMe();
  if (!can(me, 'XS-02')) return <NoPermission />;
  return <Follow me={me} />;
}

interface Filters extends ListState {
  q: string;
  fu?: string;
}
const DEFAULTS: Filters = { q: '', sort: 'desc', size: 10 };
const CLEARED: Partial<Filters> = { q: '', fu: undefined };

function Follow({ me }: { me: Me | null }) {
  const { t } = useTranslation();
  const all = !!me?.superAdmin || me?.dataScope === 'ALL';
  const [total, setTotal] = useState(0);
  const [writing, setWriting] = useState<CustomerRow | null>(null);
  const [done, setDone] = useState('');
  const ref = useRef<DataListHandle | null>(null);
  const url = (f: Filters, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    if (f.fu) ps.set('hasFollowUp', f.fu);
    if (f.q.trim()) ps.set('q', f.q.trim());
    if (after) ps.set('after', after);
    return `/api/admin/customers?${ps}`;
  };
  const filters: FilterDef<Filters>[] = [
    { kind: 'search', key: 'q', label: t('cust.search') },
    { kind: 'select', key: 'fu', label: t('fu.has'), testId: 'f-fu', options: [{ value: 'true', label: t('fu.yes') }, { value: 'false', label: t('fu.no') }] },
  ];
  const btn = (r: CustomerRow) => (
    <Button size="small" type="primary" onClick={(e) => { e.stopPropagation(); setWriting(r); }} data-testid={`fu-write-${r.id}`}>{t('cust.fuAdd')}</Button>
  );
  return (
    <>
      <PageHead className="ph">
        <h1>{all ? t('menu.follow') : t('fu.titleOwn')}</h1>
      </PageHead>
      <p className="hint">{t('fu.sub')}</p>
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      <DataList<CustomerRow, object, Filters>
        id="follow"
        url={url}
        defaults={DEFAULTS}
        cleared={CLEARED}
        filters={filters}
        scoped={!all}
        handle={ref}
        rowKey={(r) => r.id}
        onData={(d) => setTotal(d.total)}
        kpis={() => [{ k: t('fu.kpi'), v: total, id: 'total' }]}
        empty={{ title: t('fu.empty'), desc: t('fu.emptyD') }}
        card={{
          testId: 'fu-card',
          render: (r) => (
            <>
              <div><Link className="dl-card-title" to={`/customers/${r.id}`}>{r.name || r.customerNo}</Link> <span className="subtle mono">{r.customerNo}</span></div>
              <div>{r.lastFollowUp ? <span className="fu-last">{r.lastFollowUp}</span> : <span className="subtle">{t('fu.never')}</span>}</div>
              <div className="subtle">{r.lastFollowUpAt ? at(r.lastFollowUpAt) : ''}</div>
              <div>{btn(r)}</div>
            </>
          ),
        }}
        columns={[
          { title: t('cust.col.customer'), key: 'c', render: (_: unknown, r) => <div><Link to={`/customers/${r.id}`}><b>{r.name || r.customerNo}</b></Link><div className="subtle mono">{r.customerNo}</div></div> },
          { title: t('cust.col.sales'), key: 's', render: (_: unknown, r) => <SalesCell r={r} /> },
          { title: t('fu.last'), dataIndex: 'lastFollowUp', render: (v: string | null) => (v ? <span className="fu-last" data-testid="fu-last">{v}</span> : <span className="subtle">{t('fu.never')}</span>) },
          { title: t('fu.lastAt'), dataIndex: 'lastFollowUpAt', className: 'dl-nowrap', render: (v: string | null) => at(v) },
          { title: '', key: 'act', render: (_: unknown, r) => btn(r) },
        ]}
      />
      {writing && (
        <FollowUpModal open customer={writing} onClose={() => setWriting(null)}
          onSaved={() => { setDone(t('cust.fuDone')); setWriting(null); ref.current?.reload(); }} />
      )}
    </>
  );
}
