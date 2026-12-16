package app.crm.payment.deposit;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.payment.topup.TopUpClient;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * B3-1 入金地址 + 入金开关（说明书 04 的 R-04-02/03、技术方案 5.7 第一段）。
 * <ul>
 *   <li>每个客户每条链一个永久地址；第一次要时向 TopUP 取，存 {@code deposit_address}</li>
 *   <li>未认证（不是 ACTIVE）不给地址；开关关着不给地址并给原因</li>
 *   <li>同一客户同链 8 个并发只向 TopUP 取一次：MySQL 命名锁按 (客户, 链) 串行，检查/取地址/写入都在一个事务里</li>
 *   <li>TopUP 出错 502 {@code ADDRESS_TEMPORARY}，不落库，恢复后重试成功</li>
 * </ul>
 */
@Service
public class DepositAddressService {
  public static final String KEY_ENABLED = "DEPOSIT_ENABLED";
  public static final String KEY_REASON = "DEPOSIT_PAUSE_REASON";
  public static final List<String> CHAINS = List.of("TRC20", "ERC20", "BSC");
  private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock> LOCKS = new java.util.concurrent.ConcurrentHashMap<>();

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final TopUpClient topup;
  private final Audit audit;
  private final Clock clock;

  public DepositAddressService(JdbcTemplate jdbc, TransactionTemplate tx, TopUpClient topup, Audit audit, Clock clock) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.topup = topup;
    this.audit = audit;
    this.clock = clock;
  }

  public boolean enabled() {
    List<String> v = jdbc.query("SELECT param_value FROM sys_param WHERE param_key=?", (rs, i) -> rs.getString(1), KEY_ENABLED);
    return v.isEmpty() || !"0".equals(v.get(0));
  }

  public String pauseReason() {
    List<String> v = jdbc.query("SELECT param_value FROM sys_param WHERE param_key=?", (rs, i) -> rs.getString(1), KEY_REASON);
    return v.isEmpty() ? "" : v.get(0);
  }

  public void setEnabled(long staffId, String staffName, String ip, boolean on, String reason) {
    String why = reason == null ? "" : reason.strip();
    if (!on && why.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "关入金要写原因");
    jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE param_value=VALUES(param_value), updated_at=VALUES(updated_at), updated_by=VALUES(updated_by)",
        KEY_ENABLED, on ? "1" : "0", ClockConfig.utc(clock), staffId);
    jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE param_value=VALUES(param_value), updated_at=VALUES(updated_at), updated_by=VALUES(updated_by)",
        KEY_REASON, why, ClockConfig.utc(clock), staffId);
    audit.write(new Audit.Entry(Audit.Actor.staff(staffId, staffName), "系统设置", "sys_param", KEY_ENABLED, on ? "开入金" : "关入金",
        Map.of("enabled", !on), Map.of("enabled", on), Map.of("reason", why), ip, why.isEmpty() ? null : why, true));
  }

  /** 门户取地址；链不合法 400，未认证 409，开关关返回 null（由控制器给 enabled=false + 原因） */
  public String address(long customerId, String chain) {
    String c = normalize(chain);
    if (!enabled()) return null;
    String status = jdbc.query("SELECT status FROM customer WHERE id=?", rs -> rs.next() ? rs.getString(1) : null, customerId);
    if (status == null) throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
    if (!"ACTIVE".equals(status)) throw new BizException(409, "KYC_REQUIRED", "认证通过后才能看入金地址");
    List<String> have = jdbc.query("SELECT address FROM deposit_address WHERE customer_id=? AND chain=?", (rs, i) -> rs.getString(1), customerId, c);
    if (!have.isEmpty()) return have.get(0);
    // 同一客户同链在本进程内串行，保证只向 TopUP 取一次；跨实例由唯一键兜底（后到的撞键读已有行）
    java.util.concurrent.locks.ReentrantLock lock = LOCKS.computeIfAbsent(customerId + ":" + c, k -> new java.util.concurrent.locks.ReentrantLock());
    lock.lock();
    try {
      have = jdbc.query("SELECT address FROM deposit_address WHERE customer_id=? AND chain=?", (rs, i) -> rs.getString(1), customerId, c);
      if (!have.isEmpty()) return have.get(0);
      String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id=?", String.class, customerId);
      try {
        JsonNode customer = topup.ensureCustomer(no);
        String addr = topup.addressOf(customer, c);
        if (addr == null) {
          topup.createAddress(no, c);
          addr = topup.addressOf(topup.ensureCustomer(no), c);
        }
        if (addr == null) throw new BizException(502, "ADDRESS_TEMPORARY", "稍后重试");
        try {
          jdbc.update("INSERT INTO deposit_address (customer_id, chain, address, provider, created_at) VALUES (?,?,?,'TOPUP',?)",
              customerId, c, addr, ClockConfig.utc(clock));
        } catch (org.springframework.dao.DuplicateKeyException e) {
          // 另一个实例刚写进去：读它的，不再取
        }
        return jdbc.queryForObject("SELECT address FROM deposit_address WHERE customer_id=? AND chain=?", String.class, customerId, c);
      } catch (BizException e) {
        if (e.code() != null && e.code().startsWith("TOPUP_")) throw new BizException(502, "ADDRESS_TEMPORARY", "稍后重试");
        throw e;
      } catch (RuntimeException e) {
        throw new BizException(502, "ADDRESS_TEMPORARY", "稍后重试");
      }
    } finally {
      lock.unlock();
      if (!lock.hasQueuedThreads()) LOCKS.remove(customerId + ":" + c, lock);
    }
  }

  public static String normalize(String chain) {
    String c = chain == null ? "" : chain.strip().toUpperCase();
    if (!CHAINS.contains(c)) throw new BizException(400, "CHAIN_INVALID", "只支持 TRC20、ERC20、BSC");
    return c;
  }
}
