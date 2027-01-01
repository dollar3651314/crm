import { Fragment, useCallback, useEffect, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { Alert, Button, Checkbox, Descriptions, Empty, Input, Modal, Result, Select, Skeleton, Space, Table, Tag, type ModalProps } from 'antd';
import { useTranslation } from 'react-i18next';
import { REASON_COUNT } from '../config/limits';
import { ApiError, api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { useNarrow } from '../hooks';
import { Kpis, StaffTabs } from '../components/ListBits';
import { DataScopeLabel, dataScopeColumn, dataScopeOptions } from '../components/DataList';
import { ListEmpty, RangeTooLong, SpanFilter, rangeTooLong, spanParams, type SpanValue } from '../components/ListFilters';
import { useListState } from '../listState';
import { PageHead } from '../components/PageHead';
import { roleLabel } from '../config/roleName';
import { useLatestRequest } from '../useLatestRequest';

/** 员工列表、详情里的一行（时间是服务器时间，到分钟） */
export interface StaffRow {
  id: number;
  name: string;
  email: string;
  roleId: number;
  roleName: string;
  roleCode: string | null;
  /** VOIDED = 邀请已作废（首位超管激活时自动作废其余邀请，🟡2 Amos 12-10）：不算已禁用、不能恢复 */
  status: 'INVITED' | 'ACTIVE' | 'DISABLED' | 'VOIDED';
  has2fa: boolean;
  resetPending: boolean;
  /** 重置后 24 小时没重新绑，已作废（要再重置一次） */
  resetExpired: boolean;
  lastLoginAt: string | null;
  createdAt: string | null;
  /** 角色上的数据范围（第 1 批 D4-1 后端给；列表"数据范围"一列和筛选，D4-2） */
  dataScope?: 'ALL' | 'TEAM' | 'OWN';
  /** 当前所在团队（V43 员工团队段的当前段；没有为空串） */
  team?: string;
  teamId?: number | null;
  /** 能点哪些按钮（后端按权限点、状态、最后一个超管算好；执行时后端再判一次） */
  self?: boolean;
  canReset2fa?: boolean;
  canResendInvite?: boolean;
  canDisable?: boolean;
  canRestore?: boolean;
  /**
   * 只差一条不能恢复时给原因：ROLE_DISABLED 角色已停用（PR #13 产品审查 🟡2）；HIGH_RISK_ROLE 角色带 ★、自己不是超管（Amos 12-10 默认③）。
   * 恢复按钮灰掉、下面写原因
   */
  restoreBlocked?: string | null;
  canChangeRole?: boolean;
  /** 不是超管、对方现在的角色带 ★：改角色弹窗提示"改走后只有超管能改回来"（PR #14 产品审查 🟡3；照样能改走） */
  fromStarRole?: boolean;
  lastSuperAdmin?: boolean;
}
export interface StaffDetail extends StaffRow {
  /** 邀请已作废的：原因、时间（服务器时间）、谁 */
  voided?: { at: string | null; by: string; reason: string };
  /** 这个邮箱已经用来新建了员工：现在用着它的那条（后端按邮箱找；PR #14 产品审查 🟡1） */
  reusedBy?: { id: number; name: string };
}
interface RoleOption {
  id: number;
  name: string;
  code: string;
  /** 带 ★ 权限点 */
  highRisk?: boolean;
  /** 不是超管时带 ★ 的为 false：选项灰掉（Amos 12-10 默认③，后端执行时再判一次） */
  assignable?: boolean;
  /** 销售、销售主管：新建要选团队（R-14-05） */
  needsTeam?: boolean;
}

interface TeamOption {
  id: number;
  name: string;
}

/** 团队下拉（一页给全） */
function useTeams(open: boolean) {
  const [teams, setTeams] = useState<TeamOption[]>([]);
  useEffect(() => {
    if (!open) return;
    let live = true;
    // 同客户标签目录：按页取到没有下一页（后端现在一页给全，next 为空）
    (async () => {
      const all: TeamOption[] = [];
      let after: string | null = null;
      for (let i = 0; i < 20; i++) {
        const r: { items: TeamOption[]; next: string | null } = await api<{ items: TeamOption[]; next: string | null }>(`/api/admin/teams?size=50${after ? `&after=${encodeURIComponent(after)}` : ''}`);
        all.push(...r.items);
        after = r.next;
        if (!after) break;
      }
      if (live) setTeams(all);
    })().catch(() => live && setTeams([]));
    return () => {
      live = false;
    };
  }, [open]);
  return teams;
}

/** 角色下拉的选项：带 ★、自己不能分的灰掉，后面写"（★ 只有超管能分）"（括号在翻译里：中文全角、英文半角，PR #14 产品审查 🟡2） */
function roleOptions(roles: RoleOption[], t: (k: string) => string) {
  return roles.map((r) => ({
    value: r.id,
    disabled: r.assignable === false,
    label: r.assignable === false ? `${roleLabel(r.code, r.name)}${t('staff.starRoleOnlySa')}` : roleLabel(r.code, r.name),
  }));
}

const STATUS_COLOR: Record<string, string> = { INVITED: 'gold', ACTIVE: 'green', DISABLED: 'default', VOIDED: 'purple' };

function StatusTag({ v }: { v: string }) {
  const { t } = useTranslation();
  return (
    <Tag color={STATUS_COLOR[v]} className="tag-wrap">
      {t(`staff.st.${v}`)}
    </Tag>
  );
}

/** 2FA 一栏：已重置待绑 / 重置已过期 / 已绑 / 没绑（列表和详情共用） */
function TwoFa({ r }: { r: StaffRow }) {
  const { t } = useTranslation();
  // 标签可换行（手机 390 宽时"2FA 已重置·待重新绑定"不把角色一栏挤出去，PR #10 产品复审 🟢1）
  if (r.resetPending) return <Tag color="orange" className="tag-wrap">{t('staff.resetPending')}</Tag>;
  // 过期了：标签里写明要再重置一次（PR #10 产品复审 🟢5）
  if (r.resetExpired) return <Tag color="red" className="tag-wrap">{t('staff.resetExpired')}</Tag>;
  return <>{r.has2fa ? t('staff.bound') : t('staff.unbound')}</>;
}

/** 没有权限点：不显示内容，显示"无权限"（R-31-01）；直接输网址进来也一样。给"回首页"按钮（PR #12 产品审查 🟢3），首页人人都能看 */
export function NoPermission() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  return (
    <Result
      status="403"
      title={t('staff.noPermission')}
      extra={
        <Button type="primary" onClick={() => navigate('/home')}>
          {t('staff.backHome')}
        </Button>
      }
    />
  );
}

/**
 * ★ 操作的确认弹窗（说明书 31：★ 要二次确认 + 写原因）：原因必填、勾"我已确认"才能提交；后端回错就留在弹窗里显示。
 */
export function ReasonModal({ open, title, warn, okText, onCancel, onOk, children, check, danger = true, onRefresh, staleCodes = ['STATE_CHANGED'] }: {
  open: boolean;
  title: string;
  warn: string;
  okText: string;
  onCancel: () => void;
  onOk: (reason: string) => Promise<void>;
  /** 原因上面的其他字段（改角色的"新角色"） */
  children?: ModalProps['children'];
  /** 其他字段的前端校验：回错误文字就不调接口 */
  check?: () => string;
  danger?: boolean;
  /** 后端回 STATE_CHANGED（这位员工刚被别人改过）时，红框里给"刷新"按钮：关弹窗、重新拉列表或详情（和编辑角色页的 ROLE_CHANGED 一样，PR #13 产品审查 🟡4） */
  onRefresh?: () => void;
  /** 哪些错误码算"被别人改过、要刷新"（默认 STATE_CHANGED；客户档案改销售加 SALES_CHANGED，AC-12-60） */
  staleCodes?: string[];
}) {
  const { t } = useTranslation();
  const [stale, setStale] = useState(false);
  const [reason, setReason] = useState('');
  const [confirmed, setConfirmed] = useState(false);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    if (open) {
      setReason('');
      setConfirmed(false);
      setError('');
      setStale(false);
    }
  }, [open]);
  const submit = async () => {
    const bad = check?.();
    if (bad) return setError(bad);
    if (!reason.trim()) return setError(t('staff.reasonRequired'));
    if (!confirmed) return setError(t('staff.confirmRequired'));
    setBusy(true);
    setError('');
    setStale(false);
    try {
      await onOk(reason.trim());
    } catch (e) {
      setStale(e instanceof ApiError && staleCodes.includes(e.code));
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal open={open} title={title} onCancel={onCancel} onOk={() => void submit()} okText={okText} okButtonProps={{ danger, loading: busy, disabled: busy }} cancelText={t('staff.cancel')} destroyOnHidden>
      <Alert type="warning" showIcon message={warn} style={{ marginBottom: 12 }} />
      {children}
      <label className="field">
        <span className="field-label">{t('staff.reason')}</span>
        <Input.TextArea rows={2} aria-label={t('staff.reason')} count={REASON_COUNT} value={reason} onChange={(e) => setReason(e.target.value)} />
      </label>
      <Checkbox checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)}>
        {t('staff.confirmCheck')}
      </Checkbox>
      {error && (
        <Alert
          type="error"
          role="alert"
          data-testid="modal-error"
          message={error}
          style={{ marginTop: 12 }}
          action={
            stale && onRefresh ? (
              <Button size="small" onClick={onRefresh}>
                {t('staff.refresh')}
              </Button>
            ) : undefined
          }
        />
      )}
    </Modal>
  );
}

/** 新建员工（XT-01 ★）：邮箱、姓名、角色、原因、二次确认 → 发邀请邮件（72 小时） */
function CreateModal({ open, onClose, onCreated }: { open: boolean; onClose: () => void; onCreated: (id: number) => void }) {
  const { t } = useTranslation();
  const [roles, setRoles] = useState<RoleOption[]>([]);
  const [email, setEmail] = useState('');
  const [name, setName] = useState('');
  const [roleId, setRoleId] = useState<number | undefined>();
  const [teamId, setTeamId] = useState<number | undefined>();
  const [reason, setReason] = useState('');
  const [confirmed, setConfirmed] = useState(false);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const teams = useTeams(open);
  const needsTeam = roles.find((x) => x.id === roleId)?.needsTeam === true;
  useEffect(() => {
    if (!open) return;
    setEmail('');
    setName('');
    setRoleId(undefined);
    setTeamId(undefined);
    setReason('');
    setConfirmed(false);
    setError('');
    // crm-latest-request#2：关了再开时，上一次的回应后回来不写
    let live = true;
    api<RoleOption[]>('/api/admin/staff/roles')
      .then((v) => { if (live) setRoles(v); })
      .catch((e: unknown) => { if (live) setError(errorText(t, e)); });
    return () => { live = false; };
  }, [open, t]);
  const submit = async () => {
    if (!email.trim() || !name.trim() || !roleId) return setError(t('staff.fillAll'));
    if (needsTeam && !teamId) return setError(t('staff.pickTeam'));
    if (!reason.trim()) return setError(t('staff.reasonRequired'));
    if (!confirmed) return setError(t('staff.confirmRequired'));
    setBusy(true);
    setError('');
    try {
      const r = await api<{ id: number }>('/api/admin/staff', { email: email.trim(), name: name.trim(), roleId, ...(teamId ? { teamId } : {}), reason: reason.trim(), confirm: true });
      onCreated(r.id);
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal open={open} title={t('staff.create')} onCancel={onClose} onOk={() => void submit()} okText={t('staff.sendInvite')} okButtonProps={{ loading: busy, disabled: busy }} cancelText={t('staff.cancel')} destroyOnHidden>
      <label className="field">
        <span className="field-label">{t('staff.email')}</span>
        <Input type="email" value={email} onChange={(e) => setEmail(e.target.value)} />
      </label>
      <label className="field">
        <span className="field-label">{t('staff.name')}</span>
        <Input maxLength={64} value={name} onChange={(e) => setName(e.target.value)} />
      </label>
      <label className="field">
        <span className="field-label">{t('staff.role')}</span>
        <Select<number> aria-label={t('staff.role')} style={{ width: '100%' }} value={roleId} onChange={setRoleId} options={roleOptions(roles, t)} />
      </label>
      <label className="field">
        <span className="field-label">{t('staff.team')}</span>
        <Select<number> allowClear aria-label={t('staff.team')} style={{ width: '100%' }} value={teamId} onChange={setTeamId}
          options={teams.map((x) => ({ value: x.id, label: x.name }))} />
      </label>
      <p className="hint">{t('staff.salesLater')}</p>
      <label className="field">
        <span className="field-label">{t('staff.reason')}</span>
        <Input.TextArea rows={2} aria-label={t('staff.reason')} count={REASON_COUNT} value={reason} onChange={(e) => setReason(e.target.value)} />
      </label>
      <Checkbox checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)}>
        {t('staff.confirmCheck')}
      </Checkbox>
      {error && <Alert type="error" role="alert" data-testid="modal-error" message={error} style={{ marginTop: 12 }} />}
    </Modal>
  );
}

/** 后端写进审计的作废原因（InviteService.VOID_REASON）：英文界面换成翻译 */
const VOID_REASON_ZH = '首位超管激活时自动作废';

type ActionKey = 'reset' | 'resend' | 'disable' | 'restore' | 'role' | 'team';

/**
 * 一位员工能点的按钮 + 对应的确认弹窗（列表行里和详情页共用；按后端算好的 can* 显示，后端执行时再判一次）。
 * 都是 ★（XT-01 / XT-09）：原因必填、二次确认。改角色：选新角色（只列启用的、能分的）。
 */
function StaffActions({ r, size, onDone, onReload }: { r: StaffRow; size?: 'small'; onDone: (msg: string) => void; onReload: () => void }) {
  const { t } = useTranslation();
  const [modal, setModal] = useState<ActionKey | null>(null);
  const [roles, setRoles] = useState<RoleOption[]>([]);
  const [roleId, setRoleId] = useState<number | undefined>();
  const [teamId, setTeamId] = useState<number | undefined>();
  const teams = useTeams(modal === 'team');
  const open = (k: ActionKey) => {
    setModal(k);
    if (k === 'team') setTeamId(undefined);
    if (k === 'role') {
      setRoleId(undefined);
      api<RoleOption[]>('/api/admin/staff/roles')
        .then((rs) => setRoles(rs.filter((x) => x.id !== r.roleId)))
        .catch(() => setRoles([]));
    }
  };
  const post = (path: string, body: object, msg: string) => async () => {
    await api(`/api/admin/staff/${r.id}/${path}`, body);
    setModal(null);
    onDone(msg);
  };
  const close = () => setModal(null);
  /** STATE_CHANGED 的"刷新"：关弹窗、重新拉列表（宽屏行里）或详情（详情页，手机只在详情页操作） */
  const refresh = () => {
    setModal(null);
    onReload();
  };
  const blocked = !r.canRestore && (r.restoreBlocked === 'ROLE_DISABLED' || r.restoreBlocked === 'HIGH_RISK_ROLE');
  return (
    <>
      <div className="staff-actions">
        <Space wrap size={4}>
          {r.canChangeRole && (
            <Button size={size} onClick={() => open('role')}>
              {t('staff.changeRole')}
            </Button>
          )}
          {/* 设团队只放在详情页：列表 1280 宽再多一个按钮就横滑（e2e staff-roles-layout） */}
          {r.canChangeRole && size !== 'small' && (
            <Button size={size} onClick={() => open('team')}>
              {t('staff.setTeam')}
            </Button>
          )}
          {r.canResendInvite && (
            <Button size={size} onClick={() => open('resend')}>
              {t('staff.resend')}
            </Button>
          )}
          {r.canRestore && (
            <Button size={size} onClick={() => open('restore')}>
              {t('staff.restore')}
            </Button>
          )}
          {blocked && (
            <Button size={size} disabled aria-describedby={`restore-blocked-${r.id}`}>
              {t('staff.restore')}
            </Button>
          )}
          {r.canDisable && (
            <Button size={size} danger onClick={() => open('disable')}>
              {t('staff.disable')}
            </Button>
          )}
          {r.canReset2fa && (
            <Button size={size} danger onClick={() => open('reset')}>
              {t('staff.reset2fa')}
            </Button>
          )}
        </Space>
        {/* 原因单独一行、限宽可断行：放在按钮旁边会把宽屏列表的操作列撑出屏幕（e2e 1280 宽量出来的） */}
        {blocked && (
          <div className="hint-inline restore-blocked" id={`restore-blocked-${r.id}`} data-testid="restore-blocked">
            {t(`staff.restoreBlocked_${r.restoreBlocked}`, { role: r.roleName })}
          </div>
        )}
      </div>
      {modal === 'reset' && (
        <ReasonModal open title={t('staff.reset2faTitle', { name: r.name })} warn={t('staff.reset2faWarn')} okText={t('staff.reset2fa')} onCancel={close} onRefresh={refresh}
          onOk={(reason) => post('reset-2fa', { reason, confirm: true }, t('staff.reset2faDone'))()} />
      )}
      {modal === 'resend' && (
        <ReasonModal open title={t('staff.resendTitle', { name: r.name })} warn={t('staff.resendWarn')} okText={t('staff.resend')} onCancel={close} onRefresh={refresh}
          onOk={(reason) => post('resend-invite', { reason, confirm: true }, t('staff.resendDone'))()} />
      )}
      {modal === 'disable' && (
        <ReasonModal open title={t('staff.disableTitle', { name: r.name })} warn={t(r.status === 'INVITED' ? 'staff.disableWarnInvited' : 'staff.disableWarn')} okText={t('staff.disable')} onCancel={close} onRefresh={refresh}
          onOk={(reason) => post('disable', { reason, confirm: true }, t('staff.disableDone', { name: r.name }))()} />
      )}
      {modal === 'restore' && (
        <ReasonModal open danger={false} title={t('staff.restoreTitle', { name: r.name })} warn={t('staff.restoreWarn')} okText={t('staff.restore')} onCancel={close} onRefresh={refresh}
          onOk={(reason) => post('restore', { reason, confirm: true }, t('staff.restoreDone', { name: r.name }))()} />
      )}
      {modal === 'team' && (
        <ReasonModal open danger={false} title={t('staff.setTeamTitle', { name: r.name })} warn={t('staff.setTeamWarn')} okText={t('staff.save')} onCancel={close} onRefresh={refresh}
          check={() => (teamId ? '' : t('staff.pickTeam'))}
          onOk={(reason) => post('team', { teamId, reason, confirm: true }, t('staff.setTeamDone', { name: r.name }))()}>
          <label className="field">
            <span className="field-label">{t('staff.team')}</span>
            <Select<number> aria-label={t('staff.team')} style={{ width: '100%' }} value={teamId} onChange={setTeamId}
              options={teams.filter((x) => x.id !== r.teamId).map((x) => ({ value: x.id, label: x.name }))} />
          </label>
        </ReasonModal>
      )}
      {modal === 'role' && (
        <ReasonModal open danger={false} title={t('staff.changeRoleTitle', { name: r.name })} warn={t('staff.changeRoleWarn')} okText={t('staff.save')} onCancel={close} onRefresh={refresh}
          check={() => (roleId ? '' : t('staff.pickRole'))}
          onOk={(reason) => post('role', { roleId, reason, confirm: true }, t('staff.changeRoleDone', { name: r.name }))()}>
          {r.fromStarRole && (
            <div className="hint-inline" data-testid="from-star-role" style={{ marginBottom: 8 }}>
              {t('staff.fromStarRole', { role: r.roleName })}
            </div>
          )}
          <label className="field">
            <span className="field-label">{t('staff.newRole')}</span>
            <Select<number> aria-label={t('staff.newRole')} style={{ width: '100%' }} value={roleId} onChange={setRoleId}
              options={roleOptions(roles, t)} />
          </label>
        </ReasonModal>
      )}
    </>
  );
}

/**
 * 员工列表（L11）：上面"员工 / 角色"两个标签页，统计卡（员工、在职、已邀请（没绑 2FA）、已禁用；邀请已作废的不算已禁用），
 * 宽屏每行有按钮（改角色、禁用、恢复、重发邀请、重置 2FA，原型 v6）；手机上点姓名进详情页操作。
 * 第 1 批 D4-2：加"数据范围"一列（角色上的：全部 / 本团队 / 名下；宽屏才有，手机在详情页看）和按数据范围筛（后端参数 dataScope，筛选记在这次浏览器会话）；
 * 统计卡按筛选后的结果算（LB-3）。其余筛选、分页在后面的批次（说明书 35；员工列表这次不改用 DataList，任务书 D4-a2）。
 */
export function StaffListPage() {
  const { t } = useTranslation();
  const me = useMe();
  const narrow = useNarrow();
  const navigate = useNavigate();
  const [rows, setRows] = useState<StaffRow[] | null>(null);
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [creating, setCreating] = useState(false);
  const [newTeam, setNewTeam] = useState(false);
  const [teamName, setTeamName] = useState('');
  const [roleN, setRoleN] = useState<number | undefined>();
  // 第 6 批 B6-9f（AC-35-06 L11）：按创建时间筛，默认"全部"——LB-2 的例外（Amos 12-22 确认，同通知中心；员工就几十上百人，默认近 30 天平常找人要先切"全部"）。
  // 默认"全部"时不发时间参数（后端不带就不筛），所以不用 explicitSpanParams
  const [f, setF] = useListState<{ dataScope?: string } & SpanValue>('staff', {});
  const tooLong = rangeTooLong(f);
  const spanOn = !!f.span && f.span !== 'all';
  const clearFilters = () => setF({ dataScope: undefined, span: undefined, from: undefined, to: undefined });
  // crm-latest-request#2（审查 #44 🟡1）：连着改数据范围 / 时间段时只认最后一次请求
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    // 自定义超过 12 个月：前端拦，不发请求，不留上一次的行
    if (tooLong) {
      setRows([]);
      return;
    }
    // 参数按名字 set（机器检查 M7）；不筛时网址不带问号
    const ps = new URLSearchParams();
    if (f.dataScope) ps.set('dataScope', f.dataScope);
    const sp = spanParams(f);
    for (const k of ['span', 'from', 'to'] as const) {
      const v = sp[k];
      if (v && v !== 'all') ps.set(k, v);
    }
    const qs = ps.toString();
    setError('');
    api<StaffRow[]>(`/api/admin/staff${qs ? `?${qs}` : ''}`)
      .then((v) => {
        if (!live()) return;
        setRows(v);
      })
      .catch((e: unknown) => {
        if (!live()) return;
        // 出错不留上一次的行（不然看着像这个时间段的结果）
        setRows([]);
        setError(errorText(t, e));
      });
    // f 是对象，按里面的值比
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [t, f.dataScope, f.span, f.from, f.to, tooLong, latest]);
  useEffect(() => {
    if (!can(me, 'XT-01')) return;
    load();
    // 标签页上的角色数：拿不到不影响列表
    // crm-latest-request#2：筛选变了会重跑这里，上一次的数后回来不写
    let live = true;
    api<unknown[]>('/api/admin/roles')
      .then((rs) => { if (live) setRoleN(rs.length); })
      .catch(() => { if (live) setRoleN(undefined); });
    return () => { live = false; };
  }, [me, load]);
  if (!can(me, 'XT-01')) return <NoPermission />;
  const n = (st: string) => (rows ?? []).filter((r) => r.status === st).length;
  const voided = n('VOIDED');
  return (
    <>
      <PageHead className="ph ph-row">
        <h1>{t('menu.staff')}</h1>
        <Space>
          <Button onClick={() => setNewTeam(true)}>{t('staff.newTeam')}</Button>
          <Button type="primary" onClick={() => setCreating(true)}>
            {t('staff.create')}
          </Button>
        </Space>
      </PageHead>
      <StaffTabs tab="staff" staffN={rows?.length} roleN={roleN} />
      {error && <Alert type="error" message={error} style={{ marginBottom: 12 }} />}
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      {rows && (
        <Kpis
          items={[
            { k: t('staff.kpiAll'), v: rows.length, d: voided ? t('staff.kpiVoided', { count: voided }) : undefined, id: 'all' },
            { k: t('staff.st.ACTIVE'), v: n('ACTIVE'), id: 'active' },
            { k: t('staff.kpiInvited'), v: n('INVITED'), id: 'invited' },
            { k: t('staff.st.DISABLED'), v: n('DISABLED'), id: 'disabled' },
          ]}
        />
      )}
      <div className="filters">
        <SpanFilter value={f} fallback="all" allLabel={t('staff.spanAll')} onChange={(v) => setF({ span: v.span, from: v.from, to: v.to })} />
        <Select allowClear aria-label={t('role.scope')} placeholder={t('role.scope')} value={f.dataScope} className="f-sel" data-testid="scope-filter"
          onChange={(v: string | undefined) => setF({ dataScope: v })} options={dataScopeOptions(t)} />
      </div>
      {tooLong && <RangeTooLong />}
      {/* 手机宽度（≤ 860）每人一张卡片（LB-13，PR #27 联合审查 🟡1）：姓名 + 状态，2FA、角色、数据范围各一行；按钮在详情页。
          以前是 4 列小号表格，390 宽表头、状态、2FA 会被逐字折断 */}
      {narrow ? (
        <div className="dl-cards staff-cards" data-testid="staff-cards">
          {rows === null && !error ? (
            <div className="dl-skeleton" data-testid="list-skeleton" aria-busy="true">
              <Skeleton active title={false} paragraph={{ rows: 6 }} />
            </div>
          ) : rows !== null && rows.length === 0 ? (
            f.dataScope || spanOn ? <ListEmpty filtered onClear={clearFilters} title="" desc="" /> : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} />
          ) : (
            (rows ?? []).map((r) => (
              <div key={r.id} className="card dl-card staff-card" data-testid="staff-card">
                <div className="staff-card-1">
                  <Link className="dl-card-title" to={`/staff/${r.id}`}>{r.name}</Link> <StatusTag v={r.status} />
                </div>
                {/* 标签灰、值正文色（三行一样，PR #27 第 3 轮复审 🟢E） */}
                <div><span className="subtle">{t('staff.twofa')}{t('audit.colon')}</span><TwoFa r={r} /></div>
                <div data-testid="staff-card-role"><span className="subtle">{t('staff.role')}{t('audit.colon')}</span>{roleLabel(r.roleCode, r.roleName)}</div>
                <div><span className="subtle">{t('role.scope')}{t('audit.colon')}</span><DataScopeLabel v={r.dataScope} /></div>
              </div>
            ))
          )}
        </div>
      ) : (
      /* 宽屏不按内容撑宽：每行有按钮那一列后，1280、1440 宽横向滚动才看得到按钮（做法 02 C45，第 1 批 D1 e2e 量出来的） */
      <Table<StaffRow>
        rowKey="id"
        className="staff-table"
        loading={rows === null && !error}
        dataSource={rows ?? []}
        pagination={false}
        locale={f.dataScope || spanOn ? { emptyText: <ListEmpty filtered onClear={clearFilters} title="" desc="" /> } : undefined}
        columns={[
          // 姓名、2FA 两列给够宽度（PR #27 复审 🟡1：1280 宽中文"Staff 1"折成两行、"已绑定"拆成"已绑/定"）：格子里包一层 .cell-fit，
          // 宽度 = 不折行时的宽度，超过上限（姓名 14em、2FA 10em）才折——短的不被挤折，没空格的长名字也不把表格撑宽
          { title: t('staff.name'), dataIndex: 'name', className: 'dl-nowrap', render: (v: string, r) => <Link className="cell-fit cell-fit-name" to={`/staff/${r.id}`}>{v}</Link> },
          { title: t('staff.status'), dataIndex: 'status', render: (v: string) => <StatusTag v={v} /> },
          { title: t('staff.twofa'), key: 'twofa', className: 'dl-nowrap', render: (_, r) => <span className="cell-fit cell-fit-2fa"><TwoFa r={r} /></span> },
          // 角色名可能是一长串英文：宽屏只让这一列折行、定宽，别的列不折（第 1 批 D4-2 多了数据范围一列，1280 宽英文才放得下按钮）
          // D4-3：姓名、2FA 按内容宽以后，1280 英文的自动表格布局把长角色名挤到 109px（每行 5 个字母）；格子里包一层最小 8em 的块，
          // 挤不动角色列，宽度从最后登录（日期、时分可以分两行）那边来
          { title: t('staff.role'), dataIndex: 'roleName', className: 'staff-role', width: 200, render: (v: string, r: StaffRow) => <span className="cell-min-role">{roleLabel(r.roleCode, v)}</span> },
          // 数据范围（D4-2）：表头、单元格都不折行（"数据范/围"，PR #27 联合审查 🟡1）
          dataScopeColumn<StaffRow>(t('role.scope'), (r) => r.dataScope),
          { title: t('staff.email'), dataIndex: 'email' },
          // 日期、时分各自不折（英文 1280 宽"2026-12-09 10:00"会在连字符处折成 3 行，第 3 轮排版检查抓到的）
          // D4-3：空格放在两段中间（以前放在第二段里面，不折行的段里的空格不算折行点，日期和时分其实从来分不开）
          { title: t('staff.lastLogin'), dataIndex: 'lastLoginAt', render: (v: string | null) => (v ? <span className="au-at">{v.split(' ').map((x, i) => <Fragment key={i}>{i > 0 && ' '}<span>{x}</span></Fragment>)}</span> : '—') },
          {
            title: t('staff.actions'),
            key: 'actions',
            responsive: ['md'],
            render: (_, r) =>
              r.lastSuperAdmin ? (
                <span className="hint-inline">{t('staff.lastSaHint')}</span>
              ) : (
                <StaffActions r={r} size="small" onDone={(msg) => { setDone(msg); load(); }} onReload={load} />
              ),
          },
        ]}
      />
      )}
      {newTeam && (
        <ReasonModal open danger={false} title={t('staff.newTeam')} warn={t('staff.newTeamWarn')} okText={t('staff.save')} onCancel={() => setNewTeam(false)}
          check={() => (teamName.trim() ? '' : t('staff.teamNameRequired'))}
          onOk={async (reason) => {
            await api('/api/admin/teams', { name: teamName.trim(), reason, confirm: true });
            setNewTeam(false);
            setTeamName('');
            setDone(t('staff.newTeamDone'));
          }}>
          <label className="field">
            <span className="field-label">{t('staff.teamName')}</span>
            <Input aria-label={t('staff.teamName')} maxLength={64} value={teamName} onChange={(e) => setTeamName(e.target.value)} />
          </label>
        </ReasonModal>
      )}
      <CreateModal
        open={creating}
        onClose={() => setCreating(false)}
        onCreated={(id) => {
          setCreating(false);
          navigate(`/staff/${id}`);
        }}
      />
    </>
  );
}

/**
 * 员工详情：基本信息 + 按钮（重置 2FA、重发邀请、改角色、禁用、恢复，按后端算好的 can* 显示；AC-14-63、AC-14-64）。
 * 邀请已作废的：显示作废原因、时间、谁（🟡2 Amos 12-10 按默认），没有按钮（不能恢复、不能重发）。
 */
export function StaffDetailPage() {
  const { t } = useTranslation();
  const me = useMe();
  const { id } = useParams();
  const [d, setD] = useState<StaffDetail | null>(null);
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  // crm-latest-request#2：换了员工（id 变了）时，上一位的详情后回来不盖掉这一位的
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    api<StaffDetail>(`/api/admin/staff/${id}`)
      .then((v) => {
        if (!live()) return;
        setD(v);
      })
      .catch((e: unknown) => {
        if (!live()) return;
        setError(errorText(t, e));
      });
  }, [id, t, latest]);
  useEffect(() => {
    if (can(me, 'XT-01')) load();
  }, [me, load]);
  if (!can(me, 'XT-01')) return <NoPermission />;
  return (
    <>
      <PageHead className="ph ph-row">
        <h1>
          <Link to="/staff">{t('menu.staff')}</Link> / {d?.name ?? ''}
        </h1>
        {d && (
          <StaffActions
            r={d}
            onDone={(msg) => {
              setDone(msg);
              load();
            }}
            onReload={() => {
              setDone('');
              load();
            }}
          />
        )}
      </PageHead>
      {error && <Alert type="error" message={error} style={{ marginBottom: 12 }} />}
      {done && <Alert type="success" showIcon message={done} style={{ marginBottom: 12 }} data-testid="done" />}
      {/* 自己的详情页：说明为什么没有"禁用""改角色"（Amos 2026-12-11：谁都不能禁用自己；12-10：谁都不能改自己的角色）。
          超管看自己也显示；是最后一个在职超管时下面再补一行（PR #20 审查 🟡5：测试服只有一个超管时，照验收步骤也看得到这条） */}
      {d?.self && (d.status === 'ACTIVE' || d.status === 'INVITED') && (
        <Alert type="info" showIcon data-testid="self-hint" message={t('staff.selfHint')} style={{ marginBottom: 12 }} />
      )}
      {d?.lastSuperAdmin && <Alert type="info" showIcon data-testid="last-sa-hint" message={t('staff.lastSaHint')} style={{ marginBottom: 12 }} />}
      {d?.status === 'VOIDED' && (
        <Alert
          type="info"
          showIcon
          data-testid="voided"
          style={{ marginBottom: 12 }}
          message={t('staff.voidedTitle')}
          description={
            <>
              <div>
                {d.voided
                  ? t(d.reusedBy ? 'staff.voidedDescReused' : 'staff.voidedDesc', {
                      reason: d.voided.reason === VOID_REASON_ZH ? t('staff.voidedReason') : d.voided.reason,
                      at: d.voided.at ?? '—',
                      by: d.voided.by,
                    })
                  : t('staff.voidedReason')}
              </div>
              {/* 邮箱已经用来新建了员工：写是谁并链过去（PR #14 产品审查 🟡1） */}
              {d.reusedBy && (
                <div>
                  <Link to={`/staff/${d.reusedBy.id}`} data-testid="reused-by">
                    {t('staff.voidedReusedBy', { name: d.reusedBy.name, id: d.reusedBy.id })}
                  </Link>
                </div>
              )}
            </>
          }
        />
      )}
      {d && (
        <Descriptions bordered size="small" column={{ xs: 1, md: 2 }}>
          <Descriptions.Item label={t('staff.name')}>{d.name}</Descriptions.Item>
          <Descriptions.Item label={t('staff.email')}>{d.email}</Descriptions.Item>
          <Descriptions.Item label={t('staff.role')}>{roleLabel(d.roleCode, d.roleName)}</Descriptions.Item>
          <Descriptions.Item label={t('role.scope')}>
            <DataScopeLabel v={d.dataScope} />
          </Descriptions.Item>
          <Descriptions.Item label={t('staff.team')}>{d.team || '—'}</Descriptions.Item>
          <Descriptions.Item label={t('staff.status')}>
            <StatusTag v={d.status} />
          </Descriptions.Item>
          <Descriptions.Item label={t('staff.twofa')}>
            <TwoFa r={d} />
          </Descriptions.Item>
          <Descriptions.Item label={t('staff.lastLogin')}>{d.lastLoginAt ?? '—'}</Descriptions.Item>
          <Descriptions.Item label={t('staff.createdAt')}>{d.createdAt ?? '—'}</Descriptions.Item>
        </Descriptions>
      )}
    </>
  );
}
