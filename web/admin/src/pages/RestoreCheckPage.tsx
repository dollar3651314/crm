import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Card, Form, Input, Modal, Space, Table, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { ApiError, api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { at } from './CustomerPage';
import { RestoreOrphanCard } from './RestoreOrphanCard';
import { PageHead } from '../components/PageHead';

/**
 * 资金管理 › 恢复核对（第 7 批 B7-3，R-43-02、R-43-03；原型"恢复核对"标签）：看、下结论都要 ZJ-06。
 * 上面是确认清单（几类各多少张、核了多少张），下面是待财务确认的出金（恢复前状态、最后发出、门槛、恢复后收到的 TopUP 回调，三种结论）、
 * 恢复后标了待核对的审批中出金 / 调账 / 划转、已通过·等执行的调账 / 提佣（标已核对）。资金分支（能不能标再发、是不是审核中）由后端算好，页面只照着显示。
 */
interface Callback { at: string; status: string | null; txid: string | null; reason: string | null; held: boolean }
interface Check { verdict: string; topupRef: string | null; txHash: string | null; note: string | null; prevStatus: string; checkedAt: string | null; staffName: string; at: string }
interface WdRow {
  id: number; txNo: string; customerNo: string | null; customerName: string | null; amount: string; chain: string; addressMasked: string;
  status: string; prevStatus: string | null; payoutNo: string | null; payoutState: string | null; lastSentAt: string | null; gateAt: string;
  canResend: boolean; reviewing: boolean; suspendReasons: string[]; callbacks: Callback[]; check: Check | null;
  failedBlockedReason: string | null;
  /** #327 审查 🟡4：原因码（funds.refundBlocked.<码>）和对账差异号；没有码的旧后端照显示 failedBlockedReason */
  failedBlockedCode?: string | null; failedBlockedDiff?: number | null;
}
interface OtherRow {
  id: number; txNo: string; type: string; status: string; frozenFailed: boolean; customerNo: string | null; customerName: string | null;
  amount: string; createdAt: string; check: Check | null;
}
interface Count { total: number; checked: number }
interface PageData {
  present: boolean; pending?: boolean; restoredAt?: string; restorePoint?: string; serverNow?: string;
  withdrawals?: WdRow[]; marked?: OtherRow[]; waiting?: OtherRow[];
  counts?: { withdrawals: Count; marked: Count; waiting: Count };
}
type Verdict = 'PAID' | 'FAILED' | 'RESEND';

const URL = '/api/admin/funds/restore-check';

export function RestoreCheckPage() {
  const { t, i18n } = useTranslation();
  const me = useMe();
  const canView = can(me, 'ZJ-06');
  const [data, setData] = useState<PageData | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [verdictFor, setVerdictFor] = useState<{ row: WdRow; verdict: Verdict } | null>(null);
  const [checkFor, setCheckFor] = useState<OtherRow | null>(null);
  const [form] = Form.useForm();
  const [checkNote, setCheckNote] = useState('');
  const [modalError, setModalError] = useState('');

  /** 本页的错误码先找本页的说明（STATE_CHANGED 全局那条写的是员工），没有再用全局 */
  const errText = useCallback((e: unknown) => {
    if (e instanceof ApiError && i18n.exists(`restoreCheck.err.${e.code}`)) return t(`restoreCheck.err.${e.code}`, { ...e.extra });
    return errorText(t, e);
  }, [t, i18n]);

  const load = useCallback(async () => {
    if (!canView) return;
    setError('');
    try { setData(await api<PageData>(URL)); } catch (e) { setError(errText(e)); }
  }, [canView, errText]);
  useEffect(() => { void load(); }, [load]);

  if (!canView) return <Alert type="warning" showIcon message={t('restoreCheck.noPerm')} />;

  const openVerdict = (row: WdRow, verdict: Verdict) => {
    setModalError('');
    form.setFieldsValue({ topupRef: '', checkedAt: (data?.serverNow ?? '').replace('T', ' ').slice(0, 16), txHash: '', note: '' });
    setVerdictFor({ row, verdict });
  };

  const submitVerdict = async () => {
    if (!verdictFor) return;
    let v: { topupRef: string; checkedAt: string; txHash?: string; note?: string };
    try { v = await form.validateFields(); } catch { return; } // 必填没填：表单项下面已经写了原因
    setBusy(true); setModalError('');
    try {
      const p = await api<PageData>(`/api/admin/funds/restore-check/withdrawals/${verdictFor.row.id}/verdict`, {
        verdict: verdictFor.verdict, topupRef: v.topupRef, checkedAt: v.checkedAt, txHash: v.txHash || null, note: v.note || null,
      });
      setData(p); setVerdictFor(null);
    } catch (e) { setModalError(errText(e)); } finally { setBusy(false); }
  };

  const submitCheck = async () => {
    if (!checkFor) return;
    if (!checkNote.trim()) return setModalError(t('restoreCheck.noteRequired'));
    setBusy(true); setModalError('');
    try {
      const p = await api<PageData>(`/api/admin/funds/restore-check/items/${checkFor.id}/checked`, { note: checkNote.trim() });
      setData(p); setCheckFor(null); setCheckNote('');
    } catch (e) { setModalError(errText(e)); } finally { setBusy(false); }
  };

  const verdictTag = (c: Check | null) => (c ? (
    <Space direction="vertical" size={0}>
      <Tag color={c.verdict === 'FAILED' ? 'orange' : 'green'}>{t(`restoreCheck.verdict.${c.verdict}`)}</Tag>
      <Typography.Text type="secondary" style={{ fontSize: 12 }}>{c.staffName} · {at(c.at)}{c.topupRef ? ` · ${c.topupRef}` : ''}</Typography.Text>
    </Space>
  ) : null);

  const status = (s: string | null) => (s ? t(`funds.wdStatus.${s}`, { defaultValue: t(`funds.adjStatus.${s}`, { defaultValue: s }) }) : '—');
  const cust = (r: { customerNo: string | null; customerName: string | null }) => `${r.customerNo ?? '—'}${r.customerName ? ` · ${r.customerName}` : ''}`;

  const wdColumns = [
    { title: t('funds.txNo'), dataIndex: 'txNo', key: 'txNo' },
    { title: t('funds.customer'), key: 'cust', render: (_: unknown, r: WdRow) => cust(r) },
    { title: t('funds.amount'), dataIndex: 'amount', key: 'amount' },
    { title: t('funds.address'), key: 'addr', render: (_: unknown, r: WdRow) => `${r.chain} ${r.addressMasked}` },
    { title: t('restoreCheck.prev'), key: 'prev', render: (_: unknown, r: WdRow) => (
      <Space direction="vertical" size={0}>
        <span>{status(r.prevStatus)}</span>
        {r.suspendReasons.length > 0 && <Tag color="red">{t('restoreCheck.suspended', { reasons: r.suspendReasons.join('、') })}</Tag>}
      </Space>
    ) },
    { title: t('restoreCheck.sentGate'), key: 'gate', render: (_: unknown, r: WdRow) => (
      <Space direction="vertical" size={0}>
        <span>{t('restoreCheck.lastSent')}：{r.lastSentAt ? at(r.lastSentAt) : t('restoreCheck.neverSent')}</span>
        <span>{t('restoreCheck.gate')}：{at(r.gateAt)}</span>
      </Space>
    ) },
    { title: t('restoreCheck.callbacks'), key: 'cb', render: (_: unknown, r: WdRow) => (r.callbacks.length === 0 ? t('restoreCheck.noCallback') : (
      <Space direction="vertical" size={0}>
        {r.callbacks.map((c, i) => (
          <span key={i}>{at(c.at)} {c.status ?? '—'}{c.txid ? ` ${c.txid}` : ''}{c.reason ? `（${c.reason}）` : ''}</span>
        ))}
      </Space>
    )) },
    { title: t('restoreCheck.verdictCol'), key: 'act', render: (_: unknown, r: WdRow) => (r.check ? verdictTag(r.check) : (
      <Space direction="vertical" size={4}>
        {r.reviewing && <Tag color="gold">{t('restoreCheck.reviewing')}</Tag>}
        {r.failedBlockedReason && (
          <Typography.Text type="danger" data-testid={`failed-blocked-${r.id}`}>{t('restoreCheck.failedBlocked', { reason: r.failedBlockedCode ? t(`funds.refundBlocked.${r.failedBlockedCode}`, { diff: r.failedBlockedDiff ?? '', defaultValue: r.failedBlockedReason ?? '' }) : r.failedBlockedReason })}</Typography.Text>
        )}
        <Space wrap>
          <Button size="small" disabled={r.reviewing} onClick={() => openVerdict(r, 'PAID')}>{t('restoreCheck.btn.PAID')}</Button>
          <Button size="small" disabled={r.reviewing || !!r.failedBlockedReason} onClick={() => openVerdict(r, 'FAILED')}>{t('restoreCheck.btn.FAILED')}</Button>
          <Button size="small" disabled={r.reviewing || !r.canResend} title={r.canResend ? undefined : t('restoreCheck.beforeGate', { at: at(r.gateAt) })}
            onClick={() => openVerdict(r, 'RESEND')}>{t('restoreCheck.btn.RESEND')}</Button>
        </Space>
      </Space>
    )) },
  ];

  const otherColumns = [
    { title: t('funds.txNo'), dataIndex: 'txNo', key: 'txNo' },
    { title: t('funds.typeLabel'), key: 'type', render: (_: unknown, r: OtherRow) => t(`restoreCheck.type.${r.type}`, { defaultValue: r.type }) },
    { title: t('funds.customer'), key: 'cust', render: (_: unknown, r: OtherRow) => cust(r) },
    { title: t('funds.amount'), dataIndex: 'amount', key: 'amount' },
    { title: t('funds.statusLabel'), key: 'status', render: (_: unknown, r: OtherRow) => (
      <Space size={4} wrap>
        <span>{status(r.status)}</span>
        {r.frozenFailed && <Tag color="red">{t('restoreCheck.frozenFailed')}</Tag>}
      </Space>
    ) },
    { title: t('restoreCheck.verdictCol'), key: 'act', render: (_: unknown, r: OtherRow) => (r.check ? verdictTag(r.check) : (
      <Space wrap>
        <Button size="small" onClick={() => { setModalError(''); setCheckNote(''); setCheckFor(r); }}>{t('restoreCheck.markChecked')}</Button>
        <Link to="/funds">{t('restoreCheck.toAdjust')}</Link>
      </Space>
    )) },
  ];

  const c = data?.counts;
  const left = c ? (c.withdrawals.total - c.withdrawals.checked) + (c.marked.total - c.marked.checked) + (c.waiting.total - c.waiting.checked) : 0;

  return (
    <>
      <PageHead><h1>{t('restoreCheck.title')}</h1></PageHead>
      <p><Link to="/funds">{t('recon.back')}</Link></p>
      {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 12 }} />}
      {data && !data.present && <Alert type="info" showIcon message={t('restoreCheck.none')} />}
      {data?.present && c && (
        <>
          <Card title={<span data-testid="restore-check-list">{t('restoreCheck.listTitle')}</span>} style={{ marginBottom: 16 }}>
            <p>{t('restoreCheck.restored', { at: at(data.restoredAt ?? null), point: at(data.restorePoint ?? null) })}</p>
            <Table rowKey="k" size="small" pagination={false} scroll={{ x: true }}
              dataSource={(['withdrawals', 'marked', 'waiting'] as const).map((k) => ({ k, ...c[k] }))}
              columns={[
                { title: t('restoreCheck.group'), key: 'g', render: (_: unknown, r: { k: string }) => t(`restoreCheck.groupName.${r.k}`) },
                { title: t('restoreCheck.total'), dataIndex: 'total', key: 'total' },
                { title: t('restoreCheck.checked'), dataIndex: 'checked', key: 'checked' },
              ]} />
            {left === 0
              ? <Alert type="success" showIcon style={{ marginTop: 12 }} message={t('restoreCheck.allDone')} data-testid="restore-all-done" />
              : <Alert type="warning" showIcon style={{ marginTop: 12 }} message={t('restoreCheck.left', { n: left })} />}
            <Typography.Paragraph type="secondary" style={{ marginTop: 8 }}>{t('restoreCheck.gateNote')}</Typography.Paragraph>
          </Card>
          <RestoreOrphanCard />
          <Card title={t('restoreCheck.wdTitle')} style={{ marginBottom: 16 }}>
            <Table<WdRow> rowKey="id" size="small" pagination={false} scroll={{ x: true }} dataSource={data.withdrawals ?? []} columns={wdColumns}
              locale={{ emptyText: t('restoreCheck.empty') }} />
          </Card>
          <Card title={t('restoreCheck.markedTitle')} style={{ marginBottom: 16 }}>
            <Table<OtherRow> rowKey="id" size="small" pagination={false} scroll={{ x: true }} dataSource={data.marked ?? []} columns={otherColumns}
              locale={{ emptyText: t('restoreCheck.empty') }} />
          </Card>
          <Card title={t('restoreCheck.waitingTitle')}>
            <Table<OtherRow> rowKey="id" size="small" pagination={false} scroll={{ x: true }} dataSource={data.waiting ?? []} columns={otherColumns}
              locale={{ emptyText: t('restoreCheck.empty') }} />
          </Card>
        </>
      )}
      <Modal open={!!verdictFor} title={verdictFor ? t('restoreCheck.modalTitle', { verdict: t(`restoreCheck.btn.${verdictFor.verdict}`), no: verdictFor.row.txNo }) : ''}
        okText={t('restoreCheck.submit')} onOk={() => void submitVerdict()} confirmLoading={busy} onCancel={() => setVerdictFor(null)} destroyOnHidden>
        <Alert type="warning" showIcon message={t('restoreCheck.auditNote')} style={{ marginBottom: 12 }} />
        {modalError && <Alert type="error" showIcon message={modalError} style={{ marginBottom: 12 }} />}
        <Form form={form} layout="vertical">
          <Form.Item name="topupRef" label={t('restoreCheck.topupRef')} rules={[{ required: true, whitespace: true, message: t('restoreCheck.topupRefRequired') }]}>
            <Input maxLength={200} />
          </Form.Item>
          <Form.Item name="checkedAt" label={t('restoreCheck.checkedAt')} rules={[{ required: true, message: t('restoreCheck.checkedAtRequired') }]}>
            <Input placeholder="2026-12-23 12:00" />
          </Form.Item>
          {verdictFor?.verdict === 'PAID' && (
            <Form.Item name="txHash" label={t('restoreCheck.txHash')} rules={[{ required: true, whitespace: true, message: t('restoreCheck.txHashRequired') }]}>
              <Input maxLength={128} />
            </Form.Item>
          )}
          <Form.Item name="note" label={t('restoreCheck.note')}>
            <Input.TextArea maxLength={500} rows={2} />
          </Form.Item>
        </Form>
      </Modal>
      <Modal open={!!checkFor} title={checkFor ? t('restoreCheck.markTitle', { no: checkFor.txNo }) : ''} okText={t('restoreCheck.submit')}
        onOk={() => void submitCheck()} confirmLoading={busy} onCancel={() => setCheckFor(null)} destroyOnHidden>
        <Alert type="warning" showIcon message={t('restoreCheck.auditNote')} style={{ marginBottom: 12 }} />
        {modalError && <Alert type="error" showIcon message={modalError} style={{ marginBottom: 12 }} />}
        <Input.TextArea aria-label={t('restoreCheck.note')} placeholder={t('restoreCheck.markPlaceholder')} maxLength={500} rows={3}
          value={checkNote} onChange={(e) => setCheckNote(e.target.value)} />
      </Modal>
    </>
  );
}
