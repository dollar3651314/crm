package app.crm.sales.api;

/**
 * 销售分配（说明书 12、流程 ①；技术方案 3.5 的第一种"时间段表"）。注册时定第一段：
 * 推广链接 → 归 IB 自己的销售；没有推广码 → 按国家规则；都没有 → 待分配池（销售为空）。
 * 第一段的 {@code effective_from_mt5_utc} 为空（P6：客户的第一段不设起点，返佣从注册起算）。
 * 换销售（交接）在销售模块做，本批只留"补一段"的写法。
 */
public interface SalesRules {
  /** 来源：推广链接归 IB 的销售 */
  String PROMO = "PROMO";
  /** 来源：按国家规则（国家 → 销售） */
  String COUNTRY = "COUNTRY";
  /** 来源：待分配池（销售为空，运营再分） */
  String POOL = "POOL";
  /** 来源：默认销售（没有推广、国家规则也没配） */
  String DEFAULT = "DEFAULT";

  /**
   * 定第一段并返回销售（池里返回 null）。promoSalesId 是推广码所属 IB 的销售；country 是注册国家。
   * 写 {@code sales_assignment_log} 一行，起点为空。createdAt 是这一行的记录时刻（注册时刻，调用方给；不是生效时刻）：
   * 写段的类不自己取时间（{@code arch/EffectiveTimeOnlyTest}，crm-effective-time-scope 起管 sales 包）。
   */
  Long firstSegment(long customerId, Long promoSalesId, String country, java.time.LocalDateTime createdAt);

  /**
   * 条件换段（AC-12-56、AC-12-60）：只有客户现在的销售还是 {@code expected}（都为空也算相等）才换，起点 = 调用方给的生效时刻 {@code at.mt5Utc()}
   * （调用方在事务里用 {@code EffectiveTime.forReview()} 取，技术方案 10.3 表"销售分配"、10.5；批量改销售整批取一次，所有新段同一个生效时刻；
   * crm-a-batch#2 起，以前是 crm 时钟）。{@code customer.updated_at}、段的 {@code created_at} 记 crm 时钟 {@code at.crmAtUtc()}。先按条件改 customer.sales_id（条件更新），改到了才关旧段、开新段；
   * 没改到（别人先改了）返回 false、一行不写。调用方先锁好客户行。
   */
  boolean newSegmentIf(long customerId, Long expected, Long salesId, String source, app.crm.common.time.EffectiveTime.Stamp at);

  /** 客户经理（门户"我的"显示，G6）：在职销售的姓名、邮箱 */
  record Manager(String name, String email) {}

  /** 这个销售（staff.id）在职就回姓名、邮箱；空、不存在、不在职回空（门户显示"待分配"） */
  java.util.Optional<Manager> manager(Long salesId);
}
