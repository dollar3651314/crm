package app.crm.arch;

import java.util.Map;

/**
 * {@link LeftoverRowsGuard} 的存量名单：类名（完整类名）→ 表名 → 这个类最多还能留几行。<b>只许变短</b>：删条目、调小行数可以，加条目、调大不行。
 *
 * <p>第 1 步（只报告模式）是空的：先让 CI 全量量出存量（{@code target/surefire-reports/leftover-rows.tsv}），
 * 第 2 步按量出来的结果冻结（主会话 2026-12-22 定：进行中资金单留下的类超过 10 个就先进名单、排进待统一修复清单）。
 */
final class LeftoverRowsBaseline {
  private LeftoverRowsBaseline() {}

  static final Map<String, Map<String, Integer>> ROWS = Map.of();
}
