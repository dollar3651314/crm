import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Checkbox, Input, Modal, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { PageHead } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 「佣金与日结 › 跳过」（第 5 批 B5-5，FY-05 看、FY-07 重新计算；接口写死 GET /api/admin/commission/skipped-deals、
 * POST /api/admin/commission/deals/{deal}/recalc）。跳过·数据不完整的成交（R-11-19）：数据补好后点"重新计算"，
 * ★ 高危：二次确认 + 原因必填，算完进点的那天的日结单（AC-11-64）。后端只有真算完才回成功（B191），别的情况都按错误提示。
 */
interface Row {
  deal: number;
  login: number;
  symbol: string;
  lots: string;
  timeUtc: string;
  timeServer: string;
  serverOffset: number;
  dstHour: boolean;
  serverDay: string;
}

interface Page {
  items: Row[];
  total: number;
  size: number;
  next: string | null;
}

export function SkippedTab() {
  const { t } = useTranslation();
  const me = useMe();
  const [draft, setDraft] = useState('');
  const [login, setLogin] = useState('');
  const [rows, setRows] = useState<Row[]>([]);
  const [total, setTotal] = useState(0);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [target, setTarget] = useState<Row | null>(null);
  const [reason, setReason] = useState('');
  const [confirm, setConfirm] = useState(false);
  const [saving, setSaving] = useState(false);
  const [formError, setFormError] = useState('');
  const canView = can(me, 'FY-05');
  const canRecalc = can(me, 'FY-07');

  const latest = useLatestRequest();
  const load = useCallback(async (after?: string) => {
    if (!canView) return;
    const live = after ? latest.join() : latest.begin();
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams();
      qs.set('size', '20');
      if (after) qs.set('after', after);
      if (login.trim()) qs.set('login', login.trim());
      const p = await api<Page>(`/api/admin/commission/skipped-deals?${qs.toString()}`);
      if (!live()) return;
      setRows((old) => (after ? [...old, ...p.items] : p.items));
      setTotal(p.total);
      setNext(p.next);
    } catch (e) {
      if (!live()) return;
      setError(errorText(t, e));
    } finally {
      if (live()) setLoading(false);
    }
  }, [canView, login, t, latest]);

  useEffect(() => { void load(); }, [load]);

  if (!canView) return <Alert type="error" showIcon message={t('err.FORBIDDEN')} />;

  const open = (r: Row) => {
    setTarget(r);
    setReason('');
    setConfirm(false);
    setFormError('');
  };

  const submit = async () => {
    if (!target) return;
    if (!reason.trim()) return setFormError(t('skip.reasonRequired'));
    if (!confirm) return setFormError(t('skip.confirmRequired'));
    setSaving(true);
    setFormError('');
    try {
      await api(`/api/admin/commission/deals/${target.deal}/recalc`, { reason: reason.trim(), confirm: true });
      setDone(t('skip.done', { deal: target.deal }));
      setTarget(null);
      void load();
    } catch (e) {
      setFormError(errorText(t, e));
    } finally {
      setSaving(false);
    }
  };

  const cols = [
    { title: t('comm.time'), key: 'time', className: 'dl-nowrap', render: (_: unknown, r: Row) => (
      <span>
        {r.timeUtc.replace('T', ' ')}
        {r.dstHour && <Tag style={{ marginLeft: 4 }}>{t('comm.dstGmt', { time: r.timeServer.replace('T', ' '), gmt: r.serverOffset })}</Tag>}
      </span>
    ) },
    { title: t('comm.deal'), dataIndex: 'deal', key: 'deal', className: 'dl-nowrap' },
    { title: t('comm.login'), dataIndex: 'login', key: 'login', className: 'dl-nowrap' },
    { title: t('comm.symbol'), dataIndex: 'symbol', key: 'symbol' },
    { title: t('comm.lots'), dataIndex: 'lots', key: 'lots', className: 'num dl-nowrap' },
    { title: t('comm.serverDay'), dataIndex: 'serverDay', key: 'serverDay', className: 'dl-nowrap' },
    { title: t('comm.status'), key: 'status', className: 'dl-nowrap', render: () => <Tag color="red">{t('skip.status')}</Tag> },
    { title: t('skip.action'), key: 'action', className: 'dl-nowrap', render: (_: unknown, r: Row) => (canRecalc
      ? <Button size="small" onClick={() => open(r)} data-testid={`recalc-${r.deal}`}>{t('skip.recalc')}</Button>
      : <span className="muted">{t('skip.noPerm')}</span>) },
  ];

  return (
    <>
      <PageHead><h1>{t('skip.title')}</h1></PageHead>
      <p className="muted">{t('skip.sub')}</p>
      {error && <Alert type="error" showIcon message={error} />}
      {done && <Alert type="success" showIcon message={done} closable onClose={() => setDone('')} />}
      <Space style={{ marginBottom: 12 }} wrap>
        <Input aria-label={t('comm.login')} placeholder={t('comm.login')} style={{ width: 150 }} value={draft}
          onChange={(e) => setDraft(e.target.value)} onPressEnter={() => setLogin(draft)} />
        <Button type="primary" onClick={() => setLogin(draft)}>{t('comm.search')}</Button>
        <Button onClick={() => { setDraft(''); setLogin(''); }}>{t('comm.reset')}</Button>
      </Space>
      <Table<Row> rowKey="deal" size="small" loading={loading} dataSource={rows} columns={cols} pagination={false} scroll={{ x: true }}
        locale={{ emptyText: t('skip.empty') }} />
      <div className="dl-foot">
        <span>{t('comm.total', { n: total })}</span>
        {next && <Button onClick={() => void load(next)} loading={loading} disabled={loading}>{t('comm.more')}</Button>}
      </div>
      <Modal open={target !== null} title={t('skip.modalTitle', { deal: target?.deal ?? '' })} onCancel={() => setTarget(null)} onOk={() => void submit()}
        okText={t('skip.recalc')} okButtonProps={{ danger: true, loading: saving, disabled: saving }} destroyOnHidden>
        <p>{t('skip.modalBody')}</p>
        <Input.TextArea aria-label={t('skip.reason')} placeholder={t('skip.reason')} maxLength={200} value={reason} onChange={(e) => setReason(e.target.value)} />
        <Checkbox style={{ marginTop: 8 }} checked={confirm} onChange={(e) => setConfirm(e.target.checked)}>{t('skip.confirm')}</Checkbox>
        {formError && <Alert style={{ marginTop: 8 }} type="error" showIcon message={formError} />}
      </Modal>
    </>
  );
}
