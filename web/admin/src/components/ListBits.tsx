import { Link } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { SubNav } from './PageHead';

/**
 * 列表页上面的统计卡（原型 v6 的 .lstats / .kpi：名称、数字、可选的一行说明）。
 * 宽屏按每张至少 150px 自动排几列；手机宽度两列（shell.css），长英文名称换行，不横滑。
 */
export function Kpis({ items }: { items: { k: string; v: number | string; d?: string; id: string }[] }) {
  return (
    <div className="lstats">
      {items.map((x) => (
        <div className="kpi" key={x.id} data-testid={`kpi-${x.id}`}>
          <div className="k">{x.k}</div>
          <div className="v">{x.v}</div>
          {x.d && <div className="d">{x.d}</div>}
        </div>
      ))}
    </div>
  );
}

/** 员工与角色页的两个标签页（原型 v6：员工 n / 角色 n）；数字拿不到就不显示 */
export function StaffTabs({ tab, staffN, roleN }: { tab: 'staff' | 'roles'; staffN?: number; roleN?: number }) {
  const { t } = useTranslation();
  const items: [key: 'staff' | 'roles', to: string, label: string, n?: number][] = [
    ['staff', '/staff', t('staff.tabStaff'), staffN],
    ['roles', '/staff/roles', t('staff.tabRoles'), roleN],
  ];
  return (
    <SubNav>
      <div className="tabs" role="tablist">
        {items.map(([k, to, label, n]) => (
          <Link key={k} to={to} role="tab" aria-selected={tab === k} className={tab === k ? 'on' : ''}>
            {label}
            {n !== undefined && <span className="tab-n">{n}</span>}
          </Link>
        ))}
      </div>
    </SubNav>
  );
}
