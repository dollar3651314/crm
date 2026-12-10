import { useCallback, useEffect, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { Alert, Button, Checkbox, Descriptions, Input, Modal, Result, Select, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';

/** 员工列表、详情里的一行（时间是服务器时间，到分钟） */
export interface StaffRow {
  id: number;
  name: string;
  email: string;
  roleId: number;
  roleName: string;
  roleCode: string | null;
  status: 'INVITED' | 'ACTIVE' | 'DISABLED';
  has2fa: boolean;
  resetPending: boolean;
  lastLoginAt: string | null;
  createdAt: string | null;
}
export interface StaffDetail extends StaffRow {
  self: boolean;
  canReset2fa: boolean;
  canResendInvite: boolean;
}
interface RoleOption {
  id: number;
  name: string;
  code: string;
}

const STATUS_COLOR: Record<string, string> = { INVITED: 'gold', ACTIVE: 'green', DISABLED: 'default' };

/** 没有权限点：不显示内容，显示"无权限"（R-31-01）；直接输网址进来也一样 */
export function NoPermission() {
  const { t } = useTranslation();
  return <Result status="403" title={t('staff.noPermission')} />;
}

/**
 * ★ 操作的确认弹窗（说明书 31：★ 要二次确认 + 写原因）：原因必填、勾"我已确认"才能提交；后端回错就留在弹窗里显示。
 */
function ReasonModal({ open, title, warn, okText, onCancel, onOk }: {
  open: boolean;
  title: string;
  warn: string;
  okText: string;
  onCancel: () => void;
  onOk: (reason: string) => Promise<void>;
}) {
  const { t } = useTranslation();
  const [reason, setReason] = useState('');
  const [confirmed, setConfirmed] = useState(false);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    if (open) {
      setReason('');
      setConfirmed(false);
      setError('');
    }
  }, [open]);
  const submit = async () => {
    if (!reason.trim()) return setError(t('staff.reasonRequired'));
    if (!confirmed) return setError(t('staff.confirmRequired'));
    setBusy(true);
    setError('');
    try {
      await onOk(reason.trim());
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal open={open} title={title} onCancel={onCancel} onOk={() => void submit()} okText={okText} okButtonProps={{ danger: true, loading: busy }} cancelText={t('staff.cancel')} destroyOnHidden>
      <Alert type="warning" showIcon message={warn} style={{ marginBottom: 12 }} />
      <label className="field">
        <span>{t('staff.reason')}</span>
        <Input.TextArea rows={2} maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} />
      </label>
      <Checkbox checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)}>
        {t('staff.confirmCheck')}
      </Checkbox>
      {error && <Alert type="error" role="alert" data-testid="modal-error" message={error} style={{ marginTop: 12 }} />}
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
  const [reason, setReason] = useState('');
  const [confirmed, setConfirmed] = useState(false);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    if (!open) return;
    setEmail('');
    setName('');
    setRoleId(undefined);
    setReason('');
    setConfirmed(false);
    setError('');
    api<RoleOption[]>('/api/admin/staff/roles')
      .then(setRoles)
      .catch((e: unknown) => setError(errorText(t, e)));
  }, [open, t]);
  const submit = async () => {
    if (!email.trim() || !name.trim() || !roleId) return setError(t('staff.fillAll'));
    if (!reason.trim()) return setError(t('staff.reasonRequired'));
    if (!confirmed) return setError(t('staff.confirmRequired'));
    setBusy(true);
    setError('');
    try {
      const r = await api<{ id: number }>('/api/admin/staff', { email: email.trim(), name: name.trim(), roleId, reason: reason.trim(), confirm: true });
      onCreated(r.id);
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal open={open} title={t('staff.create')} onCancel={onClose} onOk={() => void submit()} okText={t('staff.sendInvite')} okButtonProps={{ loading: busy }} cancelText={t('staff.cancel')} destroyOnHidden>
      <label className="field">
        <span>{t('staff.email')}</span>
        <Input type="email" value={email} onChange={(e) => setEmail(e.target.value)} />
      </label>
      <label className="field">
        <span>{t('staff.name')}</span>
        <Input maxLength={64} value={name} onChange={(e) => setName(e.target.value)} />
      </label>
      <label className="field">
        <span>{t('staff.role')}</span>
        <Select<number> aria-label={t('staff.role')} style={{ width: '100%' }} value={roleId} onChange={setRoleId} options={roles.map((r) => ({ value: r.id, label: r.name }))} />
      </label>
      <p className="hint">{t('staff.salesLater')}</p>
      <label className="field">
        <span>{t('staff.reason')}</span>
        <Input.TextArea rows={2} maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} />
      </label>
      <Checkbox checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)}>
        {t('staff.confirmCheck')}
      </Checkbox>
      {error && <Alert type="error" role="alert" data-testid="modal-error" message={error} style={{ marginTop: 12 }} />}
    </Modal>
  );
}

/** 员工列表（L11 的最小版：第 1 批 C 只有列表和新建；筛选、分页、禁用、恢复、角色编辑在后面的批次） */
export function StaffListPage() {
  const { t } = useTranslation();
  const me = useMe();
  const navigate = useNavigate();
  const [rows, setRows] = useState<StaffRow[] | null>(null);
  const [error, setError] = useState('');
  const [creating, setCreating] = useState(false);
  const load = useCallback(() => {
    api<StaffRow[]>('/api/admin/staff')
      .then(setRows)
      .catch((e: unknown) => setError(errorText(t, e)));
  }, [t]);
  useEffect(() => {
    if (can(me, 'XT-01')) load();
  }, [me, load]);
  if (!can(me, 'XT-01')) return <NoPermission />;
  return (
    <>
      <div className="ph ph-row">
        <h1>{t('menu.staff')}</h1>
        <Button type="primary" onClick={() => setCreating(true)}>
          {t('staff.create')}
        </Button>
      </div>
      {error && <Alert type="error" message={error} style={{ marginBottom: 12 }} />}
      <Table<StaffRow>
        rowKey="id"
        loading={rows === null && !error}
        dataSource={rows ?? []}
        pagination={false}
        scroll={{ x: 'max-content' }}
        columns={[
          { title: t('staff.name'), dataIndex: 'name', render: (v: string, r) => <Link to={`/staff/${r.id}`}>{v}</Link> },
          { title: t('staff.email'), dataIndex: 'email' },
          { title: t('staff.role'), dataIndex: 'roleName' },
          { title: t('staff.status'), dataIndex: 'status', render: (v: string) => <Tag color={STATUS_COLOR[v]}>{t(`staff.st.${v}`)}</Tag> },
          { title: t('staff.twofa'), render: (_, r) => (r.resetPending ? <Tag color="orange">{t('staff.resetPending')}</Tag> : r.has2fa ? t('staff.bound') : t('staff.unbound')) },
          { title: t('staff.lastLogin'), dataIndex: 'lastLoginAt', render: (v: string | null) => v ?? '—' },
        ]}
      />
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
 * 员工详情：基本信息 + 按钮。"重置 2FA"只在有 XT-09、不是自己、在职时显示（S-Q57、AC-14-64，后端算好 canReset2fa）；
 * "重发邀请"只给已邀请的。两个都是 ★：原因必填、二次确认（AC-14-63）。
 */
export function StaffDetailPage() {
  const { t } = useTranslation();
  const me = useMe();
  const { id } = useParams();
  const [d, setD] = useState<StaffDetail | null>(null);
  const [error, setError] = useState('');
  const [modal, setModal] = useState<'reset' | 'resend' | null>(null);
  const [done, setDone] = useState('');
  const load = useCallback(() => {
    api<StaffDetail>(`/api/admin/staff/${id}`)
      .then(setD)
      .catch((e: unknown) => setError(errorText(t, e)));
  }, [id, t]);
  useEffect(() => {
    if (can(me, 'XT-01')) load();
  }, [me, load]);
  if (!can(me, 'XT-01')) return <NoPermission />;
  return (
    <>
      <div className="ph ph-row">
        <h1>
          <Link to="/staff">{t('menu.staff')}</Link> / {d?.name ?? ''}
        </h1>
        {d && (
          <Space wrap>
            {d.canResendInvite && <Button onClick={() => setModal('resend')}>{t('staff.resend')}</Button>}
            {d.canReset2fa && (
              <Button danger onClick={() => setModal('reset')}>
                {t('staff.reset2fa')}
              </Button>
            )}
          </Space>
        )}
      </div>
      {error && <Alert type="error" message={error} style={{ marginBottom: 12 }} />}
      {done && <Alert type="success" showIcon message={done} style={{ marginBottom: 12 }} data-testid="done" />}
      {d && (
        <Descriptions bordered size="small" column={{ xs: 1, md: 2 }}>
          <Descriptions.Item label={t('staff.name')}>{d.name}</Descriptions.Item>
          <Descriptions.Item label={t('staff.email')}>{d.email}</Descriptions.Item>
          <Descriptions.Item label={t('staff.role')}>{d.roleName}</Descriptions.Item>
          <Descriptions.Item label={t('staff.status')}>
            <Tag color={STATUS_COLOR[d.status]}>{t(`staff.st.${d.status}`)}</Tag>
          </Descriptions.Item>
          <Descriptions.Item label={t('staff.twofa')}>{d.resetPending ? t('staff.resetPending') : d.has2fa ? t('staff.bound') : t('staff.unbound')}</Descriptions.Item>
          <Descriptions.Item label={t('staff.lastLogin')}>{d.lastLoginAt ?? '—'}</Descriptions.Item>
          <Descriptions.Item label={t('staff.createdAt')}>{d.createdAt ?? '—'}</Descriptions.Item>
        </Descriptions>
      )}
      <ReasonModal
        open={modal === 'reset'}
        title={t('staff.reset2faTitle', { name: d?.name ?? '' })}
        warn={t('staff.reset2faWarn')}
        okText={t('staff.reset2fa')}
        onCancel={() => setModal(null)}
        onOk={async (reason) => {
          await api(`/api/admin/staff/${id}/reset-2fa`, { reason, confirm: true });
          setModal(null);
          setDone(t('staff.reset2faDone'));
          load();
        }}
      />
      <ReasonModal
        open={modal === 'resend'}
        title={t('staff.resendTitle', { name: d?.name ?? '' })}
        warn={t('staff.resendWarn')}
        okText={t('staff.resend')}
        onCancel={() => setModal(null)}
        onOk={async (reason) => {
          await api(`/api/admin/staff/${id}/resend-invite`, { reason, confirm: true });
          setModal(null);
          setDone(t('staff.resendDone'));
          load();
        }}
      />
    </>
  );
}
