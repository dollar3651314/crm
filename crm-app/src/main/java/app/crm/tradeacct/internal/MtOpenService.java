package app.crm.tradeacct.internal;

import app.crm.risk.api.Restrictions;
import app.crm.restore.api.RestoreGate;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.common.web.Paging;
import app.crm.customer.api.Customers;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.mtsync.api.MtSync;
import app.crm.sales.api.PerfEvents;
import app.crm.tradeacct.api.LoginPool;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * <p><b>暂停开户</b>（R-03-03、AC-03-06）：{@code sys_param.MT_OPEN_PAUSED=1}（人工开关）<b>或网关报 MT5 连接断开</b>
 * （{@link MtGatewayClient#connected}，缓存 10 秒）时门户显示"开户暂停中"，开户直接 409 MT_OPEN_PAUSED、不建单、不占号；后台仍可人工核对已有单。
 *
 * <p><b>通知</b>（E-08、E-09、3.6，{@link TradeNotices}）：开户成功（直接、复查查到、人工核对查到、人工标已开户）给客户站内信 + 邮件、上级 IB 站内信；
 * 没成功（MT5 拒绝、确定没发出、人工作废）、转不明给客户站内信；改 MT5 密码成功给客户站内信。都和单据改状态同一个事务。
 * 开户成功时账号快照写开户时间 {@code opened_at} = 开户单发给 MT5 的时刻。
 *
 * <p><b>密码</b>：主密码、投资者（只读）密码各随机生成一个（两个不同），只在开户结果里出现一次，不入库（库只存 MT5 登录号）；
 * 门户不回初始密码，客户开户成功后在门户自己设（CU-08 / R-03-12，{@link #changePassword}，经网关 {@code user/change_password}）。
 *
 * <p><b>每人 5 个</b>（D-Q14）：在开户事务里先锁客户行，再数"正常的账号 + 还在发送 / 不明 / 待人工的开户单"，两个请求同时开第 5 个只有一个过（🟡3）。
 *
 * <p><b>状态不明的恢复</b>（R-03-09，{@link MtOpenJob} 每分钟调）：发出 30 秒还没结果 → 不明；不明的每 5 分钟按登录号 {@code user/get} 查一次，
 * 查到 = 已开户（号已用、落账号快照、写上级 IB 归属段）；发出 30 分钟还查不到 → 待人工（MANUAL），后台核对后标结果。始终只查不重发。
 */
@Service
public class MtOpenService {
  private static final Logger log = LoggerFactory.getLogger(MtOpenService.class);
  public static final String PAUSE_KEY = "MT_OPEN_PAUSED";
  static final int LEV_MIN = 1;
  /** 杠杆上限跟 mt5-sim / MT5 一致：1～1000（🔴B：去掉 2000 档） */
  static final int LEV_MAX = 1000;
  /** 发了超过这么久还没结果，当作不明（技术方案 4.3 的启动扫描） */
  static final int STALE_SECONDS = 30;
  /** 不明单多久按登录号查一次（R-03-09） */
  static final int RECHECK_MINUTES = 5;
  /** 发出后多久还查不到就转待人工（R-03-09） */
  static final int MANUAL_AFTER_MINUTES = 30;
  /** 还没结论的开户单状态：算进每人 5 个，扫描和人工核对只看这些 */
  static final List<String> OPEN_STATES = List.of("SENDING", "UNKNOWN", "MANUAL");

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
  private final TradeNotices notices;
  private final SecureRandom random = new SecureRandom();

  private final app.crm.common.param.SysParams params;
  private final app.crm.ib.api.AccountAttrs attrs;

  private final PerfEvents perf;

  /** 第 7 批 B7-2：恢复数据待确认时的闸门 */
  private final RestoreGate restore;

  /** 每个客户最多几个交易账号（D-Q14；crm-proto-gap#1 第 4 项起在后台"系统参数"改，默认 5，1～20） */
  private final app.crm.common.param.SystemParams systemParams;

  /** 风控限制（禁开新账号）；只经 risk.api 问 */
  private final Restrictions restrictions;

  public int accountLimit() {
    return systemParams.accountLimit();
  }

  public MtOpenService(JdbcTemplate jdbc, LoginPool pool, AccountTypeService types, Customers customers, MtGatewayClient gateway, MtSync sync, DocNoAllocator docNo,
      Audit audit, Clock clock, PlatformTransactionManager txm, TradeNotices notices, app.crm.common.param.SysParams params,
      app.crm.ib.api.AccountAttrs attrs, PerfEvents perf, RestoreGate restore, app.crm.common.param.SystemParams systemParams,
      @org.springframework.context.annotation.Lazy Restrictions restrictions) {
    this.restrictions = restrictions;
    this.systemParams = systemParams;
    this.restore = restore;
    this.perf = perf;
    this.attrs = attrs;
    this.params = params;
    this.notices = notices;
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

  /** 开户结果：password（主密码）只在成功时给一次，之后任何接口都不返回；门户也不回它（客户自己设） */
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
    if (lev < LEV_MIN || lev > LEV_MAX) throw new BizException(400, "LEVERAGE_INVALID", "杠杆要在 1 到 1000 之间");
    if (manualPaused()) throw new BizException(409, "MT_OPEN_PAUSED", "开户暂时关闭，请稍后再试或联系客服");
    restore.requireOpen("开户"); // B7-2：开户开关可能被提前打开，闸门在确认前一直关着；409，不建单、不占号、不调 user/add
    Customers.Customer c = customers.get(customerId);
    if (Customers.DISABLED.equals(c.status())) throw new BizException(403, "CUSTOMER_DISABLED", "账号已停用，请联系客服");
    if (!Customers.ACTIVE.equals(c.status())) throw new BizException(409, "KYC_REQUIRED", "认证通过后才能开交易账号");
    if (restrictions.active(customerId, Restrictions.OPEN_ACCOUNT_BAN)) throw banned(); // 先不加锁看一眼；定论在开户事务里
    // 先不加锁看一眼（满了就不取单号）；真正的判断在开户事务里锁住客户行之后再数一次（🟡3）
    if (accountsInUse(customerId) >= accountLimit()) throw accountLimitError();
    // R-03-03：MT5 连接断开 → 开户暂停中，不建单（放在认证、上限这些客户自己能改的检查之后：先告诉客户他自己的问题）
    if (!gateway.connected()) throw new BizException(409, "MT_OPEN_PAUSED", "交易服务器暂时连不上，开户暂停中，请稍后再试");

    // 🟡1：单号在开户事务外取（DocNo 分配不占业务事务连接），事务内只写单
    String no = docNo.next(DocNo.Type.OPN, ServerTime.serverDay(clock.instant()));
    Pending p = tx.execute(st -> create(customerId, g, lev, c.email(), no, typeCode));
    Result r = send(p, c.email());
    audit.write(new Entry(new Actor(Audit.ActorType.CUSTOMER, customerId, actorName(c)), "风控", "mt_open_order", String.valueOf(p.id()), "开户",
        Map.of(), Map.of("login", p.login(), "group", g, "leverage", lev, "status", r.status()),
        Map.of("orderNo", p.no(), "error", r.error() == null ? "" : r.error()), ip, null, true));
    return r;
  }

  private record Pending(long id, String no, long login, String group, int leverage, String typeCode, long customerId, LocalDateTime sentAt) {}

  /**
   * 事务一：锁客户行 → 数账号 → 占号 → 写开户单，提交后才允许调 MT5；单号由调用方在事务外取好（🟡1）。
   * 锁顺序：客户行 → MT5 登录号池（项目地图第 4 节第 34 条）。同一个客户同时开户的请求在客户行上排队，后来的数得到前面刚写的开户单（🟡3）。
   */
  private Pending create(long customerId, String group, int leverage, String email, String no, String typeCode) {
    List<String> st = jdbc.query("SELECT c.status FROM customer c WHERE c.id=? FOR UPDATE OF c", (rs, i) -> rs.getString(1), customerId);
    if (!st.isEmpty()) app.crm.customer.api.CustomerLocks.registerHeld(customerId, st.get(0));
    // crm-regression-fix-a#1 禁开新账号：锁住客户行后加锁读限制（锁顺序 客户行 → 客户限制 → 号池）；风控加限制也先锁客户行，
    // 所以和"加禁开"并发时要么先开成（之后才禁），要么被拒，不会漏过；被拒整个事务回滚，不占号、不建单
    if (restrictions.activeLocked(customerId, Restrictions.OPEN_ACCOUNT_BAN)) throw banned();
    // 规则 15 #28（crm-rule15-legacy#1）：先做完加锁读（客户行 → 号池取号），再普通读数账号；超限抛错整个事务回滚，取的号跟着放回。
    // 事务外已经预检过超限（open 里），正常情况报错先后不变
    long login = pool.claimReserved();
    if (accountsInUse(customerId) >= accountLimit()) throw accountLimitError();
    pool.markSent(login);
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("INSERT INTO mt_open_order (order_no, customer_id, group_name, leverage, status, login, created_at, sent_at, account_type_code)"
        + " VALUES (?,?,?,?,?,?,?,?,?)", no, customerId, group, leverage, "SENDING", login, now, now, typeCode);
    long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    return new Pending(id, no, login, group, leverage, typeCode, customerId, now);
  }

  /** 正常的账号 + 还没结论的开户单（发送中 / 不明 / 待人工）：开户成功的单已经变成账号，不会数两次 */
  private int accountsInUse(long customerId) {
    Integer n = jdbc.queryForObject("SELECT (SELECT COUNT(*) FROM mt_account WHERE customer_id=? AND status='ACTIVE')"
        + " + (SELECT COUNT(*) FROM mt_open_order WHERE customer_id=? AND status IN ('SENDING','UNKNOWN','MANUAL'))", Integer.class, customerId, customerId);
    return n == null ? 0 : n;
  }

  private BizException accountLimitError() {
    int n = accountLimit();
    return new BizException(409, "ACCOUNT_LIMIT", "每个客户最多 " + n + " 个交易账号（含正在开的）", java.util.Map.of("limit", n));
  }

  /** 事务二之外：调 MT5，再按结果落库（每段落一个短事务） */
  private Result send(Pending p, String email) {
    String password = password();
    String investor = password();
    while (investor.equals(password)) investor = password();
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("login", p.login());
    params.put("group", p.group());
    params.put("leverage", p.leverage());
    params.put("name", shortName(email));
    // 🔴A：MT5 主密码 / 投资者（只读）密码两个参数，两个口令不同（CU-08 复审）；客户之后在门户自己改
    params.put("pass_main", password);
    params.put("pass_investor", investor);
    params.put("comment", "CRM#" + p.no());
    GatewayResult r;
    try {
      r = gateway.call("user/add", params);
    } catch (BizException e) {
      // 连不上网关 / 没配：确定没发出（ConnectException）按“没发生”处理，号退回空闲；其它当不明
      if ("GATEWAY_UNREACHABLE".equals(e.code()) || "GATEWAY_URL_MISSING".equals(e.code()) || "GATEWAY_TOKEN_MISSING".equals(e.code())) {
        tx.executeWithoutResult(st -> {
          customers.lockForUpdate(p.customerId()); // #177 方向 B：客户行最先（要写站内信）
          jdbc.update("UPDATE mt_open_order SET status='REFUSED', error_code=?, finished_at=? WHERE id=?", e.code(), ClockConfig.utc(clock), p.id());
          pool.markVoid(p.login(), e.code());
          notices.openFailed(p.customerId(), TradeNotices.OpenFail.GATEWAY);
        });
        return new Result(p.id(), p.no(), p.login(), null, "REFUSED", e.code());
      }
      return finishUnknown(p, e.code());
    }
    if (r.done()) {
      // #177 方向 B 复审 ②：重试在这里（最外层事务边界）；MT5 已经开好，重试只重跑落库这一段，不再调 MT5。3 次还不行 409，开户单留在发送中，
      // 由超时转不明 → 按登录号查到 → markFound 接住
      app.crm.customer.api.CustomerLocks.retrying(guessParent(p.customerId()), g -> {
      tx.executeWithoutResult(st -> {
        // 第一句先锁客户行（B5-7，#99 复审）：默认上级从锁住的那一行拿；同时有换上级 / 改上级在批时排队，不会把新账号挂到旧上级下。
        // #177 方向 B：连上级 IB 一起按升序锁（开户通知要给上级发站内信）
        Long parent = customers.lockWithParent(p.customerId(), g).customer().parentIbId();
        jdbc.update("UPDATE mt_open_order SET status='DONE', retcode=?, finished_at=? WHERE id=?", r.retcode(), ClockConfig.utc(clock), p.id());
        pool.markUsed(p.login());
        sync.upsertLocalAccount(p.login(), p.customerId(), p.typeCode(), p.group(), p.leverage(), p.sentAt());
        writeOwnerSegment(p.login(), parent);
        // 首个真实账号：客户行已在本事务第一句锁住之后再写（锁顺序：客户行在前）
        firstAccount(p.customerId(), p.sentAt());
        sync.noteLocalChange("ACCOUNT", p.login(), "login", null, String.valueOf(p.login()), p.no());
        notices.opened(p.customerId(), p.login());
      });
      return null;
      });
      return new Result(p.id(), p.no(), p.login(), password, "DONE", null);
    }
    if (r.refused()) {
      tx.executeWithoutResult(st -> {
        customers.lockForUpdate(p.customerId()); // #177 方向 B：客户行最先（要写站内信）
        jdbc.update("UPDATE mt_open_order SET status='REFUSED', retcode=?, error_code='MT5_REFUSED', finished_at=? WHERE id=?",
            r.retcode(), ClockConfig.utc(clock), p.id());
        pool.markVoid(p.login(), "MT5 拒绝 " + r.retcode());
        notices.openFailed(p.customerId(), TradeNotices.OpenFail.MT5_REFUSED);
      });
      return new Result(p.id(), p.no(), p.login(), null, "REFUSED", "MT5_REFUSED/" + r.retcode());
    }
    return finishUnknown(p, "MT5_UNKNOWN/" + r.retcode());
  }

  private Result finishUnknown(Pending p, String why) {
    tx.executeWithoutResult(st -> {
      customers.lockForUpdate(p.customerId()); // #177 方向 B：客户行最先（要写站内信）
      jdbc.update("UPDATE mt_open_order SET status='UNKNOWN', error_code=?, checked_at=? WHERE id=?", why, ClockConfig.utc(clock), p.id());
      pool.markUnknown(p.login(), why);
      notices.openPending(p.customerId());
    });
    log.warn("开户结果不明：单 {} 登录号 {}，{}", p.no(), p.login(), why);
    return new Result(p.id(), p.no(), p.login(), null, "UNKNOWN", why);
  }

  /**
   * B5-9 业绩"首个真实账号"（技术方案 7.7、FL-Q13）：开户完成的同一事务写，source_id = 客户 id，唯一键挡住第二个账号（一个客户只算一次）；
   * 时刻 = 开户发出时刻（和 mt_account.opened_at 一致）。门户、后台开的都是真实账号（模拟账号不经 CRM 开）。
   * 调用方已在本事务第一句锁住客户行（锁顺序：客户行在前，B5-7），这里在它之后写。
   */
  private void firstAccount(long customerId, LocalDateTime openedAt) {
    // crm-a-batch#2#4：发出时刻是 crm 时钟记的，交给 PerfEvents 换成 MT5 时钟再找段；没有发出时刻按"现在"（MT5 时钟）
    if (openedAt == null) perf.recordNow(PerfEvents.FIRST_ACCOUNT, String.valueOf(customerId), customerId, java.math.BigDecimal.ONE);
    else perf.recordAtCrmTime(PerfEvents.FIRST_ACCOUNT, String.valueOf(customerId), customerId, openedAt.toInstant(java.time.ZoneOffset.UTC), java.math.BigDecimal.ONE);
  }

  /** 开户成功后按客户的上级 IB 写当前归属段（🟡3 / 🔴D 共用段写法） */
  /**
   * 写第一段归属。parentCustomerId = 调用方在本事务第一句锁住客户行时读到的默认上级（上级 IB 的客户 id；account_attr_log.ib_id 是 ib_node.id）。
   * 以前在这里普通读 customer：和换上级"通过"同时时读到旧上级（#99 复审第 2 点）。客户 id → IB 节点是建了不改的对应，普通读没问题。
   */
  private void writeOwnerSegment(long login, Long parentCustomerId) {
    if (parentCustomerId == null) return;
    Long ib = jdbc.query("SELECT n.id FROM ib_node n WHERE n.customer_id = ?", rs -> rs.next() ? rs.getObject(1, Long.class) : null, parentCustomerId);
    if (ib == null) return;
    // 第 5 批 B5-2：第一段写 account_attr_log（ib 模块的 AccountAttrs，不设起点），ib_account_owner 停写
    attrs.openFirst(login, ib, ClockConfig.utc(clock));
  }

  /** 风控禁开：sys_param 里按客户单独置 1（风控批次前的最小实现） */
  private static BizException banned() {
    return new BizException(409, "MT_OPEN_BANNED", "风控禁止开新账号，请联系客服");
  }

  // ------------------------------------------------------------------ 不明核对

  /** 开户单里核对要用的那几列 */
  private record Order(long id, String no, long login, String status, long customerId, String group, int leverage, String typeCode, LocalDateTime sentAt) {}

  private Order order(long orderId) {
    return jdbc.query("SELECT id, order_no, login, status, customer_id, group_name, leverage, account_type_code, sent_at FROM mt_open_order WHERE id=?",
        rs -> rs.next() ? new Order(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4), rs.getLong(5), rs.getString(6), rs.getInt(7),
            rs.getString(8), rs.getTimestamp(9) == null ? null : rs.getTimestamp(9).toLocalDateTime()) : null, orderId);
  }

  /** 人工核对（SP-04）：只查 {@code user/get}，查到就是成功，查不到保持原状态（不重发） */
  public Map<String, Object> check(long orderId) {
    Order o = order(orderId);
    if (o == null) throw new BizException(404, "ORDER_NOT_FOUND", "没有这张开户单");
    if (!OPEN_STATES.contains(o.status())) return Map.of("status", o.status(), "login", o.login(), "changed", false);
    GatewayResult r;
    try {
      r = gateway.call("user/get", Map.of("login", o.login()));
    } catch (BizException e) {
      throw new BizException(502, "CHECK_FAILED", "查询失败，稍后再试：" + e.code());
    }
    if (r.done() && markFound(o)) return Map.of("status", "DONE", "login", o.login(), "changed", true);
    jdbc.update("UPDATE mt_open_order SET checked_at=? WHERE id=?", ClockConfig.utc(clock), orderId);
    String now = jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id=?", String.class, orderId);
    return Map.of("status", now, "login", o.login(), "changed", false);
  }

  /**
   * MT5 里查到了这个号 = 开户成功：单 DONE、号已用、落账号快照（带我方类型码）、写上级 IB 归属段，一个事务。
   * 条件更新（还在 发送中 / 不明 / 待人工 才改），两处同时核对只有一处做后面的事。
   */
  private boolean markFound(Order o) {
    Boolean done = app.crm.customer.api.CustomerLocks.retrying(guessParent(o.customerId()), g -> tx.execute(st -> {
      // #177 方向 B：第一步锁客户行和上级 IB（升序，上级按锁住时读到的核对）
      Long parent = customers.lockWithParent(o.customerId(), g).customer().parentIbId();
      LocalDateTime now = ClockConfig.utc(clock);
      int n = jdbc.update("UPDATE mt_open_order SET status='DONE', checked_at=?, finished_at=? WHERE id=? AND status IN ('SENDING','UNKNOWN','MANUAL')",
          now, now, o.id());
      if (n != 1) return false;
      finishDone(o, parent);
      return true;
    }));
    return Boolean.TRUE.equals(done);
  }

  /** 开户成功的后半段（核对查到、人工标成功共用）：号已用、账号快照（开户时间 = 发出时刻）、归属段、通知（E-08） */
  private void finishDone(Order o, Long parent) {
    // 调用方已在事务第一步锁好客户行和上级（lockWithParent），parent 是锁住时读到的（B5-7、#177 方向 B）
    pool.markUsed(o.login());
    sync.upsertLocalAccount(o.login(), o.customerId(), o.typeCode(), o.group(), o.leverage(), o.sentAt() == null ? ClockConfig.utc(clock) : o.sentAt());
    writeOwnerSegment(o.login(), parent);
    firstAccount(o.customerId(), o.sentAt());
    notices.opened(o.customerId(), o.login());
  }

  /** 人工标结果（SP-04）：只能从 不明 / 待人工 改；DONE 同时把号标已用、落快照、写归属段，REFUSED 作废号 */
  public void manual(long orderId, String status) {
    String s = status == null ? "" : status.toUpperCase();
    if (!"DONE".equals(s) && !"REFUSED".equals(s)) throw new BizException(400, "BAD_STATUS", "只能标已开户或作废");
    Order o = order(orderId);
    if (o == null) throw new BizException(404, "ORDER_NOT_FOUND", "没有这张开户单");
    if (!"UNKNOWN".equals(o.status()) && !"MANUAL".equals(o.status())) throw new BizException(409, "ORDER_STATE", "只有状态不明 / 待人工的单能人工标结果");
    app.crm.customer.api.CustomerLocks.retrying(guessParent(o.customerId()), g -> {
    tx.executeWithoutResult(st -> {
      // #177 方向 B：第一步锁客户行和上级 IB（标成功要给上级发站内信）
      Long parent = customers.lockWithParent(o.customerId(), g).customer().parentIbId();
      int n = jdbc.update("UPDATE mt_open_order SET status=?, checked_at=?, finished_at=? WHERE id=? AND status IN ('UNKNOWN','MANUAL')",
          s, ClockConfig.utc(clock), ClockConfig.utc(clock), orderId);
      if (n != 1) throw new BizException(409, "ORDER_STATE", "只有状态不明 / 待人工的单能人工标结果");
      if ("DONE".equals(s)) {
        finishDone(o, parent);
      } else {
        pool.markVoid(o.login(), "人工核对：MT5 没有这个号");
        notices.openFailed(o.customerId(), TradeNotices.OpenFail.VOID);
      }
    });
    return null;
    });
  }

  /** 事务外普通读到的上级（只当猜测，事务里按锁住时读到的核对，#177 方向 B 复审 ②） */
  private Long guessParent(long customerId) {
    return customers.get(customerId).parentIbId();
  }

  // ------------------------------------------------------------------ 定时扫描

  /** 每分钟：发的太久还没结果的转不明（启动扫描同一段逻辑） */
  public int markStale() {
    List<Long> ids = jdbc.query("SELECT id FROM mt_open_order WHERE status='SENDING' AND sent_at < ?",
        (rs, i) -> rs.getLong(1), ClockConfig.utc(clock).minusSeconds(STALE_SECONDS));
    int n = 0;
    for (Long id : ids) {
      Map<String, Object> o = jdbc.query("SELECT login, customer_id FROM mt_open_order WHERE id=?",
          rs -> rs.next() ? Map.of("login", rs.getLong(1), "customer", rs.getLong(2)) : null, id);
      if (o == null) continue;
      long login = (Long) o.get("login");
      long owner = (Long) o.get("customer");
      try {
        tx.executeWithoutResult(st -> {
          customers.lockForUpdate(owner); // #177 方向 B：客户行最先（要写站内信）；开户单的客户号建单后不变
          int changed = jdbc.update("UPDATE mt_open_order SET status='UNKNOWN', error_code='SENDING_TIMEOUT', checked_at=? WHERE id=? AND status='SENDING'",
              ClockConfig.utc(clock), id);
          if (changed == 1) {
            pool.markUnknown(login, "发送后超 30 秒没有结果");
            notices.openPending(owner);
          }
        });
        n++;
      } catch (RuntimeException e) {
        log.warn("开户单 {} 转不明失败：{}", id, e.getMessage());
      }
    }
    return n;
  }

  /**
   * 每分钟（R-03-09）：不明的单每 5 分钟按登录号查一次，查到 = 已开户；发出 30 分钟还没查到 → 待人工（MANUAL）。
   * 只查不重发；查询失败（网关不通）也算"没查到"，到 30 分钟照样交人工。返回这一轮改了状态的单数。
   */
  public int recheckUnknown() {
    LocalDateTime now = ClockConfig.utc(clock);
    List<Long> ids = jdbc.query("SELECT id FROM mt_open_order WHERE status='UNKNOWN' AND (checked_at IS NULL OR checked_at < ?) ORDER BY id LIMIT 50",
        (rs, i) -> rs.getLong(1), now.minusMinutes(RECHECK_MINUTES));
    int n = 0;
    for (Long id : ids) {
      try {
        n += recheckOne(id, now);
      } catch (RuntimeException e) {
        log.warn("开户单 {} 复查失败：{}，下一轮再查", id, e.getMessage());
      }
    }
    return n;
  }

  private int recheckOne(long id, LocalDateTime now) {
    Order o = order(id);
    if (o == null || !"UNKNOWN".equals(o.status())) return 0;
    boolean found = false;
    try {
      found = gateway.call("user/get", Map.of("login", o.login())).done();
    } catch (BizException e) {
      log.warn("开户单 {} 按登录号查询失败：{}，下一轮再查", o.no(), e.code());
    }
    if (found && markFound(o)) return 1;
    LocalDateTime since = o.sentAt() == null ? now : o.sentAt();
    if (!since.isAfter(now.minusMinutes(MANUAL_AFTER_MINUTES))) {
      int n = jdbc.update("UPDATE mt_open_order SET status='MANUAL', checked_at=? WHERE id=? AND status='UNKNOWN'", now, id);
      log.warn("开户单 {}（登录号 {}）发出 {} 分钟仍查不到，转待人工", o.no(), o.login(), MANUAL_AFTER_MINUTES);
      return n;
    }
    jdbc.update("UPDATE mt_open_order SET checked_at=? WHERE id=? AND status='UNKNOWN'", now, id);
    return 0;
  }

  // ------------------------------------------------------------------ 查询 / 开关

  /** 门户看到的"开户暂停中"（R-03-03）：人工开关关了，或 MT5 连接断开 */
  public boolean paused() {
    return manualPaused() || !gateway.connected();
  }

  /** 网关报 MT5 连得上吗（缓存 10 秒） */
  public boolean gatewayConnected() {
    return gateway.connected();
  }

  /** 只看人工开关（sys_param.MT_OPEN_PAUSED；后台开户单页显示的是这个） */
  public boolean manualPaused() {
    List<String> v = jdbc.query("SELECT param_value FROM sys_param WHERE param_key=?", (rs, i) -> rs.getString(1), PAUSE_KEY);
    return !v.isEmpty() && "1".equals(v.get(0));
  }

  /** MT5 服务器名（配置项，门户显示）；没配是 null */
  public String serverName() {
    return notices.serverName();
  }

  public void setPaused(boolean paused, long staffId) {
    params.set(PAUSE_KEY, paused ? "1" : "0", staffId);
  }

  /** 客户自己的开户单：type 是我方账号类型码（不是 MT5 组），typeNameZh / typeNameEn 是类型名；后台直接指定组的旧单没有类型码，两项为空 */
  public List<Map<String, Object>> customerOrders(long customerId) {
    return jdbc.query("SELECT o.id, o.order_no, o.account_type_code, o.leverage, o.status, o.login, o.error_code, o.created_at, o.finished_at, t.name_zh, t.name_en"
        + " FROM mt_open_order o LEFT JOIN mt_account_type t ON t.code = o.account_type_code"
        + " WHERE o.customer_id=? ORDER BY o.id DESC LIMIT 20", (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong(1));
          m.put("orderNo", rs.getString(2));
          m.put("type", rs.getString(3));
          m.put("typeNameZh", rs.getString(10));
          m.put("typeNameEn", rs.getString(11));
          m.put("leverage", rs.getInt(4));
          m.put("status", rs.getString(5));
          m.put("login", rs.getObject(6));
          m.put("error", rs.getString(7));
          m.put("createdAt", rs.getTimestamp(8).toLocalDateTime());
          m.put("finishedAt", rs.getTimestamp(9) == null ? null : rs.getTimestamp(9).toLocalDateTime());
          return m;
        }, customerId);
  }

  /** 后台开户单列表的游标列（按建单时间倒序，同一时刻按编号） */
  public static final Paging.CursorCols ORDER_CURSOR = new Paging.CursorCols("mt_open_order", "o", "created_at", "id");

  /** 后台开户单：状态只认这几种（筛选框的选项）；别的 400，不悄悄当成"全部" */
  static final Set<String> ORDER_STATES = Set.of("SENDING", "UNKNOWN", "MANUAL", "DONE", "REFUSED");

  private static String orderStatus(String status) {
    String st = status == null || status.isBlank() ? null : status.strip().toUpperCase();
    if (st != null && !ORDER_STATES.contains(st)) throw new BizException(400, "BAD_STATUS", "开户单状态不认识");
    return st;
  }

  /** 后台开户单筛选后的总条数 */
  public long countOrders(String status) {
    String st = orderStatus(status);
    Long n = st == null ? jdbc.queryForObject("SELECT COUNT(*) FROM mt_open_order", Long.class)
        : jdbc.queryForObject("SELECT COUNT(*) FROM mt_open_order WHERE status=?", Long.class, st);
    return n == null ? 0 : n;
  }

  /** 后台开户单的一页：按（建单时间, id）倒序，page 的游标是 Paging 的"毫秒_编号" */
  public List<Map<String, Object>> orders(String status, Paging page, int limit) {
    String st = orderStatus(status);
    List<Object> args = new ArrayList<>();
    if (st != null) args.add(st);
    String keyset = page.keyset(ORDER_CURSOR, false, args);
    args.add(limit);
    String sql = "SELECT o.id, o.order_no, o.customer_id, c.customer_no, c.name, o.group_name, o.leverage, o.status, o.login, o.retcode, o.error_code,"
        + " o.created_at, o.sent_at, o.finished_at, o.account_type_code FROM mt_open_order o LEFT JOIN customer c ON c.id=o.customer_id"
        + (st == null ? " WHERE 1=1" : " WHERE o.status=?") + keyset + " ORDER BY o.created_at DESC, o.id DESC LIMIT ?";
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
      m.put("type", rs.getString(15));
      return m;
    }, args.toArray());
  }

  // ------------------------------------------------------------------ 客户自设 MT5 密码（CU-08、R-03-12）

  /** MT5 密码策略（R-03-12 的默认值，以实测为准）：8～16 位，只许看得见的 ASCII（不含空格），至少 1 个字母、1 位数字 */
  static final int PASSWORD_MIN = 8;
  static final int PASSWORD_MAX = 16;

  static boolean passwordOk(String p) {
    if (p == null || p.length() < PASSWORD_MIN || p.length() > PASSWORD_MAX) return false;
    boolean letter = false;
    boolean digit = false;
    for (int i = 0; i < p.length(); i++) {
      char c = p.charAt(i);
      if (c <= 0x20 || c >= 0x7F) return false;
      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) letter = true;
      if (c >= '0' && c <= '9') digit = true;
    }
    return letter && digit;
  }

  /**
   * 客户给自己的交易账号设主密码（type=main）或只读密码（type=investor），经网关 {@code user/change_password}（参数 login、type、password）。
   * 只能改自己名下的账号：别人的、不存在的一律 404（和"没有这个号"一样，不让人试出别人的登录号）。密码不入库、不进审计、不进日志。
   * 不合策略的在本地就拦（不调 MT5，AC-03-09）；MT5 拒绝（参数错 3）→ 400 PASSWORD_REJECTED，密码不变；网关不通 / 结果不明 → 502，可以再试（改密码重复做结果一样）。
   */
  public void changePassword(long customerId, long login, String type, String password, String ip) {
    String t = type == null ? "" : type.strip().toLowerCase(java.util.Locale.ROOT);
    if (!"main".equals(t) && !"investor".equals(t)) throw new BizException(400, "PASSWORD_TYPE_INVALID", "只能改主密码（main）或只读密码（investor）");
    boolean mine = sync.accountsOf(customerId).stream().anyMatch(a -> ((Number) a.get("login")).longValue() == login);
    if (!mine) throw new BizException(404, "ACCOUNT_NOT_FOUND", "没有这个交易账号");
    if (!passwordOk(password)) {
      throw new BizException(400, "PASSWORD_WEAK", "密码要 " + PASSWORD_MIN + "～" + PASSWORD_MAX + " 位，至少有 1 个字母和 1 位数字，不能有空格");
    }
    Customers.Customer c = customers.get(customerId);
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("login", login);
    params.put("type", t);
    params.put("password", password);
    String result;
    String retcode = null;
    try {
      GatewayResult r = gateway.call("user/change_password", params);
      retcode = r.retcode();
      result = r.done() ? "DONE" : retcode != null && retcode.strip().startsWith("3") ? "REJECTED" : "FAILED";
    } catch (BizException e) {
      result = "FAILED";
      retcode = e.code();
    }
    audit.write(new Entry(new Actor(Audit.ActorType.CUSTOMER, customerId, actorName(c)), "风控", "mt_account", String.valueOf(login),
        "main".equals(t) ? "改 MT5 主密码" : "改 MT5 只读密码", Map.of(), Map.of("result", result),
        Map.of("retcode", retcode == null ? "" : retcode), ip, null, true));
    if ("REJECTED".equals(result)) throw new BizException(400, "PASSWORD_REJECTED", "密码不符合 MT5 的要求，密码没有改");
    if (!"DONE".equals(result)) throw new BizException(502, "PASSWORD_CHANGE_FAILED", "暂时没改成，请稍后再试");
    notices.passwordChanged(customerId, login, "main".equals(t));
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
    return c.auditName();
  }

  private static String shortName(String email) {
    String local = email == null ? "client" : email.split("@")[0];
    return local.length() > 32 ? local.substring(0, 32) : local;
  }
}
