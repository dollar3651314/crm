package app.crm.tradeacct.api;

/**
 * 门户交易账号页实时数（净值、余额、持仓数）的缓存（实现是 {@code tradeacct.internal.MtLiveService}，每个登录号缓存 10 秒）。
 * 划转等动了 MT5 余额的操作做完后调 {@link #forget(long)}，下次打开交易账号页马上从 MT5 取新的
 * （crm-regression-fix-b#1 第 6 项：划转后净值是新的、余额还是旧的）。
 */
public interface LiveCache {
  /** 丢掉这个登录号的缓存；没有缓存什么都不做 */
  void forget(long login);
}
