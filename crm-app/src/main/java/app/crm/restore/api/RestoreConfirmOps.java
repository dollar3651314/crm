package app.crm.restore.api;

import java.util.Map;

/**
 * {@code crm restore-confirm}（第 7 批 B7-4，R-43-04、技术方案 8.7 续"确认前的清单"）：宿主机脚本核对完执行人后进容器调这里。
 * 预览只读（记一行 restore_confirm_log）；确认要带回预览的摘要和 Amos 输入的总笔数，对上才清 {@code restore.pending}。
 */
public interface RestoreConfirmOps {
  /**
   * 预览：不在待确认 → 409 RESTORE_NOT_PENDING；有挡确认的单 → 409 RESTORE_BLOCKED（details.blockers 列单号）；
   * 否则返回 groups（每组 group、label、count、amount、nos）、totalCount、totalAmount、digest。
   *
   * @param actorName 审计经办人（服务器命令·姓名）
   */
  Map<String, Object> preview(String operator, String actorName, Map<String, String> identity);

  /**
   * 确认：清单重算后摘要和 digest 不一致 → 409 RESTORE_LIST_CHANGED；输入笔数和总笔数不一致 → 409 RESTORE_COUNT_MISMATCH（什么都不改）；
   * 对上 → 条件更新清 pending、写 confirmed_at、审计（高危），返回预览同样的内容加 confirmedAt。两个终端同时确认只一个成功（另一个 409 RESTORE_NOT_PENDING）。
   */
  Map<String, Object> confirm(String operator, String actorName, Map<String, String> identity, String digest, Integer inputCount);

  /**
   * 确认后的执行任务跑一轮（每分钟的定时任务、确认后马上那一轮都走这里；没拿到租约 / 还没确认 = 空）：返回每组每种结果的张数（组键 → 结果 → 张数）。
   * 不能在事务里调（要发 HTTP）。
   */
  Map<String, Map<RestoreResume.Result, Integer>> resumeRound();
}
