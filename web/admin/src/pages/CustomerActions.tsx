import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Input, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { ReasonModal } from './StaffPage';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 第 6 批 B6-11b 客户档案的两张卡片（原型 内部后台.html 客户档案"银行和钱包地址""备注"两个标签；现在的档案页是一列卡片，照现有写法做成卡片）：
 * - {@link AddressCard}：出金钱包地址（KH-06，后端只给前 6 后 4，crm-scope-fix#1），有 KH-07 的每行有"停用…"（高危：二次确认 + 原因必填，原型 addrStop）；银行账户第一期没有（原型原文）。
 * - {@link NoteCard}：备注（KH-10），客户看不到；只能追加（原型 noteAdd）。
 */

interface AddressRow {
  /** 停用时传回去的那张出金单（后端不收地址原文） */
  ref: number;
  chain: string;
  address: string;
  firstUsedAt: string;
  blocked: boolean;
  blockedAt?: string;
}

export function AddressCard({ customerId, canBlock }: { customerId: number; canBlock: boolean }) {
  const { t } = useTranslation();
  const [rows, setRows] = useState<AddressRow[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [target, setTarget] = useState<AddressRow | null>(null);
  const [done, setDone] = useState('');
  const latest = useLatestRequest();
  const load = useCallback(async () => {
    const live = latest.begin();
    setLoading(true);
    setError('');
    try {
      const p = await api<{ items: AddressRow[] }>(`/api/admin/customers/${customerId}/withdraw-addresses`);
      if (!live()) return;
      setRows(p.items);
    } catch (e) {
      if (!live()) return;
      setError(errorText(t, e));
    } finally {
      if (live()) setLoading(false);
    }
  }, [customerId, t, latest]);
  useEffect(() => {
    void load();
  }, [load]);
  return (
    <div className="card cust-wide" data-testid="cust-address">
      <h2>{t('cust.b.addrTitle')}</h2>
      {done && <Alert type="success" showIcon message={done} />}
      {error && <Alert type="error" showIcon message={error} />}
      {!error && !loading && rows.length === 0 ? (
        <p className="hint">{t('cust.b.addrEmpty')}</p>
      ) : (
        !error && (
          <Table<AddressRow> size="small" rowKey={(r) => r.ref} loading={loading} dataSource={rows} pagination={false} scroll={{ x: 'max-content' }}
            columns={[
              { title: t('cust.b.chain'), dataIndex: 'chain' },
              { title: t('cust.b.address'), dataIndex: 'address', render: (v: string) => <span className="mono">{v}</span> },
              { title: t('cust.b.firstUsed'), dataIndex: 'firstUsedAt' },
              { title: t('cust.b.addrStatus'), key: 'st', render: (_: unknown, r) => (r.blocked ? <Tag color="red">{t('cust.b.blocked')}</Tag> : <Tag color="green">{t('cust.b.inUse')}</Tag>) },
              ...(canBlock
                ? [{ title: '', key: 'op', render: (_: unknown, r: AddressRow) => (!r.blocked ? <Button size="small" danger onClick={() => setTarget(r)} data-testid="addr-block">{t('cust.b.block')}</Button> : null) }]
                : []),
            ]} />
        )
      )}
      <h2 style={{ marginTop: 16 }}>{t('cust.b.bankTitle')}</h2>
      <p className="hint">{t('cust.b.bankNone')}</p>
      <ReasonModal open={!!target} title={t('cust.b.blockTitle')} warn={t('cust.b.blockWarn', { address: target?.address ?? '' })} okText={t('cust.b.blockOk')}
        onCancel={() => setTarget(null)}
        onOk={async (reason) => {
          await api(`/api/admin/customers/${customerId}/withdraw-addresses/block`, { ref: target?.ref, reason });
          setTarget(null);
          setDone(t('cust.b.blockDone'));
          await load();
        }} />
    </div>
  );
}

interface NoteRow {
  id: number;
  staffName: string;
  content: string;
  at: string;
}

export function NoteCard({ customerId }: { customerId: number }) {
  const { t } = useTranslation();
  const [items, setItems] = useState<NoteRow[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [error, setError] = useState('');
  const [text, setText] = useState('');
  const [busy, setBusy] = useState(false);
  const [saveError, setSaveError] = useState('');
  const latest = useLatestRequest();
  const load = useCallback(async (after: string | null) => {
    const live = after ? latest.join() : latest.begin();
    setError('');
    try {
      const p = await api<{ items: NoteRow[]; next: string | null }>(`/api/admin/customers/${customerId}/notes?size=20${after ? `&after=${encodeURIComponent(after)}` : ''}`);
      if (!live()) return;
      setItems((old) => (after ? [...old, ...p.items] : p.items));
      setNext(p.next);
    } catch (e) {
      if (!live()) return;
      setError(errorText(t, e));
    }
  }, [customerId, t, latest]);
  useEffect(() => {
    void load(null);
  }, [load]);
  const save = async () => {
    if (!text.trim()) return setSaveError(t('cust.b.noteRequired'));
    setBusy(true);
    setSaveError('');
    try {
      await api(`/api/admin/customers/${customerId}/notes`, { content: text.trim() });
      setText('');
      await load(null);
    } catch (e) {
      setSaveError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <div className="card cust-wide" data-testid="cust-note">
      <h2>{t('cust.b.noteTitle')}</h2>
      <p className="hint">{t('cust.b.noteHint')}</p>
      {error && <Alert type="error" showIcon message={error} />}
      {items.length === 0 && !error && <p className="hint">{t('cust.b.noteEmpty')}</p>}
      {items.map((n) => (
        <div key={n.id} className="note-row" data-testid="note-row">
          <div style={{ whiteSpace: 'pre-wrap' }}>{n.content}</div>
          <div className="subtle">{n.staffName} · {n.at}</div>
        </div>
      ))}
      {next && <Button onClick={() => void load(next)}>{t('cust.b.more')}</Button>}
      <label className="field" style={{ display: 'block', marginTop: 12 }}>
        <span>{t('cust.b.noteAdd')}</span>
        <Input.TextArea rows={2} maxLength={500} value={text} onChange={(e) => setText(e.target.value)} placeholder={t('cust.b.notePh')} data-testid="note-in" />
      </label>
      {saveError && <Alert type="error" showIcon message={saveError} />}
      <Button type="primary" loading={busy} disabled={busy} onClick={() => void save()} data-testid="note-save">{t('cust.b.noteSave')}</Button>
    </div>
  );
}

interface DisableInfo {
  status: string;
  verified: boolean;
  disabled: { at: string; actorName: string; reason: string | null } | null;
}

/**
 * 解禁（KH-12★，R-01-16；原型 custUnban，agents main 0a9adf0（#379））：打开时取禁用时间、经办人、原因和现在的认证结果，写出解禁后回到哪个状态；
 * 二次确认 + 原因必填（ReasonModal）；之前失效的会话不恢复、不通知客户。
 */
export function UnbanModal({ open, customerId, name, onCancel, onDone }: { open: boolean; customerId: number; name: string; onCancel: () => void; onDone: () => void }) {
  const { t } = useTranslation();
  const [info, setInfo] = useState<DisableInfo | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    if (!open) return;
    setInfo(null);
    setError('');
    // crm-latest-request#2：换了客户 / 关了再开时，上一次的回应后回来不写
    let live = true;
    api<DisableInfo>(`/api/admin/customers/${customerId}/disable-info`).then((v) => { if (live) setInfo(v); }, (e) => { if (live) setError(errorText(t, e)); });
    return () => { live = false; };
  }, [open, customerId, t]);
  const back = info ? t(info.verified ? 'cust.b.backVerified' : 'cust.b.backRegistered') : '';
  return (
    <ReasonModal open={open} danger={false} title={t('cust.b.unbanTitle')} warn={info ? t('cust.b.unbanWarn', { name, back }) : t('cust.b.unbanLoading')} okText={t('cust.b.unbanOk')}
      onCancel={onCancel}
      onOk={async (reason) => {
        await api(`/api/admin/customers/${customerId}/enable`, { reason });
        onDone();
      }}>
      {error && <Alert type="error" showIcon message={error} />}
      {info?.disabled && (
        <p className="subtle" data-testid="unban-info">{t('cust.b.unbanInfo', { at: info.disabled.at, by: info.disabled.actorName, reason: info.disabled.reason ?? '—' })}</p>
      )}
    </ReasonModal>
  );
}
