import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Empty, Input, Skeleton, Space, Tag, Typography } from 'antd';
import { LoadingOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { useMe } from '../auth/me';
import { Bidi } from '../safeText';
import { NotFoundPage } from './PlaceholderPage';

/**
 * 模拟邮箱（仅测试环境；crm-sim-mailbox#1，Amos"做模拟邮箱页面"）：测试服的信都进 mt5-sim 的假邮箱，超管在这里直接看最近的信，
 * 不用再找 Amos 上服务器执行 crm sim-mails。输入邮箱只看发给它的；不输看全部收件人最近的。正文里的验证码、链接（含员工邀请链接 /admin/invite#…）单独列出、能复制。
 * 只在后端说可用（/api/admin/me 的 simMailbox：非生产 + 超管）时有这个菜单；直接输网址进来、不可用的显示"页面不存在"。
 * 只读：没有删信、发信的按钮。mt5-sim 不在时后端回 available=false，这里提示"模拟邮箱不可用"。每次查看后端记一条审计。
 */

export interface SimMail {
  id: number;
  to: string[];
  subject: string;
  receivedAt: string | null;
  text: string;
  codes: string[];
  links: string[];
}

export interface SimMailboxView {
  available: boolean;
  limit: number;
  mails: SimMail[];
}

/** UTC 时刻 → "2026-12-29 08:00:05 UTC" */
function utc(at: string | null): string {
  if (!at) return '—';
  const d = new Date(at);
  return Number.isNaN(d.getTime()) ? at : `${d.toISOString().slice(0, 19).replace('T', ' ')} UTC`;
}

/** 几分钟前（验证码 5 分钟有效，一眼看出还新不新）；0 = 不到 1 分钟 */
function minutesAgo(at: string | null, now: number): number | null {
  if (!at) return null;
  const d = new Date(at).getTime();
  return Number.isNaN(d) ? null : Math.max(0, Math.floor((now - d) / 60_000));
}

export function SimMailboxPage() {
  const { t } = useTranslation();
  const me = useMe();
  const [input, setInput] = useState('');
  const [view, setView] = useState<SimMailboxView | null>(null);
  const [err, setErr] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [now, setNow] = useState(() => Date.now());

  // crm-simmail-click#1：查询中再点"查看"（或回车）= 取消上一次、按新条件再查。以前按钮带 antd 的 loading，加载中点击被 antd 直接丢掉，
  // 进页面自动查的那次还没回来时输邮箱点"查看"什么都不发生（e2e sim-mailbox.spec.ts 偶发红就是这个）。只认最后一次的结果
  const inflight = useRef<AbortController | null>(null);
  const load = useCallback(
    async (addr: string) => {
      inflight.current?.abort();
      const ctl = new AbortController();
      inflight.current = ctl;
      setLoading(true);
      setErr(null);
      try {
        const q = new URLSearchParams({ to: addr.trim() });
        const v = await api<SimMailboxView>(`/api/admin/sim-mailbox?${q}`, undefined, undefined, ctl.signal);
        if (inflight.current !== ctl) return;
        setView(v);
        setNow(Date.now());
      } catch (e) {
        if (inflight.current !== ctl) return; // 被新的一次取消了：不动页面
        setView(null);
        setErr(errorText(t, e));
      } finally {
        if (inflight.current === ctl) {
          inflight.current = null;
          setLoading(false);
        }
      }
    },
    [t],
  );
  useEffect(() => () => inflight.current?.abort(), []);

  const allowed = !!me?.simMailbox;
  useEffect(() => {
    if (allowed) void load('');
  }, [allowed, load]);

  if (!allowed) return <NotFoundPage />;

  return (
    <div data-testid="sim-mailbox">
      <h2 style={{ marginTop: 0 }}>{t('simMail.title')}</h2>
      <Alert type="warning" showIcon style={{ marginBottom: 12 }} message={t('simMail.notice')} />
      <Space.Compact style={{ width: '100%', maxWidth: 560, marginBottom: 12 }}>
        <Input
          allowClear
          value={input}
          maxLength={254}
          placeholder={t('simMail.placeholder')}
          aria-label={t('simMail.placeholder')}
          data-testid="sim-mail-to"
          onChange={(e) => setInput(e.target.value)}
          onPressEnter={() => void load(input)}
        />
        {/* 不用 loading 属性（加载中 antd 会吞掉点击）：只换图标、标 aria-busy，点了照样取消上一次再查 */}
        <Button type="primary" icon={loading ? <LoadingOutlined /> : undefined} aria-busy={loading} data-testid="sim-mail-search" onClick={() => void load(input)}>
          {t('simMail.search')}
        </Button>
      </Space.Compact>
      {err && <Alert type="error" showIcon message={err} style={{ marginBottom: 12 }} data-testid="sim-mail-error" />}
      {loading && !view && <Skeleton active />}
      {view && !view.available && <Alert type="error" showIcon message={t('simMail.unavailable')} description={t('simMail.unavailableTip')} data-testid="sim-mail-unavailable" />}
      {view && view.available && view.mails.length === 0 && <Empty description={t('simMail.empty')} data-testid="sim-mail-empty" />}
      {view && view.available && view.mails.length > 0 && (
        <>
          <div style={{ marginBottom: 8, color: 'var(--ant-color-text-secondary, #888)' }}>{t('simMail.count', { n: view.mails.length, limit: view.limit })}</div>
          {view.mails.map((m) => {
            const ago = minutesAgo(m.receivedAt, now);
            return (
              <Card key={m.id} size="small" className="sim-mail" style={{ marginBottom: 12 }} data-testid="sim-mail"
                title={<Bidi text={m.subject || t('simMail.noSubject')} />}
                extra={<span title={utc(m.receivedAt)}>{utc(m.receivedAt)}{ago !== null && `（${t('simMail.ago', { n: ago })}）`}</span>}>
                <div style={{ marginBottom: 6 }}>
                  {t('simMail.to')}：{m.to.map((a) => <Tag key={a}><Bidi text={a} /></Tag>)}
                </div>
                {m.codes.length > 0 && (
                  <div style={{ marginBottom: 6 }} data-testid="sim-mail-codes">
                    {t('simMail.codes')}：
                    {m.codes.map((c) => (
                      <Typography.Text key={c} strong code copyable={{ text: c }} style={{ fontSize: 16, marginRight: 12 }}>{c}</Typography.Text>
                    ))}
                  </div>
                )}
                {m.links.length > 0 && (
                  <div style={{ marginBottom: 6 }} data-testid="sim-mail-links">
                    {t('simMail.links')}：
                    {m.links.map((l) => (
                      <div key={l} style={{ wordBreak: 'break-all' }}>
                        <Typography.Text copyable={{ text: l }}>
                          {/^https?:\/\//i.test(l) ? <a href={l} target="_blank" rel="noopener noreferrer">{l}</a> : l}
                        </Typography.Text>
                      </div>
                    ))}
                  </div>
                )}
                <details open>
                  <summary>{t('simMail.body')}</summary>
                  <pre style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-all', margin: '6px 0 0' }} data-testid="sim-mail-text">{m.text}</pre>
                </details>
              </Card>
            );
          })}
        </>
      )}
    </div>
  );
}
