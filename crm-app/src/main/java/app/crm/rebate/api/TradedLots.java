package app.crm.rebate.api;

import java.util.Collection;
import java.util.Map;

/**
 * 返佣模块给别的模块的只读口子（crm-proto-gap-2 H2）：交易账号本月（服务器月，按成交的服务器日）的平仓手数。
 * 口径和算佣一致（{@code CommissionCalcService.Deal#counted}、{@code #qty}）：只算买卖（action 0 / 1）里的平仓类（entry 1 OUT、2 INOUT、3 OUT_BY），
 * INOUT 取平仓量；数据来自成交副本 {@code deal_copy}（只追加）。只普通读，不写不锁。
 */
public interface TradedLots {
  /** 这些账号本月的手数（两位小数的字符串）；没成交的账号不在结果里（调用方按 "0.00" 显示） */
  Map<Long, String> thisMonth(Collection<Long> logins);

  /** 同上，任意一段服务器日（含两头；界面改版 PR2 门户 IB 首页"较上月同期"用） */
  Map<Long, String> between(Collection<Long> logins, java.time.LocalDate from, java.time.LocalDate to);
}
