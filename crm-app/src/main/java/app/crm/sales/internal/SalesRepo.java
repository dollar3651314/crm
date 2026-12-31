package app.crm.sales.internal;

import app.crm.common.time.ClockConfig;
import app.crm.sales.api.SalesRules;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 销售分配段（说明书 12）。本批只有注册时的第一段：推广码所属 IB 的销售 → 国家规则 → 默认销售 → 待分配池。
 * 国家规则暂时是配置项（{@code crm.sales.country-rules} 形如 {@code MY:2,ID:3}），设置页做成数据库表在设置页那批换。
 */
@Component
public class SalesRepo implements SalesRules {
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final java.util.Map<String, Long> countryRules;
  private final Long defaultSalesId;
  /** 员工站内信（B6-10：E-03 分到销售） */
  private final app.crm.notify.api.Notices notices;

  public SalesRepo(JdbcTemplate jdbc, Clock clock, @Value("${crm.sales.country-rules:}") String rules,
      @Value("${crm.registration.default-sales-id:0}") long defaultSalesId, app.crm.notify.api.Notices notices) {
    this.jdbc = jdbc;
    this.notices = notices;
    this.clock = clock;
    this.defaultSalesId = defaultSalesId;
    java.util.Map<String, Long> m = new java.util.LinkedHashMap<>();
    for (String part : rules.split("[,;\\s]+")) {
      if (part.isBlank()) continue;
      int c = part.indexOf(':');
      if (c <= 0) continue;
      try {
        m.put(part.substring(0, c).strip().toUpperCase(java.util.Locale.ROOT), Long.parseLong(part.substring(c + 1).strip()));
      } catch (NumberFormatException ignore) {
        // 配置写错的国家规则跳过，不因为一条配置起不来
      }
    }
    this.countryRules = java.util.Map.copyOf(m);
  }

  @Override
  public Long firstSegment(long customerId, Long promoSalesId, String country) {
    String source;
    Long sales;
    if (promoSalesId != null) {
      source = PROMO;
      sales = promoSalesId;
    } else if (country != null && countryRules.containsKey(country.toUpperCase(java.util.Locale.ROOT))) {
      source = COUNTRY;
      sales = countryRules.get(country.toUpperCase(java.util.Locale.ROOT));
    } else if (defaultSalesId > 0 && exists(defaultSalesId)) {
      source = DEFAULT;
      sales = defaultSalesId;
    } else {
      source = POOL;
      sales = null;
    }
    LocalDateTime now = ClockConfig.utc(clock);
    // 池里也写一段（销售为空），"这段客户归谁"查得到是"还没分"
    jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at)"
        + " VALUES (?,?,?,NULL,NULL,?)", customerId, sales, source, now);
    jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", sales, customerId);
    // B6-10（说明书 32 的 E-03、流程 ⑫-1：分到销售 → 销售站内信 + 角标；进待分配池的由首页待办 SalesPoolTodoSource 提醒运营）。
    // 和注册同一个事务；销售已禁用不写（TZ-7，Notices.add 自己判）；同一客户只有这一段"第一段"，sourceKey 按客户
    if (sales != null) {
      String no = customerNo(customerId);
      notices.add(sales, "CUSTOMER", "E-03", java.util.Map.of("customerNo", app.crm.customer.api.CustomerNo.display(no), "source", source), "customer",
          String.valueOf(customerId), "E-03:customer:" + customerId + ":sales:" + sales);
    }
    return sales;
  }

  @Override
  public void newSegment(long customerId, Long salesId, String source) {
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("UPDATE sales_assignment_log SET effective_to_mt5_utc = ? WHERE customer_id = ? AND effective_to_mt5_utc IS NULL", now, customerId);
    jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at)"
        + " VALUES (?,?,?,?,NULL,?)", customerId, salesId, source, now, now);
    jdbc.update("UPDATE customer SET sales_id = ?, updated_at = ? WHERE id = ?", salesId, now, customerId);
  }

  @Override
  public boolean newSegmentIf(long customerId, Long expected, Long salesId, String source, app.crm.common.time.EffectiveTime.Stamp at) {
    LocalDateTime from = at.mt5Utc();
    // 条件更新：sales_id <=> ? 让"都为空"也算相等（待分配池）
    int n = jdbc.update("UPDATE customer SET sales_id = ?, updated_at = ? WHERE id = ? AND sales_id <=> ?", salesId, at.crmAtUtc(), customerId, expected);
    if (n == 0) return false;
    jdbc.update("UPDATE sales_assignment_log SET effective_to_mt5_utc = ? WHERE customer_id = ? AND effective_to_mt5_utc IS NULL", from, customerId);
    jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at)"
        + " VALUES (?,?,?,?,NULL,?)", customerId, salesId, source, from, at.crmAtUtc());
    return true;
  }

  /** 只读客户号（建了不改，LockOrder.PLAIN_READ_OK 登记）：E-03 站内信里写给销售看 */
  private String customerNo(long customerId) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, customerId);
  }

  private boolean exists(long staffId) {
    List<Long> l = jdbc.query("SELECT id FROM staff WHERE id = ?", (rs, i) -> rs.getLong(1), staffId);
    return !l.isEmpty();
  }

  @Override
  public java.util.Optional<Manager> manager(Long salesId) {
    if (salesId == null) return java.util.Optional.empty();
    List<Manager> l = jdbc.query("SELECT name, email FROM staff WHERE id = ? AND status = 'ACTIVE'", (rs, i) -> new Manager(rs.getString(1), rs.getString(2)),
        salesId);
    return l.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(l.get(0));
  }
}
