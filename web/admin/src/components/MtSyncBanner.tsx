import { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { Alert } from 'antd';
import { useTranslation } from 'react-i18next';
import { api } from '../api';
import { can, useMe } from '../auth/me';
import { at } from '../pages/CustomerPage';

/** MT5 页面点"立即同步"跑完、或别处知道同步结果变了时发这个事件，顶部红条马上重取（不用等下一分钟） */
export const MT_SYNC_CHANGED = 'crm:mt-sync-changed';

export function notifyMtSyncChanged() {
  window.dispatchEvent(new Event(MT_SYNC_CHANGED));
}

interface LastSync {
  result: string;
  startedAt: string;
  finishedAt: string | null;
  error: string | null;
}

/**
 * 同步失败的红条放在整个后台顶部（原型 v6 的 banner、AC-08-04；#46 偏离第 7 条改回原型）：
 * 有 MT-01 的员工在任何页面都看得到"MT5 同步失败"，带失败时间和原因、写明下一轮会自动再试；下一轮成功后红条消失。
 * 每分钟问一次概览；MT5 页面同步跑完会发 {@link MT_SYNC_CHANGED} 让它马上重取。取不到概览（网络、权限）不显示，不打扰别的页面。
 */
export function MtSyncBanner() {
  const { t } = useTranslation();
  const me = useMe();
  const enabled = can(me, 'MT-01');
  const [last, setLast] = useState<LastSync | null>(null);
  const [tick, setTick] = useState(0);
  useEffect(() => {
    if (!enabled) return undefined;
    const again = () => setTick((n) => n + 1);
    const h = setInterval(again, 60_000);
    window.addEventListener(MT_SYNC_CHANGED, again);
    return () => {
      clearInterval(h);
      window.removeEventListener(MT_SYNC_CHANGED, again);
    };
  }, [enabled]);
  useEffect(() => {
    if (!enabled) return undefined;
    let live = true;
    api<{ lastSync: LastSync | null }>('/api/admin/mt/overview')
      .then((o) => live && setLast(o.lastSync))
      .catch(() => {
        /* 概览取不到不在顶部报错（MT5 页面自己会说） */
      });
    return () => {
      live = false;
    };
  }, [enabled, tick]);
  if (!enabled || !last || last.result !== 'FAILED') return null;
  return (
    <Alert
      type="error"
      showIcon
      data-testid="mt-sync-failed"
      style={{ marginBottom: 12 }}
      message={t('mt.syncFailed', { at: at(last.finishedAt ?? last.startedAt) })}
      description={
        <>
          {t('mt.syncFailedD', { why: last.error || t('mt.unknownWhy') })} <Link to="/mt5/sync">{t('mt.goRuns')}</Link>
        </>
      }
    />
  );
}
