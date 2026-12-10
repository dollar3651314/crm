import { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { Result } from 'antd';
import { useTranslation } from 'react-i18next';
import { api } from '../api';
import { can, useMe } from '../auth/me';
import { APPROVAL_VIEW_PERM, APPROVALS_CHANGED_EVENT } from './ApprovalPage';

/** 待领取的审批单数（能审的类型、不是自己发起的；后端 /api/admin/approvals/badge）。没有 SP-01 或取不到时是 undefined */
export function useApprovalBadge(): number | undefined {
  const me = useMe();
  const allowed = can(me, APPROVAL_VIEW_PERM);
  const [n, setN] = useState<number | undefined>();
  useEffect(() => {
    if (!allowed) {
      setN(undefined);
      return;
    }
    let live = true;
    const load = () =>
      api<{ n: number }>('/api/admin/approvals/badge')
        .then((b) => live && setN(b.n))
        .catch(() => live && setN(undefined));
    void load();
    window.addEventListener(APPROVALS_CHANGED_EVENT, load);
    // 别人新建、领取的单：每分钟重取一次（通知中心第 1 批 E 之后改成推送）
    const timer = setInterval(load, 60_000);
    return () => {
      live = false;
      window.removeEventListener(APPROVALS_CHANGED_EVENT, load);
      clearInterval(timer);
    };
  }, [allowed]);
  return n;
}

/**
 * 首页待办（第 1 批 D2 只放审批，Amos 12-10 定）：有 SP-01 的人看到"待领取的审批单 n 张"，点进审批中心"我的待办"。
 * 资金异常、MT5 提醒等别的待办在接上那些模块的批次加。
 */
export function HomePage() {
  const { t } = useTranslation();
  const me = useMe();
  const n = useApprovalBadge();
  return (
    <>
      <div className="ph">
        <h1>{t('menu.home')}</h1>
      </div>
      {can(me, APPROVAL_VIEW_PERM) ? (
        <div className="home-cards">
          <Link to="/approvals" className="kpi home-card" data-testid="home-approvals">
            <div className="k">{t('home.approvals')}</div>
            <div className="v">{n ?? '—'}</div>
            <div className="d">{n === 0 ? t('home.approvalsNone') : t('home.approvalsGo')}</div>
          </Link>
        </div>
      ) : (
        <Result status="info" title={t('home.nothing')} subTitle={t('home.later')} />
      )}
      {can(me, APPROVAL_VIEW_PERM) && <p className="hint">{t('home.later')}</p>}
    </>
  );
}
