import { useEffect, useState } from 'react';
import { Alert } from 'antd';
import { Link } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { api } from '../api';
import { at } from '../pages/CustomerPage';

interface RestoreStatus {
  pending: boolean;
  restoredAt: string | null;
  restorePoint: string | null;
}

/**
 * 恢复数据待确认的红条（第 7 批 B7-1，技术方案 8.7 续第 2 条；原型截图 后台-恢复期开关全关）：放在整个后台顶部，登录的员工都看得到（不按权限点）。
 * 写恢复时刻、恢复点，说明出金不发、调账和划转停着、开关全关，等财务核对和 Amos 在服务器上确认。每分钟问一次；取不到不显示，不打扰别的页面。
 */
export function RestoreBanner() {
  const { t } = useTranslation();
  const [s, setS] = useState<RestoreStatus | null>(null);
  const [tick, setTick] = useState(0);
  useEffect(() => {
    const h = setInterval(() => setTick((n) => n + 1), 60_000);
    return () => clearInterval(h);
  }, []);
  useEffect(() => {
    let live = true;
    api<RestoreStatus>('/api/admin/restore/status')
      .then((r) => live && setS(r))
      .catch(() => {
        /* 取不到不在顶部报错 */
      });
    return () => {
      live = false;
    };
  }, [tick]);
  if (!s?.pending) return null;
  return (
    <Alert
      type="error"
      showIcon
      data-testid="restore-pending"
      style={{ marginBottom: 12 }}
      message={t('restore.pending', { at: at(s.restoredAt) })}
      description={<>{t('restore.pendingD', { point: at(s.restorePoint) })} <Link to="/funds/restore-check">{t('restore.toCheck')} →</Link></>}
    />
  );
}
