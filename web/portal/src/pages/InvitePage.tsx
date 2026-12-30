import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Input, QRCode, Skeleton, Space, Table, Tag, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { ApiError, api } from '../api';
import { LoadError } from './common';
import { PageHead } from '../components/PageHead';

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

/** 客户注册链接：门户地址 + /r/推广码（落地页 PromoLanding；注册后归到这个 IB 名下） */
export function promoUrl(code: string, origin = window.location.origin) {
  return `${origin}/r/${code}`;
}

/** 一张链接卡片：标题、二维码、链接（只读）+ 复制、说明 */
function LinkCard({ id, title, url, code, note }: { id: string; title: string; url: string; code?: string; note: string }) {
  const { t } = useTranslation();
  const copy = () => {
    navigator.clipboard?.writeText(url).then(() => message.success(t('invite.copied')), () => {});
  };
  return (
    <section className="card link-card" data-testid={`${id}-card`}>
      <h2>{title}</h2>
      <div className="link-card-row">
        <QRCode value={url} type="svg" size={128} bordered={false} data-testid={`${id}-qr`} aria-label={t('invite.qr', { title })} />
        <div className="link-card-body">
          <Space.Compact style={{ width: '100%' }}>
            <Input readOnly value={url} aria-label={title} data-testid={`${id}-url`} />
            <Button type="primary" onClick={copy} data-testid={`${id}-copy`}>{t('invite.copy')}</Button>
          </Space.Compact>
          {code && <p className="link-card-code">{t('invite.promoCode')}：<b className="mono" data-testid={`${id}-code`}>{code}</b></p>}
          <p className="muted">{note}</p>
        </div>
      </div>
    </section>
  );
}

const COLOR: Record<string, string> = { PENDING: 'gold', APPROVED: 'green', REJECTED: 'default' };

/**
 * IB 门户「推广链接」（原型 iblinks；第 5 批 B5-6 的"邀请下级 IB"，crm-funds-list#1 补上客户注册链接）：
 * 客户注册链接（/r/推广码，二维码 + 复制 + 推广码；客户用它注册后归到这个 IB 名下）、邀请下级 IB 链接（/ri/邀请码，二维码 + 复制），
 * 下面是邀请记录（被邀请人打码、注册时间、待审核 / 已成为下级 IB / 未通过；R-07-01、R-07-05）。
 * 只有 IB 能看到入口（导航按 /me 的 isIb）；直接打开网址的非 IB 看到"你还不是 IB"（接口 404 NOT_IB）。
 */
export function InvitePage() {
  const { t } = useTranslation();
  const [code, setCode] = useState<string | null>(null);
  const [promo, setPromo] = useState<string | null>(null);
  const [rows, setRows] = useState<(InviteRow & { k: number })[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [notIb, setNotIb] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [loading, setLoading] = useState(false);

  const load = useCallback(async () => {
    setError(null);
    try {
      const l = await api<{ inviteCode: string; promoCode: string }>('/api/portal/ib/invite-link');
      const p = await api<InvitePage>('/api/portal/ib/invites?size=20');
      setCode(l.inviteCode);
      setPromo(l.promoCode);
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

  if (notIb) return <Alert type="info" showIcon message={t('invite.notIb')} data-testid="invite-not-ib" />;
  if (error) return <LoadError error={error} onRetry={() => void load()} />;
  if (code === null) return <Skeleton active />;

  const cols = [
    { title: t('invite.invitee'), dataIndex: 'invitee', key: 'invitee' },
    { title: t('invite.registeredAt'), dataIndex: 'registeredAt', key: 'registeredAt', className: 'dl-nowrap' },
    { title: t('invite.status'), key: 'status', className: 'dl-nowrap', render: (_: unknown, r: InviteRow) => (
      <Tag color={COLOR[r.status]}>{t(`invite.statuses.${r.status}`, { defaultValue: r.status })}</Tag>
    ) },
  ];

  return (
    <>
      <PageHead><h1>{t('invite.title')}</h1></PageHead>
      <div className="link-cards">
        {promo && <LinkCard id="promo" title={t('invite.promoTitle')} url={promoUrl(promo)} code={promo} note={t('invite.promoNote')} />}
        <LinkCard id="invite" title={t('invite.inviteTitle')} url={inviteUrl(code)} note={t('invite.note')} />
      </div>
      <h2>{t('invite.records')}</h2>
      <Table<InviteRow & { k: number }> rowKey="k" size="small" dataSource={rows} columns={cols} pagination={false}
        scroll={{ x: true }} locale={{ emptyText: t('invite.empty') }} />
      {next && <Button style={{ marginTop: 12 }} onClick={() => void more()} loading={loading} disabled={loading}>{t('commission.more')}</Button>}
    </>
  );
}
