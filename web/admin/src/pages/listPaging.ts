import type { TFunction } from 'i18next';
import type { TablePaginationConfig } from 'antd';

/** 后端 Paging.Page：一页的行、筛选后的总数、快照号、统计卡 */
export interface Page<T, S> {
  items: T[];
  total: number;
  page: number;
  size: number;
  asOf: number;
  stats: S;
}

/** 分页条（LB-5）：每页 10 / 20 / 50，底部"共 N 条""第 x / y 页" */
export function pager<T, S>(t: TFunction, data: Page<T, S> | null, page: number, size: number, on: (page: number, size: number) => void): TablePaginationConfig {
  const total = data?.total ?? 0;
  const pages = Math.max(1, Math.ceil(total / size));
  return {
    current: page,
    pageSize: size,
    total,
    pageSizeOptions: [10, 20, 50],
    showSizeChanger: true,
    showTotal: () => t('list.total', { total, page, pages }),
    onChange: on,
    size: 'small',
    locale: { items_per_page: t('list.perPage') },
  };
}
