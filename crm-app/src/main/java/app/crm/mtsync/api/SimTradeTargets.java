package app.crm.mtsync.api;

import java.util.List;

/**
 * 后台"测试环境"页造成交前查目标（crm-sim-console#1）：客户号 / MT5 登录号 → crm 里的 MT5 账号、归属客户、有没有上级 IB。
 * 和 {@code crm demo-trade} 的 {@code demo_trade_accounts}（deploy/crm）同一条查询，只读。
 * <p>实现只在非生产 profile 注册（{@code mtsync.internal.SimTradeTargetsRepo}，带 {@code @NonProductionOnly}），生产里没有这个 Bean。
 */
public interface SimTradeTargets {
  /**
   * 一行目标。按登录号查：customerNo 为空 = 这个账号在 crm 里没有归属客户；按客户号查：login 为空 = 客户还没有 MT5 账号。
   */
  record Target(Long login, String customerNo, boolean hasParentIb) {}

  /** 按 MT5 登录号：crm 里没有这个登录号 → 空；有 → 1 行 */
  List<Target> byLogin(long login);

  /** 按客户号（库里存的形式）：没有这个客户 → 空；客户没有 MT5 账号 → 1 行 login 为空；有几个账号就几行（按登录号排） */
  List<Target> byCustomerNo(String customerNo);
}
