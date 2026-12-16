package app.crm.tradeacct.internal;

import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.mtsync.api.MtSync;
import app.crm.tradeacct.api.LoginPool;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * MT5 开户（B2-3，说明书 03；技术方案 04-3、4.3）。
 *
 * <p><b>顺序</b>：事务里占号（FREE → RESERVED → SENT）并写开户单，<b>提交之后</b>才调 {@code user/add}；网络调用不占事务、不占连接。
 * 成功 → 号 USED + 账号快照 + 记本方变更；明确拒绝 → 号 VOID；超时 / 其它 → 号 UNKNOWN，单据 UNKNOWN，<b>只查不重发</b>。
 *
 * <p><b>暂停开户</b>：{@code sys_param.MT_OPEN_PAUSED=1} 时门户直接 409，后台仍可人工核对已有单。
 *
 * <p><b>密码</b>：随机生成，只在开户响应里返回一次，不入库（库只存 MT5 登录号）。客户忘了走“重置密码”（第 4 批），本批不做。
 */
@Service
public class MtOpenService {
  private static final Logger log = LoggerFactory.getLogger(MtOpenService.class);
  public static final String PAUSE_KEY = "MT_OPEN_PAUSED";
  static final int LEV_MIN = 1;
  static final int LEV_MAX = 2000;
  /** 发了超过这么久还没结果，当作不明（技术方案 4.3 的启动扫描） */
  static final int STALE_SECONDS = 30;

  private final JdbcTemplate jdbc;
  private final LoginPool pool;
  private final AccountTypeService types;
  private final Customers customers;
  private final MtGatewayClient gateway;
  private final MtSync sync;
  private final DocNoAllocator docNo;
  private final Audit audit;
  private final Clock clock;
  private final TransactionTemplate tx;
  private final SecureRandom random = new SecureRandom();

  public MtOpenService(JdbcTemplate jdbc, LoginPool pool, AccountTypeService types, Customers customers, MtGatewayClient gateway, MtSync sync, DocNoAllocator docNo,
      Audit audit, Clock clock, PlatformTransactionManager txm) {
    this.jdbc = jdbc;
    this.pool = pool;
    this.types = types;
    this.customers = customers;
    this.gateway = gateway;
    this.sync = sync;
    this.docNo = docNo;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  /** 开户结果：password 只在成功时给一次，之后任何接口都不返回 */
  public record Result(long orderId, String orderNo, Long login, String password, String status, String error) {}

  /** 门户开户：只选账号类型，组由类型决定，杠杆必须在档位内（第 2 轮 🔴B） */
  public Result openByType(long customerId, String typeCode, Integer leverage, String ip) {
    int lev = leverage == null ? 100 : leverage;
    AccountTypeService.Type t = types.resolveForOpen(typeCode, lev);
    return doOpen(customerId, t.group(), lev, t.code(), ip);
  }

  /** 旧入口：后台/测试直接指定组（不校验类型）；门户走 {@link #openByType} */
  public Result open(long customerId, String group, Integer leverage, String ip) {
    return doOpen(customerId, group, leverage == null ? 100 : leverage, null, ip);
  }

  private Result doOpen(long customerId, String group, int lev, String typeCode, String ip) {
    String g = group == null ? "" : group.strip();
    if (g.isEmpty() || g.length() > 64) throw new BizException(400, "GROUP_REQUIRED", "请选择账号类型");
    if (lev < LEV_MIN || lev > LEV_MAX) throw new BizException(400, "LEVERAGE_INVALID", "杠杆要在 1 到 2000 之间");
    if (paused()) throw new BizException(409, "MT_OPEN_PAUSED", "开户暂时关闭，请稍后再试或联系客服");
    Customers.Customer c = customers.get(customerId);
    if (Customers.DISABLED.equals(c.status())) throw new BizException(403, "CUSTOMER_DISABLED", "账号已停用，请联系客服");
    if (!Customers.ACTIVE.equals(c.status())) throw new BizException(409, "KYC_REQUIRED", "认证通过后才能开交易账号");
    if (banned(customerId)) throw new BizException(409, "MT_OPEN_BANNED", "风控禁止开新账号，请联系客服");
    Integer active = jdbc.queryForObject("SELECT COUNT(*) FROM mt_account WHERE customer_id=? AND status='ACTIVE'", Integer.class, customerId);
    if (active != null && active >= 5) throw new BizException(409, "ACCOUNT_LIMIT", "每个客户最多 5 个交易账号");

    // 🟡1：单号在开户事务外取（DocNo 分配不占业务事务连接），事务内只写单
    String no = docNo.next(DocNo.Type.OPN, ServerTime.serverDay(clock.instant()));
    Pending p = tx.execute(st -> create(customerId, g, lev, c.email(), no, typeCode));
    Result r = send(p, c.email());
    audit.write(new Entry(new Actor(Audit.ActorType.CUSTOMER, customerId, actorName(c)), "风控", "mt_open_order", String.valueOf(p.id()), "开户",
        Map.of(), Map.of("login", p.login(), "group", g, "leverage", lev, "status", r.status()),
        Map.of("orderNo", p.no(), "error", r.error() == null ? "" : r.error()), ip, null, true));
    return r;
  }

  private record Pending(long id, String no, long login, String group, int leverage, String typeCode) {}

  /** 事务一：开户单 + 占号，提交后才允许调 MT5；单号由调用方在事务外取好（🟡1） */
  private Pending create(long customerId, String group, int leverage, String email, String no, String typeCode) {
    long login = pool.claimReserved();
    pool.markSent(login);
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("INSERT INTO mt_open_order (order_no, customer_id, group_name, leverage, status, login, created_at, sent_at, account_type_code)"
        + " VALUES (?,?,?,?,?,?,?,?,?)", no, customerId, group, leverage, "SENDING", login, now, now, typeCode);
    long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    return new Pending(id, no, login, group, leverage, typeCode);
  }

  /** 事务二之外：调 MT5，再按结果落库（每段落一个短事务） */
  private Result send(Pending p, String email) {
    String password = password();
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("login", p.login());
    params.put("group", p.group());
    params.put("leverage", p.leverage());
    params.put("name", shortName(email));
    // 🔴A：MT5 主密码 / 投资人密码两个参数；本机同一口令下发，真实网关由反代遮罩（部署项我方负责）
    params.put("pass_main", password);
    params.put("pass_investor", password);
    params.put("comment", "CRM#" + p.no());
    GatewayResult r;
    try {
      r = gateway.call("user/add", params);
    } catch (BizException e) {
      // 连不上网关 / 没配：确定没发出（ConnectException）按“没发生”处理，号退回空闲；其它当不明
      if ("GATEWAY_UNREACHABLE".equals(e.code()) || "GATEWAY_URL_MISSING".equals(e.code()) || "GATEWAY_TOKEN_MISSING".equals(e.code())) {
        tx.executeWithoutResult(st -> {
          jdbc.update("UPDATE mt_open_order SET status='REFUSED', error_code=?, finished_at=? WHERE id=?", e.code(), ClockConfig.utc(clock), p.id());
          pool.markVoid(p.login(), e.code());
        });
        return new Result(p.id(), p.no(), p.login(), null, "REFUSED", e.code());
      }
      return finishUnknown(p, e.code());
    }
    if (r.done()) {
      tx.executeWithoutResult(st -> {
        jdbc.update("UPDATE mt_open_order SET status='DONE', retcode=?, finished_at=? WHERE id=?", r.retcode(), ClockConfig.utc(clock), p.id());
        pool.markUsed(p.login());
        sync.upsertLocalAccount(p.login(), customerIdOf(p.id()), p.group(), p.leverage());
        writeOwnerSegment(p.login(), customerIdOf(p.id()));
        sync.noteLocalChange("ACCOUNT", p.login(), "login", null, String.valueOf(p.login()), p.no());
      });
      return new Result(p.id(), p.no(), p.login(), password, "DONE", null);
    }
    if (r.refused()) {
      tx.executeWithoutResult(st -> {
        jdbc.update("UPDATE mt_open_order SET status='REFUSED', retcode=?, error_code='MT5_REFUSED', finished_at=? WHERE id=?",
            r.retcode(), ClockConfig.utc(clock), p.id());
        pool.markVoid(p.login(), "MT5 拒绝 " + r.retcode());
      });
      return new Result(p.id(), p.no(), p.login(), null, "REFUSED", "MT5_REFUSED/" + r.retcode());
    }
    return finishUnknown(p, "MT5_UNKNOWN/" + r.retcode());
  }

  private Result finishUnknown(Pending p, String why) {
    tx.executeWithoutResult(st -> {
      jdbc.update("UPDATE mt_open_order SET status='UNKNOWN', error_code=?, checked_at=? WHERE id=?", why, ClockConfig.utc(clock), p.id());
      pool.markUnknown(p.login(), why);
    });
    log.warn("开户结果不明：单 {} 登录号 {}，{}", p.no(), p.login(), why);
    return new Result(p.id(), p.no(), p.login(), null, "UNKNOWN", why);
  }

  /** 开户成功后按客户的上级 IB 写当前归属段（🟡3 / 🔴D 共用段写法） */
  private void writeOwnerSegment(long login, long customerId) {
    Long ib = jdbc.query("SELECT parent_ib_id FROM customer WHERE id=?", rs -> rs.next() ? rs.getObject(1, Long.class) : null, customerId);
    if (ib == null) return;
    LocalDateTime now = ClockConfig.utc(clock);
    Integer has = jdbc.queryForObject("SELECT COUNT(*) FROM ib_account_owner WHERE login=? AND effective_to IS NULL", Integer.class, login);
    if (has != null && has > 0) return;
    jdbc.update("INSERT INTO ib_account_owner (login, ib_id, effective_from, effective_to, created_at) VALUES (?,?,?,NULL,?)", login, ib, now, now);
  }

  /** 风控禁开：sys_param 里按客户单独置 1（风控批次前的最小实现） */
  private boolean banned(long customerId) {
    List<String> v = jdbc.query("SELECT param_value FROM sys_param WHERE param_key=?", (rs, i) -> rs.getString(1), "MT_OPEN_BANNED_" + customerId);
    return !v.isEmpty() && "1".equals(v.get(0));
  }

  private long customerIdOf(long orderId) {
    Long id = jdbc.queryForObject("SELECT customer_id FROM mt_open_order WHERE id=?", Long.class, orderId);
    return id == null ? 0 : id;
  }

  // ------------------------------------------------------------------ 不明核对

  /** 人工核对（SP-04）：只查 {@code user/get}，查到就是成功，查不到仍是不明（不重发） */
  public Map<String, Object> check(long orderId) {
    Map<String, Object> o = jdbc.query("SELECT order_no, login, status FROM mt_open_order WHERE id=?", rs -> {
      if (!rs.next()) return null;
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("no", rs.getString(1));
      m.put("login", rs.getLong(2));
      m.put("status", rs.getString(3));
      return m;
    }, orderId);
    if (o == null) throw new BizException(404, "ORDER_NOT_FOUND", "没有这张开户单");
    if (!"UNKNOWN".equals(o.get("status")) && !"SENDING".equals(o.get("status"))) {
      return Map.of("status", o.get("status"), "login", o.get("login"), "changed", false);
    }
    long login = (Long) o.get("login");
    GatewayResult r;
    try {
      r = gateway.call("user/get", Map.of("login", login));
    } catch (BizException e) {
      throw new BizException(502, "CHECK_FAILED", "查询失败，稍后再试：" + e.code());
    }
    if (r.done()) {
      tx.executeWithoutResult(st -> {
        jdbc.update("UPDATE mt_open_order SET status='DONE', checked_at=?, finished_at=? WHERE id=?", ClockConfig.utc(clock), ClockConfig.utc(clock), orderId);
        pool.markUsed(login);
        sync.upsertLocalAccount(login, customerIdOf(orderId), groupOf(orderId), leverageOf(orderId));
      });
      return Map.of("status", "DONE", "login", login, "changed", true);
    }
    jdbc.update("UPDATE mt_open_order SET checked_at=? WHERE id=?", ClockConfig.utc(clock), orderId);
    return Map.of("status", "UNKNOWN", "login", login, "changed", false);
  }

  /** 人工标结果（SP-04）：只能从 UNKNOWN 改，DONE 要同时把号标已用；REFUSED 作废号 */
  public void manual(long orderId, String status) {
    String s = status == null ? "" : status.toUpperCase();
    if (!"DONE".equals(s) && !"REFUSED".equals(s)) throw new BizException(400, "BAD_STATUS", "只能标已开户或作废");
    Map<String, Object> o = jdbc.query("SELECT login, status FROM mt_open_order WHERE id=?", rs -> rs.next() ? Map.of("login", rs.getLong(1), "status", rs.getString(2)) : null, orderId);
    if (o == null) throw new BizException(404, "ORDER_NOT_FOUND", "没有这张开户单");
    if (!"UNKNOWN".equals(o.get("status"))) throw new BizException(409, "ORDER_STATE", "只有状态不明的单能人工标结果");
    long login = (Long) o.get("login");
    tx.executeWithoutResult(st -> {
      int n = jdbc.update("UPDATE mt_open_order SET status=?, checked_at=?, finished_at=? WHERE id=? AND status='UNKNOWN'",
          s, ClockConfig.utc(clock), ClockConfig.utc(clock), orderId);
      if (n != 1) throw new BizException(409, "ORDER_STATE", "只有状态不明的单能人工标结果");
      if ("DONE".equals(s)) {
        pool.markUsed(login);
        sync.upsertLocalAccount(login, customerIdOf(orderId), groupOf(orderId), leverageOf(orderId));
      } else {
        pool.markVoid(login, "人工核对：MT5 没有这个号");
      }
    });
  }

  // ------------------------------------------------------------------ 定时扫描

  /** 每分钟：发的太久还没结果的转不明（启动扫描同一段逻辑） */
  public int markStale() {
    List<Long> ids = jdbc.query("SELECT id FROM mt_open_order WHERE status='SENDING' AND sent_at < ?",
        (rs, i) -> rs.getLong(1), ClockConfig.utc(clock).minusSeconds(STALE_SECONDS));
    int n = 0;
    for (Long id : ids) {
      Map<String, Object> o = jdbc.query("SELECT login FROM mt_open_order WHERE id=?", rs -> rs.next() ? Map.of("login", rs.getLong(1)) : null, id);
      if (o == null) continue;
      long login = (Long) o.get("login");
      try {
        tx.executeWithoutResult(st -> {
          jdbc.update("UPDATE mt_open_order SET status='UNKNOWN', error_code='SENDING_TIMEOUT', checked_at=? WHERE id=? AND status='SENDING'",
              ClockConfig.utc(clock), id);
          pool.markUnknown(login, "发送后超 30 秒没有结果");
        });
        n++;
      } catch (RuntimeException e) {
        log.warn("开户单 {} 转不明失败：{}", id, e.getMessage());
      }
    }
    return n;
  }

  // ------------------------------------------------------------------ 查询 / 开关

  public boolean paused() {
    List<String> v = jdbc.query("SELECT param_value FROM sys_param WHERE param_key=?", (rs, i) -> rs.getString(1), PAUSE_KEY);
    return !v.isEmpty() && "1".equals(v.get(0));
  }

  public void setPaused(boolean paused, long staffId) {
    jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?,?,?,?)"
        + " ON DUPLICATE KEY UPDATE param_value=VALUES(param_value), updated_at=VALUES(updated_at), updated_by=VALUES(updated_by)",
        PAUSE_KEY, paused ? "1" : "0", ClockConfig.utc(clock), staffId);
  }

  public List<Map<String, Object>> customerOrders(long customerId) {
    return jdbc.query("SELECT id, order_no, group_name, leverage, status, login, error_code, created_at, finished_at FROM mt_open_order"
        + " WHERE customer_id=? ORDER BY id DESC LIMIT 20", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong(1));
          m.put("orderNo", rs.getString(2));
          m.put("type", rs.getString(3));
          m.put("leverage", rs.getInt(4));
          m.put("status", rs.getString(5));
          m.put("login", rs.getObject(6));
          m.put("error", rs.getString(7));
          m.put("createdAt", rs.getTimestamp(8).toLocalDateTime());
          m.put("finishedAt", rs.getTimestamp(9) == null ? null : rs.getTimestamp(9).toLocalDateTime());
          return m;
        }, customerId);
  }

  public List<Map<String, Object>> orders(String status, Long beforeId, int limit) {
    String st = status == null || status.isBlank() ? null : status.toUpperCase();
    String sql = "SELECT o.id, o.order_no, o.customer_id, c.customer_no, c.name, o.group_name, o.leverage, o.status, o.login, o.retcode, o.error_code,"
        + " o.created_at, o.sent_at, o.finished_at FROM mt_open_order o LEFT JOIN customer c ON c.id=o.customer_id"
        + (st == null ? " WHERE 1=1" : " WHERE o.status=?") + (beforeId == null ? "" : " AND o.id < " + beforeId) + " ORDER BY o.id DESC LIMIT " + limit;
    return jdbc.query(sql, (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", rs.getLong(1));
      m.put("orderNo", rs.getString(2));
      m.put("customerId", rs.getLong(3));
      m.put("customerNo", rs.getString(4));
      m.put("customerName", rs.getString(5));
      m.put("group", rs.getString(6));
      m.put("leverage", rs.getInt(7));
      m.put("status", rs.getString(8));
      m.put("login", rs.getObject(9));
      m.put("retcode", rs.getString(10));
      m.put("error", rs.getString(11));
      m.put("createdAt", rs.getTimestamp(12).toLocalDateTime());
      m.put("sentAt", rs.getTimestamp(13) == null ? null : rs.getTimestamp(13).toLocalDateTime());
      m.put("finishedAt", rs.getTimestamp(14) == null ? null : rs.getTimestamp(14).toLocalDateTime());
      return m;
    }, st == null ? new Object[0] : new Object[] {st});
  }

  private String groupOf(long orderId) {
    return jdbc.queryForObject("SELECT group_name FROM mt_open_order WHERE id=?", String.class, orderId);
  }

  private int leverageOf(long orderId) {
    Integer v = jdbc.queryForObject("SELECT leverage FROM mt_open_order WHERE id=?", Integer.class, orderId);
    return v == null ? 100 : v;
  }

  /** 初始口令 12 位：字母（去掉易混 il1o0）+ 数字，保证至少 1 个字母和 1 位数字（退回 🔴A，不再出现全字母/全数字） */
  private static String password() {
    String letters = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
    String digits = "23456789";
    SecureRandom r = new SecureRandom();
    List<Character> ch = new ArrayList<>(12);
    for (int i = 0; i < 10; i++) ch.add(letters.charAt(r.nextInt(letters.length())));
    ch.add(digits.charAt(r.nextInt(digits.length())));
    ch.add(letters.charAt(r.nextInt(letters.length())));
    Collections.shuffle(ch, r);
    StringBuilder b = new StringBuilder(12);
    for (Character c : ch) b.append(c);
    return b.toString();
  }

  /** 审计人员名兜底（🔴I）：客户名空白时用客户号，保证 actor_name 非空 */
  private static String actorName(Customers.Customer c) {
    String n = c.name();
    return n == null || n.isBlank() ? c.no() : n;
  }

  private static String shortName(String email) {
    String local = email == null ? "client" : email.split("@")[0];
    return local.length() > 32 ? local.substring(0, 32) : local;
  }
}
