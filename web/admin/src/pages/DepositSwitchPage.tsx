import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Card, Input, Modal, Skeleton, Space, Switch, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { NoPermission } from './StaffPage';
import { SettingsTabs } from './TemplatePage';

/** GET /api/admin/settings/deposit 的回包（AdminDepositSettingsController.View） */
export interface DepositSettingsView {
  enabled: boolean;
  reason: string | null;
  chains: string[];
}

const URL = '/api/admin/settings/deposit';

/**
 * 设置 › 应急开关 › 入金（B3-1 后台半；AC-04-03 后台：关闭必填原因、★ 审计、显示状态与原因）。
 * 权限点 XT-05（R-14-08 权限表）；其余五个应急开关（注册 / 出金 / 开户 / 划转 / 提佣）随各自批次接入同一个页签，本块只放入金。
 */
export function DepositSwitchPage() {
  const me = useMe();
  if (!can(me, 'XT-05')) return <NoPermission />;
  return <SwitchBody />;
}

function SwitchBody() {
  const { t } = useTranslation();
  const [view, setView] = useState<DepositSettingsView | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [done, setDone] = useState('');
  const [modalOpen, setModalOpen] = useState(false);
  const [reason, setReason] = useState('');
  const [reasonErr, setReasonErr] = useState('');

  const load = useCallback(() => {
    setError('');
    api<DepositSettingsView>(URL)
      .then(setView)
      .catch((e: unknown) => setError(errorText(t, e)));
  }, [t]);
  useEffect(load, [load]);

  const open = async () => {
    setBusy(true);
    setDone('');
    setError('');
    try {
      setView(await api<DepositSettingsView>(URL, { enabled: true, reason: '' }, 'PUT'));
      setDone(t('switch.openOk'));
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };

  const close = async () => {
    const why = reason.trim();
    if (!why) {
      setReasonErr(t('err.REASON_REQUIRED'));
      return;
    }
    setBusy(true);
    setReasonErr('');
    setError('');
    try {
      setView(await api<DepositSettingsView>(URL, { enabled: false, reason: why }, 'PUT'));
      setModalOpen(false);
      setReason('');
      setDone(t('switch.closeOk'));
    } catch (e) {
      setError(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <div className="ph">
        <h1>{t('menu.settings')}</h1>
        <p className="hint" style={{ margin: '4px 0 0' }}>
          {t('switch.hint')}
        </p>
      </div>
      <SettingsTabs tab="switch" />
      {done && <Alert type="success" showIcon message={done} style={{ marginBottom: 12 }} data-testid="switch-done" closable onClose={() => setDone('')} />}
      {error && (
        <Alert
          type="error"
          showIcon
          message={error}
          style={{ marginBottom: 12 }}
          action={
            <Button size="small" onClick={load}>
              {t('list.retry')}
            </Button>
          }
        />
      )}
      {!view && !error && <Skeleton active paragraph={{ rows: 6 }} data-testid="switch-loading" />}
      {view && (
        <Card data-testid="switch-card">
          <Space direction="vertical" size={12} style={{ width: '100%' }}>
            <Space align="center" size={12}>
              <Switch
                checked={view.enabled}
                loading={busy}
                onChange={(checked) => {
                  setDone('');
                  setError('');
                  if (checked) void open();
                  else {
                    setReason('');
                    setReasonErr('');
                    setModalOpen(true);
                  }
                }}
                data-testid="switch-toggle"
              />
              <Tag color={view.enabled ? 'success' : 'error'} data-testid="switch-status">
                {view.enabled ? t('switch.enabled') : t('switch.paused')}
              </Tag>
              <Typography.Text type="secondary">{t('switch.title')}</Typography.Text>
            </Space>

            {!view.enabled && (
              <div data-testid="switch-reason">
                <Typography.Text type="secondary">{t('switch.reasonLabel')}：</Typography.Text>
                <span>{view.reason || t('switch.reasonEmpty')}</span>
              </div>
            )}

            <div>
              <Typography.Text type="secondary">{t('switch.chainsLabel')}：</Typography.Text>
              {view.chains.map((c) => (
                <Tag key={c} data-testid={`switch-chain-${c}`}>
                  {t(`switch.chainNames.${c}`, { defaultValue: c })}
                </Tag>
              ))}
            </div>

            <Typography.Text type="secondary" data-testid="switch-audit-note">
              {t('switch.auditNote')}
            </Typography.Text>
          </Space>
        </Card>
      )}

      <Modal
        title={t('switch.closeTitle')}
        open={modalOpen}
        onCancel={() => setModalOpen(false)}
        onOk={close}
        okText={t('switch.closeSubmit')}
        okButtonProps={{ danger: true, loading: busy }}
        cancelText={t('alert.cancel')}
        data-testid="switch-modal"
      >
        <p>{t('switch.closeReasonLabel')}</p>
        <Input.TextArea
          rows={3}
          value={reason}
          onChange={(e) => {
            setReason(e.target.value);
            if (reasonErr) setReasonErr('');
          }}
          placeholder={t('switch.closeReasonPlaceholder')}
          status={reasonErr ? 'error' : ''}
          data-testid="switch-reason-input"
        />
        {reasonErr && (
          <div role="alert" data-testid="switch-reason-err" style={{ color: 'var(--danger,#d4380d)', marginTop: 8 }}>
            {reasonErr}
          </div>
        )}
      </Modal>
    </>
  );
}
