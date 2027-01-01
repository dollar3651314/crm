import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { Link, Navigate, useLocation, useParams } from 'react-router-dom';
import { Alert, Button, Checkbox, Input, InputNumber, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import type { TFunction } from 'i18next';
import { ApiError, api, errorText } from '../api';
import { can, useMe, type Me } from '../auth/me';
import { Kpis } from '../components/ListBits';
import { DataList, type DataListColumn, type DataListHandle, type FilterDef, type ListState } from '../components/DataList';
import { explicitSpanParams, rangeTooLong } from '../components/ListFilters';
import { useListState } from '../listState';
import { NoPermission, ReasonModal } from './StaffPage';
import { at } from './CustomerPage';
import { refreshHome } from './homeTodos';
import { notifyMtSyncChanged } from '../components/MtSyncBanner';
import { PageHead, SubNav } from '../components/PageHead';
import { useLatestRequest } from '../useLatestRequest';

/**
 * 后台 MT5 页面（第 2 批 B2-7；原型 v6 的 mt5 页"MT5 基础信息"，说明书 03、08、15、31）。一页多个标签，标签就是路由 /mt5/<标签>：
 * - 概览（/mt5）、账号、同步记录、提醒、变更记录、用户组、产品组、产品：看要 MT-01；"立即同步"要 MT-02，处理提醒（标已处理、确认无需处理）要 MT-03；
 *   标签最后一个"提醒邮箱"是去 设置 › 提醒邮箱 的入口（有 XT-04 才显示）；
 * - 开户单（/mt5/open）：看要 SP-01，核对 / 人工标结果要 SP-04 ★；
 * - 改杠杆单（/mt5/leverage）：看要 SP-03，核对 / 人工标结果要 SP-09 ★；首页待办带 ?status=MANUAL 进来只列待人工的。
 * 第 2 批收尾（#46 的 7 处偏离改回原型，Amos 定）：菜单"MT5 基础信息"只给 MT-01（客服不显示）；客服从首页待办进开户单 / 改杠杆单
 * （原型放在审批中心，要新审批类型 = 要迁移，先保留在这里）；账户类型挪到 设置 › 账户类型，暂停开户挪到 设置 › 应急开关；
 * 同步失败的红条挪到整个后台顶部（components/MtSyncBanner，AC-08-04），这里只留同步状态条。
 * ★ 操作一律写原因 + 勾选确认（ReasonModal），原因进审计。MT5 组名只在后台显示（门户不出现）。
 * 还没有的（要加库表列，等外包 B3-1 合并后取迁移号）：提醒"确认无需处理"的原因只在审计里（mt_alert 没有原因列，列表不显示原因）。
 */

/** 后端 /api/admin/mt/overview */
export interface MtOverview {
  accounts: number;
  groups: number;
  symbols: number;
  openHigh: number;
  openMedium: number;
  overdue: number;
  lastSync: SyncRun | null;
}

export interface SyncRun {
  id: number;
  trigger: string;
  startedAt: string;
  finishedAt: string | null;
  accounts: number;
  groups?: number;
  symbols?: number;
  changes: number;
  result: string;
  error: string | null;
}

interface AccountRow {
  login: number;
  customerId: number | null;
  customerNo: string | null;
  customerName: string | null;
  group: string | null;
  typeCode: string | null;
  leverage: number | null;
  /** crm-mt5-sync-guard#1：同步时在 MT5 找不到的账号 balance、credit 为 null、unsynced = true，显示"MT5 缺失"（不把旧快照当真；crm-batch-b#1 Amos 01-01 定，原来写"未同步 / 取不到"，门户仍是那句） */
  balance: number | null;
  credit: number | null;
  unsynced?: boolean;
  missingSince?: string | null;
  status: string;
  openedAt: string | null;
}

/** 余额"MT5 缺失"：同步时 MT5 里找不到这个账号（crm-mt5-sync-guard#1），悬停看从什么时候起 */
function Unsynced({ since }: { since?: string | null }) {
  const { t } = useTranslation();
  return (
    <Tag color="orange" data-testid="acc-unsynced" title={since ? t('mt.acc.unsyncedSince', { at: at(since) }) : undefined}>
      {t('mt.acc.unsynced')}
    </Tag>
  );
}

interface AlertRow {
  id: number;
  level: string;
  category: string;
  titleZh: string;
  titleEn: string;
  bodyZh?: string;
  bodyEn?: string;
  status: string;
  createdAt: string;
  ackAt: string | null;
  overdue: boolean;
}

interface ChangeRow {
  id: number;
  kind: string;
  login: number | null;
  field: string;
  before: string | null;
  after: string | null;
  source: string;
  orderRef: string | null;
  severity: string;
  status: string;
  at: string;
  by: string | null;
}

interface GroupRow {
  name: string;
  currency: string | null;
  marginMode: string | null;
  leverageDefault: number | null;
  syncedAt: string;
  /** 镜像里这个组的账号数 */
  accounts?: number;
  /** 返佣配了没有：返佣方案第 5 批才有，后端现在一律 NONE（未配） */
  rebate?: string;
}

interface PgroupRow {
  name: string;
  symbols: number;
  list: string[];
}

interface SymbolRow {
  symbol: string;
  description: string | null;
  path: string | null;
  digits: number | null;
  /** crm-proto-gap-2 H16：合约大小（MT5 ContractSize）；升级后还没同步过为空 */
  contractSize?: string | null;
  /** 近 30 天第一次同步进来 / 近 30 天同步发现变过 */
  isNew?: boolean;
  changed?: boolean;
}

/** H16：产品列表的统计（全部产品，不只这一页） */
interface SymbolStats {
  total?: number;
  fresh?: number;
  changed?: number;
  recentDays?: number;
}

interface OpenOrder {
  id: number;
  orderNo: string;
  customerId: number;
  customerNo: string | null;
  customerName: string | null;
  group: string;
  type: string | null;
  leverage: number;
  status: string;
  login: number | null;
  retcode: string | null;
  error: string | null;
  createdAt: string;
  sentAt: string | null;
  finishedAt: string | null;
}

interface LevOrder {
  id: number;
  orderNo: string;
  customerId?: number;
  customerNo?: string | null;
  customerName?: string | null;
  login: number;
  from: number;
  to: number;
  status: string;
  reason: string | null;
  error: string | null;
  createdAt: string;
  finishedAt: string | null;
  approvalStatus: string | null;
  rejectReason: string | null;
}

interface AccountType {
  code: string;
  nameZh: string;
  nameEn: string;
  group: string;
  tiers: number[];
  visible: boolean;
  sort: number;
}

/** 标签：键 = 路由段（概览是空串）；看它要的权限点 */
const TABS: { key: string; perm: string }[] = [
  { key: '', perm: 'MT-01' },
  { key: 'accounts', perm: 'MT-01' },
  { key: 'sync', perm: 'MT-01' },
  { key: 'alerts', perm: 'MT-01' },
  { key: 'changes', perm: 'MT-01' },
  { key: 'groups', perm: 'MT-01' },
  { key: 'pgroups', perm: 'MT-01' },
  { key: 'symbols', perm: 'MT-01' },
  { key: 'open', perm: 'SP-01' },
  { key: 'leverage', perm: 'SP-03' },
];

/** 菜单只给 MT-01（见 menu.ts）；开户单、改杠杆单的标签按 SP-01 / SP-03 再判，客服从首页待办直接进 */
export function MtPage() {
  const me = useMe();
  const { tab = '' } = useParams();
  const def = TABS.find((x) => x.key === tab);
  if (!def) return <NoPermission />;
  const visible = TABS.filter((x) => can(me, x.perm));
  if (!can(me, def.perm)) {
    // /mt5 进来但没有 MT-01（客服）：去第一个能看的标签
    if (tab === '' && visible.length > 0) return <Navigate to={`/mt5/${visible[0].key}`} replace />;
    return <NoPermission />;
  }
  return <Mt me={me} tab={tab} tabs={visible.map((x) => x.key)} />;
}

function Mt({ me, tab, tabs }: { me: Me | null; tab: string; tabs: string[] }) {
  const { t } = useTranslation();
  const mt01 = can(me, 'MT-01');
  const sync = useSyncState(mt01);
  return (
    <>
      <PageHead className="ph ph-row">
        <h1>{t('menu.mt5')}</h1>
        {can(me, 'MT-02') && (
          <Button type="primary" onClick={() => void sync.start()} disabled={sync.running} loading={sync.running} data-testid="mt-sync">
            {sync.running ? t('mt.syncing') : t('mt.syncNow')}
          </Button>
        )}
      </PageHead>
      <p className="hint">{t('mt.sub')}</p>
      {mt01 && <SyncBar s={sync} />}
      <MtTabs tab={tab} tabs={tabs} alerts={sync.overview ? sync.overview.openHigh + sync.overview.openMedium : undefined} mailLink={mt01 && can(me, 'XT-04')} />
      {tab === '' && <OverviewTab s={sync} />}
      {tab === 'accounts' && <AccountsTab />}
      {tab === 'sync' && <RunsTab version={sync.version} superAdmin={!!me?.superAdmin} sync={can(me, 'MT-02') ? sync : undefined} />}
      {tab === 'alerts' && <AlertsTab me={me} onChanged={sync.reload} version={sync.version} />}
      {tab === 'changes' && <ChangesTab version={sync.version} />}
      {tab === 'groups' && <GroupsTab version={sync.version} />}
      {tab === 'pgroups' && <PgroupsTab version={sync.version} />}
      {tab === 'symbols' && <SymbolsTab version={sync.version} />}
      {tab === 'open' && <OpenTab me={me} />}
      {tab === 'leverage' && <LeverageTab me={me} />}
    </>
  );
}

function MtTabs({ tab, tabs, alerts, mailLink }: { tab: string; tabs: string[]; alerts?: number; mailLink?: boolean }) {
  const { t } = useTranslation();
  return (
    <SubNav>
      <div className="tabs mt-tabs" role="tablist" data-testid="mt-tabs">
        {tabs.map((k) => (
          <Link key={k || 'overview'} to={k ? `/mt5/${k}` : '/mt5'} role="tab" aria-selected={tab === k} className={tab === k ? 'on' : ''}>
            {t(`mt.tab.${k || 'overview'}`)}
            {k === 'alerts' && alerts !== undefined && alerts > 0 && <span className="tab-n">{alerts}</span>}
          </Link>
        ))}
        {/* 原型的"提醒邮箱"标签：设置页已经有，这里给一个入口（#46 偏离第 4 条） */}
        {mailLink && (
          <Link to="/settings/alert-recipients" role="tab" aria-selected={false} data-testid="mt-mail-link">
            {t('mt.tab.mail')}
          </Link>
        )}
      </div>
    </SubNav>
  );
}

interface SyncState {
  overview: MtOverview | null;
  error: unknown;
  running: boolean;
  message: string;
  /** 每次同步跑完 +1：列表跟着重取 */
  version: number;
  start: () => Promise<void>;
  reload: () => void;
}

/** 概览 + 立即同步：点了以后每 1.5 秒问一次概览，直到这一次同步不再是"运行中" */
function useSyncState(enabled: boolean): SyncState {
  const { t } = useTranslation();
  const [overview, setOverview] = useState<MtOverview | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [waiting, setWaiting] = useState(false);
  const [message, setMessage] = useState('');
  const [version, setVersion] = useState(0);
  const [tick, setTick] = useState(0);
  const reload = useCallback(() => setTick((n) => n + 1), []);
  useEffect(() => {
    if (!enabled) return;
    let live = true;
    api<MtOverview>('/api/admin/mt/overview')
      .then((o) => {
        if (!live) return;
        setOverview(o);
        setError(null);
      })
      .catch((e: unknown) => live && setError(e));
    return () => {
      live = false;
    };
  }, [enabled, tick]);
  const lastRunning = overview?.lastSync?.result === 'RUNNING';
  const running = waiting || lastRunning;
  // 正在跑：隔一会儿再问；跑完了列表重取、首页待办（提醒条数）跟着变
  const wasRunning = useRef(false);
  useEffect(() => {
    if (running) {
      wasRunning.current = true;
      const h = setTimeout(reload, 1500);
      return () => clearTimeout(h);
    }
    if (wasRunning.current) {
      wasRunning.current = false;
      setVersion((v) => v + 1);
      refreshHome();
      notifyMtSyncChanged();
    }
    return undefined;
  }, [running, tick, reload]);
  const start = async () => {
    setMessage('');
    try {
      await api<{ run: number; result: string }>('/api/admin/mt/sync', {});
      setWaiting(true);
      // 同步已在后台开始：等概览里这一次变成成功 / 失败
      setTimeout(() => setWaiting(false), 1200);
      reload();
    } catch (e) {
      if (e instanceof ApiError && e.code === 'SYNC_RUNNING') reload();
      setMessage(errorText(t, e));
    }
  };
  return { overview, error, running, message, version, start, reload };
}

function SyncBar({ s }: { s: SyncState }) {
  const { t } = useTranslation();
  const last = s.overview?.lastSync;
  if (s.error && !s.overview) return <Alert type="error" showIcon message={errorText(t, s.error)} style={{ marginBottom: 12 }} action={<Button size="small" onClick={s.reload}>{t('list.retry')}</Button>} />;
  // 概览还没回来：先不写"还没有同步过"（免得一闪而过的错话）
  if (!s.overview) return null;
  return (
    <>
      {s.message && <Alert type="error" showIcon closable message={s.message} style={{ marginBottom: 12 }} data-testid="mt-sync-msg" />}
      {last && last.result === 'FAILED' ? (
        // 失败的红条在整个后台顶部（MtSyncBanner，AC-08-04）；这里只写一句，不重复一条红条
        <div className="card mt-syncbar" data-testid="mt-sync-bar">
          <b className="red">{t('mt.lastFailed', { at: at(last.finishedAt ?? last.startedAt) })}</b>
          <span className="subtle"> · {t('mt.every15')}</span>
        </div>
      ) : (
        <div className="card mt-syncbar" data-testid="mt-sync-bar">
          {!last && <span>{t('mt.neverSynced')}</span>}
          {last && last.result === 'RUNNING' && <b>{t('mt.runningSince', { at: at(last.startedAt) })}</b>}
          {last && last.result === 'OK' && (
            <span>
              <b>{t('mt.lastOk', { at: at(last.finishedAt ?? last.startedAt) })}</b>
              <span className="subtle"> · {t(`mt.trigger.${last.trigger}`, { defaultValue: last.trigger })} · {t('mt.every15')}</span>
            </span>
          )}
        </div>
      )}
    </>
  );
}

function OverviewTab({ s }: { s: SyncState }) {
  const { t } = useTranslation();
  const o = s.overview;
  if (!o) return null;
  return (
    <section className="card" data-testid="mt-overview">
      <Kpis
        items={[
          { id: 'accounts', k: t('mt.kpi.accounts'), v: o.accounts },
          { id: 'groups', k: t('mt.kpi.groups'), v: o.groups },
          { id: 'symbols', k: t('mt.kpi.symbols'), v: o.symbols },
          { id: 'open', k: t('mt.kpi.openAlerts'), v: o.openHigh + o.openMedium, d: t('mt.kpi.openAlertsD', { high: o.openHigh, medium: o.openMedium }) },
          { id: 'overdue', k: t('mt.kpi.overdue'), v: o.overdue, d: t('mt.kpi.overdueD') },
        ]}
      />
      <p className="hint">
        <Link to="/mt5/alerts">{t('mt.goAlerts')}</Link> · <Link to="/mt5/changes">{t('mt.goChanges')}</Link>
      </p>
    </section>
  );
}

/** 状态标签（各列表共用）：认不得的原样 */
function St({ ns, v, color }: { ns: string; v: string; color?: Record<string, string> }) {
  const { t } = useTranslation();
  return <Tag color={color?.[v]} className="tag-wrap">{t(`mt.${ns}.${v}`, { defaultValue: v })}</Tag>;
}

const ORDER_COLOR: Record<string, string> = { DONE: 'green', REFUSED: 'red', REJECTED: 'red', UNKNOWN: 'gold', MANUAL: 'orange', SENDING: 'cyan', APPROVED: 'cyan', PENDING: 'cyan', WITHDRAWN: 'default' };

function Customer({ id, no, name }: { id?: number | null; no?: string | null; name?: string | null }) {
  if (!id || !no) return <span className="subtle">—</span>;
  return (
    <div>
      <Link to={`/customers/${id}`}>{name || no}</Link>
      <div className="subtle mono">{no}</div>
    </div>
  );
}

/** 统计卡要的"共 N 条"：kpis 只拿得到 stats，total 由 onData 记下来（同 FollowPage） */
function useTotal(): [number, (d: { total: number }) => void] {
  const [total, setTotal] = useState(0);
  return [total, (d) => setTotal(d.total)];
}

const money = (v: number | null | undefined) => (v === null || v === undefined ? '—' : Number(v).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 }));

// ------------------------------------------------------------------ 账号

interface AccF extends ListState {
  keyword: string;
  login: string;
  group: string;
}
const ACC_DEFAULTS: AccF = { keyword: '', login: '', group: '', sort: 'desc', size: 20 };

function AccountsTab() {
  const { t } = useTranslation();
  const [total, onTotal] = useTotal();
  const url = (f: AccF, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    if (f.keyword.trim()) ps.set('keyword', f.keyword.trim());
    if (f.login.trim()) ps.set('login', f.login.trim());
    if (f.group.trim()) ps.set('group', f.group.trim());
    if (after) ps.set('after', after);
    return `/api/admin/mt/accounts?${ps}`;
  };
  const filters: FilterDef<AccF>[] = [
    { kind: 'search', key: 'keyword', label: t('mt.acc.search') },
    { kind: 'text', key: 'login', label: t('mt.acc.login'), testId: 'acc-login' },
    { kind: 'text', key: 'group', label: t('mt.acc.group'), testId: 'acc-group' },
  ];
  return (
    <section className="card">
      <DataList<AccountRow, object, AccF>
        id="mt-accounts"
        url={url}
        defaults={ACC_DEFAULTS}
        cleared={{ keyword: '', login: '', group: '' }}
        filters={filters}
        rowKey={(r) => r.login}
        onData={onTotal}
        kpis={() => [{ id: 'total', k: t('mt.acc.total'), v: total }]}
        empty={{ title: t('mt.acc.empty'), desc: t('mt.acc.emptyD') }}
        card={{
          testId: 'acc-card',
          render: (r) => (
            <>
              <div><b className="mono">{r.login}</b> <St ns="accSt" v={r.status} color={{ ACTIVE: 'green', DISABLED: 'red' }} /></div>
              <div className="subtle">{r.customerNo ?? t('mt.acc.noCustomer')} · <span className="mono">{r.group ?? '—'}</span> · 1:{r.leverage ?? '—'}</div>
              <div>
                {t('mt.acc.balance')} {r.unsynced ? <Unsynced since={r.missingSince} /> : money(r.balance)} · {t('mt.acc.credit')}{' '}
                {r.unsynced ? <Unsynced since={r.missingSince} /> : money(r.credit)}
              </div>
            </>
          ),
        }}
        columns={[
          { title: t('mt.acc.login'), dataIndex: 'login', className: 'mono dl-nowrap' },
          { title: t('mt.acc.customer'), key: 'c', render: (_: unknown, r: AccountRow) => (r.customerId ? <Customer id={r.customerId} no={r.customerNo} name={r.customerName} /> : <span className="subtle">{t('mt.acc.noCustomer')}</span>) },
          { title: t('mt.acc.group'), dataIndex: 'group', className: 'mono', render: (v: string | null) => v ?? '—' },
          { title: t('mt.acc.type'), dataIndex: 'typeCode', className: 'dl-nowrap', render: (v: string | null) => v ?? '—' },
          { title: t('mt.acc.leverage'), dataIndex: 'leverage', className: 'dl-nowrap', render: (v: number | null) => (v ? `1:${v}` : '—') },
          { title: t('mt.acc.balance'), dataIndex: 'balance', className: 'num dl-nowrap', render: (v: number | null, r: AccountRow) => (r.unsynced ? <Unsynced since={r.missingSince} /> : money(v)) },
          { title: t('mt.acc.credit'), dataIndex: 'credit', className: 'num dl-nowrap', render: (v: number | null, r: AccountRow) => (r.unsynced ? <Unsynced since={r.missingSince} /> : money(v)) },
          { title: t('mt.acc.status'), dataIndex: 'status', render: (v: string) => <St ns="accSt" v={v} color={{ ACTIVE: 'green', DISABLED: 'red' }} /> },
          { title: t('mt.acc.opened'), dataIndex: 'openedAt', className: 'dl-nowrap', render: (v: string | null) => at(v) },
        ]}
      />
    </section>
  );
}

// ------------------------------------------------------------------ 同步记录

const PLAIN: ListState = { sort: 'desc', size: 10 };

/** crm-sync-baseline#1：GET /api/admin/mt/sync-baseline */
export interface SyncBaselineView {
  canInitiate: boolean;
  latest: null | {
    id: number;
    status: 'PENDING' | 'CONFIRMED' | 'USED' | 'EXPIRED' | 'REJECTED' | 'WITHDRAWN' | 'CANCELLED';
    reason: string;
    failedError: string | null;
    initiator: string | null;
    initiatedAt: string;
    approvalNo: string | null;
    confirmer: string | null;
    confirmedAt: string | null;
    finishedAt: string | null;
    usedRun: number | null;
    /** crm-a-batch#3 遗留 ⑤：发起这一轮的账号数；少于"少了一半"的门槛（4 个）时 lowBase，确认后以后再少一半也不报 */
    pulled: number;
    lowBase: boolean;
  };
}

/**
 * crm-sync-baseline#1"确认账号变少、以本轮为新基线"：最近一轮同步因为"账号比上次少了一半以上"作废时出现；超管写原因发起 → 审批中心有调账审核（ZJ-08）的同事确认
 * （项目地图第 92 条：超管也可以自己确认）→ 下一轮同步照 MT5 实际数通过。读不到就不显示（不挡同步记录）
 */
function BaselineCard({ version, superAdmin, sync }: { version: number; superAdmin: boolean; sync?: { running: boolean; start: () => Promise<void> } }) {
  const { t } = useTranslation();
  const [v, setV] = useState<SyncBaselineView | null>(null);
  const [open, setOpen] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  const [done, setDone] = useState('');
  // crm-latest-request#2：刷新连着发时（操作后刷新、轮询）只认最后一次
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    api<SyncBaselineView>('/api/admin/mt/sync-baseline').then((x) => { if (live()) setV(x); }, () => { if (live()) setV(null); });
  }, [latest]);
  useEffect(load, [load, version]);
  if (!v || (!v.canInitiate && !v.latest)) return null;
  const l = v.latest;
  return (
    <div className="card" data-testid="mt-baseline" style={{ marginBottom: 12 }}>
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 8 }} data-testid="mt-baseline-done" />}
      {v.canInitiate && (
        <Alert type="warning" showIcon message={t('mt.baseline.needTitle')} description={t('mt.baseline.needDesc')} style={{ marginBottom: 8 }}
          action={superAdmin ? <Button danger onClick={() => setOpen(true)} data-testid="mt-baseline-start">{t('mt.baseline.start')}</Button> : undefined} />
      )}
      {v.canInitiate && !superAdmin && <div className="subtle" data-testid="mt-baseline-sa-only">{t('mt.baseline.saOnly')}</div>}
      {l && (
        <div data-testid="mt-baseline-latest">
          <b>{t('mt.baseline.latest')}</b>
          <Tag color={l.status === 'USED' ? 'green' : l.status === 'PENDING' || l.status === 'CONFIRMED' ? 'orange' : 'default'} style={{ marginLeft: 8 }}>
            {t(`mt.baseline.st.${l.status}`)}
          </Tag>
          <div className="subtle">
            {t('mt.baseline.by', { who: l.initiator ?? '—', at: at(l.initiatedAt), no: l.approvalNo ?? '—' })}
            {l.confirmer && <> · {t('mt.baseline.confirmedBy', { who: l.confirmer, at: at(l.confirmedAt) })}</>}
          </div>
          <div className="subtle">{t('mt.baseline.reason')}：{l.reason}</div>
          {/* crm-a-batch#3 遗留 ⑤：新基线账号太少，以后再少一半不报 */}
          {(l.status === 'PENDING' || l.status === 'CONFIRMED') && l.lowBase && (
            <Alert type="warning" showIcon message={t('mt.baseline.lowBase', { n: l.pulled })} style={{ marginTop: 6 }} data-testid="mt-baseline-lowbase" />
          )}
          {/* crm-a-batch#3 遗留 ③：已确认的要等下一轮同步才生效（最多 15 分钟）；有"立即同步"权限的可以马上跑一轮 */}
          {l.status === 'CONFIRMED' && (
            <Alert type="info" showIcon message={t('mt.baseline.confirmedHint')} style={{ marginTop: 6 }} data-testid="mt-baseline-confirmed-hint"
              action={sync ? (
                <Button size="small" type="primary" onClick={() => void sync.start()} disabled={sync.running} loading={sync.running} data-testid="mt-baseline-sync">
                  {t('mt.syncNow')}
                </Button>
              ) : undefined} />
          )}
          {/* #234 复审 🔴1 b：超管取消没结束的基线（等确认、已确认），写原因 */}
          {superAdmin && (l.status === 'PENDING' || l.status === 'CONFIRMED') && (
            <Button size="small" danger style={{ marginTop: 6 }} onClick={() => setCancelling(true)} data-testid="mt-baseline-cancel">{t('mt.baseline.cancel')}</Button>
          )}
        </div>
      )}
      {l && (
        <ReasonModal
          open={cancelling}
          title={t('mt.baseline.cancel')}
          warn={t('mt.baseline.cancelWarn')}
          okText={t('mt.baseline.cancelOk')}
          onCancel={() => setCancelling(false)}
          onOk={async (reason) => {
            await api(`/api/admin/mt/sync-baseline/${l.id}/cancel`, { reason });
            setDone(t('mt.baseline.cancelled'));
            setCancelling(false);
            load();
            refreshHome();
          }}
        />
      )}
      <ReasonModal
        open={open}
        title={t('mt.baseline.start')}
        warn={t('mt.baseline.warn')}
        okText={t('mt.baseline.ok')}
        onCancel={() => setOpen(false)}
        onOk={async (reason) => {
          const r = await api<{ approvalNo: string }>('/api/admin/mt/sync-baseline', { reason });
          setDone(t('mt.baseline.started', { no: r.approvalNo }));
          setOpen(false);
          load();
          refreshHome();
        }}
      />
    </div>
  );
}

function RunsTab({ version, superAdmin, sync }: { version: number; superAdmin: boolean; sync?: { running: boolean; start: () => Promise<void> } }) {
  const { t } = useTranslation();
  const url = (f: ListState, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    if (after) ps.set('after', after);
    return `/api/admin/mt/sync-runs?${ps}`;
  };
  const result = (r: SyncRun) => <St ns="result" v={r.result} color={{ OK: 'green', FAILED: 'red', RUNNING: 'cyan' }} />;
  return (
    <section className="card">
      <BaselineCard version={version} superAdmin={superAdmin} sync={sync} />
      <p className="hint">{t('mt.runs.hint')}</p>
      <DataList<SyncRun, object, ListState>
        key={version}
        id="mt-runs"
        url={url}
        defaults={PLAIN}
        cleared={{}}
        filters={[]}
        rowKey={(r) => r.id}
        empty={{ title: t('mt.runs.empty'), desc: t('mt.runs.emptyD') }}
        card={{
          testId: 'run-card',
          render: (r) => (
            <>
              <div>{at(r.startedAt)} {result(r)}</div>
              <div className="subtle">{t(`mt.trigger.${r.trigger}`, { defaultValue: r.trigger })} · {t('mt.runs.counts', { accounts: r.accounts, groups: r.groups ?? 0, symbols: r.symbols ?? 0, changes: r.changes })}</div>
              {r.error && <div className="red">{r.error}</div>}
            </>
          ),
        }}
        columns={[
          { title: t('mt.runs.started'), dataIndex: 'startedAt', className: 'dl-nowrap', render: (v: string) => at(v) },
          { title: t('mt.runs.finished'), dataIndex: 'finishedAt', className: 'dl-nowrap', render: (v: string | null) => at(v) },
          { title: t('mt.runs.trigger'), dataIndex: 'trigger', className: 'dl-nowrap', render: (v: string) => t(`mt.trigger.${v}`, { defaultValue: v }) },
          { title: t('mt.runs.result'), key: 'r', render: (_: unknown, r: SyncRun) => result(r) },
          { title: t('mt.runs.what'), key: 'n', className: 'dl-nowrap', render: (_: unknown, r: SyncRun) => t('mt.runs.counts', { accounts: r.accounts, groups: r.groups ?? 0, symbols: r.symbols ?? 0, changes: r.changes }) },
          // 作废原因可能很长（列出缺的账号），由它折行；上面几列不折，免得被挤成竖条（crm-a-batch#3，e2e 排版检查）
          { title: t('mt.runs.error'), dataIndex: 'error', render: (v: string | null) => v || '—' },
        ]}
      />
    </section>
  );
}

// ------------------------------------------------------------------ 提醒

interface AlertF extends ListState {
  status: string;
  level?: string;
  q: string;
}
const ALERT_DEFAULTS: AlertF = { status: 'OPEN', level: undefined, q: '', sort: 'desc', size: 10 };

/** 原型"去配规则"：客户被挪进没配返佣的组、出现新产品这类提醒，处理办法是去返佣方案配规则（返佣方案页第 5 批做，现在是占位页） */
// B5-5：新增用户组·未配返佣、客户被移进没配返佣的组、开户的组没配返佣、格子没配（NORULE）也给"去配返佣"
const RULE_CATEGORIES = new Set(['GROUP', 'SYMBOL', 'NORULE']);

function AlertsTab({ me, onChanged, version }: { me: Me | null; onChanged: () => void; version: number }) {
  const { t, i18n } = useTranslation();
  const canAck = can(me, 'MT-03');
  const [total, onTotal] = useTotal();
  const ref = useRef<DataListHandle | null>(null);
  const [done, setDone] = useState('');
  const [err, setErr] = useState('');
  const zh = i18n.language.startsWith('zh');
  const [ignoring, setIgnoring] = useState<AlertRow | null>(null);
  // #135 审查 🔴1：待处理提醒早于所选时间段的条数（后端 stats.olderOpen）；首页待办、角标一直算它们，列表上方提示"另有 N 条"、一键看全部
  const st = useListState<AlertF>('mt-alerts', ALERT_DEFAULTS);
  const [af, setAf] = st;
  const [older, setOlder] = useState(0);
  const url = (f: AlertF, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    // 第 6 批 B6-9f LB-2（AC-35-06 L9 提醒）：按发现时间，默认近 30 天、前端显式发（后端不带时间参数不筛）
    const sp = explicitSpanParams(f);
    for (const k of ['span', 'from', 'to'] as const) {
      const v = sp[k];
      if (v) ps.set(k, v);
    }
    ps.set('status', f.status || 'OPEN');
    if (f.level) ps.set('level', f.level);
    if (f.q.trim()) ps.set('q', f.q.trim());
    if (after) ps.set('after', after);
    return `/api/admin/mt/alerts?${ps}`;
  };
  const ack = async (r: AlertRow) => {
    setErr('');
    try {
      await api(`/api/admin/mt/alerts/${r.id}/ack`, {});
      setDone(t('mt.alert.acked', { what: zh ? r.titleZh : r.titleEn }));
      ref.current?.reload();
      onChanged();
      refreshHome();
    } catch (e) {
      setErr(errorText(t, e));
    }
  };
  const level = (r: AlertRow) => <St ns="level" v={r.level} color={{ HIGH: 'red', MEDIUM: 'gold' }} />;
  const ackBtn = (r: AlertRow) =>
    canAck && r.status === 'OPEN' ? (
      <span className="row-actions">
        {RULE_CATEGORIES.has(r.category) && (
          <Link to="/plans" data-testid={`rule-${r.id}`}>
            {t('mt.alert.goRule')}
          </Link>
        )}{' '}
        <Button size="small" onClick={() => void ack(r)} data-testid={`ack-${r.id}`}>
          {t('mt.alert.ack')}
        </Button>{' '}
        <Button size="small" onClick={() => setIgnoring(r)} data-testid={`ignore-${r.id}`}>
          {t('mt.alert.ignore')}
        </Button>
      </span>
    ) : null;
  const when = (r: AlertRow) => (
    <span className={r.overdue ? 'red' : undefined} data-testid={r.overdue ? `overdue-${r.id}` : undefined}>
      {at(r.createdAt)}
      {r.overdue && ` · ${t('mt.alert.overdue')}`}
    </span>
  );
  return (
    <section className="card">
      <p className="hint">{t('mt.alert.hint')}</p>
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      {err && <Alert type="error" showIcon closable message={err} style={{ marginBottom: 12 }} onClose={() => setErr('')} />}
      <DataList<AlertRow, { high?: number; overdue?: number; olderOpen?: number; from?: string | null; to?: string }, AlertF>
        key={version}
        id="mt-alerts"
        url={url}
        handle={ref}
        defaults={ALERT_DEFAULTS}
        state={st}
        above={
          (af.status || 'OPEN') === 'OPEN' && af.span !== 'all' && !rangeTooLong(af) && older > 0 ? (
            <Alert type="warning" showIcon data-testid="older-open" style={{ marginBottom: 12 }} message={t('mt.alert.older', { n: older })}
              action={<Button size="small" onClick={() => setAf({ span: 'all', from: undefined, to: undefined })} data-testid="older-open-all">{t('mt.alert.olderAll')}</Button>} />
          ) : null
        }
        cleared={{ status: 'OPEN', level: undefined, q: '', span: undefined, from: undefined, to: undefined }}
        filters={[
          { kind: 'search', key: 'q', label: t('mt.alert.search') },
          { kind: 'span' },
          { kind: 'select', key: 'level', label: t('mt.alert.level'), options: ['HIGH', 'MEDIUM'].map((v) => ({ value: v, label: t(`mt.level.${v}`) })), testId: 'alert-level' },
          { kind: 'select', key: 'status', label: t('mt.alert.status'), options: ['OPEN', 'ACK'].map((v) => ({ value: v, label: t(`mt.alertSt.${v}`) })), testId: 'alert-status' },
        ]}
        rowKey={(r) => r.id}
        onData={(d) => {
          onTotal(d);
          setOlder(d.stats?.olderOpen ?? 0);
        }}
        kpis={(s) => [
          { id: 'total', k: t('mt.alert.total'), v: total },
          { id: 'high', k: t('mt.alert.high'), v: s.high ?? 0, red: (s.high ?? 0) > 0 },
          { id: 'overdue', k: t('mt.alert.overdueN'), v: s.overdue ?? 0, red: (s.overdue ?? 0) > 0 },
        ]}
        range={(s) => (s.to ? { from: s.from ?? null, to: s.to } : null)}
        rowProps={(r) => ({ className: r.overdue ? 'row-overdue' : undefined })}
        empty={{ title: t('mt.alert.empty'), desc: t('mt.alert.emptyD') }}
        card={{
          testId: 'alert-card',
          render: (r) => (
            <>
              <div>{level(r)} <b>{zh ? r.titleZh : r.titleEn}</b></div>
              <div className="subtle">{when(r)} · {t(`mt.alertSt.${r.status}`, { defaultValue: r.status })}</div>
              {ackBtn(r)}
            </>
          ),
        }}
        columns={[
          { title: t('mt.alert.level'), key: 'lv', className: 'dl-nowrap', render: (_: unknown, r: AlertRow) => level(r) },
          { title: t('mt.alert.what'), key: 'w', render: (_: unknown, r: AlertRow) => <div><b>{zh ? r.titleZh : r.titleEn}</b>{(zh ? r.bodyZh : r.bodyEn) && <div className="subtle">{zh ? r.bodyZh : r.bodyEn}</div>}</div> },
          { title: t('mt.alert.found'), key: 'at', className: 'dl-nowrap', render: (_: unknown, r: AlertRow) => when(r) },
          { title: t('mt.alert.status'), dataIndex: 'status', className: 'dl-nowrap', render: (v: string, r: AlertRow) => (v === 'OPEN' ? t('mt.alertSt.OPEN') : `${t(`mt.alertSt.${v}`, { defaultValue: v })} ${at(r.ackAt)}`) },
          ...(canAck ? [{ title: t('staff.actions'), key: 'act', className: 'dl-nowrap', render: (_: unknown, r: AlertRow) => ackBtn(r) ?? <span className="subtle">—</span> }] : []),
        ]}
      />
      <ReasonModal
        open={ignoring !== null}
        title={t('mt.alert.ignore')}
        warn={ignoring ? t('mt.alert.ignoreWarn', { what: zh ? ignoring.titleZh : ignoring.titleEn }) : ''}
        okText={t('mt.alert.ignore')}
        danger={false}
        onCancel={() => setIgnoring(null)}
        onOk={async (reason) => {
          if (!ignoring) return;
          await api(`/api/admin/mt/alerts/${ignoring.id}/ignore`, { reason });
          setDone(t('mt.alert.ignored', { what: zh ? ignoring.titleZh : ignoring.titleEn }));
          setIgnoring(null);
          ref.current?.reload();
          onChanged();
          refreshHome();
        }}
      />
    </section>
  );
}

// ------------------------------------------------------------------ 变更记录

interface ChangeF extends ListState {
  source?: string;
  severity?: string;
  login: string;
}
// 下拉筛选没选时是 undefined（antd 的 Select 才显示占位文字），同 AuditPage
const CHANGE_DEFAULTS: ChangeF = { source: undefined, severity: undefined, login: '', sort: 'desc', size: 20 };

/** 一行变更的"改了什么"：手动同步写"手动同步 · 谁 · 结果"，别的写字段 前值 → 后值 */
function changeText(t: TFunction, r: ChangeRow): ReactNode {
  if (r.kind === 'SYNC' && r.field === 'schedule') return t('mt.chg.skipped');
  if (r.kind === 'SYNC') return t('mt.chg.manualSync', { by: r.by ?? '—', result: t(`mt.result.${r.after ?? ''}`, { defaultValue: r.after ?? '' }) });
  return `${t(`mt.chg.field.${r.field}`, { defaultValue: r.field })}：${r.before ?? '—'} → ${r.after ?? '—'}`;
}

function ChangesTab({ version }: { version: number }) {
  const { t } = useTranslation();
  const [total, onTotal] = useTotal();
  const url = (f: ChangeF, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    // 第 6 批 B6-9f LB-2（AC-35-06 L10）：按发现时间，默认近 30 天、前端显式发（后端不带时间参数不筛）
    const sp = explicitSpanParams(f);
    for (const k of ['span', 'from', 'to'] as const) {
      const v = sp[k];
      if (v) ps.set(k, v);
    }
    if (f.source) ps.set('source', f.source);
    if (f.severity) ps.set('severity', f.severity);
    if (f.login.trim()) ps.set('login', f.login.trim());
    if (after) ps.set('after', after);
    return `/api/admin/mt/changes?${ps}`;
  };
  return (
    <section className="card">
      <p className="hint">{t('mt.chg.hint')}</p>
      <DataList<ChangeRow, { from?: string | null; to?: string }, ChangeF>
        key={version}
        id="mt-changes"
        url={url}
        defaults={CHANGE_DEFAULTS}
        cleared={{ source: undefined, severity: undefined, login: '', span: undefined, from: undefined, to: undefined }}
        filters={[
          { kind: 'span' },
          { kind: 'select', key: 'source', label: t('mt.chg.source'), options: ['MT5', 'CRM', 'RECON'].map((v) => ({ value: v, label: t(`mt.chg.src.${v}`) })), testId: 'chg-source' },
          { kind: 'select', key: 'severity', label: t('mt.chg.severity'), options: ['HIGH', 'MEDIUM', 'LOW'].map((v) => ({ value: v, label: t(`mt.chg.sev.${v}`) })), testId: 'chg-severity' },
          { kind: 'text', key: 'login', label: t('mt.acc.login'), testId: 'chg-login' },
        ]}
        rowKey={(r) => r.id}
        onData={onTotal}
        kpis={() => [{ id: 'total', k: t('mt.chg.total'), v: total }]}
        range={(s) => (s.to ? { from: s.from ?? null, to: s.to } : null)}
        empty={{ title: t('mt.chg.empty'), desc: t('mt.chg.emptyD') }}
        card={{
          testId: 'chg-card',
          render: (r) => (
            <>
              <div>{at(r.at)} · {t(`mt.chg.kind.${r.kind}`, { defaultValue: r.kind })}{r.login ? <span className="mono"> {r.login}</span> : null}</div>
              <div data-testid={`chg-${r.id}`}>{changeText(t, r)}</div>
              <div className="subtle">{t(`mt.chg.src.${r.source}`, { defaultValue: r.source })}</div>
            </>
          ),
        }}
        columns={[
          { title: t('mt.chg.at'), dataIndex: 'at', className: 'dl-nowrap', render: (v: string) => at(v) },
          { title: t('mt.chg.kindT'), dataIndex: 'kind', className: 'dl-nowrap', render: (v: string) => t(`mt.chg.kind.${v}`, { defaultValue: v }) },
          { title: t('mt.acc.login'), dataIndex: 'login', className: 'mono dl-nowrap', render: (v: number | null) => v ?? '—' },
          { title: t('mt.chg.what'), key: 'w', render: (_: unknown, r: ChangeRow) => <span data-testid={`chg-${r.id}`}>{changeText(t, r)}</span> },
          { title: t('mt.chg.source'), dataIndex: 'source', className: 'dl-nowrap', render: (v: string) => t(`mt.chg.src.${v}`, { defaultValue: v }) },
          { title: t('mt.chg.ref'), dataIndex: 'orderRef', className: 'mono', render: (v: string | null) => v ?? '—' },
        ]}
      />
    </section>
  );
}

// ------------------------------------------------------------------ 用户组、产品

function GroupsTab({ version }: { version: number }) {
  const { t } = useTranslation();
  const [total, onTotal] = useTotal();
  // 返佣方案第 5 批才有：后端一律 NONE，这里写"未配 → 成交记 0"（原型的写法）
  const rebate = (r: GroupRow) => (r.rebate === 'SET' ? <Tag color="green">{t('mt.grp.rebateSet')}</Tag> : <Tag color="gold">{t('mt.grp.rebateNone')}</Tag>);
  const url = (f: ListState, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    if (after) ps.set('after', after);
    return `/api/admin/mt/groups?${ps}`;
  };
  return (
    <section className="card">
      <p className="hint">{t('mt.grp.hint')}</p>
      <DataList<GroupRow, object, ListState>
        key={version}
        id="mt-groups"
        url={url}
        defaults={{ sort: 'desc', size: 20 }}
        cleared={{}}
        filters={[]}
        rowKey={(r) => r.name}
        onData={onTotal}
        kpis={() => [{ id: 'total', k: t('mt.grp.total'), v: total }, { id: 'norebate', k: t('mt.grp.noRebate'), v: total, d: t('mt.grp.noRebateD') }]}
        empty={{ title: t('mt.grp.empty'), desc: t('mt.grp.emptyD') }}
        card={{ testId: 'grp-card', render: (r) => (<><div className="mono"><b>{r.name}</b> {rebate(r)}</div><div className="subtle">{t('mt.grp.accounts')} {r.accounts ?? 0} · {r.currency ?? '—'} · {t('mt.grp.synced')} {at(r.syncedAt)}</div></>) }}
        columns={[
          { title: t('mt.grp.name'), dataIndex: 'name', className: 'mono' },
          { title: t('mt.grp.accounts'), dataIndex: 'accounts', className: 'num dl-nowrap', render: (v: number | undefined) => v ?? 0 },
          { title: t('mt.grp.rebate'), key: 'rebate', className: 'dl-nowrap', render: (_: unknown, r: GroupRow) => rebate(r) },
          { title: t('mt.grp.currency'), dataIndex: 'currency', render: (v: string | null) => v ?? '—' },
          { title: t('mt.grp.margin'), dataIndex: 'marginMode', render: (v: string | null) => v ?? '—' },
          { title: t('mt.grp.leverage'), dataIndex: 'leverageDefault', render: (v: number | null) => (v ? `1:${v}` : '—') },
          { title: t('mt.grp.synced'), dataIndex: 'syncedAt', className: 'dl-nowrap', render: (v: string) => at(v) },
        ]}
      />
    </section>
  );
}

/** 产品组（原型"产品组"标签）：产品组 = 品种所在的最末一级路径，直接来自 MT5，crm 不建（FL-Q14） */
function PgroupsTab({ version }: { version: number }) {
  const { t } = useTranslation();
  const [total, onTotal] = useTotal();
  const url = (f: ListState, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    if (after) ps.set('after', after);
    return `/api/admin/mt/symbol-groups?${ps}`;
  };
  return (
    <section className="card">
      <p className="hint">{t('mt.pg.hint')}</p>
      <DataList<PgroupRow, object, ListState>
        key={version}
        id="mt-pgroups"
        url={url}
        defaults={{ sort: 'desc', size: 20 }}
        cleared={{}}
        filters={[]}
        rowKey={(r) => r.name}
        onData={onTotal}
        kpis={() => [{ id: 'total', k: t('mt.pg.total'), v: total }]}
        empty={{ title: t('mt.pg.empty'), desc: t('mt.grp.emptyD') }}
        card={{ testId: 'pg-card', render: (r) => (<><div className="mono"><b>{r.name}</b> · {t('mt.pg.count', { n: r.symbols })}</div><div className="subtle mono">{r.list.join('、')}</div></>) }}
        columns={[
          { title: t('mt.pg.name'), dataIndex: 'name', className: 'mono dl-nowrap' },
          { title: t('mt.pg.symbols'), dataIndex: 'symbols', className: 'num dl-nowrap' },
          { title: t('mt.pg.list'), key: 'list', className: 'mono', render: (_: unknown, r: PgroupRow) => r.list.join('、') },
        ]}
      />
    </section>
  );
}

function SymbolsTab({ version }: { version: number }) {
  const { t } = useTranslation();
  const [total, onTotal] = useTotal();
  const url = (f: ListState, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    if (after) ps.set('after', after);
    return `/api/admin/mt/symbols?${ps}`;
  };
  return (
    <section className="card">
      <p className="hint">{t('mt.sym.hint')}</p>
      <DataList<SymbolRow, SymbolStats, ListState>
        key={version}
        id="mt-symbols"
        url={url}
        defaults={{ sort: 'desc', size: 20 }}
        cleared={{}}
        filters={[]}
        rowKey={(r) => r.symbol}
        onData={onTotal}
        kpis={(s) => [
          { id: 'total', k: t('mt.sym.total'), v: s.total ?? total },
          { id: 'sym-new', k: t('mt.sym.kpiNew'), v: s.fresh ?? 0, d: t('mt.sym.kpiRecent', { n: s.recentDays ?? 30 }) },
          { id: 'sym-changed', k: t('mt.sym.kpiChanged'), v: s.changed ?? 0, d: t('mt.sym.kpiChangedD', { n: s.recentDays ?? 30 }) },
        ]}
        empty={{ title: t('mt.sym.empty'), desc: t('mt.grp.emptyD') }}
        card={{ testId: 'sym-card', render: (r) => (<><div className="mono"><b>{r.symbol}</b> <SymbolFlags r={r} /></div><div className="subtle"><span className="mono">{r.path ?? '—'}</span> · {t('mt.sym.digits')} {r.digits ?? '—'} · {t('mt.sym.contract')} {r.contractSize ?? '—'}</div></>) }}
        columns={[
          { title: t('mt.sym.symbol'), dataIndex: 'symbol', className: 'mono dl-nowrap', render: (v: string, r: SymbolRow) => <span>{v} <SymbolFlags r={r} /></span> },
          { title: t('mt.sym.path'), dataIndex: 'path', className: 'mono', render: (v: string | null) => v ?? '—' },
          { title: t('mt.sym.desc'), dataIndex: 'description', render: (v: string | null) => v ?? '—' },
          { title: t('mt.sym.digits'), dataIndex: 'digits', className: 'dl-nowrap', render: (v: number | null) => v ?? '—' },
          { title: t('mt.sym.contract'), dataIndex: 'contractSize', className: 'num dl-nowrap', render: (v?: string | null) => <span data-testid="sym-contract">{v ?? '—'}</span> },
        ]}
      />
    </section>
  );
}

/** H16：近 30 天新增 / 有变化的产品，代码旁标一下（和统计卡同一口径） */
function SymbolFlags({ r }: { r: SymbolRow }) {
  const { t } = useTranslation();
  return (
    <>
      {r.isNew && <Tag color="green" data-testid="sym-new">{t('mt.sym.kpiNew')}</Tag>}
      {r.changed && <Tag color="orange" data-testid="sym-changed">{t('mt.sym.kpiChanged')}</Tag>}
    </>
  );
}

// ------------------------------------------------------------------ 开户单、改杠杆单：人工核对

type CheckResult = { status: string; changed: boolean };

/** 开户单的两个接口（网址写成字面量模板，后台入口检查 check-admin-entries 认得出来） */
const OPEN_API = {
  check: (id: number) => api<CheckResult>(`/api/admin/mt/open/orders/${id}/check`, {}),
  manual: (id: number, status: string, reason: string) => api(`/api/admin/mt/open/orders/${id}/manual`, { status, reason }),
};
/** 改杠杆单的两个接口 */
const LEV_API = {
  check: (id: number) => api<CheckResult>(`/api/admin/mt/leverage/orders/${id}/check`, {}),
  manual: (id: number, status: string, reason: string) => api(`/api/admin/mt/leverage/orders/${id}/manual`, { status, reason }),
};

/** 查 MT5 / 人工标结果 的按钮和弹窗（开户单、改杠杆单共用）。核对只查不重发；人工标是 ★：原因必填、勾选确认 */
function ManualActions({ calls, id, label, onDone, okLabel, failLabel, okText, failText }: {
  calls: typeof OPEN_API;
  id: number;
  label: string;
  onDone: (msg: string) => void;
  okLabel: string;
  failLabel: string;
  okText: string;
  failText: string;
}) {
  const { t } = useTranslation();
  const [mark, setMark] = useState<'DONE' | 'REFUSED' | null>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState('');
  const check = async () => {
    setBusy(true);
    setErr('');
    try {
      const r = await calls.check(id);
      onDone(r.changed ? t('mt.manual.found', { what: label }) : t('mt.manual.notFound', { what: label, status: t(`mt.orderSt.${r.status}`, { defaultValue: r.status }) }));
    } catch (e) {
      setErr(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <div className="row-actions">
      <Button size="small" onClick={() => void check()} loading={busy} disabled={busy} data-testid={`check-${id}`}>{t('mt.manual.check')}</Button>
      <Button size="small" onClick={() => setMark('DONE')} data-testid={`done-${id}`}>{okLabel}</Button>
      <Button size="small" danger onClick={() => setMark('REFUSED')} data-testid={`refuse-${id}`}>{failLabel}</Button>
      {err && <div className="red" role="alert">{err}</div>}
      <ReasonModal
        open={mark !== null}
        title={`${mark === 'DONE' ? okLabel : failLabel} · ${label}`}
        warn={mark === 'DONE' ? okText : failText}
        okText={mark === 'DONE' ? okLabel : failLabel}
        danger={mark === 'REFUSED'}
        onCancel={() => setMark(null)}
        onOk={async (reason) => {
          if (mark) await calls.manual(id, mark, reason);
          setMark(null);
          onDone(t('mt.manual.marked', { what: label, status: mark === 'DONE' ? okLabel : failLabel }));
          refreshHome();
        }}
      />
    </div>
  );
}

interface OpenF extends ListState {
  status?: string;
}

function OpenTab({ me }: { me: Me | null }) {
  const { t } = useTranslation();
  const location = useLocation();
  const initial = new URLSearchParams(location.search).get('status');
  const canMark = can(me, 'SP-04');
  const ref = useRef<DataListHandle | null>(null);
  const [done, setDone] = useState('');
  const [meta, setMeta] = useState<{ paused?: boolean; connected?: boolean; manual?: number; unknown?: number }>({});
  const url = (f: OpenF, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    if (f.status) ps.set('status', f.status);
    if (after) ps.set('after', after);
    return `/api/admin/mt/open/orders?${ps}`;
  };
  const after = (msg: string) => {
    setDone(msg);
    ref.current?.reload();
  };
  const actions = (r: OpenOrder) =>
    canMark && (r.status === 'UNKNOWN' || r.status === 'MANUAL') ? (
      <ManualActions calls={OPEN_API} id={r.id} label={r.orderNo} onDone={after}
        okLabel={t('mt.open.markDone')} failLabel={t('mt.open.markVoid')} okText={t('mt.open.markDoneWarn', { login: r.login ?? '—' })} failText={t('mt.open.markVoidWarn', { login: r.login ?? '—' })} />
    ) : null;
  const status = (r: OpenOrder) => <St ns="orderSt" v={r.status} color={ORDER_COLOR} />;
  return (
    <section className="card">
      <p className="hint">{t('mt.open.hint')}</p>
      {meta.connected === false && <Alert type="error" showIcon message={t('mt.open.disconnected')} style={{ marginBottom: 12 }} data-testid="open-disconnected" />}
      {/* 暂停开户的开关挪到 设置 › 应急开关（#46 偏离第 3 条）；这里只显示现在的状态 */}
      {meta.paused !== undefined && (
        <div className="row between mt-pause" data-testid="open-pause">
          <span>{meta.paused ? <Tag color="red">{t('mt.open.paused')}</Tag> : <Tag color="green">{t('mt.open.running')}</Tag>}</span>
          {can(me, 'XT-05') && <Link to="/settings/switches" data-testid="open-pause-link">{t('mt.open.goSwitches')}</Link>}
        </div>
      )}
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      <DataList<OpenOrder, { paused?: boolean; connected?: boolean; manual?: number; unknown?: number }, OpenF>
        id="mt-open"
        url={url}
        handle={ref}
        defaults={{ status: undefined, sort: 'desc', size: 10 }}
        initial={initial ? { status: initial } : undefined}
        cleared={{ status: undefined }}
        filters={[{ kind: 'select', key: 'status', label: t('mt.open.status'), options: ['MANUAL', 'UNKNOWN', 'SENDING', 'DONE', 'REFUSED'].map((v) => ({ value: v, label: t(`mt.orderSt.${v}`) })), testId: 'open-status' }]}
        rowKey={(r) => r.id}
        onData={(d) => setMeta(d.stats ?? {})}
        kpis={(s) => [
          { id: 'manual', k: t('mt.open.manualN'), v: s.manual ?? 0, red: (s.manual ?? 0) > 0 },
          { id: 'unknown', k: t('mt.open.unknownN'), v: s.unknown ?? 0 },
        ]}
        empty={{ title: t('mt.open.empty'), desc: t('mt.open.emptyD') }}
        card={{
          testId: 'open-card',
          render: (r) => (
            <>
              <div><b className="mono">{r.orderNo}</b> {status(r)}</div>
              <div className="subtle">{r.customerNo ?? '—'} · {r.type ?? r.group} · 1:{r.leverage} · {t('mt.acc.login')} {r.login ?? '—'}</div>
              <div className="subtle">{at(r.createdAt)}{r.error ? ` · ${r.error}` : ''}</div>
              {actions(r)}
            </>
          ),
        }}
        columns={[
          { title: t('mt.open.no'), dataIndex: 'orderNo', className: 'mono dl-nowrap' },
          { title: t('mt.acc.customer'), key: 'c', render: (_: unknown, r: OpenOrder) => <Customer id={r.customerId} no={r.customerNo} name={r.customerName} /> },
          { title: t('mt.acc.type'), key: 'type', render: (_: unknown, r: OpenOrder) => <div>{r.type ?? '—'}<div className="subtle mono">{r.group}</div></div> },
          { title: t('mt.acc.leverage'), dataIndex: 'leverage', className: 'dl-nowrap', render: (v: number) => `1:${v}` },
          { title: t('mt.acc.login'), dataIndex: 'login', className: 'mono dl-nowrap', render: (v: number | null) => v ?? '—' },
          { title: t('mt.open.status'), key: 'st', render: (_: unknown, r: OpenOrder) => <div>{status(r)}{r.error && <div className="subtle">{r.error}</div>}</div> },
          { title: t('mt.open.created'), dataIndex: 'createdAt', className: 'dl-nowrap', render: (v: string) => at(v) },
          ...(canMark ? [{ title: t('staff.actions'), key: 'act', className: 'dl-nowrap', render: (_: unknown, r: OpenOrder) => actions(r) ?? <span className="subtle">—</span> }] : []),
        ]}
      />
    </section>
  );
}

function LeverageTab({ me }: { me: Me | null }) {
  const { t } = useTranslation();
  const location = useLocation();
  const initial = new URLSearchParams(location.search).get('status');
  const canMark = can(me, 'SP-09');
  const ref = useRef<DataListHandle | null>(null);
  const [done, setDone] = useState('');
  // #46 审查：首页待办"改杠杆单 N 张待人工核对"带 ?status=MANUAL 进来，只列待人工的（和开户单一样）
  const url = (f: OpenF, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    if (f.status) ps.set('status', f.status);
    if (after) ps.set('after', after);
    return `/api/admin/mt/leverage/orders?${ps}`;
  };
  const after = (msg: string) => {
    setDone(msg);
    ref.current?.reload();
  };
  const actions = (r: LevOrder) =>
    canMark && (r.status === 'UNKNOWN' || r.status === 'MANUAL') ? (
      <ManualActions calls={LEV_API} id={r.id} label={r.orderNo} onDone={after}
        okLabel={t('mt.lev.markDone')} failLabel={t('mt.lev.markFail')} okText={t('mt.lev.markDoneWarn', { login: r.login, to: r.to })} failText={t('mt.lev.markFailWarn', { login: r.login, from: r.from })} />
    ) : null;
  const status = (r: LevOrder) => <St ns="orderSt" v={r.status} color={ORDER_COLOR} />;
  const why = (r: LevOrder) => r.rejectReason || r.error || '';
  return (
    <section className="card">
      <p className="hint">{t('mt.lev.hint')}</p>
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      <DataList<LevOrder, { manual?: number; unknown?: number }, OpenF>
        id="mt-leverage"
        url={url}
        handle={ref}
        defaults={{ status: undefined, sort: 'desc', size: 10 }}
        initial={initial ? { status: initial } : undefined}
        cleared={{ status: undefined }}
        filters={[{ kind: 'select', key: 'status', label: t('mt.open.status'), options: ['MANUAL', 'UNKNOWN', 'PENDING', 'SENDING', 'DONE', 'REFUSED', 'REJECTED', 'WITHDRAWN'].map((v) => ({ value: v, label: t(`mt.orderSt.${v}`) })), testId: 'lev-status' }]}
        rowKey={(r) => r.id}
        kpis={(s) => [
          { id: 'manual', k: t('mt.open.manualN'), v: s.manual ?? 0, red: (s.manual ?? 0) > 0 },
          { id: 'unknown', k: t('mt.open.unknownN'), v: s.unknown ?? 0 },
        ]}
        empty={{ title: t('mt.lev.empty'), desc: t('mt.lev.emptyD') }}
        card={{
          testId: 'lev-card',
          render: (r) => (
            <>
              <div><b className="mono">{r.orderNo}</b> {status(r)}</div>
              <div className="subtle">{r.customerNo ?? '—'} · <span className="mono">{r.login}</span> · 1:{r.from} → 1:{r.to}</div>
              {why(r) && <div className="subtle">{why(r)}</div>}
              {actions(r)}
            </>
          ),
        }}
        columns={[
          { title: t('mt.open.no'), dataIndex: 'orderNo', className: 'mono dl-nowrap' },
          { title: t('mt.acc.customer'), key: 'c', render: (_: unknown, r: LevOrder) => <Customer id={r.customerId} no={r.customerNo} name={r.customerName} /> },
          { title: t('mt.acc.login'), dataIndex: 'login', className: 'mono dl-nowrap' },
          { title: t('mt.lev.change'), key: 'ch', className: 'dl-nowrap', render: (_: unknown, r: LevOrder) => `1:${r.from} → 1:${r.to}` },
          { title: t('mt.open.status'), key: 'st', render: (_: unknown, r: LevOrder) => <div>{status(r)}{why(r) && <div className="subtle">{why(r)}</div>}</div> },
          { title: t('mt.lev.reason'), dataIndex: 'reason', render: (v: string | null) => v || '—' },
          { title: t('mt.open.created'), dataIndex: 'createdAt', className: 'dl-nowrap', render: (v: string) => at(v) },
          ...(canMark ? [{ title: t('staff.actions'), key: 'act', className: 'dl-nowrap', render: (_: unknown, r: LevOrder) => actions(r) ?? <span className="subtle">—</span> }] : []),
        ]}
      />
    </section>
  );
}

// ------------------------------------------------------------------ 账户类型

/** 杠杆档位输入"100, 200, 500" → [100, 200, 500]；有不是 1～1000 整数的回 null（和后端 LEVERAGE_TIER_RANGE 同一条规则） */
export function parseTiers(s: string): number[] | null {
  const parts = s.split(/[,，\s]+/).filter(Boolean);
  if (parts.length === 0) return null;
  const out: number[] = [];
  for (const p of parts) {
    if (!/^\d+$/.test(p)) return null;
    const n = Number(p);
    if (n < 1 || n > 1000) return null;
    out.push(n);
  }
  return [...new Set(out)].sort((a, b) => a - b);
}

const CODE_RE = /^[A-Z][A-Z0-9_]{1,31}$/;

function TypeModal({ row, onClose, onSaved }: { row: AccountType | 'new' | null; onClose: () => void; onSaved: (code: string) => void }) {
  const { t } = useTranslation();
  const isNew = row === 'new';
  const [code, setCode] = useState('');
  const [nameZh, setNameZh] = useState('');
  const [nameEn, setNameEn] = useState('');
  const [group, setGroup] = useState('');
  const [tiers, setTiers] = useState('');
  const [visible, setVisible] = useState(false);
  const [sort, setSort] = useState<number | null>(0);
  useEffect(() => {
    if (!row) return;
    const r = row === 'new' ? null : row;
    setCode(r?.code ?? '');
    setNameZh(r?.nameZh ?? '');
    setNameEn(r?.nameEn ?? '');
    setGroup(r?.group ?? '');
    setTiers(r ? r.tiers.join(', ') : '');
    setVisible(r?.visible ?? false);
    setSort(r?.sort ?? 0);
  }, [row]);
  const check = () => {
    const bad: string[] = [];
    if (isNew && !CODE_RE.test(code.trim().toUpperCase())) bad.push(t('mt.type.badCode'));
    if (!nameZh.trim() || !nameEn.trim() || !group.trim()) bad.push(t('mt.type.required'));
    if (!parseTiers(tiers)) bad.push(t('mt.type.badTiers'));
    return bad.join('；');
  };
  return (
    <ReasonModal
      open={row !== null}
      title={isNew ? t('mt.type.add') : t('mt.type.editTitle', { code })}
      warn={t('mt.type.warn')}
      okText={t('mt.type.save')}
      danger={false}
      check={check}
      onCancel={onClose}
      onOk={async (reason) => {
        const c = code.trim().toUpperCase();
        await api(`/api/admin/mt/account-types/${encodeURIComponent(c)}`, { nameZh: nameZh.trim(), nameEn: nameEn.trim(), group: group.trim(), tiers: parseTiers(tiers), visible, sort: sort ?? 0, reason });
        onSaved(c);
      }}
    >
      {isNew && (
        <label className="field">
          <span className="field-label">{t('mt.type.code')}</span>
          <Input aria-label={t('mt.type.code')} value={code} maxLength={32} onChange={(e) => setCode(e.target.value.toUpperCase())} placeholder="VIP" />
        </label>
      )}
      <label className="field">
        <span className="field-label">{t('mt.type.nameZh')}</span>
        <Input aria-label={t('mt.type.nameZh')} value={nameZh} maxLength={64} onChange={(e) => setNameZh(e.target.value)} />
      </label>
      <label className="field">
        <span className="field-label">{t('mt.type.nameEn')}</span>
        <Input aria-label={t('mt.type.nameEn')} value={nameEn} maxLength={64} onChange={(e) => setNameEn(e.target.value)} />
      </label>
      <label className="field">
        <span className="field-label">{t('mt.type.group')}</span>
        <Input aria-label={t('mt.type.group')} className="mono" value={group} maxLength={64} onChange={(e) => setGroup(e.target.value)} />
      </label>
      <label className="field">
        <span className="field-label">{t('mt.type.tiers')}</span>
        <Input aria-label={t('mt.type.tiers')} value={tiers} onChange={(e) => setTiers(e.target.value)} placeholder="100, 200, 500" />
      </label>
      <label className="field">
        <span className="field-label">{t('mt.type.sort')}</span>
        <InputNumber aria-label={t('mt.type.sort')} value={sort} min={0} max={9999} precision={0} onChange={(v) => setSort(v)} />
      </label>
      <Checkbox checked={visible} onChange={(e) => setVisible(e.target.checked)} style={{ marginBottom: 12 }}>{t('mt.type.visible')}</Checkbox>
    </ReasonModal>
  );
}

/** 账户类型列表 + 新增 / 编辑（设置 › 账户类型用，#46 偏离第 2 条从 MT5 页挪过去） */
export function TypesTab({ me }: { me: Me | null }) {
  const { t, i18n } = useTranslation();
  const canEdit = can(me, 'XT-02');
  const ref = useRef<DataListHandle | null>(null);
  const [edit, setEdit] = useState<AccountType | 'new' | null>(null);
  const [done, setDone] = useState('');
  const zh = i18n.language.startsWith('zh');
  const url = (f: ListState, after: string | null) => {
    const ps = new URLSearchParams({ size: String(f.size) });
    if (after) ps.set('after', after);
    return `/api/admin/mt/account-types?${ps}`;
  };
  const tiers = (r: AccountType) => r.tiers.map((x) => `1:${x}`).join('、');
  const editBtn = (r: AccountType) => (canEdit ? <Button size="small" onClick={() => setEdit(r)} data-testid={`type-edit-${r.code}`}>{t('mt.type.edit')}</Button> : null);
  return (
    <section className="card">
      <div className="row between">
        <p className="hint">{t('mt.type.hint')}</p>
        {canEdit && <Button onClick={() => setEdit('new')} data-testid="type-add">{t('mt.type.add')}</Button>}
      </div>
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      <DataList<AccountType, object, ListState>
        id="mt-types"
        url={url}
        handle={ref}
        defaults={PLAIN}
        cleared={{}}
        filters={[]}
        rowKey={(r) => r.code}
        empty={{ title: t('mt.type.empty'), desc: t('mt.type.emptyD') }}
        card={{
          testId: 'type-card',
          render: (r) => (
            <>
              <div><b>{zh ? r.nameZh : r.nameEn}</b> <span className="subtle mono">{r.code}</span> {r.visible ? <Tag color="green">{t('mt.type.shown')}</Tag> : <Tag>{t('mt.type.hidden')}</Tag>}</div>
              <div className="subtle"><span className="mono">{r.group}</span> · {tiers(r)}</div>
              {editBtn(r)}
            </>
          ),
        }}
        columns={[
          { title: t('mt.type.code'), dataIndex: 'code', className: 'mono dl-nowrap' },
          { title: t('mt.type.name'), key: 'n', render: (_: unknown, r: AccountType) => <div>{r.nameZh}<div className="subtle">{r.nameEn}</div></div> },
          { title: t('mt.type.group'), dataIndex: 'group', className: 'mono' },
          { title: t('mt.type.tiers'), key: 'tiers', render: (_: unknown, r: AccountType) => tiers(r) },
          { title: t('mt.type.visibleT'), dataIndex: 'visible', className: 'dl-nowrap', render: (v: boolean) => (v ? <Tag color="green">{t('mt.type.shown')}</Tag> : <Tag>{t('mt.type.hidden')}</Tag>) },
          { title: t('mt.type.sort'), dataIndex: 'sort', className: 'dl-nowrap' },
          ...(canEdit ? [{ title: t('staff.actions'), key: 'act', className: 'dl-nowrap', render: (_: unknown, r: AccountType) => editBtn(r) } as DataListColumn<AccountType>] : []),
        ]}
      />
      <TypeModal
        row={edit}
        onClose={() => setEdit(null)}
        onSaved={(code) => {
          setEdit(null);
          setDone(t('mt.type.saved', { code }));
          ref.current?.reload();
        }}
      />
    </section>
  );
}
