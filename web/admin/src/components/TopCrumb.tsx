import { createContext, useContext, useEffect, useState, type ReactNode } from 'react';
import { Input } from 'antd';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { MENU, type MenuItem } from '../config/menu';

/**
 * 顶栏面包屑 + 全局搜索（界面改版 PR1b，crm-ui-refresh#5；产品需求说明前端页第 3 节"顶栏：面包屑、全局搜索……"）。
 *
 * 面包屑：菜单分组 / 当前页 / 详情页的对象名（例：返佣 / IB 列表；客户 / 姓名）。
 * - `.crumb` 里只放当前页名，和改版前一样（e2e smoke 用 `header.topbar .crumb` 核对"审批中心""MT5 基础信息"整段文字、不被截断）；
 *   分组、对象名是它前后的兄弟元素。分组名和页名一样时（客户 / 客户）不重复写分组。
 * - 对象名由详情页用 useCrumbTail(名字) 报上来，离开页面时清掉。
 *
 * 全局搜索（1360 宽以下 CSS 藏起来，顶栏放不下）：只搜客户（现有客户列表接口 /api/admin/customers 的 q：客户号、邮箱、推广码要完整，姓名按开头），
 * 回车跳到客户列表并带上关键词、时间选"全部"（默认近 30 天会漏掉老客户）；看不到客户菜单（没有 KH-01）的人不显示；
 * 客户列表、分配销售、销售跟进页自己有同名搜索框，不放（AppLayout 的 ownSearch）。
 * 提示文字沿用客户列表搜索框的 cust.search（i18n 不新增）。手机宽度不显示（顶栏留给页名），去客户列表搜。
 */
const TailContext = createContext<{ tail: string | null; setTail: (v: string | null) => void }>({ tail: null, setTail: () => {} });

export function CrumbProvider({ children }: { children: ReactNode }) {
  const [tail, setTail] = useState<string | null>(null);
  return <TailContext.Provider value={{ tail, setTail }}>{children}</TailContext.Provider>;
}

/** 详情页把对象名（客户姓名 / 客户号）报给顶栏面包屑；null = 还没取到 */
export function useCrumbTail(name: string | null) {
  const { setTail } = useContext(TailContext);
  useEffect(() => {
    setTail(name);
    return () => setTail(null);
  }, [name, setTail]);
}

export function groupOf(item: MenuItem | undefined): string | null {
  if (!item) return null;
  return MENU.find((g) => g.items.some((m) => m.key === item.key))?.key ?? null;
}

export function TopCrumb({ current, page }: { current: MenuItem | undefined; page: string }) {
  const { t } = useTranslation();
  const { tail } = useContext(TailContext);
  const g = groupOf(current);
  const grp = g ? t(`menu.group.${g}`) : null;
  return (
    <div className="crumbs" data-testid="top-crumbs">
      {grp && grp !== page && (
        <>
          <span className="crumb-grp">{grp}</span>
          <span className="crumb-sep" aria-hidden="true">/</span>
        </>
      )}
      <div className="crumb">{page}</div>
      {tail && (
        <>
          <span className="crumb-sep" aria-hidden="true">/</span>
          <span className="crumb-tail" data-testid="crumb-tail">{tail}</span>
        </>
      )}
    </div>
  );
}

/** 回车后去哪：客户列表 + 关键词 + 时间"全部"；空的不跳 */
export function searchTarget(v: string): string | null {
  const q = v.trim();
  return q ? `/customers?q=${encodeURIComponent(q)}&span=all` : null;
}

export function TopSearch() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [v, setV] = useState('');
  return (
    <Input.Search
      className="top-search"
      allowClear
      maxLength={300}
      value={v}
      onChange={(e) => setV(e.target.value)}
      placeholder={t('cust.search')}
      aria-label={t('cust.search')}
      data-testid="top-search"
      onSearch={(x) => {
        const to = searchTarget(x);
        if (to) navigate(to);
      }}
    />
  );
}
