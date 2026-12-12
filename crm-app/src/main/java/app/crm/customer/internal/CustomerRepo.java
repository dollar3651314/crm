package app.crm.customer.internal;

import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 客户表（说明书 30 的 3.9）。只改状态，不删；邮箱唯一键建在小写值上（3.1）。 */
@Component
public class CustomerRepo implements Customers {
  private static final RowMapper<Customer> MAPPER = (rs, n) -> new Customer(rs.getLong("id"), rs.getString("customer_no"), rs.getString("email"),
      rs.getString("name"), rs.getString("country_code"), rs.getString("status"), (Long) rs.getObject("parent_ib_id", Long.class), (Long) rs.getObject("sales_id", Long.class),
      rs.getBoolean("kyc_locked"), rs.getInt("failed_count"), rs.getObject("locked_until", LocalDateTime.class),
      rs.getObject("created_at", LocalDateTime.class));

  private final JdbcTemplate jdbc;
  private final DocNoAllocator docNo;
  private final Clock clock;

  public CustomerRepo(JdbcTemplate jdbc, DocNoAllocator docNo, Clock clock) {
    this.jdbc = jdbc;
    this.docNo = docNo;
    this.clock = clock;
  }

  @Override
  public String allocateNo(LocalDateTime atUtc) {
    // 取号是 REQUIRES_NEW：外层有事务时会再借一个连接（一个请求两个连接），所以只许在事务外调（PR #23 联合审查 🟡1）
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("客户号要在事务外取（取号是独立事务，在事务里取一个请求会占两个连接）");
    }
    LocalDateTime at = atUtc == null ? LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC) : atUtc;
    return docNo.next(DocNo.Type.KH, ServerTime.serverDay(at.toInstant(ZoneOffset.UTC)));
  }

  @Override
  public long create(NewCustomer c) {
    if (c.customerNo() == null || c.customerNo().isBlank()) throw new IllegalArgumentException("客户号要先用 allocateNo 在事务外取好");
    LocalDateTime now = c.now() == null ? LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC) : c.now();
    String no = c.customerNo();
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, parent_ib_id, sales_id, ref_source,"
        + " promo_code, register_ip, created_at, updated_by_type, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'CUSTOMER',?)",
        no, c.email(), c.emailLc(), c.name(), c.passwordHash(), c.countryCode(), REGISTERED, c.parentIbId(), c.salesId(), c.refSource(), c.promoCode(), c.ip(),
        now, now);
    Long id = jdbc.queryForObject("SELECT id FROM customer WHERE email_lc = ?", Long.class, c.emailLc());
    return id == null ? 0 : id;
  }

  @Override
  public Customer byEmailLc(String emailLc) {
    List<Customer> l = jdbc.query("SELECT * FROM customer WHERE email_lc = ?", MAPPER, emailLc);
    return l.isEmpty() ? null : l.get(0);
  }

  @Override
  public Customer get(long id) {
    List<Customer> l = jdbc.query("SELECT * FROM customer WHERE id = ?", MAPPER, id);
    if (l.isEmpty()) throw new BizException(404, "CUSTOMER_NOT_FOUND", "没有这个客户");
    return l.get(0);
  }

  @Override
  public void markEmailVerified(long id, LocalDateTime atUtc) {
    jdbc.update("UPDATE customer SET email_verified_at = ?, updated_at = ? WHERE id = ?", atUtc, atUtc, id);
  }

  @Override
  public void loginOk(long id, LocalDateTime atUtc) {
    jdbc.update("UPDATE customer SET failed_count = 0, locked_until = NULL, last_login_at = ?, updated_at = ? WHERE id = ?", atUtc, atUtc, id);
  }

  @Override
  public boolean locked(Customer c, LocalDateTime atUtc) {
    return c.lockedUntil() != null && c.lockedUntil().isAfter(atUtc);
  }

  @Override
  public void setKycLocked(long id, boolean locked) {
    jdbc.update("UPDATE customer SET kyc_locked = ?, updated_at = ? WHERE id = ?", locked, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), id);
  }

  @Override
  public void setStatus(long id, String status, String byType, Long byId, LocalDateTime atUtc) {
    jdbc.update("UPDATE customer SET status = ?, updated_by_type = ?, updated_by = ?, updated_at = ? WHERE id = ?", status, byType, byId, atUtc, id);
  }
}
