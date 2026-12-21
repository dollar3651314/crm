import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Input, Skeleton, Space, Table, Tag, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api } from '../api';
import { LoadError } from './common';

/** GET /api/portal/ib/invites 一行（被邀请人打码；状态只有三种，不给驳回原因，AC-07-63） */
interface InviteRow {
  invitee: string;
  registeredAt: string;
  status: 'PENDING' | 'APPROVED' | 'REJECTED';
}

interface InvitePage {
  items: InviteRow[];
  next: string | null;
}

/** 邀请链接：门户地址 + /ri/邀请码（落地页 PromoLanding invite） */
export function inviteUrl(code: string, origin = window.location.origin) {
  return `${origin}/ri/${code}`;
}

const COLOR: Record<string, string> = { PENDING: 'gold', APPROVED: 'green', REJECTED: 'default' };

/**
 * IB 门户"邀请下级 IB"（第 5 批 B5-6；R-07-01、R-07-05）：邀请链接（复制）+ 邀请记录（被邀请人打码、注册时间、待审核 / 已成为下级 IB / 未通过）。
 * 只有 IB 能看到入口（导航按 /me 的 isIb）；直接打开网址的非 IB 看到"你还不是 IB"。
 */
export function InvitePage() {
  const { t } = useTranslation();
  const [code, setCode] = useState<string | null>(null);
  const [rows, setRows] = useState<(InviteRow & { k: number })[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [notIb, setNotIb] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [loading, setLoading] = useState(false);

  const load = useCallback(async () => {
    setError(null);
    try {
      const l = await api<{ inviteCode: string }>('/api/portal/ib/invite-link');
      const p = await api<InvitePage>('/api/portal/ib/invites?size=20');
      setCode(l.inviteCode);
      setRows(p.items.map((r, i) => ({ ...r, k: i })));
      setNext(p.next);
    } catch (e) {
      if (e instanceof ApiError && e.code === 'NOT_IB') setNotIb(true);
      else setError(e);
    }
  }, []);

  useEffect(() => { void load(); }, [load]);

  const more = async () => {
    if (!next) return;
    setLoading(true);
    try {
      const p = await api<InvitePage>(`/api/portal/ib/invites?size=20&after=${encodeURIComponent(next)}`);
      setRows((old) => [...old, ...p.items.map((r, i) => ({ ...r, k: old.length + i }))]);
      setNext(p.next);
    } catch (e) {
      setError(e);
    } finally {
      setLoading(false);
    }
  };

  if (notIb) return <Alert type="info" showIcon message={t('commission.notIb')} />;
  if (error) return <LoadError error={error} onRetry={() => void load()} />;
  if (code === null) return <Skeleton active />;

  const url = inviteUrl(code);
  const copy = () => {
    navigator.clipboard?.writeText(url).then(() => message.success(t('invite.copied')), () => {});
  };
  const cols = [
    { title: t('invite.invitee'), dataIndex: 'invitee', key: 'invitee' },
    { title: t('invite.registeredAt'), dataIndex: 'registeredAt', key: 'registeredAt', className: 'dl-nowrap' },
    { title: t('invite.status'), key: 'status', className: 'dl-nowrap', render: (_: unknown, r: InviteRow) => (
      <Tag color={COLOR[r.status]}>{t(`invite.statuses.${r.status}`, { defaultValue: r.status })}</Tag>
    ) },
  ];

  return (
    <>
      <h1>{t('invite.title')}</h1>
      <p className="muted">{t('invite.note')}</p>
      <Space.Compact style={{ width: '100%', maxWidth: 560, marginBottom: 16 }}>
        <Input readOnly value={url} aria-label={t('invite.link')} data-testid="invite-url" />
        <Button type="primary" onClick={copy}>{t('invite.copy')}</Button>
      </Space.Compact>
      <h2>{t('invite.records')}</h2>
      <Table<InviteRow & { k: number }> rowKey="k" size="small" dataSource={rows} columns={cols} pagination={false}
        scroll={{ x: true }} locale={{ emptyText: t('invite.empty') }} />
      {next && <Button style={{ marginTop: 12 }} onClick={() => void more()} loading={loading}>{t('commission.more')}</Button>}
    </>
  );
}
