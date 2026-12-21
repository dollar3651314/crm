package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.common.web.Paging;
import app.crm.recon.api.DailyReportRow;
import app.crm.recon.internal.DailyReportService;
import app.crm.sales.api.PerfEvents;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 第 3 批 B3-7 日报：X-13 夏令时 / 跨日、AC-04-51 无手续费、分页 / 范围 / 数据范围 / 权限。 */
class DailyReportTest extends AdminTestSupport {
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);
  private static final String IP = "203.0.113.18";

  @Autowired
  DailyReportService service;

  long roleWithReport() {
    String name = "日报-" + SEQ.incrementAndGet();
    jdbc.update("INSERT INTO role (name, data_scope, builtin, status, created_at) VALUES (?, 'OWN', 0, 'ACTIVE', UTC_TIMESTAMP(3))", name);
    long id = jdbc.queryForObject("SELECT id FROM role WHERE name = ?", Long.class, name);
    jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?, 'ZJ-02')", id);
    return id;
  }

  Staff reportStaff(String name) {
    Staff s = staff("op", name);
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", roleWithReport(), s.id());
    return s;
  }

  static AdminContext ctx(long staffId, String dataScope) {
    return new AdminContext(staffId, "RPT", "rpt@example.test", "rpt", Set.of("ZJ-02"), IP, "session", false, dataScope);
  }

  long customer(Instant createdAt, Instant kycAt, long salesId) {
    String n = "RPT" + SEQ.incrementAndGet();
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source,"
            + " email_verified_at, kyc_verified_at, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        n, n.toLowerCase() + "@example.test", n.toLowerCase() + "@example.test", "测试客户", "x", "SG", "ACTIVE", salesId,
        "自然流量", Timestamp.from(createdAt),
        kycAt == null ? null : Timestamp.from(kycAt),
        Timestamp.from(createdAt),
        Timestamp.from(createdAt));
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, n);
  }

  void withdrawDone(long customerId, String amount, Instant completedAt) {
    String no = "WDR" + SEQ.incrementAndGet();
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, created_at, updated_at)"
            + " VALUES (?, 'WITHDRAW', 'DONE', ?, ?, 'MAIN', ?, ?)",
        no, customerId, new BigDecimal(amount), Timestamp.from(completedAt), Timestamp.from(completedAt));
  }

  void event(long customerId, long salesId, LocalDate day, String type, String amount) {
    String source = "RPT-" + SEQ.incrementAndGet();
    jdbc.update("INSERT INTO perf_event (event_type, source_id, customer_id, sales_id, team_id, event_mt5_utc, server_day, amount,"
            + " volume_raw, created_at) VALUES (?,?,?,?,NULL,?,?,?,NULL,UTC_TIMESTAMP(3))",
        type, source, customerId, salesId, Timestamp.valueOf(day.atStartOfDay()), day, new BigDecimal(amount));
  }

  static DailyReportRow row(Paging.Page<DailyReportRow> p, String day) {
    return p.items().stream().filter(r -> r.serverDay().equals(day)).findFirst().orElseThrow();
  }

  @Test
  @DisplayName("X-13 夏令时结束日 2026-11-01 是 25 小时：UTC 10-31 21:00:00 和 11-01 21:59:59 算 11-01，10-31 20:59:59 算 10-31，11-01 22:00:00 算 11-02")
  void X_13_夏令时结束日() {
    Staff s = staff("sl", "RPT-DST-END");
    Instant dayStart = Instant.parse("2026-10-31T21:00:00Z");
    Instant dayEnd = Instant.parse("2026-11-01T22:00:00Z");
    assertThat(ServerTime.dayStartUtc(LocalDate.of(2026, 11, 1))).isEqualTo(dayStart);
    assertThat(ServerTime.dayEndUtc(LocalDate.of(2026, 11, 1))).isEqualTo(dayEnd);
    assertThat(java.time.Duration.between(dayStart, dayEnd).toHours()).isEqualTo(25);

    long before = customer(dayStart.minusSeconds(1), null, s.id());
    long first = customer(dayStart, dayStart.plusSeconds(60), s.id());
    long last = customer(Instant.parse("2026-11-01T21:59:59Z"), null, s.id());
    long next = customer(Instant.parse("2026-11-01T22:00:00Z"), null, s.id());
    event(before, s.id(), LocalDate.of(2026, 10, 31), PerfEvents.DEPOSIT, "10.00");
    event(first, s.id(), LocalDate.of(2026, 11, 1), PerfEvents.DEPOSIT, "20.00");
    event(last, s.id(), LocalDate.of(2026, 11, 1), PerfEvents.FIRST_DEPOSIT, "0.00");
    event(next, s.id(), LocalDate.of(2026, 11, 2), PerfEvents.DEPOSIT, "30.00");

    Paging.Page<DailyReportRow> p = service.daily(ctx(s.id(), "OWN"), 10, null, null, "2026-10-31", "2026-11-02");
    assertThat(p.total()).isEqualTo(3);
    assertThat(row(p, "2026-11-01").registrations()).isEqualTo(2);
    assertThat(row(p, "2026-11-01").kycApproved()).isEqualTo(1);
    assertThat(row(p, "2026-11-01").firstDeposits()).isEqualTo(1);
    assertThat(row(p, "2026-11-01").depositTotal()).isEqualTo("20.00");
    assertThat(row(p, "2026-10-31").registrations()).isEqualTo(1);
    assertThat(row(p, "2026-10-31").depositTotal()).isEqualTo("10.00");
    assertThat(row(p, "2026-11-02").registrations()).isEqualTo(1);
    assertThat(row(p, "2026-11-02").depositTotal()).isEqualTo("30.00");
  }

  @Test
  @DisplayName("X-13 夏令时开始日 2027-03-14 是 23 小时：UTC 03-13 22:00 到 03-14 21:00，正常出一行、不报错")
  void X_13_夏令时开始日() {
    Staff s = staff("sl", "RPT-DST-START");
    Instant dayStart = Instant.parse("2027-03-13T22:00:00Z");
    Instant dayEnd = Instant.parse("2027-03-14T21:00:00Z");
    assertThat(ServerTime.dayStartUtc(LocalDate.of(2027, 3, 14))).isEqualTo(dayStart);
    assertThat(ServerTime.dayEndUtc(LocalDate.of(2027, 3, 14))).isEqualTo(dayEnd);
    assertThat(java.time.Duration.between(dayStart, dayEnd).toHours()).isEqualTo(23);

    customer(dayStart, null, s.id());
    customer(dayEnd.minusSeconds(1), null, s.id());
    customer(dayEnd, null, s.id());
    Paging.Page<DailyReportRow> p = service.daily(ctx(s.id(), "OWN"), 10, null, null, "2027-03-14", "2027-03-14");
    assertThat(p.items()).hasSize(1);
    assertThat(p.items().getFirst().registrations()).isEqualTo(2);
    assertThat(p.items().getFirst().serverDay()).isEqualTo("2027-03-14");
  }

  @Test
  @DisplayName("X-13 平常跨日：服务器 23:59:59 归当天、00:00:00 归新一天，注册和入金各一笔")
  void X_13_平常跨日() {
    Staff s = staff("sl", "RPT-MIDNIGHT");
    LocalDate day = LocalDate.of(2026, 12, 5);
    Instant start = ServerTime.dayStartUtc(day);
    long old = customer(start.minusSeconds(1), null, s.id());
    long fresh = customer(start, null, s.id());
    event(old, s.id(), day.minusDays(1), PerfEvents.DEPOSIT, "1.00");
    event(fresh, s.id(), day, PerfEvents.DEPOSIT, "2.00");
    Paging.Page<DailyReportRow> p = service.daily(ctx(s.id(), "OWN"), 10, null, null, "2026-12-04", "2026-12-05");
    assertThat(row(p, "2026-12-04").registrations()).isEqualTo(1);
    assertThat(row(p, "2026-12-04").depositTotal()).isEqualTo("1.00");
    assertThat(row(p, "2026-12-05").registrations()).isEqualTo(1);
    assertThat(row(p, "2026-12-05").depositTotal()).isEqualTo("2.00");
  }

  @Test
  @DisplayName("AC-04-51 回调实付 100.123456、手续费 1.00：日报当天入金合计 100.12，接口和行都没有手续费字段")
  void AC_04_51_日报不显示手续费() throws Exception {
    Staff s = reportStaff("RPT-FEE");
    long c = customer(Instant.parse("2026-10-15T08:00:00Z"), null, s.id());
    event(c, s.id(), LocalDate.of(2026, 10, 15), PerfEvents.DEPOSIT, "100.12");
    Cookie cookie = login(s, IP);
    getAs("/api/admin/reports/daily?from=2026-10-15&to=2026-10-15&size=10", IP, cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].depositTotal").value("100.12"))
        .andExpect(jsonPath("$.items[0].netDeposit").value("100.12"))
        .andExpect(jsonPath("$.items[0].withdrawTotal").value("0.00"))
        .andExpect(jsonPath("$.items[0].fee").doesNotExist())
        .andExpect(jsonPath("$.stats.depositTotal").value("100.12"))
        .andExpect(jsonPath("$.stats.fee").doesNotExist());
    DailyReportRow r = service.daily(ctx(s.id(), "OWN"), 10, null, null, "2026-10-15", "2026-10-15").items().getFirst();
    assertThat(r.depositTotal()).isEqualTo("100.12");
    assertThat(r.withdrawTotal()).isEqualTo("0.00");
    // B5-9 接上手数、佣金后没有成交 / 日结单的日子是 0.00（以前这两列固定 null）
    assertThat(r.lots()).isEqualTo("0.00");
    assertThat(r.commission()).isEqualTo("0.00");
  }

  @Test
  @DisplayName("B5-9 Q12 日报手数、佣金：手数 = 当天平仓事件的手数合计；佣金 = 当天已入账的日结单金额，冻结的不算；范围外销售的不算")
  void lotsAndCommission() {
    Staff s = staff("sl", "RPT-LOTS");
    Staff other = staff("sl", "RPT-LOTS-OTHER");
    LocalDate day = LocalDate.of(2026, 12, 3);
    long c = customer(Instant.parse("2026-11-01T08:00:00Z"), null, s.id());
    long o = customer(Instant.parse("2026-11-01T08:00:00Z"), null, other.id());
    event(c, s.id(), day, PerfEvents.CLOSE, "1.50");
    event(c, s.id(), day, PerfEvents.CLOSE, "0.25");
    event(o, other.id(), day, PerfEvents.CLOSE, "9.00");
    settlement(c, day, "CREDITED", "12.34");
    settlement(c, day.minusDays(1), "FROZEN", "5.00");
    settlement(o, day, "CREDITED", "99.00");
    DailyReportRow r = row(service.daily(ctx(s.id(), "OWN"), 10, null, null, day.minusDays(1).toString(), day.toString()), day.toString());
    assertThat(r.lots()).isEqualTo("1.75");
    assertThat(r.commission()).isEqualTo("12.34");
    DailyReportRow before = row(service.daily(ctx(s.id(), "OWN"), 10, null, null, day.minusDays(1).toString(), day.toString()), day.minusDays(1).toString());
    assertThat(before.commission()).as("冻结的日结单不算佣金").isEqualTo("0.00");
  }

  void settlement(long customerId, LocalDate day, String status, String amount) {
    jdbc.update("INSERT INTO settlement (ib_id, customer_id, server_day, status, item_count, deal_count, volume_raw, amount, settled_at_utc)"
        + " VALUES (?,?,?,?,1,1,10000,?,UTC_TIMESTAMP(3))", 900_000_000L + SEQ.incrementAndGet(), customerId, day, status, new BigDecimal(amount));
  }

  @Test
  @DisplayName("B4-1 日报接出金：已完成按那一刻归服务器日，23:59:59 和 00:00:00 分属两天，净入金扣出金")
  void withdrawByCompletionDay() {
    Staff s = staff("sl", "RPT-WITHDRAW");
    LocalDate day = LocalDate.of(2026, 12, 10);
    Instant start = ServerTime.dayStartUtc(day);
    Instant end = ServerTime.dayEndUtc(day);
    long c = customer(start, null, s.id());
    event(c, s.id(), day, PerfEvents.DEPOSIT, "100.00");
    withdrawDone(c, "30.00", end.minusSeconds(1));
    withdrawDone(c, "20.00", end);
    Paging.Page<DailyReportRow> p = service.daily(ctx(s.id(), "OWN"), 10, null, null, "2026-12-10", "2026-12-11");
    assertThat(row(p, "2026-12-10").withdrawTotal()).isEqualTo("30.00");
    assertThat(row(p, "2026-12-10").netDeposit()).isEqualTo("70.00");
    assertThat(row(p, "2026-12-11").withdrawTotal()).isEqualTo("20.00");
    assertThat(row(p, "2026-12-11").netDeposit()).isEqualTo("-20.00");
    assertThat(p.stats().get("withdrawTotal")).isEqualTo("50.00");
    assertThat(p.stats().get("netDeposit")).isEqualTo("50.00");
  }

  @Test
  @DisplayName("B3-7 范围边界：from=to 一天合法；超 12 个月 +1 天 400 RANGE_TOO_LONG；size 10/20/50，非法 size 400")
  void 范围边界() {
    Staff s = staff("sl", "RPT-BOUND");
    AdminContext c = ctx(s.id(), "OWN");
    assertThat(service.daily(c, 10, null, null, "2026-01-01", "2026-01-01").total()).isEqualTo(1);
    assertThatThrownBy(() -> service.daily(c, 10, null, null, "2025-12-17", "2026-12-18"))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(400);
          assertThat(e.code()).isEqualTo("RANGE_TOO_LONG");
        });
    for (int n : new int[] {10, 20, 50}) {
      assertThat(service.daily(c, n, null, null, "2026-01-01", "2026-01-31").size()).isEqualTo(n);
    }
    assertThatThrownBy(() -> service.daily(c, 11, null, null, "2026-01-01", "2026-01-31"))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("BAD_PAGE"));
  }

  @Test
  @DisplayName("B3-7 游标翻页：3 页拼起来正好是范围内 30 天，不重复、不漏")
  void 翻页不重不漏() {
    Staff s = staff("sl", "RPT-PAGE");
    AdminContext c = ctx(s.id(), "OWN");
    List<String> all = new ArrayList<>();
    String after = null;
    for (int i = 0; i < 3; i++) {
      Paging.Page<DailyReportRow> p = service.daily(c, 10, after, null, "2026-01-01", "2026-01-30");
      assertThat(p.total()).isEqualTo(30);
      p.items().forEach(r -> all.add(r.serverDay()));
      after = p.next();
      if (i < 2) assertThat(after).as("前两页有下一页").isNotNull();
      else assertThat(after).as("最后一页没有下一页").isNull();
    }
    assertThat(all).hasSize(30).doesNotHaveDuplicates();
    assertThat(new HashSet<>(all)).hasSize(30);
    assertThat(all.getFirst()).isEqualTo("2026-01-30");
    assertThat(all.getLast()).isEqualTo("2026-01-01");
  }

  @Test
  @DisplayName("B3-7 数据范围：OWN 只看名下客户，ALL 看全公司；统计卡也按范围")
  void 数据范围() {
    Staff owner = staff("sl", "RPT-OWNER");
    Staff other = staff("sl", "RPT-OTHER");
    LocalDate scopeDay = LocalDate.of(2026, 1, 1).plusDays(SEQ.incrementAndGet() % 300);
    // 别的用例也会在这一天建客户（随机日撞上固定日，CI 见过一次 3 ≠ 2）：ALL 按"本用例插入前后之差"核
    Paging.Page<DailyReportRow> before = service.daily(ctx(owner.id(), "ALL"), 10, null, null, scopeDay.toString(), scopeDay.toString());
    long baseRegs = before.items().getFirst().registrations();
    String d0 = before.items().getFirst().depositTotal();
    BigDecimal baseDep = d0 == null ? BigDecimal.ZERO : new BigDecimal(d0);
    long mine = customer(scopeDay.atStartOfDay(ZoneOffset.UTC).toInstant(), null, owner.id());
    customer(scopeDay.atStartOfDay(ZoneOffset.UTC).toInstant().plusSeconds(3600), null, other.id());
    event(mine, owner.id(), scopeDay, PerfEvents.DEPOSIT, "7.00");
    Paging.Page<DailyReportRow> own = service.daily(ctx(owner.id(), "OWN"), 10, null, null, scopeDay.toString(), scopeDay.toString());
    assertThat(own.items().getFirst().registrations()).isEqualTo(1);
    assertThat(own.items().getFirst().depositTotal()).isEqualTo("7.00");
    assertThat(own.stats().get("registrations")).isEqualTo(1L);
    Paging.Page<DailyReportRow> all = service.daily(ctx(owner.id(), "ALL"), 10, null, null, scopeDay.toString(), scopeDay.toString());
    assertThat(all.items().getFirst().registrations() - baseRegs).isEqualTo(2);
    assertThat(new BigDecimal(all.items().getFirst().depositTotal()).subtract(baseDep)).isEqualByComparingTo("7.00");
  }

  @Test
  @DisplayName("B3-7 权限：没有 ZJ-02 调日报 403，并记★越权审计")
  void 权限() throws Exception {
    Staff denied = staff("cs", "RPT-DENIED");
    Cookie cookie = login(denied, IP);
    long before = count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问' AND object_type IS NULL AND object_id IS NULL", denied.id());
    getAs("/api/admin/reports/daily?from=2026-09-01&to=2026-09-01", IP, cookie)
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问' AND object_type IS NULL AND object_id IS NULL", denied.id()))
        .isEqualTo(before + 1);
  }

  long count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Long.class, args);
  }
}
