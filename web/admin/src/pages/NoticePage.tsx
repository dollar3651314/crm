import { useEffect, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Alert, Button, Popconfirm, Tag } from 'antd';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { useMe } from '../auth/me';
import { DataList, type DataListHandle, type FilterDef, type ListState } from '../components/DataList';
import { ErrorRetry, spanParams } from '../components/ListFilters';
import { Bidi, hasControls, visibleControls } from '../safeText';
import { PageHead } from '../components/PageHead';

/** 站内信有变化（标已读、全部标已读）：顶栏铃铛重取未读数 */
export const NOTICES_CHANGED_EVENT = 'crm:notices-changed';
const changed = () => window.dispatchEvent(new CustomEvent(NOTICES_CHANGED_EVENT));

export interface NoticeRow {
  id: number;
  type: string;
  event: string;
  params: string;
  objectType: string | null;
  objectId: string | null;
  at: string;
  read: boolean;
}

interface Stats {
  all: number;
  unread: number;
  today: number;
  /** 不限时间时是 null */
  from: string | null;
  to: string;
}

/** 原型的 7 类 */
export const NOTICE_TYPES = ['APPROVAL', 'CUSTOMER', 'FUNDS', 'REBATE', 'MT5', 'SYSTEM', 'SECURITY'] as const;
const TYPE_COLOR: Record<string, string | undefined> = { APPROVAL: 'blue', FUNDS: 'orange', SECURITY: 'red' };

function parse(p: string): Record<string, string> {
  try {
    const o = JSON.parse(p) as unknown;
    return o && typeof o === 'object' ? (o as Record<string, string>) : {};
  } catch {
    return {};
  }
}

/**
 * 站内信文案：后端只存参数，按当前语言拼（不存 HTML；React 按文本显示）。参数里用户填的字（驳回原因、单号……）先把双向控制符、
 * 零宽字符变成看得见的 \uXXXX（运维安全审查 🟢3），免得把后面的字倒过来显示。
 */
/** 参数里有没有方向控制符、零宽字符（noticeText 已经把它们换成 \uXXXX 了，"含隐藏字符"标签要看原文；PR #18 复审 🟢1） */
export function paramsHaveControls(params: string): boolean {
  return Object.values(parse(params)).some((v) => typeof v === 'string' && hasControls(v));
}

export function noticeText(t: TFunction, lang: string, n: Pick<NoticeRow, 'event' | 'params'>): string {
  const raw = parse(n.params);
  const p: Record<string, string> = {};
  for (const [k, v] of Object.entries(raw)) p[k] = typeof v === 'string' ? visibleControls(v) : v;
  if (n.event === 'E-39') {
    const type = (lang.startsWith('en') ? p.typeEn : p.typeZh) ?? p.type ?? '';
    if (p.result === 'REJECTED') return t('notices.e39.rejected', { no: p.no, type, reason: p.reason ?? '' });
    return t('notices.e39.approved', { no: p.no, type });
  }
  if (n.event === 'RB-CELL') {
    // 返佣方案新加了格子、用这个方案的链有没填的（R-09-13 汇总提醒；Amos 2026-12-20 定为正式编号）；格子之间后端用"、"连，英文界面换成逗号
    const cells = lang.startsWith('en') ? (p.cells ?? '').split('、').join(', ') : p.cells ?? '';
    return t('notices.rbCell', { plan: p.plan ?? '', cells, chains: p.chains ?? '' });
  }
  // 第 6 批 B6-10 通知缺口（说明书 32）：给销售的客户类站内信
  if (n.event === 'E-05') return t('notices.kycApproved', { customer: p.customerNo ?? '' });
  if (n.event === 'E-06') {
    const reason = (lang.startsWith('en') ? p.reasonEn : p.reason) ?? p.reason ?? '';
    return t('notices.kycRejected', { customer: p.customerNo ?? '', reason });
  }
  if (n.event === 'E-03') {
    const src = p.source && ['PROMO', 'COUNTRY', 'DEFAULT'].includes(p.source) ? t(`notices.assignSource.${p.source}`) : p.source ?? '';
    return t('notices.assigned', { customer: p.customerNo ?? '', source: src });
  }
  if (n.event === 'E-33') return t('notices.reassigned', { customer: p.customerNo ?? '' });
  if (n.event === 'E-34') return t('notices.handover', { from: p.from ?? '', customers: p.customers ?? '0', ibs: p.ibs ?? '0' });
  if (n.event === 'E-11') return t('notices.firstDeposit', { customer: p.customerNo ?? '', amount: p.amount ?? '', no: p.fundTxNo ?? '' });
  if (n.event === 'E-21') return t('notices.ibApply.created', { no: p.no ?? '', customer: p.customer ?? '' });
  if (n.event === 'E-22') return t('notices.ibApply.approved', { no: p.no ?? '', customer: p.customer ?? '', code: p.promoCode ?? '' });
  if (n.event === 'E-23') return t('notices.ibApply.rejected', { no: p.no ?? '', customer: p.customer ?? '', reason: p.reason ?? '' });
  // 第 5 批 B5-7：IB 换上级待审批（E-26）、已生效（E-27，at = 生效的服务器时间）
  if (n.event === 'E-26') return t('notices.ibMove.created', { no: p.no ?? '' });
  if (n.event === 'E-27') return t('notices.ibMove.effective', { no: p.no ?? '', ib: p.ib ?? '', at: p.at ?? '' });
  if (n.event === 'E-45') {
    // 日结后才算到的前一天成交，记进了"发现那天"的日结单（第 5 批 B5-3，P19 ①）
    return t('notices.lateDeals', { count: p.count ?? '', day: p.day ?? '' });
  }
  if (n.event === 'RB-STUCK') {
    // 高级提醒：日结结完一遍还有 IB 的明细待结算（漏入账），这天的闸没关、每分钟重试（第 5 批 B5-3 #95 审查）
    return t('notices.settleStuck', { count: p.count ?? '', day: p.day ?? '' });
  }
  // 第 6 批 B6-3：对账差异停在等调账审批超过 3 天（每天一条，同一天不重复）
  if (n.event === 'RC-WAIT') return t('notices.rcWait', { ref: p.refNo ?? '' });
  return t('notices.unknown', { event: n.event, no: p.no ?? '' });
}

/** 顶栏铃铛的未读数（/api/admin/notices/badge）：每分钟重取一次，标已读后马上重取；取不到时是 0 */
export function useNoticeBadge(): number {
  const me = useMe();
  const [n, setN] = useState(0);
  // 只按"是谁"重新订阅（不按 me 对象）：换页时外壳重取"我是谁"会换一个新对象，不能靠它顺带重取未读数，标已读后的重取靠 NOTICES_CHANGED 事件
  const who = me && !me.testAdmin ? me.staffId : null;
  useEffect(() => {
    if (who === null) return;
    let live = true;
    const load = () =>
      api<{ unread: number }>('/api/admin/notices/badge')
        .then((b) => live && setN(b.unread))
        .catch(() => live && setN(0));
    void load();
    window.addEventListener(NOTICES_CHANGED_EVENT, load);
    const timer = setInterval(load, 60_000);
    return () => {
      live = false;
      window.removeEventListener(NOTICES_CHANGED_EVENT, load);
      clearInterval(timer);
    };
  }, [who]);
  return n;
}

interface Filters extends ListState {
  type?: string;
  read?: string;
  q: string;
}

const DEFAULTS: Filters = { q: '', sort: 'desc', size: 10 };
const CLEARED: Partial<Filters> = { type: undefined, read: undefined, q: '', span: undefined, from: undefined, to: undefined };

/**
 * 通知中心（L23，原型 notices 页；说明书 32 的 TZ-8、TZ-9；第 1 批 D3a，PR #18 产品审查改；第 1 批 D4-2 改用 DataList）：自己的站内信。筛类型、已读，
 * 搜单号、类型、驳回原因（≥ 2 个字）；时间默认"全部"——LB-2 例外（🟡6）：和铃铛的全部未读、"全部标已读"同一口径，
 * 快捷 今天 / 近 7 天 / 近 30 天、自定义照常；
 * 统计卡 未读 / 今天 / 全部（按筛选后的全部结果）；未读加粗；点一条标已读并打开对应的页；全部标已读（页面里二次确认）。服务端游标分页。
 * 手机宽度（≤ 860）每条一张卡片（LB-13，任务书 D4-a2；以前是小号表格）：类型 + 时间、内容（未读加粗）、已读状态，整张卡片可点。
 */
export function NoticeListPage() {
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [unread, setUnread] = useState(0);
  const list = useRef<DataListHandle | null>(null);

  /** 这一次请求的网址（参数按名字 set，机器检查 M7 读这里） */
  const url = (f: Filters, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size), sort: f.sort });
    if (f.type) ps.set('type', f.type);
    if (f.read) ps.set('read', f.read);
    if (f.q.trim()) ps.set('q', f.q.trim());
    const sp = spanParams(f);
    for (const k of ['span', 'from', 'to'] as const) {
      const v = sp[k];
      if (v) ps.set(k, v);
    }
    if (after) ps.set('after', after);
    return `/api/admin/notices?${ps}`;
  };
  const open = async (n: NoticeRow) => {
    try {
      if (!n.read) await api(`/api/admin/notices/${n.id}/read`, {});
      changed();
    } catch (e) {
      setError(errorText(t, e));
      return;
    }
    if (n.objectType === 'approval' && n.objectId) navigate(`/approvals/${n.objectId}`);
    else if (n.objectType === 'rebate_plan' && n.objectId) navigate(`/plans/${n.objectId}/chains`);
    else if (n.objectType === 'ib_application' && n.objectId) navigate(`/ibapps/${encodeURIComponent(n.objectId)}`);
    else if (n.objectType === 'customer' && n.objectId) navigate(`/customers/${encodeURIComponent(n.objectId)}`);
    else list.current?.reload();
  };
  const readAll = async () => {
    setError('');
    try {
      const r = await api<{ marked: number }>('/api/admin/notices/read-all', {});
      setDone(t('notices.readAllDone', { n: r.marked }));
      changed();
      list.current?.refresh();
    } catch (e) {
      setError(errorText(t, e));
    }
  };
  const typeTag = (v: string) => <Tag color={TYPE_COLOR[v]}>{t(`notices.type.${v}`)}</Tag>;
  const status = (v: boolean) => (v ? <span className="subtle">{t('notices.read.read')}</span> : <Tag color="blue">{t('notices.read.unread')}</Tag>);
  const filters: FilterDef<Filters>[] = [
    { kind: 'search', key: 'q', label: t('notices.search'), minChars: 2, minMsg: t('notices.qMin') },
    { kind: 'select', key: 'type', label: t('notices.col.type'), options: NOTICE_TYPES.map((x) => ({ value: x, label: t(`notices.type.${x}`) })) },
    { kind: 'select', key: 'read', label: t('notices.col.status'), options: (['unread', 'read'] as const).map((x) => ({ value: x, label: t(`notices.read.${x}`) })) },
    // 默认"全部"：LB-2 例外（🟡6），见上面的说明
    { kind: 'span', fallback: 'all' },
  ];
  return (
    <>
      <PageHead className="ph ph-row">
        <h1>{t('notices.title')}</h1>
        {!!unread && (
          <Popconfirm title={t('notices.readAllConfirm')} okText={t('notices.readAll')} cancelText={t('notices.cancel')} onConfirm={() => void readAll()}>
            <Button data-testid="read-all">{t('notices.readAll')}</Button>
          </Popconfirm>
        )}
      </PageHead>
      <p className="hint">{t('notices.sub')}</p>
      <DataList<NoticeRow, Stats, Filters>
        id="notices"
        handle={list}
        url={url}
        defaults={DEFAULTS}
        cleared={CLEARED}
        filters={filters}
        rowKey={(n) => n.id}
        onData={(d) => {
          setUnread(d.stats.unread);
          setError('');
        }}
        above={
          <>
            {/* 标已读、全部标已读出错：和列表出错一样带"重试"（重取这一页） */}
            {error && (
              <ErrorRetry message={error} onRetry={() => {
                setError('');
                list.current?.reload();
              }} />
            )}
            {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
          </>
        }
        kpis={(s) => [
          { k: t('notices.kpi.unread'), v: s.unread, id: 'unread' },
          { k: t('notices.kpi.today'), v: s.today, id: 'today' },
          { k: t('notices.kpi.all'), v: s.all, id: 'all' },
        ]}
        range={(s) => ({ from: s.from, to: s.to })}
        empty={{ title: t('notices.empty'), desc: t('notices.emptyD') }}
        tableClassName="apr-table nt-table"
        rowProps={(n) => ({
          tabIndex: 0,
          className: `apr-row${n.read ? '' : ' nt-unread'}`,
          'aria-label': noticeText(t, i18n.language, n),
          onClick: () => void open(n),
          onKeyDown: (e) => {
            if (e.target !== e.currentTarget || (e.key !== 'Enter' && e.key !== ' ')) return;
            e.preventDefault();
            void open(n);
          },
        })}
        card={{
          className: 'nt-card',
          testId: 'nt-card',
          listClassName: 'nt-cards',
          render: (n) => (
            <>
              <div className="nt-card-1">
                {typeTag(n.type)}
                <span className="subtle">{n.at}</span>
              </div>
              <Bidi className="nt-text" text={noticeText(t, i18n.language, n)} hidden={paramsHaveControls(n.params)} />
              <div>{status(n.read)}</div>
            </>
          ),
        }}
        columns={[
          { title: t('notices.col.type'), dataIndex: 'type', className: 'nowrap', render: (v: string) => typeTag(v) },
          { title: t('notices.col.at'), dataIndex: 'at', className: 'nowrap', responsive: ['md'], sortable: true },
          {
            title: t('notices.col.text'),
            key: 'text',
            render: (_: unknown, n) => <Bidi className="nt-text" text={noticeText(t, i18n.language, n)} hidden={paramsHaveControls(n.params)} />,
          },
          { title: t('notices.col.status'), dataIndex: 'read', className: 'nowrap', render: (v: boolean) => status(v) },
        ]}
      />
    </>
  );
}
