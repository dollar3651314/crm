package app.crm.tradeacct.api;

import java.math.BigDecimal;

/**
 * 交易账号的实时资金（界面改版 PR2：后台客户档案"MT5 净值"、门户"浮动盈亏"）。实现是 {@code tradeacct.internal.MtLiveService}：
 * 打开页面时经网关 {@code user/account/get} 取，每个登录号缓存 10 秒；网关断开、查询失败返回 null，不抛错。只读。
 */
public interface LiveFunds {
  /** 净值、余额、信用（MT5 口径两位小数；信用 MT5 没给是 null） */
  record Funds(BigDecimal equity, BigDecimal balance, BigDecimal credit) {}

  /** 取不到返回 null */
  Funds funds(long login);
}
