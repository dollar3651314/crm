package app.crm.home.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 首页待办的合并（第 1 批 D4-b，单元测试，不连库）：来源声明的权限点是第一道——来源自己忘了查权限，没权限的人也看不到；
 * 排序（截止升序、没有截止的最后、同一时刻按来源和标题）；超时按服务器时钟判。
 */
class HomeTodoServiceTest {
  static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");
  static final LocalDateTime NOW_UTC = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);

  /** 不自己查权限的来源（故意的）：谁调都给 */
  record Careless(String source, Set<String> perms, List<TodoItem> list) implements TodoSource {
    @Override
    public List<TodoItem> items(AdminContext ctx) {
      return list;
    }
  }

  static AdminContext ctx(String role, String... perms) {
    return new AdminContext(9, "看首页", "h@example.test", role, Set.of(perms), "203.0.113.8", "h", false);
  }

  static HomeTodoService svc(TodoSource... s) {
    return new HomeTodoService(List.of(s), Clock.fixed(NOW, ZoneOffset.UTC), org.mockito.Mockito.mock(app.crm.recon.api.DailyReports.class));
  }

  @Test
  @DisplayName("第一道权限：来源声明的权限点一个都没有就不调它（来源自己忘了查也漏不出去）；有其中任意一个、或超管，才调；测试管理员什么都看不到")
  void 来源声明的权限点先筛() {
    TodoItem a = new TodoItem("A", "甲", "a", null, "/a");
    TodoItem b = new TodoItem("B", "乙", "b", null, "/b");
    HomeTodoService s = svc(new Careless("A", Set.of("XT-01", "XT-09"), List.of(a)), new Careless("B", Set.of("XT-04"), List.of(b)));
    assertThat(s.todos(ctx("x", "KH-01"))).isEmpty();
    assertThat(s.todos(ctx("x", "XT-09"))).containsExactly(a);
    assertThat(s.todos(ctx("x", "XT-04"))).containsExactly(b);
    assertThat(s.todos(ctx("sa"))).containsExactly(a, b);
    assertThat(s.todos(new AdminContext(0, "测试管理员", "", null, Set.of(), "203.0.113.8", null, true))).isEmpty();
  }

  @Test
  @DisplayName("来源没写权限点（空集）启动就失败，不会变成谁都能看")
  void 来源必须写权限点() {
    assertThatThrownBy(() -> svc(new Careless("Z", Set.of(), List.of()))).isInstanceOf(IllegalStateException.class).hasMessageContaining("Z");
  }

  @Test
  @DisplayName("排序：截止升序、没有截止的最后、同一时刻按来源再按标题；返回体的时间按服务器时间（纽约 + 7）到秒，过了截止的 overdue = true，正好等于截止不算")
  void 排序和超时() {
    TodoItem late = new TodoItem("B", "超时的", "late", NOW_UTC.minusMinutes(1), "/late");
    TodoItem exact = new TodoItem("A", "正好到期", "exact", NOW_UTC, "/exact");
    TodoItem soonB = new TodoItem("B", "乙一", "b1", NOW_UTC.plusHours(1), "/b1");
    TodoItem soonA = new TodoItem("A", "甲一", "a1", NOW_UTC.plusHours(1), "/a1");
    TodoItem none = new TodoItem("A", "没有截止", "none", null, "/none");
    HomeTodoService s = svc(new Careless("A", Set.of("XT-01"), List.of(none, soonA, exact)), new Careless("B", Set.of("XT-01"), List.of(soonB, late)));
    assertThat(s.todos(ctx("sa"))).containsExactly(late, exact, soonA, soonB, none);

    Map<String, Object> v = s.view(ctx("sa"));
    assertThat(v.get("now")).isEqualTo("2026-12-12 12:00:00");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> items = (List<Map<String, Object>>) v.get("items");
    List<String> got = new ArrayList<>();
    for (Map<String, Object> i : items) got.add(i.get("link") + " " + i.get("dueAt") + " " + i.get("overdue"));
    assertThat(got).containsExactly("/late 2026-12-12 11:59:00 true", "/exact 2026-12-12 12:00:00 false", "/a1 2026-12-12 13:00:00 false",
        "/b1 2026-12-12 13:00:00 false", "/none null false");
  }

  @Test
  @DisplayName("crm-proto-gap#1 看板加总：今天 = 日报最新一行；近 7 天入金 / 出金 / 净入金 / 注册 / 认证合计；每天的数按日子从早到晚排（日报给的是最新在前）")
  void 看板加总() {
    app.crm.recon.api.DailyReports reports = org.mockito.Mockito.mock(app.crm.recon.api.DailyReports.class);
    AdminContext c = ctx("x", "ZJ-02");
    org.mockito.Mockito.when(reports.recent(c, 7)).thenReturn(new app.crm.recon.api.DailyReports.Recent(List.of(
        new app.crm.recon.api.DailyReportRow("2027-01-07", true, 3, 1, 1, "100.50", "20.00", "80.50", "0.00", "0.00"),
        new app.crm.recon.api.DailyReportRow("2027-01-06", false, 2, 2, 0, "0.00", "50.25", "-50.25", "0.00", "0.00"),
        new app.crm.recon.api.DailyReportRow("2027-01-05", false, 0, 0, 0, "1000.00", "0.00", "1000.00", "0.00", "0.00")), "14:30:00"));
    HomeTodoService s = new HomeTodoService(List.of(), Clock.fixed(NOW, ZoneOffset.UTC), reports);
    Map<String, Object> d = s.dashboard(c);
    assertThat(d.get("ready")).isEqualTo(true);
    assertThat(d.get("snapshotAt")).isEqualTo("14:30:00");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> cards = (List<Map<String, Object>>) d.get("cards");
    assertThat(cards).extracting(m -> m.get("key") + "=" + m.get("value") + "/" + m.get("sum7"))
        .containsExactly("deposit=100.50/1100.50", "withdrawal=20.00/70.25", "netDeposit=80.50/1030.25", "registrations=3/5");
    assertThat(cards.get(3).get("kyc7")).isEqualTo("3");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> days = (List<Map<String, Object>>) d.get("days");
    assertThat(days).extracting(m -> m.get("serverDay")).containsExactly("2027-01-05", "2027-01-06", "2027-01-07");
    assertThat(days.get(1).get("withdrawal")).isEqualTo("50.25");
  }

  static app.crm.recon.api.DailyReportRow row(String day, String dep, String wd, long first) {
    java.math.BigDecimal d = new java.math.BigDecimal(dep);
    java.math.BigDecimal w = new java.math.BigDecimal(wd);
    return new app.crm.recon.api.DailyReportRow(day, false, 0, 0, first, dep, wd, d.subtract(w).setScale(2).toPlainString(), "0.00", "0.00");
  }

  @Test
  @DisplayName("界面改版 PR2 看板（本月）：入金按本月 / 上月同期分段相加、较上月同期 %；近 30 天趋势只取 30 天里的、最早在前、合计含首次入金人数；"
      + "今日返佣按日相加（上月同期外的不算）；Top IB 占比；待审批分布合计")
  void 看板二期本月() {
    app.crm.recon.api.DailyReports reports = org.mockito.Mockito.mock(app.crm.recon.api.DailyReports.class);
    app.crm.rebate.api.CommissionStats comm = org.mockito.Mockito.mock(app.crm.rebate.api.CommissionStats.class);
    app.crm.home.api.ApprovalMix mix = org.mockito.Mockito.mock(app.crm.home.api.ApprovalMix.class);
    AdminContext c = ctx("x", "ZJ-02");
    java.time.LocalDate today = java.time.LocalDate.of(2026, 12, 12);
    org.mockito.Mockito.when(reports.recent(c, 7)).thenReturn(new app.crm.recon.api.DailyReports.Recent(List.of(row("2026-12-12", "100.00", "0.00", 0)), "12:00:00"));
    org.mockito.Mockito.when(reports.range(c, java.time.LocalDate.of(2026, 11, 1), today)).thenReturn(new app.crm.recon.api.DailyReports.Recent(List.of(
        row("2026-12-12", "100.00", "0.00", 1), row("2026-12-11", "50.00", "20.00", 2), row("2026-11-13", "1000.00", "0.00", 3),
        row("2026-11-12", "30.00", "0.00", 0), row("2026-11-05", "7.00", "0.00", 0)), "12:00:00"));
    java.util.Map<java.time.LocalDate, java.math.BigDecimal> byDay = new java.util.LinkedHashMap<>();
    byDay.put(today, new java.math.BigDecimal("4.00"));
    byDay.put(java.time.LocalDate.of(2026, 12, 3), new java.math.BigDecimal("6.00"));
    byDay.put(java.time.LocalDate.of(2026, 11, 10), new java.math.BigDecimal("5.00"));
    byDay.put(java.time.LocalDate.of(2026, 11, 20), new java.math.BigDecimal("99.00"));
    org.mockito.Mockito.when(comm.dailyTotals(c, java.time.LocalDate.of(2026, 11, 1), today)).thenReturn(byDay);
    org.mockito.Mockito.when(comm.topIbs(c, java.time.LocalDate.of(2026, 12, 1), today, 5)).thenReturn(List.of(
        new app.crm.rebate.api.CommissionStats.TopIb("C1", "甲", new java.math.BigDecimal("30.00")),
        new app.crm.rebate.api.CommissionStats.TopIb("C2", "乙", new java.math.BigDecimal("10.00"))));
    org.mockito.Mockito.when(mix.claimableByType(c)).thenReturn(List.of(new app.crm.home.api.ApprovalMix.Slice("KYC", "认证", "KYC", 3),
        new app.crm.home.api.ApprovalMix.Slice("ADJUSTMENT", "调账", "Adj", 1)));
    HomeTodoService s = new HomeTodoService(List.of(), Clock.fixed(NOW, ZoneOffset.UTC), reports, comm, mix);
    Map<String, Object> d = s.dashboard(c, "month");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> cards = (List<Map<String, Object>>) d.get("cards");
    Map<String, Object> dep = cards.get(0);
    assertThat(dep.get("cur")).as("12-01～12-12：100 + 50").isEqualTo("150.00");
    assertThat(dep.get("prev")).as("上月同期 11-01～11-12：30 + 7，11-13 的 1000 不算").isEqualTo("37.00");
    assertThat(dep.get("changePct")).isEqualTo("305.4");
    assertThat(cards.get(2).get("cur")).as("净入金 150 − 20").isEqualTo("130.00");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> trend = (List<Map<String, Object>>) d.get("trend");
    assertThat(trend).extracting(m -> m.get("serverDay")).containsExactly("2026-11-13", "2026-12-11", "2026-12-12");
    @SuppressWarnings("unchecked")
    Map<String, Object> tSum = (Map<String, Object>) d.get("trendSum");
    assertThat(tSum.get("deposit")).isEqualTo("1150.00");
    assertThat(tSum.get("withdrawal")).isEqualTo("20.00");
    assertThat(tSum.get("firstDeposits")).isEqualTo(6L);
    @SuppressWarnings("unchecked")
    Map<String, Object> rebate = (Map<String, Object>) d.get("rebate");
    assertThat(rebate.get("today")).isEqualTo("4.00");
    assertThat(rebate.get("cur")).as("12-12 的 4 + 12-03 的 6").isEqualTo("10.00");
    assertThat(rebate.get("prev")).as("11-10 的 5；11-20 在上月同期外").isEqualTo("5.00");
    assertThat(rebate.get("changePct")).isEqualTo("100.0");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> top = (List<Map<String, Object>>) d.get("topIb");
    assertThat(top).extracting(m -> m.get("rank") + " " + m.get("ibNo") + " " + m.get("amount") + " " + m.get("sharePct"))
        .containsExactly("1 C1 30.00 75.0", "2 C2 10.00 25.0");
    assertThat(d.get("approvalTotal")).isEqualTo(4L);
    assertThat(d.get("prevRange")).isEqualTo(Map.of("from", "2026-11-01", "to", "2026-11-12"));
  }
}
