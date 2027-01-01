import { useCallback, useEffect, useMemo, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { Alert, Button, Checkbox, Input, Select, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { REASON_COUNT } from '../config/limits';
import { api, ApiError, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { useNarrow } from '../hooks';
import { Kpis, StaffTabs } from '../components/ListBits';
import { NoPermission, ReasonModal } from './StaffPage';
import { PageHead } from '../components/PageHead';
import { roleLabel } from '../config/roleName';
import { useLatestRequest } from '../useLatestRequest';

/** 角色列表的一行（GET /api/admin/roles） */
export interface RoleRow {
  id: number;
  code: string;
  name: string;
  dataScope: 'ALL' | 'TEAM' | 'OWN';
  builtin: boolean;
  superAdmin: boolean;
  status: 'ACTIVE' | 'DISABLED';
  version: number;
  /** 在用的员工（已邀请 + 在职） */
  users: number;
  permCount: number;
}
interface RoleDetail extends RoleRow {
  perms: string[];
}
/** 能分的权限点，按模块（GET /api/admin/roles/permissions）：★ = highRisk；不是超管时 ★ 的 assignable = false */
interface PermGroup {
  group: string;
  perms: { code: string; name: string; highRisk: boolean; assignable: boolean }[];
}

const SCOPES = ['ALL', 'TEAM', 'OWN'] as const;

/**
 * 角色列表（说明书 14 R-14-01～04，原型 v6 员工与角色 → 角色）：角色、权限点 n / 总数、数据范围、用的员工、状态、按钮（编辑 / 查看、复制、停用 / 启用）。
 * 停用：有员工在用不让停用，后端回"先把 N 位员工换成别的角色"（AC-14-51）；"超管"角色没有停用按钮（AC-14-52）。
 * 手机宽度：只留 角色、权限点、状态 三列，点角色名进编辑页（编辑页上也有停用 / 启用）。
 */
export function RoleListPage() {
  const { t } = useTranslation();
  const me = useMe();
  const narrow = useNarrow();
  const navigate = useNavigate();
  const [rows, setRows] = useState<RoleRow[] | null>(null);
  const [total, setTotal] = useState(0);
  const [staffN, setStaffN] = useState<number | undefined>();
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [toggling, setToggling] = useState<RoleRow | null>(null);
  // crm-latest-request#2：刷新连着发时（操作后刷新、轮询）只认最后一次
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    api<RoleRow[]>('/api/admin/roles')
      .then((x) => { if (live()) setRows(x); })
      .catch((e: unknown) => { if (live()) setError(errorText(t, e)); });
  }, [t, latest]);
  useEffect(() => {
    if (!can(me, 'XT-01')) return;
    load();
    // crm-latest-request#2：重跑时上一次的数后回来不写
    let live = true;
    api<PermGroup[]>('/api/admin/roles/permissions')
      .then((gs) => { if (live) setTotal(gs.reduce((a, g) => a + g.perms.length, 0)); })
      .catch(() => { if (live) setTotal(0); });
    api<unknown[]>('/api/admin/staff')
      .then((s) => { if (live) setStaffN(s.length); })
      .catch(() => { if (live) setStaffN(undefined); });
    return () => { live = false; };
  }, [me, load]);
  if (!can(me, 'XT-01')) return <NoPermission />;
  const list = rows ?? [];
  return (
    <>
      <PageHead className="ph ph-row">
        <h1>{t('menu.staff')}</h1>
        <Button type="primary" onClick={() => navigate('/staff/roles/new')}>
          {t('role.create')}
        </Button>
      </PageHead>
      <StaffTabs tab="roles" staffN={staffN} roleN={rows?.length} />
      {error && <Alert type="error" message={error} style={{ marginBottom: 12 }} />}
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      {rows && (
        <Kpis
          items={[
            { k: t('role.kpiAll'), v: list.length, d: t('role.kpiDisabled', { n: list.filter((r) => r.status === 'DISABLED').length }), id: 'roles' },
            { k: t('role.kpiCustom'), v: list.filter((r) => !r.builtin).length, id: 'custom' },
            { k: t('role.kpiUsers'), v: list.reduce((a, r) => a + r.users, 0), d: t('role.kpiUsersD'), id: 'users' },
          ]}
        />
      )}
      <Table<RoleRow>
        rowKey="id"
        className="role-table"
        size={narrow ? 'small' : undefined}
        loading={rows === null && !error}
        dataSource={list}
        pagination={false}
        columns={[
          {
            title: t('role.name'),
            dataIndex: 'name',
            render: (v: string, r) => (
              <>
                <Link to={`/staff/roles/${r.id}`}>
                  <b>{roleLabel(r.code, v)}</b>
                </Link>
                {r.builtin && <span className="hint-inline"> {t('role.preset')}</span>}
              </>
            ),
          },
          { title: t('role.perms'), key: 'perms', render: (_, r) => (total ? `${r.permCount} / ${total}` : r.permCount) },
          { title: t('role.scope'), dataIndex: 'dataScope', responsive: ['md'], render: (v: string) => t(`role.sc.${v}`) },
          { title: t('role.users'), dataIndex: 'users', responsive: ['md'] },
          { title: t('staff.status'), dataIndex: 'status', render: (v: string) => <Tag color={v === 'ACTIVE' ? 'green' : 'default'}>{t(`role.st.${v}`)}</Tag> },
          {
            title: t('staff.actions'),
            key: 'actions',
            responsive: ['md'],
            render: (_, r) => (
              <Space wrap size={4}>
                <Link to={`/staff/roles/${r.id}`}>{r.superAdmin ? t('role.view') : t('role.edit')}</Link>
                <Link to={`/staff/roles/${r.id}/copy`}>{t('role.copy')}</Link>
                {!r.superAdmin && (
                  <Button size="small" danger={r.status === 'ACTIVE'} onClick={() => setToggling(r)}>
                    {r.status === 'ACTIVE' ? t('role.disable') : t('role.enable')}
                  </Button>
                )}
              </Space>
            ),
          },
        ]}
      />
      {toggling && (
        <RoleStatusModal
          role={toggling}
          onClose={() => setToggling(null)}
          onDone={(msg) => {
            setToggling(null);
            setDone(msg);
            load();
          }}
        />
      )}
    </>
  );
}

/** 停用 / 启用角色（★：原因必填、二次确认）；后端的拒绝（有员工在用、被别人改过）留在弹窗里显示 */
function RoleStatusModal({ role, onClose, onDone }: { role: RoleRow; onClose: () => void; onDone: (msg: string) => void }) {
  const { t } = useTranslation();
  const disabling = role.status === 'ACTIVE';
  return (
    <ReasonModal
      open
      danger={disabling}
      title={t(disabling ? 'role.disableTitle' : 'role.enableTitle', { name: role.name })}
      warn={t(disabling ? 'role.disableWarn' : 'role.enableWarn')}
      okText={disabling ? t('role.disable') : t('role.enable')}
      onCancel={onClose}
      onOk={async (reason) => {
        await api(`/api/admin/roles/${role.id}/${disabling ? 'disable' : 'enable'}`, { version: role.version, reason, confirm: true });
        onDone(t(disabling ? 'role.disableDone' : 'role.enableDone', { name: role.name }));
      }}
    />
  );
}

/**
 * 编辑角色（原型 v6 ⑭-1a）：/staff/roles/new 新建、/staff/roles/:id 编辑、/staff/roles/:id/copy 复制（带出原角色的权限点和数据范围，改名另存为新角色）。
 * 按模块勾权限点（模块勾选框 = 这一模块能勾的全选 / 全不选），红字 ★ = 高危；不是超管时 ★ 的勾选框灰掉（R-31-07、AC-31-04）。
 * "超管"角色只能看（R-31-05）；预置角色不能改名。有员工在用时提示"保存后他们下一次请求就按新权限"（R-14-08）。
 * 保存是 ★（XT-01）：原因必填、二次确认；两个人同时改，后保存的提示"角色已被别人改过，请刷新"（AC-14-60）。
 */
export function RoleEditPage({ copy = false }: { copy?: boolean }) {
  const { t } = useTranslation();
  const me = useMe();
  const navigate = useNavigate();
  const { id } = useParams();
  const isNew = !id;
  const [groups, setGroups] = useState<PermGroup[] | null>(null);
  const [src, setSrc] = useState<RoleDetail | null>(null);
  const [name, setName] = useState('');
  const [scope, setScope] = useState<string>('ALL');
  const [perms, setPerms] = useState<Set<string>>(new Set());
  const [reason, setReason] = useState('');
  const [confirmed, setConfirmed] = useState(false);
  const [error, setError] = useState('');
  const [stale, setStale] = useState(false);
  const [fields, setFields] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState(false);
  const [toggling, setToggling] = useState(false);
  const [done, setDone] = useState('');
  // crm-latest-request#2：换了角色（id 变了）时，上一次的回应后回来不盖掉这一次的
  const latest = useLatestRequest();
  const load = useCallback(() => {
    const live = latest.begin();
    setError('');
    setStale(false);
    api<PermGroup[]>('/api/admin/roles/permissions')
      .then((v) => { if (live()) setGroups(v); })
      .catch((e: unknown) => { if (live()) setError(errorText(t, e)); });
    if (isNew) return;
    api<RoleDetail>(`/api/admin/roles/${id}`)
      .then((r) => {
        if (!live()) return;
        setSrc(r);
        setName(copy ? t('role.copyName', { name: r.name }) : r.name);
        setScope(r.dataScope);
        setPerms(new Set(r.perms));
      })
      .catch((e: unknown) => { if (live()) setError(errorText(t, e)); });
  }, [id, isNew, copy, t, latest]);
  useEffect(() => {
    if (can(me, 'XT-01')) load();
  }, [me, load]);
  const total = useMemo(() => (groups ?? []).reduce((a, g) => a + g.perms.length, 0), [groups]);
  if (!can(me, 'XT-01')) return <NoPermission />;
  const lock = !!src?.superAdmin && !copy;
  // 带 ★ 的角色，不是超管时数据范围灰掉（Amos 12-10 默认③；后端 403 HIGH_RISK_SCOPE）。看的是原来的权限点（★ 非超管也改不了）
  const starCodes = new Set((groups ?? []).flatMap((g) => g.perms.filter((p) => p.highRisk).map((p) => p.code)));
  const scopeLocked = !isNew && !copy && !me?.superAdmin && !!src && src.perms.some((c) => starCodes.has(c));
  const presetName = !!src?.builtin && !copy;
  const editing = !isNew && !copy;
  const toggle = (code: string, on: boolean) =>
    setPerms((p) => {
      const n = new Set(p);
      if (on) n.add(code);
      else n.delete(code);
      return n;
    });
  const save = async () => {
    setFields({});
    if (!reason.trim()) return setError(t('staff.reasonRequired'));
    if (!confirmed) return setError(t('staff.confirmRequired'));
    setBusy(true);
    setError('');
    const body = { name: name.trim(), dataScope: scope, perms: [...perms], reason: reason.trim(), confirm: true };
    try {
      if (editing) {
        await api(`/api/admin/roles/${id}`, { ...body, version: src!.version });
        navigate('/staff/roles', { replace: true });
      } else {
        await api<{ id: number }>('/api/admin/roles', body);
        navigate('/staff/roles', { replace: true });
      }
    } catch (e) {
      if (e instanceof ApiError && e.code === 'ROLE_CHANGED') setStale(true);
      if (e instanceof ApiError && e.extra.fields && typeof e.extra.fields === 'object') setFields(e.extra.fields as Record<string, string>);
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  const title = isNew ? t('role.create') : copy ? t('role.copyTitle') : (src?.name ?? '');
  return (
    <>
      <PageHead className="ph ph-row">
        <h1>
          <Link to="/staff/roles">{t('staff.tabRoles')}</Link> / {title}
        </h1>
        {editing && src && !src.superAdmin && (
          <Button danger={src.status === 'ACTIVE'} onClick={() => setToggling(true)}>
            {src.status === 'ACTIVE' ? t('role.disable') : t('role.enable')}
          </Button>
        )}
      </PageHead>
      {done && <Alert type="success" showIcon message={done} style={{ marginBottom: 12 }} data-testid="done" />}
      {lock && <Alert type="info" showIcon message={t('role.saLocked')} style={{ marginBottom: 12 }} />}
      {copy && src && <Alert type="info" showIcon message={t('role.copyHint', { name: src.name })} style={{ marginBottom: 12 }} />}
      {groups && (!editing || src) && (
        <div className="role-form-wrap">
          <div className="role-form">
            <label className="field">
              <span className="field-label">{t('role.name')}</span>
              <Input aria-label={t('role.name')} maxLength={64} value={name} disabled={lock || presetName} onChange={(e) => setName(e.target.value)} status={fields.name ? 'error' : undefined} />
              {presetName && !lock && <span className="hint-inline">{t('role.presetName')}</span>}
              {fields.name && <span className="field-error">{fields.name}</span>}
            </label>
            <label className="field">
              <span className="field-label">{t('role.scopeLabel')}</span>
              <Select<string> aria-label={t('role.scopeLabel')} style={{ width: '100%' }} disabled={lock || scopeLocked} value={scope} onChange={setScope}
                options={SCOPES.map((s) => ({ value: s, label: t(`role.sc.${s}`) }))} />
              {scopeLocked && !lock && <span className="hint-inline" data-testid="scope-locked">{t('role.starScopeOnlySa')}</span>}
            </label>
          </div>
          <h3 className="role-h3">
            {t('role.permsTitle')} <span data-testid="perm-count">{t('role.picked', { n: perms.size, total })}</span>
          </h3>
          {fields.perms && <Alert type="error" message={fields.perms} style={{ marginBottom: 8 }} />}
          <div className="pmods">
            {groups.map((g) => {
              const usable = g.perms.filter((p) => p.assignable);
              const on = g.perms.filter((p) => perms.has(p.code)).length;
              const allUsableOn = usable.length > 0 && usable.every((p) => perms.has(p.code));
              return (
                <fieldset className="pmod" key={g.group} data-group={g.group}>
                  <legend>
                    <Checkbox
                      disabled={lock || usable.length === 0}
                      checked={allUsableOn}
                      indeterminate={on > 0 && !allUsableOn}
                      onChange={(e) => usable.forEach((p) => toggle(p.code, e.target.checked))}
                    >
                      <b>{t(`role.group.${g.group}`)}</b>
                    </Checkbox>{' '}
                    <span className="hint-inline">
                      {on} / {g.perms.length}
                    </span>
                  </legend>
                  {g.perms.map((p) => (
                    <div className="pp" key={p.code}>
                      <Checkbox data-perm={p.code} disabled={lock || !p.assignable} checked={perms.has(p.code)} onChange={(e) => toggle(p.code, e.target.checked)}>
                        <span className={p.highRisk ? 'star' : undefined}>
                          {p.code} {p.name}
                          {p.highRisk && ' ★'}
                        </span>
                      </Checkbox>
                    </div>
                  ))}
                </fieldset>
              );
            })}
          </div>
          {!me?.superAdmin && !lock && <p className="hint">{t('role.starOnlySa')}</p>}
          {editing && src && src.users > 0 && <Alert type="warning" showIcon message={t('role.usersWarn', { count: src.users })} style={{ marginBottom: 12 }} />}
          {!lock && (
            <>
              <label className="field">
                <span className="field-label">{t('staff.reason')}</span>
                <Input.TextArea rows={2} aria-label={t('staff.reason')} count={REASON_COUNT} value={reason} onChange={(e) => setReason(e.target.value)} />
              </label>
              <Checkbox checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)}>
                {t('staff.confirmCheck')}
              </Checkbox>
              {/* 保存按钮和出错提示贴在窗口底部：权限点模块很长，手机 390×844、笔记本 1366×768 不滚动也能看到"保存"（做法 02 C79 主操作按钮在首屏内） */}
              <div className="sticky-actions" data-testid="role-actions">
                {error && (
                  <Alert
                    type="error"
                    role="alert"
                    data-testid="form-error"
                    message={error}
                    style={{ marginBottom: 8 }}
                    action={
                      stale ? (
                        <Button size="small" onClick={load}>
                          {t('role.reload')}
                        </Button>
                      ) : undefined
                    }
                  />
                )}
                <Space>
                  <Link to="/staff/roles">{t('staff.cancel')}</Link>
                  <Button type="primary" loading={busy} disabled={busy} onClick={() => void save()}>
                    {t('staff.save')}
                  </Button>
                </Space>
              </div>
            </>
          )}
        </div>
      )}
      {(!groups || (editing && !src)) && error && <Alert type="error" message={error} style={{ marginBottom: 12 }} />}
      {toggling && src && (
        <RoleStatusModal
          role={src}
          onClose={() => setToggling(false)}
          onDone={(msg) => {
            setToggling(false);
            setDone(msg);
            load();
          }}
        />
      )}
    </>
  );
}
