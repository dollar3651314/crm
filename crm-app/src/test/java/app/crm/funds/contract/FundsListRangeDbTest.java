package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.common.web.Paging;
import app.crm.funds.adjustment.AdjustmentService;
import app.crm.funds.transfer.TransferService;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.payment.deposit.DepositExceptionService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 第 6 批 B6-9 列表默认近 30 天（说明书 35 LB-2、AC-35-06 L2 资金流水）：划转、出金、调账按建单时间 {@code fund_tx.created_at}，
 * 入金回调待财务按到账时间 {@code provider_callback.received_at_utc}；带 span / from / to 才筛（"前端显式发"约定），不带不筛。
 * 每个用例新建一个"只看名下"的销售和名下客户，只数自己的行，不受库里别的数据影响。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b6-9-funds-list-range")
@ActiveProfiles("test")
class FundsListRangeDbTest {
  @Autowired Clock clock;
  @Autowired JdbcTemplate jdbc;
  @Autowired TransferService transfers;
  @Autowired WithdrawalPayoutService withdrawals;
  @Autowired AdjustmentService adjustments;
  @Autowired DepositExceptionService depositExceptions;

  AdminContext ctx;
  long customerId;
  LocalDate today;
  LocalDateTime start30;
  LocalDateTime now;

  @BeforeEach
  void setUp() {
    String tag = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    jdbc.update("INSERT INTO role (name, data_scope, builtin, status, version, created_at) VALUES (?, 'OWN', 0, 'ACTIVE', 0, ?)", "b69-" + tag, LocalDateTime.now());
    long role = jdbc.queryForObject("SELECT id FROM role WHERE name=?", Long.class, "b69-" + tag);
    String email = "b69-" + tag + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) VALUES (?,?,?,?,'ACTIVE','x',?)",
        email, email, "b69", role, LocalDateTime.now());
    long staff = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc=?", Long.class, email);
    String no = "B69" + tag.toUpperCase();
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', ?, '自然流量', ?, ?)", no, no + "@example.test", no.toLowerCase() + "@example.test", no, staff,
        LocalDateTime.now(), LocalDateTime.now());
    customerId = jdbc.queryForObject("SELECT id FROM customer WHERE customer_no=?", Long.class, no);
    ctx = new AdminContext(staff, "b69", email, null, Set.of("KH-17", "ZJ-07", "ZJ-03"), "127.0.0.1", "hash", false, "OWN");
    now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    today = ServerTime.serverDay(clock.instant());
    start30 = LocalDateTime.ofInstant(ServerTime.dayStartUtc(today.minusDays(29)), ZoneOffset.UTC);
  }

  /** 第 30 天服务器日 0 点（含）、前一毫秒（不含）、5 天前、100 天前、400 天前（12 个月外） */
  private List<LocalDateTime> times() {
    return List.of(now.minusDays(5), start30, start30.minusNanos(1_000_000), now.minusDays(100), now.minusDays(400));
  }

  private void fundTx(String type, LocalDateTime at) {
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, created_at, updated_at) VALUES (?, ?, 'DONE', ?, ?, 'MAIN', ?, ?)",
        "B69-" + UUID.randomUUID().toString().substring(0, 18), type, customerId, new BigDecimal("1.00"), at, at);
  }

  private void callback(LocalDateTime at) {
    jdbc.update("INSERT INTO provider_callback (provider, event_id, callback_type, verify_result, handle_result, customer_id, paid_amount, raw_body,"
        + " received_at_utc, finance_status) VALUES ('TOPUP', ?, 'deposit', 'VALID', 'DIFFERENT_AMOUNT', ?, ?, '{}', ?, 'PENDING')",
        "b69-" + UUID.randomUUID(), customerId, new BigDecimal("1.00"), at);
  }

  private interface Lister {
    Paging.Page<Map<String, Object>> list(String span, String from, String to);
  }

  /** 同一套断言：30d 含第 30 天 0 点、不含前一毫秒；不带参数不筛；全部 = 12 个月；自定义按服务器日；超 12 个月 400；stats 回起止 */
  private void check(String what, Lister l) {
    var d30 = l.list("30d", null, null);
    assertThat(d30.total()).as(what + "：近 30 天").isEqualTo(2);
    assertThat(d30.items()).hasSize(2);
    assertThat(d30.stats()).as(what).containsEntry("from", today.minusDays(29).toString()).containsEntry("to", today.toString());
    var none = l.list(null, null, null);
    assertThat(none.total()).as(what + "：不带时间参数不筛").isEqualTo(5);
    assertThat(none.stats()).as(what).doesNotContainKeys("from", "to");
    assertThat(l.list("all", null, null).total()).as(what + "：全部 = 最近 12 个月").isEqualTo(4);
    String day100 = ServerTime.serverDay(now.minusDays(100).toInstant(ZoneOffset.UTC)).toString();
    assertThat(l.list(null, day100, day100).total()).as(what + "：自定义一天").isEqualTo(1);
    assertThatThrownBy(() -> l.list(null, today.minusMonths(12).minusDays(1).toString(), today.toString()))
        .as(what).isInstanceOf(BizException.class).extracting("code").isEqualTo("RANGE_TOO_LONG");
  }

  @Test
  @DisplayName("B6-9 LB-2（AC-35-06 L2）划转记录按建单时间筛：span=30d 含第 30 天服务器日 0 点、不含前一毫秒；不带时间参数不筛；全部 = 12 个月；自定义按服务器日；超 12 个月 400；stats 回起止")
  void transfers() {
    times().forEach(t -> fundTx("WALLET_TO_MT5", t));
    check("划转", (s, f, t) -> transfers.list(ctx, 20, null, s, f, t));
  }

  @Test
  @DisplayName("B6-9 LB-2（AC-35-06 L2）出金按申请时间筛，规则同划转；和状态筛选一起用")
  void withdrawals() {
    times().forEach(t -> fundTx("WITHDRAW", t));
    check("出金", (s, f, t) -> withdrawals.adminList(ctx, 20, null, null, null, s, f, t));
    assertThat(withdrawals.adminList(ctx, 20, null, "DONE", null, "30d", null, null).total()).isEqualTo(2);
    assertThat(withdrawals.adminList(ctx, 20, null, "PENDING", null, "30d", null, null).total()).isZero();
  }

  @Test
  @DisplayName("B6-9 LB-2（AC-35-06 L2）调账按发起时间筛，规则同划转；和状态筛选一起用")
  void adjustments() {
    times().forEach(t -> fundTx("ADJUSTMENT", t));
    check("调账", (s, f, t) -> adjustments.list(ctx, 20, null, null, null, s, f, t));
    assertThat(adjustments.list(ctx, 20, null, "DONE", null, "30d", null, null).total()).isEqualTo(2);
    assertThat(adjustments.list(ctx, 20, null, "PENDING", null, "30d", null, null).total()).isZero();
  }

  @Test
  @DisplayName("B6-9 LB-2（AC-35-06 L2）入金回调待财务按到账时间筛，规则同划转；和状态筛选一起用")
  void depositExceptions() {
    times().forEach(this::callback);
    check("入金回调待财务", (s, f, t) -> depositExceptions.list(ctx, 20, null, null, s, f, t));
    assertThat(depositExceptions.list(ctx, 20, null, "PENDING", "30d", null, null).total()).isEqualTo(2);
    assertThat(depositExceptions.list(ctx, 20, null, "ADJUSTED", "30d", null, null).total()).isZero();
  }

  @Test
  @DisplayName("B6-9 LB-2（AC-35-06 L2）翻页游标和时间段一起用：近 30 天 12 条（其中 10 条建单时间完全相同），每页 10 条翻 2 页，不重不漏，第 2 页总数还是 12；30 天外的不混进来")
  void cursorWithRange() {
    times().forEach(t -> fundTx("WALLET_TO_MT5", t));
    LocalDateTime same = now.minusDays(2);
    for (int i = 0; i < 10; i++) fundTx("WALLET_TO_MT5", same);
    var p1 = transfers.list(ctx, 10, null, "30d", null, null);
    assertThat(p1.items()).hasSize(10);
    assertThat(p1.total()).isEqualTo(12);
    assertThat(p1.next()).isNotNull();
    var p2 = transfers.list(ctx, 10, p1.next(), "30d", null, null);
    assertThat(p2.items()).hasSize(2);
    assertThat(p2.total()).isEqualTo(12);
    assertThat(p2.next()).isNull();
    java.util.Set<Object> ids = new java.util.HashSet<>();
    p1.items().forEach(m -> ids.add(m.get("id")));
    p2.items().forEach(m -> ids.add(m.get("id")));
    assertThat(ids).hasSize(12);
  }
}
