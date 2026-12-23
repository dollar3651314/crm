package app.crm.restore.api;

import java.util.List;

/**
 * 恢复点之后的孤儿差异（R-43-08；B7-5 实现）。B7-4 只依赖这两件事：
 * <ul>
 *   <li>{@link #unsettled}：不满足放行条件的差异号（既没了结、也没挂上"已通过·等执行"的调账）——有就挡 {@code crm restore-confirm}；</li>
 *   <li>{@link #adjustmentsToRun}：挂在孤儿差异上、确认后最先执行的调账（资金单 id），清单上单独一组（R-43-05 ①）。</li>
 * </ul>
 * 名字和方法照主会话转达的 B7-5 暂定接口；<b>合并时以 B7-5 PR 里的定义为准</b>。B7-5 合入前由 restore 模块的空实现（{@code NoRestoreOrphans}）顶着：两个都返回空。
 */
public interface RestoreOrphans {
  /** 不满足放行条件的孤儿差异号；空 = 不挡 */
  List<String> unsettled();

  /** 确认后最先执行的调账（资金单 id，按要执行的顺序）；空 = 没有 */
  List<Long> adjustmentsToRun();
}
