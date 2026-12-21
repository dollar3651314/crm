package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.sales.api.PerfEvents;
import app.crm.sales.internal.PerfDailyService;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * 第 5 批 B5-9 业绩（AC-12-02 主路径、AC-12-64 换团队；说明书 R-12-09～R-12-12；技术方案 7.7）。
 * 用 2027-03-03（冬令时，服务器 = UTC+2）这一天，和别的用例的数据错开；客户的转移走后台接口，事件直接调 {@link PerfEvents}
 * （入金、出金、算佣、开户各自写事件的那一处另有用例核对）。
 */
class PerfBoardTest extends AdminTestSupport {
  static final String DAY = "2027-03-03";
  /** 服务器 2027-03-03 14:00:00 = UTC 12:00:00 */
  static final Instant TRANSFER = Instant.parse("2027-03-03T12:00:00Z");
  private static int seq;

  @Autowired PerfEvents perf;
  @Autowired PerfDailyService daily;
  @Autowired DataSource dataSource;

  long team(Cookie sa, String name) throws Exception {
    return body(postJson("/api/admin/teams", OFFICE_IP, Map.of("name", name, "reason", "建团队", "confirm", true), sa).andExpect(status().isOk()))
        .get("id").asLong();
  }

  void setTeam(Cookie sa, long staffId, long teamId) throws Exception {
    postJson("/api/admin/staff/" + staffId + "/team", OFFICE_IP, Map.of("teamId", teamId, "reason", "调团队", "confirm", true), sa).andExpect(status().isOk());
  }

  /** 客户带第一段分配（起点为空，和注册时一样） */
  long customer(long salesId) {
    String no = "P" + System.nanoTime() % 1_000_000_000L + (++seq);
    String email = no.toLowerCase() + "@example.test";
    LocalDateTime t = LocalDateTime.of(2027, 1, 1, 0, 0);
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', ?, '自然流量', ?, ?)", no, email, email, no, salesId, t, t);
    long id = jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, no);
    jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at)"
        + " VALUES (?,?, 'DEFAULT', NULL, NULL, ?)", id, salesId, t);
    return id;
  }

  JsonNode board(Cookie who, String day) throws Exception {
    return body(getAs("/api/admin/perf/board" + (day == null ? "" : "?day=" + day), OFFICE_IP, who).andExpect(status().isOk()));
  }

  static JsonNode rowOf(JsonNode b, long salesId) {
    for (JsonNode r : b.get("rows")) if (r.get("salesId").isNumber() && r.get("salesId").asLong() == salesId) return r;
    return null;
  }

  @Test
  @DisplayName("AC-12-02 主路径：14:00:00 把 Rina 从张三转给李四；10:00 入金 300、13:59:59 和 14:00:00 各平仓、15:00 出金 100 → 每个事件按事件时刻记给当时的销售"
      + "（同一秒算新）、记下当时的团队；次日 01:00 后快照两行，看板合计 = 两行相加；主管看本团队、销售看自己、别的团队看不到")
  void AC_12_02_主路径() throws Exception {
    clock.set(Instant.parse("2027-03-03T06:00:00Z"));
    Staff saStaff = staff("sa", "业绩超管");
    Cookie sa = login(saStaff, OFFICE_IP);
    long t1 = team(sa, "业绩一组" + System.nanoTime());
    long t2 = team(sa, "业绩二组" + System.nanoTime());
    Staff m1 = staff("slm", "主管M1");
    Staff zhang = staff("sl", "张三");
    Staff li = staff("sl", "李四");
    Staff wang = staff("sl", "王五");
    setTeam(sa, m1.id(), t1);
    setTeam(sa, zhang.id(), t1);
    setTeam(sa, li.id(), t1);
    setTeam(sa, wang.id(), t2);
    long rina = customer(zhang.id());
    long other = customer(wang.id());

    // 10:00 入金 300.00（张三）
    assertThat(perf.record(PerfEvents.DEPOSIT, "PB-DEP-" + rina, rina, Instant.parse("2027-03-03T08:00:00Z"), new BigDecimal("300.00"))).isTrue();
    perf.record(PerfEvents.DEPOSIT, "PB-DEP-" + other, other, Instant.parse("2027-03-03T08:30:00Z"), new BigDecimal("50.00"));

    // 14:00:00 超管把 Rina 转给李四（批量改销售：生效时刻 = 现在）
    clock.set(TRANSFER);
    sa = login(saStaff, OFFICE_IP);
    postJson("/api/admin/customers/assign", OFFICE_IP, Map.of("customerIds", List.of(rina), "salesId", li.id(), "reason", "转给李四"), sa)
        .andExpect(status().isOk());

    // 13:59:59 和 14:00:00 的两笔平仓都在转移之后才算到（迟到），按成交时刻找段；15:00 出金 100.00 完成
    clock.set(Instant.parse("2027-03-03T13:00:00Z"));
    perf.record(PerfEvents.CLOSE, "PB-D1-" + rina, rina, Instant.parse("2027-03-03T11:59:59Z"), new BigDecimal("1.00"));
    perf.record(PerfEvents.CLOSE, "PB-D2-" + rina, rina, TRANSFER, new BigDecimal("2.00"));
    perf.record(PerfEvents.WITHDRAW, "PB-WD-" + rina, rina, Instant.parse("2027-03-03T13:00:00Z"), new BigDecimal("-100.00"));
    assertThat(perf.record(PerfEvents.WITHDRAW, "PB-WD-" + rina, rina, Instant.parse("2027-03-03T13:00:00Z"), new BigDecimal("-100.00")))
        .as("同一事件写两次被唯一键挡住").isFalse();

    List<Map<String, Object>> ev = jdbc.queryForList("SELECT source_id, sales_id, team_id FROM perf_event WHERE customer_id = ? ORDER BY event_mt5_utc", rina);
    assertThat(ev).extracting(m -> m.get("source_id") + ":" + m.get("sales_id") + ":" + m.get("team_id")).containsExactly(
        "PB-DEP-" + rina + ":" + zhang.id() + ":" + t1,
        "PB-D1-" + rina + ":" + zhang.id() + ":" + t1,
        "PB-D2-" + rina + ":" + li.id() + ":" + t1,
        "PB-WD-" + rina + ":" + li.id() + ":" + t1);

    // 今天截至此刻（直接查事件）：超管看全部
    sa = login(saStaff, OFFICE_IP);
    JsonNode today = board(sa, null);
    assertThat(today.get("today").asBoolean()).isTrue();
    assertThat(rowOf(today, zhang.id()).get("netDeposit").asString()).isEqualTo("300.00");
    assertThat(rowOf(today, li.id()).get("netDeposit").asString()).isEqualTo("-100.00");

    // 次日服务器 00:30：前一天还没到期，不生成；01:00 之后生成
    clock.set(Instant.parse("2027-03-03T22:30:00Z"));
    daily.runDue();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM perf_daily WHERE server_day = ? AND sales_id IN (?, ?)", Long.class, DAY, zhang.id(), li.id()))
        .as("库里别的用例 / 上一轮留下的同日行不算，只看本用例的两位销售").isZero();
    clock.set(Instant.parse("2027-03-03T23:05:00Z"));
    daily.runDue();

    Cookie m1c = login(m1, OFFICE_IP);
    JsonNode b = board(m1c, DAY);
    assertThat(b.get("today").asBoolean()).isFalse();
    assertThat(b.get("snapshot").asBoolean()).isTrue();
    assertThat(b.get("scope").asString()).isEqualTo("TEAM");
    JsonNode z = rowOf(b, zhang.id());
    JsonNode l = rowOf(b, li.id());
    assertThat(z.get("deposit").asString()).isEqualTo("300.00");
    assertThat(z.get("withdraw").asString()).isEqualTo("0.00");
    assertThat(z.get("lots").asString()).isEqualTo("1.00");
    assertThat(l.get("deposit").asString()).isEqualTo("0.00");
    assertThat(l.get("withdraw").asString()).isEqualTo("100.00");
    assertThat(l.get("netDeposit").asString()).isEqualTo("-100.00");
    assertThat(l.get("lots").asString()).isEqualTo("2.00");
    assertThat(rowOf(b, wang.id())).as("主管看不到别的团队").isNull();
    assertThat(b.get("totals").get("netDeposit").asString()).as("合计 = 两行相加").isEqualTo("200.00");
    assertThat(b.get("totals").get("lots").asString()).isEqualTo("3.00");

    // 销售看自己
    JsonNode own = board(login(zhang, OFFICE_IP), DAY);
    assertThat(own.get("rows")).hasSize(1);
    assertThat(rowOf(own, zhang.id()).get("netDeposit").asString()).isEqualTo("300.00");

    // 晚到的事件（日结后才拉到的成交，两天后才到）：只重算受影响的那一行（前一天的行每轮都重算，所以挪到 03-05 再看 03-03）
    LocalDateTime liComputed = jdbc.queryForObject("SELECT computed_at FROM perf_daily WHERE sales_id = ? AND server_day = ?", LocalDateTime.class, li.id(), DAY);
    clock.set(Instant.parse("2027-03-05T00:00:00Z"));
    perf.record(PerfEvents.CLOSE, "PB-D3-" + rina, rina, Instant.parse("2027-03-03T09:00:00Z"), new BigDecimal("0.50"));
    clock.set(Instant.parse("2027-03-05T00:10:00Z"));
    daily.runDue();
    m1c = login(m1, OFFICE_IP);
    assertThat(rowOf(board(m1c, DAY), zhang.id()).get("lots").asString()).isEqualTo("1.50");
    assertThat(jdbc.queryForObject("SELECT computed_at FROM perf_daily WHERE sales_id = ? AND server_day = ?", LocalDateTime.class, li.id(), DAY))
        .as("没受影响的行不重算").isEqualTo(liComputed);
  }

  @Test
  @DisplayName("AC-12-64 换团队：张三 14:00:00 从 M1 团队调到 M2 团队；Rina 10:00 入金 100.00、16:00 入金 50.00 → perf_daily 张三两行 (M1 团队 100.00)、(M2 团队 50.00)；"
      + "M1 看板 100.00、M2 看板 50.00（按事件当时的团队，不按当前成员）、张三自己 150.00；今天截至此刻同样")
  void AC_12_64_换团队() throws Exception {
    // 日期早于 AC-12-02 的 03-03：perf_daily 的"上次生成时刻"取全表最大值，测试时钟往回拨会让另一条用例的迟到事件看着像已经算过（生产时钟不回拨）
    String day = "2027-02-24";
    clock.set(Instant.parse("2027-02-24T06:00:00Z"));
    Staff saStaff = staff("sa", "换团队超管");
    Cookie sa = login(saStaff, OFFICE_IP);
    long t1 = team(sa, "换团队一组" + System.nanoTime());
    long t2 = team(sa, "换团队二组" + System.nanoTime());
    Staff m1 = staff("slm", "主管M1");
    Staff m2 = staff("slm", "主管M2");
    Staff zhang = staff("sl", "张三");
    setTeam(sa, m1.id(), t1);
    setTeam(sa, m2.id(), t2);
    setTeam(sa, zhang.id(), t1);
    long rina = customer(zhang.id());

    perf.record(PerfEvents.DEPOSIT, "PB64-A-" + rina, rina, Instant.parse("2027-02-24T08:00:00Z"), new BigDecimal("100.00"));
    // 服务器 14:00:00 = UTC 12:00:00：超管把张三调到 M2 团队
    clock.set(Instant.parse("2027-02-24T12:00:00Z"));
    sa = login(saStaff, OFFICE_IP);
    setTeam(sa, zhang.id(), t2);
    clock.set(Instant.parse("2027-02-24T14:00:00Z"));
    perf.record(PerfEvents.DEPOSIT, "PB64-B-" + rina, rina, Instant.parse("2027-02-24T14:00:00Z"), new BigDecimal("50.00"));

    // 今天截至此刻（直接查事件）
    assertThat(rowOf(board(login(m1, OFFICE_IP), null), zhang.id()).get("netDeposit").asString()).as("M1 今天：调走之前的 100.00").isEqualTo("100.00");
    assertThat(rowOf(board(login(m2, OFFICE_IP), null), zhang.id()).get("netDeposit").asString()).as("M2 今天：调来之后的 50.00").isEqualTo("50.00");

    // 次日服务器 01:05 生成
    clock.set(Instant.parse("2027-02-24T23:05:00Z"));
    daily.runDue();
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT team_id, deposit FROM perf_daily WHERE sales_id = ? AND server_day = ? ORDER BY deposit DESC", zhang.id(), day);
    assertThat(rows).extracting(m -> ((Number) m.get("team_id")).longValue() + ":" + m.get("deposit")).containsExactly(t1 + ":100.00", t2 + ":50.00");

    JsonNode b1 = board(login(m1, OFFICE_IP), day);
    assertThat(rowOf(b1, zhang.id()).get("netDeposit").asString()).isEqualTo("100.00");
    assertThat(rowOf(b1, zhang.id()).get("teams")).hasSize(1);
    assertThat(b1.get("totals").get("netDeposit").asString()).isEqualTo("100.00");
    JsonNode b2 = board(login(m2, OFFICE_IP), day);
    assertThat(rowOf(b2, zhang.id()).get("netDeposit").asString()).isEqualTo("50.00");
    assertThat(b2.get("totals").get("netDeposit").asString()).isEqualTo("50.00");
    JsonNode own = board(login(zhang, OFFICE_IP), day);
    assertThat(rowOf(own, zhang.id()).get("netDeposit").asString()).as("张三自己看两段相加").isEqualTo("150.00");
    assertThat(rowOf(own, zhang.id()).get("teams")).hasSize(2);
  }

  @Test
  @DisplayName("B241：迟到事件按事件编号水位认——快照已经算到更晚的时刻（别的日子、时钟回拨）之后才写进来、写入时刻早于那一刻的事件，下一轮照样算进去，不漏")
  void B241_迟到事件按编号水位() {
    String day = "2027-02-10";
    clock.set(Instant.parse("2027-02-10T06:00:00Z"));
    Staff zhao = staff("sl", "赵六");
    long c = customer(zhao.id());
    perf.record(PerfEvents.DEPOSIT, "PB241-A-" + c, c, Instant.parse("2027-02-10T08:00:00Z"), new BigDecimal("100.00"));
    // 次日服务器 00:30 链第 ④ 步生成 02-10
    clock.set(Instant.parse("2027-02-10T22:30:00Z"));
    daily.runThrough(LocalDate.parse(day));
    assertThat(jdbc.queryForObject("SELECT deposit FROM perf_daily WHERE sales_id = ? AND server_day = ?", BigDecimal.class, zhao.id(), day)).isEqualByComparingTo("100.00");
    // 快照表里已经有更晚算出来的行（别的用例 / 时钟跑快过又拨回）：原来按"全表最大汇总时刻 − 10 分钟"找新事件，这时写进来的事件 created_at 早于那一刻，会漏
    clock.set(Instant.parse("2027-02-10T22:00:00Z"));
    perf.record(PerfEvents.DEPOSIT, "PB241-B-" + c, c, Instant.parse("2027-02-10T09:00:00Z"), new BigDecimal("50.00"));
    clock.set(Instant.parse("2027-02-10T22:45:00Z"));
    assertThat(daily.runLate()).isGreaterThanOrEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT deposit FROM perf_daily WHERE sales_id = ? AND server_day = ?", BigDecimal.class, zhao.id(), day))
        .as("编号大于水位就算新事件，和写入时刻无关").isEqualByComparingTo("150.00");
    // 再一轮没有新事件：水位挪过去了，这一行不再重算
    LocalDateTime computed = jdbc.queryForObject("SELECT computed_at FROM perf_daily WHERE sales_id = ? AND server_day = ?", LocalDateTime.class, zhao.id(), day);
    clock.set(Instant.parse("2027-02-11T03:00:00Z"));
    daily.runLate();
    assertThat(jdbc.queryForObject("SELECT computed_at FROM perf_daily WHERE sales_id = ? AND server_day = ?", LocalDateTime.class, zhao.id(), day)).isEqualTo(computed);
  }

  BigDecimal dailyDeposit(long salesId, String day) {
    return jdbc.queryForObject("SELECT deposit FROM perf_daily WHERE sales_id = ? AND server_day = ?", BigDecimal.class, salesId, day);
  }

  @Test
  @DisplayName("B241（#112 审查 🔴1）：早分到编号、上一轮读完最大编号之后才提交的事件（另一个连接写了先不提交）→ 下一轮照样算进去，不漏")
  void B241_晚提交的事件不漏() throws Exception {
    String day = "2027-02-15";
    clock.set(Instant.parse("2027-02-16T03:00:00Z"));
    Staff qian = staff("sl", "钱七");
    long c = customer(qian.id());
    perf.record(PerfEvents.DEPOSIT, "PB241-G-" + c, c, Instant.parse("2027-02-15T08:00:00Z"), new BigDecimal("10.00"));
    daily.runLate();
    assertThat(dailyDeposit(qian.id(), day)).isEqualByComparingTo("10.00");
    Map<String, Object> g = jdbc.queryForMap("SELECT sales_id, team_id, event_mt5_utc, server_day FROM perf_event WHERE source_id = ?", "PB241-G-" + c);
    clock.set(Instant.parse("2027-02-16T03:10:00Z"));
    try (Connection other = dataSource.getConnection()) {
      other.setAutoCommit(false);
      // 大事务里写事件（入金回调、出金打款）：编号这时就分了，提交在后面
      try (PreparedStatement ps = other.prepareStatement("INSERT INTO perf_event (event_type, source_id, customer_id, sales_id, team_id, event_mt5_utc,"
          + " server_day, amount, created_at) VALUES (?,?,?,?,?,?,?,?,?)")) {
        ps.setString(1, PerfEvents.DEPOSIT);
        ps.setString(2, "PB241-E-" + c);
        ps.setLong(3, c);
        ps.setObject(4, g.get("sales_id"));
        ps.setObject(5, g.get("team_id"));
        ps.setObject(6, g.get("event_mt5_utc"));
        ps.setObject(7, g.get("server_day"));
        ps.setBigDecimal(8, new BigDecimal("100.00"));
        ps.setObject(9, LocalDateTime.of(2027, 2, 16, 3, 10));
        ps.executeUpdate();
      }
      // 编号更大的事件先提交了：这一轮读到的最大编号越过了还没提交的那条
      perf.record(PerfEvents.DEPOSIT, "PB241-F-" + c, c, Instant.parse("2027-02-15T09:00:00Z"), new BigDecimal("20.00"));
      assertThat(jdbc.queryForObject("SELECT MAX(id) FROM perf_event", Long.class))
          .isGreaterThan(jdbc.queryForObject("SELECT id FROM perf_event WHERE source_id = ?", Long.class, "PB241-G-" + c) + 1);
      clock.set(Instant.parse("2027-02-16T03:11:00Z"));
      daily.runLate();
      assertThat(dailyDeposit(qian.id(), day)).as("还没提交的看不见").isEqualByComparingTo("30.00");
      other.commit();
    }
    // 下一轮在正常的 10 分钟以后：按"这一轮开头 − 10 分钟"（03:12 起）会漏掉 03:10 写入的那条；按上一整轮开头（03:11）− 10 分钟就在窗口里
    clock.set(Instant.parse("2027-02-16T03:22:00Z"));
    daily.runLate();
    assertThat(dailyDeposit(qian.id(), day)).as("晚提交的照样算进去").isEqualByComparingTo("130.00");
  }

  @Test
  @DisplayName("B241（#112 审查 🔴2）：重跑老日子那一轮不把之后几天的迟到事件越过去——重跑 02-17 时已有 02-19 的迟到事件，之后的轮次里照样算进 02-19")
  void B241_重跑老日子不越过之后的迟到事件() {
    clock.set(Instant.parse("2027-02-21T01:55:00Z"));
    Staff sun = staff("sl", "孙八");
    long c = customer(sun.id());
    daily.runLate();
    clock.set(Instant.parse("2027-02-21T02:00:00Z"));
    perf.record(PerfEvents.DEPOSIT, "PB241-R-" + c, c, Instant.parse("2027-02-19T08:00:00Z"), new BigDecimal("70.00"));
    // 10 分钟一轮那时没跑（停了一阵），运维先重跑 02-17
    clock.set(Instant.parse("2027-02-21T02:30:00Z"));
    daily.runThrough(LocalDate.parse("2027-02-17"));
    clock.set(Instant.parse("2027-02-21T02:40:00Z"));
    daily.runLate();
    assertThat(dailyDeposit(sun.id(), "2027-02-19")).as("02-19 的迟到事件没被水位越过").isEqualByComparingTo("70.00");
  }

  @Test
  @DisplayName("业绩看板要 XS-01：没有的 403；日期格式不对、选今天以后 400")
  void 权限和参数() throws Exception {
    clock.set(Instant.parse("2027-03-03T06:00:00Z"));
    Cookie fn = login(staff("fn", "财务看业绩"), OFFICE_IP);
    getAs("/api/admin/perf/board", OFFICE_IP, fn).andExpect(status().isForbidden());
    Cookie sl = login(staff("sl", "销售看业绩"), OFFICE_IP);
    getAs("/api/admin/perf/board?day=2027-3-3", OFFICE_IP, sl).andExpect(jsonPath("$.code").value("DAY_INVALID"));
    getAs("/api/admin/perf/board?day=2027-03-04", OFFICE_IP, sl).andExpect(jsonPath("$.code").value("DAY_INVALID"));
  }
}
