package app.crm.home.api;

import app.crm.admin.api.AdminContext;
import java.util.List;
import java.util.Set;

/**
 * 首页待办的一个来源（第 1 批 D4-b）。每个模块在自己的包里实现一个（Spring 组件），首页只负责合起来排序。
 *
 * <p>权限两道：{@link #perms()} 是"有其中任意一个才看得到"的权限点，首页先按它筛（没有的连来源都不调）；
 * 来源自己在 {@link #items} 里再按更细的权限过滤（例如审批只数本人能审的类型）。没权限的人连条数都看不到。
 */
public interface TodoSource {
  /** 稳定的来源编号（前端、用例按它断言，不随文案变） */
  String source();

  /** 看这个来源要的权限点（有任意一个即可；超管全有）；不能是空集 */
  Set<String> perms();

  /** 这个来源的待办；没有就是空列表，不返回 null */
  List<TodoItem> items(AdminContext ctx);
}
