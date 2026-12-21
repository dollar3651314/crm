package app.crm.rebate.contract;

import java.time.Instant;

/**
 * 契约 E 的造数口子（第 5 批 B5-2，我方写，外包原样放进仓库、不许改）：账号归属段、组段、拉取游标的表是 B5-2 自己建的，契约测试不碰表结构，
 * 由外包在测试代码里写一个实现（Spring bean，例如 {@code @Component}，契约测试按类型注入），只许造数，不许改业务结果。
 */
public interface CommissionCalcFixture {
  /**
   * crm 里有这个交易账号（实现需要的快照行都建好，F19 不会把它当成"crm 里没有"）；
   * 账号归属段第一段（不设起点）上级 IB = ibId（null = 没有上级，F8），组段第一段（不设起点）= group。
   */
  void account(long login, long customerId, Long ibId, String group);

  /** 把拉取游标设到这个时刻（UTC）：下一轮窗口从它 − 10 分钟起 */
  void cursorAt(Instant utc);
}
