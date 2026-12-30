import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, InputNumber, Skeleton, Space, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { NoPermission, ReasonModal } from './StaffPage';
import { SettingsTabs } from './TemplatePage';
import { TypesTab } from './MtPage';
import { PageHead } from '../components/PageHead';

/**
 * 设置 › 账户类型、设置 › 应急开关（第 2 批收尾，#46 偏离第 2、3 条改回原型 v6 的 settings 页）。
 * - 账户类型（/settings/account-types）：看和改都要 XT-02"账户类型（含杠杆档位）"，改要写原因（★）。以前在 MT5 页的标签里。
 * - 应急开关（/settings/switches）：XT-05 ★。现在做好三项——注册（AC-01-06：关掉后门户注册页显示原因、发不了验证码，已有客户照常登录）、
 *   开户（以前在 MT5 页开户单标签上的"暂停开户"）、入金（B3-1、AC-04-03：关掉后门户入金页隐藏地址并显示原因）、出金（B4-4）、
 *   划转 / 互转（第七批验收插队：恢复数据后 TRANSFER_ENABLED 被写成 0，要在这里打开；待确认 / 孤儿差异没处理完时后端 409）。提佣开关还没有。
 *   关要写原因；开关和原因都进审计（高危）。
 */
export function AccountTypesSettingsPage() {
  const { t } = useTranslation();
  const me = useMe();
  if (!can(me, 'XT-02')) return <NoPermission />;
  return (
    <>
      <PageHead className="ph">
        <h1>{t('menu.settings')}</h1>
        <p className="hint" style={{ margin: '4px 0 0' }}>{t('sw.typesSub')}</p>
      </PageHead>
      <SettingsTabs tab="types" />
      <TypesTab me={me} />
    </>
  );
}

interface Switches {
  register: { paused: boolean; reason: string };
  open: { paused: boolean };
  /** B3-1：GET/PUT /api/admin/settings/deposit 的回应（AdminDepositSettingsController.View） */
  deposit: { enabled: boolean; reason: string | null; chains: string[] };
  /** B4-4：GET/PUT /api/admin/settings/withdraw（AdminWithdrawSettingsController） */
  withdraw: { enabled: boolean; min: number; maxPerTx: number; maxPerDay: number; makeupHoldHours: number; ratePerMinute: number; emailChangeHoldHours: number };
  /** 第七批验收插队：GET/PUT /api/admin/settings/transfer（AdminTransferSettingsController） */
  transfer: { enabled: boolean };
}

type Which = 'register' | 'open' | 'deposit' | 'withdraw' | 'transfer';

export function SwitchesPage() {
  const me = useMe();
  if (!can(me, 'XT-05')) return <NoPermission />;
  return <SwitchList />;
}

function SwitchList() {
  const { t } = useTranslation();
  const [v, setV] = useState<Switches | null>(null);
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [editing, setEditing] = useState<Which | null>(null);
  const [wd, setWd] = useState<Switches['withdraw'] | null>(null);
  const [limitsOpen, setLimitsOpen] = useState(false);
  const load = useCallback(async () => {
    setError('');
    try {
      const [register, open, deposit, withdraw, transfer] = await Promise.all([
        api<{ paused: boolean; reason: string }>('/api/admin/register/switch'),
        api<{ paused: boolean }>('/api/admin/mt/open/pause'),
        api<Switches['deposit']>('/api/admin/settings/deposit'),
        api<Switches['withdraw']>('/api/admin/settings/withdraw'),
        api<Switches['transfer']>('/api/admin/settings/transfer'),
      ]);
      setV({ register, open, deposit, withdraw, transfer });
      setWd(withdraw);
    } catch (e) {
      setError(errorText(t, e));
    }
  }, [t]);
  useEffect(() => {
    void load();
  }, [load]);
  // 入金开关的后端字段是 enabled（B3-1 先行实现），页面上和其它开关一样按"关 / 开"显示
  const paused = (w: Which) =>
    v ? (w === 'deposit' ? !v.deposit.enabled : w === 'withdraw' ? !v.withdraw.enabled : w === 'transfer' ? !v.transfer.enabled : v[w].paused) : false;
  const row = (w: Which) => (
    <div className="todo sw-row" key={w} data-testid={`sw-${w}`}>
      <div className="tmain">
        <b>{t(`sw.${w}`)}</b>
        <div className="subtle">{t(`sw.${w}D`)}</div>
        {w === 'register' && v?.register.paused && <div className="subtle red" data-testid="sw-register-reason">{t('sw.reason', { why: v.register.reason })}</div>}
        {w === 'deposit' && v && !v.deposit.enabled && <div className="subtle red" data-testid="sw-deposit-reason">{t('sw.reason', { why: v.deposit.reason ?? '' })}</div>}
        {w === 'withdraw' && v && !v.withdraw.enabled && <div className="subtle red" data-testid="sw-withdraw-reason">{t('sw.reason', { why: t('sw.withdrawOff') })}</div>}
        {w === 'transfer' && v && !v.transfer.enabled && <div className="subtle red" data-testid="sw-transfer-reason">{t('sw.transferOff')}</div>}
      </div>
      {paused(w) ? <Tag color="red">{t('sw.off')}</Tag> : <Tag color="green">{t('sw.on')}</Tag>}
      <Button size="small" danger={!paused(w)} onClick={() => setEditing(w)} data-testid={`sw-${w}-btn`}>
        {paused(w) ? t('sw.turnOn') : t('sw.turnOff')}
      </Button>
    </div>
  );
  const w = editing;
  return (
    <>
      <PageHead className="ph">
        <h1>{t('menu.settings')}</h1>
        <p className="hint" style={{ margin: '4px 0 0' }}>{t('sw.sub')}</p>
      </PageHead>
      <SettingsTabs tab="switch" />
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      {error && !v && <Alert type="error" showIcon message={error} action={<Button size="small" onClick={() => void load()}>{t('list.retry')}</Button>} />}
      {!v && !error && <Skeleton active paragraph={{ rows: 3 }} />}
      {v && (
        <div className="card" data-testid="sw-card">
          {row('register')}
          {row('open')}
          {row('deposit')}
          {row('withdraw')}
          {row('transfer')}
          {wd && (
            <div className="card" data-testid="sw-withdraw-limits" style={{ marginTop: 12 }}>
              <b>{t('sw.withdrawLimits')}</b>
              <div className="subtle" style={{ marginBottom: 8 }}>{t('sw.withdrawLimitsD')}</div>
              <Space wrap size={12}>
                <label>{t('sw.wdMin')}<InputNumber min={0.01} precision={2} value={Number(wd.min)}
                  onChange={(x) => setWd({ ...wd, min: Number(x ?? 0) })} data-testid="sw-wd-min" /></label>
                <label>{t('sw.wdMaxPerTx')}<InputNumber min={0.01} precision={2} value={Number(wd.maxPerTx)}
                  onChange={(x) => setWd({ ...wd, maxPerTx: Number(x ?? 0) })} data-testid="sw-wd-max-tx" /></label>
                <label>{t('sw.wdMaxPerDay')}<InputNumber min={0.01} precision={2} value={Number(wd.maxPerDay)}
                  onChange={(x) => setWd({ ...wd, maxPerDay: Number(x ?? 0) })} data-testid="sw-wd-max-day" /></label>
                <label>{t('sw.wdHold')}<InputNumber min={1} max={168} precision={0} value={wd.makeupHoldHours}
                  onChange={(x) => setWd({ ...wd, makeupHoldHours: Number(x ?? 1) })} data-testid="sw-wd-hold" /></label>
                <label>{t('sw.wdRate')}<InputNumber min={1} max={60} precision={0} value={wd.ratePerMinute}
                  onChange={(x) => setWd({ ...wd, ratePerMinute: Number(x ?? 1) })} data-testid="sw-wd-rate" /></label>
                {/* B7-7（R-05-02、AC-05-53）：改邮箱后多少小时内不能出金，默认 24 */}
                <label>{t('sw.wdEmailHold')}<InputNumber min={1} max={168} precision={0} value={wd.emailChangeHoldHours}
                  onChange={(x) => setWd({ ...wd, emailChangeHoldHours: Number(x ?? 1) })} data-testid="sw-wd-email-hold" /></label>
              </Space>
              <div style={{ marginTop: 8 }}>
                <Button size="small" onClick={() => setLimitsOpen(true)} data-testid="sw-wd-save">{t('sw.saveLimits')}</Button>
              </div>
            </div>
          )}
          <p className="subtle">{t('sw.foot')}</p>
        </div>
      )}
      <ReasonModal
        open={limitsOpen}
        title={t('sw.saveLimits')}
        warn={t('sw.limitsWarn')}
        okText={t('sw.saveLimits')}
        onCancel={() => setLimitsOpen(false)}
        onOk={async (reason) => {
          if (!wd) return;
          await api('/api/admin/settings/withdraw', { ...wd, reason }, 'PUT');
          setLimitsOpen(false);
          setDone(t('sw.limitsDone'));
          await load();
        }}
      />
      <ReasonModal
        open={w !== null}
        title={w ? (paused(w) ? t('sw.turnOnTitle', { what: t(`sw.${w}`) }) : t('sw.turnOffTitle', { what: t(`sw.${w}`) })) : ''}
        warn={w ? (paused(w) ? t('sw.turnOnWarn') : t(`sw.${w}OffWarn`)) : ''}
        okText={w && paused(w) ? t('sw.turnOn') : t('sw.turnOff')}
        danger={!!w && !paused(w)}
        onCancel={() => setEditing(null)}
        onOk={async (reason) => {
          if (!w) return;
          const off = !paused(w);
          if (w === 'register') await api('/api/admin/register/switch', { paused: off, reason });
          else if (w === 'open') await api('/api/admin/mt/open/pause', { paused: off, reason });
          else if (w === 'deposit') await api('/api/admin/settings/deposit', { enabled: !off, reason: off ? reason : '' }, 'PUT');
          else if (w === 'withdraw') await api('/api/admin/settings/withdraw', { enabled: !off, reason }, 'PUT');
          else await api('/api/admin/settings/transfer', { enabled: !off, reason }, 'PUT');
          setEditing(null);
          setDone(off ? t('sw.offDone', { what: t(`sw.${w}`) }) : t('sw.onDone', { what: t(`sw.${w}`) }));
          await load();
        }}
      />
    </>
  );
}
