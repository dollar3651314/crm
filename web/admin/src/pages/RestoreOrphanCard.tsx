import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Card, Space, Table, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { api, errorText } from '../api';
import { at } from './CustomerPage';

/**
 * 恢复核对页上的"恢复后孤儿差异"块（第 7 批 B7-5，R-43-08；ZJ-06 同恢复核对页）：
 * 导入 TopUP 付款清单（CSV 原文发给后端，后端比对、记差异、加限制）、比对到账、比对 MT5 成交（B7-5 ②：只读夜间链整天补拉的结果，
 * 没拉完的天列出来，今天的要等明天夜间链跑完再比）；下面是孤儿差异（挡不挡确认由后端算好）和最近的导入。
 * 处理（领取、扣回、补单、附记录标已处理）在差异页做，这里只放链接。
 */
interface Diff {
  id: number; type: string; refNo: string; status: string; customerNo: string | null; amount: string | null; detail: string; foundAt: string;
  seenCount: number; adjustmentNo: string | null; adjustmentStatus: string | null; blocking: boolean;
}
interface Import { id: number; fileName: string; rows: number; inWindow: number; orphansNew: number; orphansSeen: number; staffName: string; at: string }
interface OrphanPage {
  present: boolean; windowFrom?: string;
  summary?: { total: number; done: number; waitingAdjustment: number; unsettled: number };
  diffs?: Diff[]; imports?: Import[];
}
interface ImportRes { rows: number; inWindow: number; orphansNew: number; orphansSeen: number; page: OrphanPage }
interface ScanRes { orphansNew: number; orphansSeen: number; incompleteDays: string[]; complete: boolean; page: OrphanPage }

const URL = '/api/admin/funds/restore-check/orphans';
const MAX_BYTES = 2 * 1024 * 1024;

/** 读文件原文（UTF-8）。用 FileReader：各浏览器、测试环境都有 */
function readText(f: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const r = new FileReader();
    r.onload = () => resolve(String(r.result ?? ''));
    r.onerror = () => reject(r.error ?? new Error('read failed'));
    r.readAsText(f, 'utf-8');
  });
}

export function RestoreOrphanCard() {
  const { t } = useTranslation();
  const [data, setData] = useState<OrphanPage | null>(null);
  const [error, setError] = useState('');
  const [note, setNote] = useState('');
  const [warn, setWarn] = useState('');
  const [busy, setBusy] = useState(false);

  const load = useCallback(async () => {
    setError('');
    try { setData(await api<OrphanPage>(URL)); } catch (e) { setError(errorText(t, e, 'funds')); }
  }, [t]);
  useEffect(() => { void load(); }, [load]);

  const onFile = async (f: File | undefined) => {
    if (!f) return;
    setError(''); setNote(''); setWarn('');
    if (f.size > MAX_BYTES) { setError(t('err.IMPORT_TOO_LARGE')); return; }
    setBusy(true);
    try {
      const r = await api<ImportRes>(`${URL}/import`, { fileName: f.name, content: await readText(f) });
      setData(r.page);
      setNote(t('restoreCheck.orphan.imported', { rows: r.rows, inWindow: r.inWindow, new: r.orphansNew, seen: r.orphansSeen }));
    } catch (e) { setError(errorText(t, e, 'funds')); } finally { setBusy(false); }
  };

  const scan = async (kind: 'arrivals' | 'deals') => {
    setError(''); setNote(''); setWarn('');
    setBusy(true);
    try {
      const r = await api<ScanRes>(`${URL}/scan-${kind}`, {});
      setData(r.page);
      if (kind === 'arrivals') {
        setNote(t('restoreCheck.orphan.scanned', { new: r.orphansNew, seen: r.orphansSeen }));
        if (!r.complete) setWarn(t('restoreCheck.orphan.scanIncomplete', { days: r.incompleteDays.join('、') }));
      } else {
        setNote(t('restoreCheck.orphan.dealsScanned', { new: r.orphansNew, seen: r.orphansSeen }));
        if (!r.complete) setWarn(t('restoreCheck.orphan.dealsIncomplete', { days: r.incompleteDays.join('、') }));
      }
    } catch (e) { setError(errorText(t, e, 'funds')); } finally { setBusy(false); }
  };

  if (data && !data.present) return null;
  const s = data?.summary;

  return (
    <Card title={<span data-testid="restore-orphans">{t('restoreCheck.orphan.title')}</span>} style={{ marginBottom: 16 }}>
      {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 12 }} />}
      {note && <Alert type="info" showIcon message={note} style={{ marginBottom: 12 }} data-testid="orphan-note" />}
      {warn && <Alert type="warning" showIcon message={warn} style={{ marginBottom: 12 }} />}
      {data?.windowFrom && <p>{t('restoreCheck.orphan.window', { from: at(data.windowFrom) })}</p>}
      {s && (
        <>
          <p data-testid="orphan-summary">{t('restoreCheck.orphan.summary', { total: s.total, done: s.done, waiting: s.waitingAdjustment, unsettled: s.unsettled })}</p>
          {s.unsettled === 0
            ? <Alert type="success" showIcon message={t('restoreCheck.orphan.allSettled')} style={{ marginBottom: 12 }} />
            : <Alert type="warning" showIcon message={t('restoreCheck.orphan.notSettled', { n: s.unsettled })} style={{ marginBottom: 12 }} />}
        </>
      )}
      <Space wrap style={{ marginBottom: 8 }}>
        <label>
          <span className="ant-btn ant-btn-default">{t('restoreCheck.orphan.importBtn')}</span>
          <input type="file" data-testid="orphan-file" disabled={busy} style={{ display: 'none' }}
            aria-label={t('restoreCheck.orphan.importBtn')}
            onChange={(e) => { const f = e.target.files?.[0]; e.target.value = ''; void onFile(f); }} />
        </label>
        <Button onClick={() => void scan('arrivals')} loading={busy} disabled={busy} data-testid="orphan-scan">{t('restoreCheck.orphan.scanBtn')}</Button>
        <Button onClick={() => void scan('deals')} loading={busy} disabled={busy} data-testid="orphan-scan-deals">{t('restoreCheck.orphan.dealsBtn')}</Button>
      </Space>
      <Typography.Paragraph type="secondary">{t('restoreCheck.orphan.importHint')}</Typography.Paragraph>
      <Table<Diff> rowKey="id" size="small" pagination={false} scroll={{ x: true }} dataSource={data?.diffs ?? []}
        locale={{ emptyText: t('restoreCheck.orphan.empty') }}
        columns={[
          { title: t('restoreCheck.orphan.colType'), key: 'type', render: (_: unknown, r: Diff) => t(`recon.type.${r.type}`) },
          { title: t('restoreCheck.orphan.colRef'), dataIndex: 'refNo', key: 'ref' },
          { title: t('restoreCheck.orphan.colCustomer'), key: 'c', render: (_: unknown, r: Diff) => r.customerNo ?? <Tag color="red">{t('restoreCheck.orphan.noCustomer')}</Tag> },
          { title: t('restoreCheck.orphan.colAmount'), dataIndex: 'amount', key: 'amount' },
          { title: t('restoreCheck.orphan.colStatus'), key: 'st', render: (_: unknown, r: Diff) => (
            <Space wrap>
              <span>{t(`recon.status.${r.status}`)}</span>
              {r.blocking && <Tag color="orange" data-testid={`orphan-blocking-${r.id}`}>{t('restoreCheck.orphan.blocking')}</Tag>}
            </Space>
          ) },
          { title: t('restoreCheck.orphan.colAdj'), key: 'adj', render: (_: unknown, r: Diff) => (r.adjustmentNo ? `${r.adjustmentNo}（${r.adjustmentStatus ?? ''}）` : '') },
          { title: '', key: 'go', render: () => <Link to="/funds/recon">{t('restoreCheck.orphan.toDiffs')}</Link> },
        ]} />
      {(data?.imports?.length ?? 0) > 0 && (
        <>
          <Typography.Title level={5} style={{ marginTop: 16 }}>{t('restoreCheck.orphan.imports')}</Typography.Title>
          <ul>
            {data?.imports?.map((i) => (
              <li key={i.id}>{at(i.at)} · {i.staffName} · {i.fileName} · {t('restoreCheck.orphan.imported', { rows: i.rows, inWindow: i.inWindow, new: i.orphansNew, seen: i.orphansSeen })}</li>
            ))}
          </ul>
        </>
      )}
    </Card>
  );
}
