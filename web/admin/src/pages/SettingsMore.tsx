import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Skeleton, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { NoPermission, ReasonModal } from './StaffPage';
import { SettingsTabs } from './TemplatePage';
import { TypesTab } from './MtPage';

/**
 * 设置 › 账户类型、设置 › 应急开关（第 2 批收尾，#46 偏离第 2、3 条改回原型 v6 的 settings 页）。
 * - 账户类型（/settings/account-types）：看和改都要 XT-02"账户类型（含杠杆档位）"，改要写原因（★）。以前在 MT5 页的标签里。
 * - 应急开关（/settings/switches）：XT-05 ★。现在做好两项——注册（AC-01-06：关掉后门户注册页显示原因、发不了验证码，已有客户照常登录）、
 *   开户（以前在 MT5 页开户单标签上的"暂停开户"）。入金、出金、划转 / 互转、提佣第 3～5 批再加。关要写原因；开关和原因都进审计（高危）。
 */
export function AccountTypesSettingsPage() {
  const { t } = useTranslation();
  const me = useMe();
  if (!can(me, 'XT-02')) return <NoPermission />;
  return (
    <>
      <div className="ph">
        <h1>{t('menu.settings')}</h1>
        <p className="hint" style={{ margin: '4px 0 0' }}>{t('sw.typesSub')}</p>
      </div>
      <SettingsTabs tab="types" />
      <TypesTab me={me} />
    </>
  );
}

interface Switches {
  register: { paused: boolean; reason: string };
  open: { paused: boolean };
}

type Which = 'register' | 'open';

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
  const load = useCallback(async () => {
    setError('');
    try {
      const [register, open] = await Promise.all([
        api<{ paused: boolean; reason: string }>('/api/admin/register/switch'),
        api<{ paused: boolean }>('/api/admin/mt/open/pause'),
      ]);
      setV({ register, open });
    } catch (e) {
      setError(errorText(t, e));
    }
  }, [t]);
  useEffect(() => {
    void load();
  }, [load]);
  const paused = (w: Which) => (v ? v[w].paused : false);
  const row = (w: Which) => (
    <div className="todo sw-row" key={w} data-testid={`sw-${w}`}>
      <div className="tmain">
        <b>{t(`sw.${w}`)}</b>
        <div className="subtle">{t(`sw.${w}D`)}</div>
        {w === 'register' && v?.register.paused && <div className="subtle red" data-testid="sw-register-reason">{t('sw.reason', { why: v.register.reason })}</div>}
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
      <div className="ph">
        <h1>{t('menu.settings')}</h1>
        <p className="hint" style={{ margin: '4px 0 0' }}>{t('sw.sub')}</p>
      </div>
      <SettingsTabs tab="switch" />
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      {error && !v && <Alert type="error" showIcon message={error} action={<Button size="small" onClick={() => void load()}>{t('list.retry')}</Button>} />}
      {!v && !error && <Skeleton active paragraph={{ rows: 3 }} />}
      {v && (
        <div className="card" data-testid="sw-card">
          {row('register')}
          {row('open')}
          <p className="subtle">{t('sw.foot')}</p>
        </div>
      )}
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
          else await api('/api/admin/mt/open/pause', { paused: off, reason });
          setEditing(null);
          setDone(off ? t('sw.offDone', { what: t(`sw.${w}`) }) : t('sw.onDone', { what: t(`sw.${w}`) }));
          await load();
        }}
      />
    </>
  );
}
