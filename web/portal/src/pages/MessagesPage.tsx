import { useCallback, useEffect, useState } from 'react';
import { Empty, Skeleton, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api } from '../api';
import { atSecond } from '../fundRecords';
import { type Notice, useUnread } from '../notices';
import { LoadError, Wrap } from './common';
import { PageHead } from '../components/PageHead';

/**
 * 门户「消息」（原型 外部门户 messages；说明书 32 TZ-1、TZ-8；crm-proto-gap#1 第 2 项）：自己的站内信，最新在前（最多 200 条）。
 * 每条：未读的带"新"、标题（按门户语言）、正文、时间。打开这页时，页面上这些未读的标成已读（"新"标记这次照样显示，下次再进就没有了；
 * 之后新到的不受影响——标已读带着最新那条的时间），导航红点随之清掉。
 */
export function MessagesPage() {
  const { t, i18n } = useTranslation();
  const zh = i18n.language.startsWith('zh');
  const unread = useUnread();
  const [items, setItems] = useState<Notice[] | null>(null);
  const [error, setError] = useState<unknown>(null);

  const load = useCallback(async () => {
    setError(null);
    try {
      const r = await api<{ items: Notice[]; unread: number }>('/api/portal/notices');
      setItems(r.items);
      if (r.items.some((n) => n.unread)) {
        const after = await api<{ unread: number }>('/api/portal/notices/read', { upTo: r.items[0].createdAt });
        unread.set(Number(after.unread) || 0);
      } else unread.set(Number(r.unread) || 0);
    } catch (e) {
      setError(e);
    }
    // unread.set 是 setState，稳定
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  useEffect(() => {
    void load();
  }, [load]);

  if (error) return <LoadError error={error} onRetry={load} />;
  return (
    <div className="messages">
      <PageHead><h1>{t('msg.title')}</h1></PageHead>
      {items === null ? (
        <Skeleton active />
      ) : items.length === 0 ? (
        <Empty description={<><b>{t('msg.empty')}</b><br /><span className="muted">{t('msg.emptyHint')}</span></>} data-testid="msg-empty" />
      ) : (
        <ul className="msg-list" data-testid="msg-list">
          {items.map((n, i) => (
            <li key={`${n.createdAt}-${i}`} className={n.unread ? 'msg-item unread' : 'msg-item'} data-testid="msg-item">
              <div className="msg-head">
                <span className="msg-title">
                  {n.unread && <Tag color="red" data-testid="msg-new">{t('msg.new')}</Tag>}
                  <b><Wrap>{zh ? n.titleZh : n.titleEn}</Wrap></b>
                </span>
                <span className="muted msg-time">{atSecond(n.createdAt)}</span>
              </div>
              <p className="msg-body"><Wrap>{zh ? n.bodyZh : n.bodyEn}</Wrap></p>
            </li>
          ))}
        </ul>
      )}
      <p className="muted msg-foot">{t('msg.foot')}</p>
    </div>
  );
}
