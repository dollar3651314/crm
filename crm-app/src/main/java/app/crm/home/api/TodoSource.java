package app.crm.home.api;

import app.crm.admin.api.AdminContext;
import java.util.List;

/**
 * 首页"待办"的一个来源（任务书第 1 批 D4-b）。
 *
 * <p>每个模块自己实现一个，{@code HomeTodoService} 只负责把各个来源合起来按截止时间排序。
 * <b>来源自己负责权限</b>：要么看 {@code ctx.has(...)}/超管直接返回空列表，要么在查询里按权限过滤——
 * 没权限的人不能看到（哪怕只看到条数）别的模块的待办。
 */
public interface TodoSource {
  /** 这个来源的待办；没有就是空列表，不要返回 null */
  List<TodoItem> items(AdminContext ctx);

  /** 稳定的来源编号（前端/用例按它断言，不随文案变） */
  String source();
}
