import i18n from '../../i18n';

/**
 * 示例页 /admin/_examples/list 的中英文字（第 1 批 D4-2）。放在示例页自己的模块里、加载时并进翻译：示例页不进生产构建，这些字也跟着不进
 * （examplesBuild.test.ts 核对）。DataList 自己的字在 i18n/zh-CN.json、en.json 的 dl.*。
 */
const zh = {
  title: '列表组件示例',
  sub: '只在开发、测试构建里有（生产构建没有这一页）。数据是内存里的假数据，接口、游标翻页、筛选和后台列表一样走 DataList。',
  state: '演示状态',
  states: {
    normal: '正常（含长串、批量）',
    empty: '还没有数据',
    filtered: '筛选后没结果',
    loading: '加载中',
    error: '出错（点重试恢复）',
  },
  search: '搜客户号、姓名',
  status: '状态',
  st: { NEW: '新客户', FOLLOW: '跟进中', CLOSED: '已关闭' },
  col: { id: '客户号', name: '姓名', amount: '入金（USDT）', status: '状态', at: '注册时间（服务器）', scope: '数据范围' },
  kpi: { total: '客户数', amount: '入金合计（USDT）', follow: '跟进中', closed: '已关闭' },
  empty: '还没有客户',
  emptyD: '客户在门户注册后会出现在这里。',
  emptyBtn: '去看注册链接',
  batchFollow: '标为跟进中',
  closedFail: '已关闭的客户不能改',
};

const en: typeof zh = {
  title: 'List component example',
  sub: 'Only in development and test builds (not in the production build). In-memory fake data; requests, cursor paging and filters go through DataList like the real admin lists.',
  state: 'Demo state',
  states: {
    normal: 'Normal (long strings, batch)',
    empty: 'No data yet',
    filtered: 'No match after filtering',
    loading: 'Loading',
    error: 'Error (Retry recovers)',
  },
  search: 'Search customer ID, name',
  status: 'Status',
  st: { NEW: 'New', FOLLOW: 'Following up', CLOSED: 'Closed' },
  col: { id: 'Customer ID', name: 'Name', amount: 'Deposits (USDT)', status: 'Status', at: 'Registered (server)', scope: 'Data scope' },
  kpi: { total: 'Customers', amount: 'Deposits total (USDT)', follow: 'Following up', closed: 'Closed' },
  empty: 'No customers yet',
  emptyD: 'Customers appear here after they sign up on the portal.',
  emptyBtn: 'View sign-up link',
  batchFollow: 'Mark as following up',
  closedFail: 'Closed customers cannot be changed',
};

i18n.addResourceBundle('zh-CN', 'translation', { ex: zh }, true, true);
i18n.addResourceBundle('en', 'translation', { ex: en }, true, true);
