<!-- 遗留（项目索引第 9 节）：crm-sticky-tabs#1 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-sticky-tabs#1 留下的（主流程通了以后再补，C166）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【C 已修】~~后台顶栏（`.topbar`）是原型 v6 的毛玻璃（半透明 + 模糊），往下翻时能隐约看到顶栏后面的表格~~ | **已处理**（crm-sticky-tabs#2，#253）：Amos 原话"同意改成 实底"；`--top-bg` 改成实底、去掉 backdrop-filter，门户 `.ptop` 本来就是实底；e2e 断言 alpha = 1 |
| 2 | 【D 未修】`scripts/check-page-head.mjs` 的 `ALLOW`（不算页面二级菜单的例外）现在可以随手加 | 要不要登记进 `check-shrink-only.mjs` 做成"只许删不许加"，等审查定；现在靠理由至少 10 个字 + 用不上就报 |
| 3 | 【C 不改】切换标签后"刚好贴顶"在新内容很短（不够一屏）时做不到，浏览器停在页面最底，二级菜单照样在屏幕上 | crm-sticky-tabs#2 起切换后 1.5 秒内垫最小高度（防止等数据时被夹回），到时拿掉；内容一直不够一屏时仍停在最底，这次不再垫 |
| 4 | 【C 未修】页头 / 二级菜单下面的表格表头（antd Table 的 thead）不跟着贴顶 | 长表格翻到中间看不到列名；要的话给 DataList 的表格开 `sticky={{ offsetHeader }}`，偏移 = 顶栏 + 二级菜单高度 |

### #253 审查（crm-sticky-tabs-review#1）留下的（审查员原话，经协调会话转述）
| # | 事项 | 说明 |
|---|---|---|
| 🟡1 | 【D 未修】白名单可绕过 | `scripts/check-page-head.mjs` 的 `ALLOW` 可以随手加（同上第 2 条），待定要不要接 `check-shrink-only` |
| 🟡3 | 【D 未修】Tabs / 路由标签 / 资金 tablist 没有 e2e | 现在 e2e 只覆盖 Segmented（佣金与日结）和页头；antd Tabs（方案详情、IB 树）、路由链接标签（员工 / 角色、设置、MT5）、资金 tablist 只有静态检查 |
| 🟡5 | 【C 未修】:has() 在 Firefox 114～120 不支持 | `.main:has(.sub-nav) .page-head` 在这些版本里不生效：有二级菜单的页页头和二级菜单都会贴顶（不会坏、只是占屏多一点） |
| 🟡6 | 【D 未修】没有单测 | `PageHead.tsx`（switchesTab、keepNavAtTop、useTallHead）只有 e2e 和变异覆盖 |
| 🟡7 | 【C 未修】两份 PageHead 重复 | `web/admin` 和 `web/portal` 各一份，改一处要同步另一处；可以挪到 `web/shell` 共用 |

### crm-sticky-tabs#3 全站固定区域复查（只列不改）
| # | 固定区域 | 现在 |
|---|---|---|
| 1 | 【C 已修】门户手机底部导航 `.tabbar` | **已处理**（#255）：`--tab-bg` 实底、去掉 backdrop-filter |
| 2 | 【C 未修】后台登录页右上角语言 / 主题 `.prefs-bar`（position:fixed） | 容器本身没有背景（透明），里面的两个下拉框是实底；登录卡片很短、页面基本不滚，内容滚到它下面时只有按钮之间的缝透出来。要不要加底色等定 |
| 3 | 【C 不改】其余：后台顶栏、侧栏 `.side`（`--side-bg`）、页头 / 二级菜单、后台和门户的 `.sticky-actions`（`--bg` / `--s1`）、门户顶栏 | 都是实底，不用改 |
