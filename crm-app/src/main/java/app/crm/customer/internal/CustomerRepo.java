package app.crm.customer.internal;

import app.crm.common.error.BizException;
import app.crm.customer.api.CustomerNoExhaustedException;
import app.crm.customer.api.Customers;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 客户表（说明书 30 的 3.9）。只改状态，不删；邮箱唯一键建在小写值上（3.1）。 */
@Component
public class CustomerRepo implements Customers {
  private static final RowMapper<Customer> MAPPER = (rs, n) -> new Customer(rs.getLong("id"), rs.getString("customer_no"), rs.getString("email"),
      rs.getString("name"), rs.getString("country_code"), rs.getString("status"), (Long) rs.getObject("parent_ib_id", Long.class), (Long) rs.getObject("sales_id", Long.class),
      rs.getBoolean("kyc_locked"), rs.getInt("failed_count"), rs.getObject("locked_until", LocalDateTime.class),
      rs.getObject("created_at", LocalDateTime.class));

  /** 撞客户号唯一键时最多插几次（每次撞的概率约 10⁻⁹，5 次只是兜底） */
  static final int MAX_ATTEMPTS = 5;
  private static final Logger log = LoggerFactory.getLogger(CustomerRepo.class);

  private final JdbcTemplate jdbc;
  private final CustomerNoGenerator numbers;
  private final Clock clock;
  private final org.springframework.transaction.support.TransactionTemplate ownTx;

  public CustomerRepo(JdbcTemplate jdbc, CustomerNoGenerator numbers, Clock clock, org.springframework.transaction.PlatformTransactionManager txm) {
    this.ownTx = new org.springframework.transaction.support.TransactionTemplate(txm);
    this.ownTx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.jdbc = jdbc;
    this.numbers = numbers;
    this.clock = clock;
  }

  @Override
  public long create(NewCustomer c) {
    // 插客户的外键检查给上级 IB 的客户行加共享锁（customer 自引用 fk_customer_parent_ib，#177 复审 ①）
    if (c.parentIbId() != null) app.crm.customer.api.CustomerLocks.requireHeld(c.parentIbId(), "插客户（上级 IB 外键）");
    LocalDateTime now = c.now() == null ? LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC) : c.now();
    for (int attempt = 1;; attempt++) {
      String no = numbers.next();
      try {
        // InnoDB 唯一键冲突只回滚这一条语句，外层事务还能接着用（CustomerNoClashTest 在真 MySQL 上证明）
        jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, parent_ib_id, sales_id, ref_source,"
            + " promo_code, register_ip, created_at, updated_by_type, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'CUSTOMER',?)",
            no, c.email(), c.emailLc(), c.name(), c.passwordHash(), c.countryCode(), REGISTERED, c.parentIbId(), c.salesId(), c.refSource(), c.promoCode(), c.ip(),
            now, now);
        break;
      } catch (DuplicateKeyException e) {
        if (!clashedOnCustomerNo(c.emailLc(), no)) throw e;
        if (attempt >= MAX_ATTEMPTS) {
          log.error("CUSTOMER_NO_EXHAUSTED 客户号连撞 {} 次，放弃注册（不该发生：查随机数来源）", attempt);
          throw new CustomerNoExhaustedException(attempt);
        }
        log.warn("CUSTOMER_NO_CLASH 客户号撞了第 {} 次，换一个重插", attempt);
      }
    }
    Long id = jdbc.queryForObject("SELECT id FROM customer WHERE email_lc = ?", Long.class, c.emailLc());
    // 新插的行本事务拿着排他锁
    if (id != null) app.crm.customer.api.CustomerLocks.registerHeld(id, REGISTERED);
    return id == null ? 0 : id;
  }

  /**
   * 撞的是不是客户号唯一键（PR #31 审查 🟢2：不靠 MySQL 错误消息的英文格式）。先按邮箱查：这个邮箱已经有客户就是撞邮箱，照旧抛（注册翻成 409 EMAIL_TAKEN）；
   * 再按这次插的客户号查：有就是撞号，换号重试；都没有（别的唯一键）也照旧抛。
   * 两次都是加锁读（当前读）：可重复读隔离级别下普通 SELECT 读的是本事务第一次读时的快照，看不到快照之后别人刚提交的那一行，
   * 会把撞号误判成"不是撞号"、回 409（CustomerNoClashTest 在真 MySQL 上有这条反例）。撞唯一键时 InnoDB 已给撞到的那一行加了共享锁，
   * 这里锁的就是它；邮箱不存在时会多一个邮箱索引上的间隙锁，只在撞号这条极少走的路上出现。
   */
  boolean clashedOnCustomerNo(String emailLc, String no) {
    if (!jdbc.queryForList("SELECT c.id FROM customer c WHERE c.email_lc = ? FOR SHARE OF c", Long.class, emailLc).isEmpty()) return false;
    return !jdbc.queryForList("SELECT c.id FROM customer c WHERE c.customer_no = ? FOR SHARE OF c", Long.class, no).isEmpty();
  }

  @Override
  public Customer byEmailLc(String emailLc) {
    List<Customer> l = jdbc.query("SELECT * FROM customer WHERE email_lc = ?", MAPPER, emailLc);
    return l.isEmpty() ? null : l.get(0);
  }

  @Override
  public Customer byNo(String customerNo) {
    List<Customer> l = jdbc.query("SELECT * FROM customer WHERE customer_no = ?", MAPPER, customerNo);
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
  public void markBadPromo(long id, String rawCode, String reason) {
    String raw = rawCode == null ? "" : rawCode.strip();
    // 按字符（码点）截，不把表情之类的代理对切成半个
    if (raw.codePointCount(0, raw.length()) > 64) raw = raw.substring(0, raw.offsetByCodePoints(0, 64));
    jdbc.update("UPDATE customer SET bad_promo_code = ?, bad_promo_reason = ? WHERE id = ?", raw, reason, id);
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
  public boolean addNotice(long customerId, String event, String titleZh, String titleEn, String bodyZh, String bodyEn) {
    // 插 customer_notice 的外键给客户行加共享锁；下面读 status 也要在锁客户行之后（#177 复审 ⑥）
    // 规则 15 #11（crm-rule15-legacy#1 PR②，选 C）：不再普通读客户行的 status（普通读定下快照，调用方之后常还要锁钱包 / 挂起），
    // 用本事务锁客户行时加锁读出、存在 CustomerLocks 里的状态（本事务自己改状态的写入点同步过）；本事务没锁这位客户直接报错（生产也报）
    String st = app.crm.customer.api.CustomerLocks.heldStatus(customerId, "写站内信 customer_notice");
    if (DISABLED.equals(st)) return false;
    jdbc.update("INSERT INTO customer_notice (customer_id, event, title_zh, title_en, body_zh, body_en, created_at) VALUES (?,?,?,?,?,?,?)", customerId, event,
        clip(titleZh, 200), clip(titleEn, 200), clip(bodyZh, 2000), clip(bodyEn, 2000), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    return true;
  }

  @Override
  public void lockForUpdate(long id) {
    requireTx();
    List<String> rows = jdbc.query("SELECT c.status FROM customer c WHERE c.id = ? FOR UPDATE OF c", (rs, i) -> rs.getString(1), id);
    if (rows.isEmpty()) throw new BizException(404, "CUSTOMER_NOT_FOUND", "没有这个客户");
    app.crm.customer.api.CustomerLocks.registerHeld(id, rows.get(0));
  }

  @Override
  public Locked lockAndRead(long id) {
    requireTx();
    List<Locked> rows = jdbc.query("SELECT c.*, c.kyc_verified_at IS NOT NULL AS verified FROM customer c WHERE c.id = ? FOR UPDATE OF c",
        (rs, i) -> new Locked(MAPPER.mapRow(rs, i), rs.getBoolean("verified")), id);
    if (rows.isEmpty()) throw new BizException(404, "CUSTOMER_NOT_FOUND", "没有这个客户");
    app.crm.customer.api.CustomerLocks.registerHeld(id, rows.get(0).customer().status());
    return rows.get(0);
  }

  @Override
  public boolean kycVerified(long id) {
    List<Boolean> l = jdbc.query("SELECT kyc_verified_at IS NOT NULL FROM customer WHERE id = ?", (rs, i) -> rs.getBoolean(1), id);
    return !l.isEmpty() && l.get(0);
  }

  @Override
  public LocalDateTime emailChangedAt(long id) {
    List<LocalDateTime> l = jdbc.query("SELECT email_changed_at FROM customer WHERE id = ?",
        (rs, i) -> rs.getObject(1, LocalDateTime.class), id);
    return l.isEmpty() ? null : l.get(0);
  }

  @Override
  public void inOwnTxLocked(long customerId, Runnable body) {
    ownTx.executeWithoutResult(s -> {
      lockForUpdate(customerId);
      body.run();
    });
  }

  @Override
  public void lockAll(java.util.Collection<Long> ids) {
    requireTx();
    java.util.TreeSet<Long> want = new java.util.TreeSet<>();
    for (Long id : ids) if (id != null && !app.crm.customer.api.CustomerLocks.isHeld(id)) want.add(id);
    if (want.isEmpty()) return;
    if (want.first() < app.crm.customer.api.CustomerLocks.maxHeld()) {
      throw new app.crm.customer.api.CustomerLocks.OrderRetry("客户行加锁顺序：要锁 " + want.first() + "，本事务已锁过更大的 "
          + app.crm.customer.api.CustomerLocks.maxHeld(), null);
    }
    for (long id : want) lockForUpdate(id);
  }

  @Override
  public Locked lockWithParent(long id, Long guessedParent) {
    requireTx();
    java.util.List<Long> both = new java.util.ArrayList<>();
    both.add(id);
    if (guessedParent != null) both.add(guessedParent);
    lockAll(both);
    Locked me = lockAndRead(id);
    Long parent = me.customer().parentIbId();
    if (parent != null && !app.crm.customer.api.CustomerLocks.isHeld(parent)) {
      if (parent < app.crm.customer.api.CustomerLocks.maxHeld()) {
        throw new app.crm.customer.api.CustomerLocks.OrderRetry("客户 " + id + " 的上级锁住前后变了（" + guessedParent + " → " + parent + "）", parent);
      }
      lockForUpdate(parent);
    }
    return me;
  }

  @Override
  public void setParentIb(long id, Long parentIbCustomerId, LocalDateTime atUtc) {
    app.crm.customer.api.CustomerLocks.requireHeld(id, "换上级（本人）");
    if (parentIbCustomerId != null) app.crm.customer.api.CustomerLocks.requireHeld(parentIbCustomerId, "换上级（新上级 IB 外键）");
    jdbc.update("UPDATE customer SET parent_ib_id = ?, updated_at = ? WHERE id = ?", parentIbCustomerId, atUtc, id);
  }

  @Override
  public boolean markFirstDeposit(long id, long depositId, LocalDateTime atUtc) {
    lockForUpdate(id);
    return jdbc.update("UPDATE customer SET ftd_at_utc = ?, ftd_deposit_id = ? WHERE id = ? AND ftd_deposit_id IS NULL", atUtc, depositId, id) == 1;
  }

  @Override
  public boolean markFirstDepositLocked(long id, long depositId, LocalDateTime atUtc) {
    requireTx();
    app.crm.customer.api.CustomerLocks.heldStatus(id, "记首次入金");
    return jdbc.update("UPDATE customer SET ftd_at_utc = ?, ftd_deposit_id = ? WHERE id = ? AND ftd_deposit_id IS NULL", atUtc, depositId, id) == 1;
  }

  @Override
  public boolean clearFirstDeposit(long id, long depositId) {
    lockForUpdate(id);
    return jdbc.update("UPDATE customer SET ftd_at_utc = NULL, ftd_deposit_id = NULL WHERE id = ? AND ftd_deposit_id = ?", id, depositId) == 1;
  }

  private static void requireTx() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalTransactionStateException("客户行加锁、记 / 清首次入金必须在调用方事务里调用");
    }
  }

  private static String clip(String s, int max) {
    if (s == null) return "";
    return s.codePointCount(0, s.length()) <= max ? s : s.substring(0, s.offsetByCodePoints(0, max));
  }

  @Override
  public void setKycLocked(long id, boolean locked) {
    jdbc.update("UPDATE customer SET kyc_locked = ?, updated_at = ? WHERE id = ?", locked, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), id);
  }

  @Override
  public void setPortalLang(long id, String lang) {
    if (!"zh".equals(lang) && !"en".equals(lang)) throw new IllegalArgumentException("门户语言只许 zh / en");
    jdbc.update("UPDATE customer SET portal_lang = ?, updated_at = ? WHERE id = ?", lang, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), id);
  }

  @Override
  public String portalLang(long id) {
    List<String> l = jdbc.query("SELECT portal_lang FROM customer WHERE id = ?", (rs, n) -> rs.getString(1), id);
    return l.isEmpty() ? null : l.get(0);
  }

  @Override
  public void setStatus(long id, String status, String byType, Long byId, LocalDateTime atUtc) {
    jdbc.update("UPDATE customer SET status = ?, updated_by_type = ?, updated_by = ?, updated_at = ? WHERE id = ?", status, byType, byId, atUtc, id);
    app.crm.customer.api.CustomerLocks.noteStatus(id, status); // 规则 15 #11：同步本事务存的客户状态（addNotice 用）
  }
}
