package app.crm.rebate.api;

import app.crm.admin.api.AdminContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 返佣模块给看板、门户 IB 首页的只读统计（界面改版 PR2，crm-ui-refresh#7）。口径在 {@code common.metrics.DisplayMetrics}（Q1、Q3）：
 * 佣金明细 {@code commission_item} 按成交的服务器日归日、所有状态都算。只普通读，不写不锁。
 */
public interface CommissionStats {
  /**
   * 后台：服务器日 from～to 每天的佣金明细合计（没有的天不在结果里）。数据范围按 <b>IB 本人这个客户</b>的当前归属销售
   * （{@code ctx.scope("c.sales_id")}，同日报佣金列）。走索引 {@code idx_commission_item_day (server_day, id)}
   */
  Map<LocalDate, BigDecimal> dailyTotals(AdminContext ctx, LocalDate from, LocalDate to);

  /** 看板 Top IB 的一行：IB 客户号、姓名、金额（不给 ib_node 自增 id，同 PR #43） */
  record TopIb(String ibNo, String name, BigDecimal amount) {}

  /** 后台：from～to 每个 IB 本人那一层的合计，倒序取 limit 个，并列按 IB 客户号升序；数据范围同 {@link #dailyTotals} */
  List<TopIb> topIbs(AdminContext ctx, LocalDate from, LocalDate to, int limit);

  /** 门户：这个 IB（ib_node.id）本人那一层 from～to 每天的合计（没有的天不在结果里）。走索引 {@code idx_commission_item_ib_day (ib_id, server_day)} */
  Map<LocalDate, BigDecimal> ibDaily(long ibNodeId, LocalDate from, LocalDate to);
}
