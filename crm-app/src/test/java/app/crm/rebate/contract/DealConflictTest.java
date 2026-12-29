package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.time.ServerTime;
import app.crm.rebate.api.CommissionCalcOps.Outcome;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * crm-deal-conflict#1：拉成交时遇到 deal_copy 里已有的 deal 号——内容相同（重叠窗口的正常重复）照旧跳过、不报；内容不同（登录号、时间、类型、成交量
 * 任一不同）副本不改、不入库、不算佣，记一条对账差异 DEAL_CONFLICT（两边内容写进说明）+ 一条高级提醒，同一 deal 号只一条；并发插同号也一样。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-deal-conflict"})
@ActiveProfiles("test")
@Import(CommissionCalcContractSupport.Config.class)
class DealConflictTest {
  /** 和别的算佣类错开的日子（每个用例往后挪一天） */
  static final Instant BASE = Instant.parse("2027-06-07T10:00:00Z");
  static final java.util.concurrent.atomic.AtomicLong DAY = new java.util.concurrent.atomic.AtomicLong();

  @Autowired
  DataSource dataSource;
  @Autowired
  Environment env;
  @Autowired
  app.crm.rebate.api.CommissionCalcOps ops;
  @Autowired
  CommissionCalcFixture fixture;
  @Autowired
  CommissionCalcMt5Fake mt5;
  @Autowired
  app.crm.testsupport.MutableClock clock;
  @Autowired
  org.springframework.jdbc.core.JdbcTemplate jdbc;

  final java.util.List<Long> mine = new java.util.ArrayList<>();
  Instant now;
  /** 这几笔成交的账号 crm 里没有（不建客户：比对 deal 号和账号、客户无关，算佣那步记"没有账号"跳过）；两个登录号 */
  long budi;
  long sari;

  @org.junit.jupiter.api.BeforeEach
  void setUp() {
    jdbc.update("DELETE FROM clock_sample");
    mt5.reset();
    now = BASE.plus(java.time.Duration.ofDays(DAY.incrementAndGet()));
    clock.set(now);
    fixture.cursorAt(now.minus(java.time.Duration.ofMinutes(30)));
    budi = 9_100_000_000L + CommissionCalcContractSupport.next();
    sari = budi + 1;
  }

  CommissionCalcMt5Fake.Deal out(long login, Instant time, long volume) {
    CommissionCalcMt5Fake.Deal d = new CommissionCalcMt5Fake.Deal(CommissionCalcContractSupport.next(), login, time, 1, 1, "DCX", volume, volume);
    mt5.add(d);
    return d;
  }

  String calcStatus(long deal) {
    return jdbc.queryForObject("SELECT calc_status FROM deal_calc WHERE deal = ?", String.class, deal);
  }

  @AfterEach
  void clean() {
    for (Long d : mine) {
      jdbc.update("DELETE FROM recon_diff WHERE diff_type = 'DEAL_CONFLICT' AND ref_no = ?", String.valueOf(d));
      jdbc.update("DELETE FROM mt_alert WHERE open_key = ?", "DEALCONF:" + d);
      jdbc.update("DELETE FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND subject LIKE ?", "%同一 deal 号内容不同：" + d + "%");
    }
  }

  List<Map<String, Object>> diffs(long deal) {
    return jdbc.queryForList("SELECT party, status, login, crm_volume_raw, party_volume_raw, seen_count, server_day, customer_id, detail FROM recon_diff"
        + " WHERE diff_type = 'DEAL_CONFLICT' AND ref_no = ?", String.valueOf(deal));
  }

  List<Map<String, Object>> alerts(long deal) {
    return jdbc.queryForList("SELECT level, category, status, title_zh, body_zh FROM mt_alert WHERE open_key = ?", "DEALCONF:" + deal);
  }

  long mails(long deal) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND to_addr = 'alert1@example.test' AND subject LIKE ?", Long.class,
        "%同一 deal 号内容不同：" + deal + "%");
  }

  String copy(long deal) {
    return jdbc.queryForObject("SELECT CONCAT(login, ' ', action, ' ', volume_raw, ' ', time_server) FROM deal_copy WHERE deal = ?", String.class, deal);
  }

  long calcRows(long deal) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM deal_calc WHERE deal = ?", Long.class, deal);
  }

  @Test
  @DisplayName("crm-deal-conflict#1 重叠窗口再见到同一笔（内容相同）：照旧跳过，不记差异、不提醒、不重复算佣")
  void sameContentOverlapIsSilent() {
    var d = out(budi, now.minusSeconds(300), 10_000);
    mine.add(d.deal());
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    String st = calcStatus(d.deal());
    clock.set(now.plusSeconds(300));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(diffs(d.deal())).isEmpty();
    assertThat(alerts(d.deal())).isEmpty();
    assertThat(calcStatus(d.deal())).as("不重复算").isEqualTo(st);
    assertThat(calcRows(d.deal())).isEqualTo(1);
  }

  @Test
  @DisplayName("crm-deal-conflict#1 同一 deal 号内容不同（登录号、成交量都变了）：副本不改、不入库、不重新算佣；记一条对账差异（两边内容、服务器日 = 副本那笔的）、"
      + "高级提醒一条（MT5 异常 + 安全收件人）；再拉一轮只加差异次数、不再提醒")
  void differentContentRecordsDiffAndAlert() {
    var d = out(budi, now.minusSeconds(300), 10_000);
    mine.add(d.deal());
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    String before = copy(d.deal());
    String st = calcStatus(d.deal());
    // MT5 换了（例如重置后成交号从头数）：同一个号，别的账号、别的成交量
    mt5.replace(new CommissionCalcMt5Fake.Deal(d.deal(), sari, d.time(), d.action(), d.entry(), d.symbol(), 30_000, 30_000));
    clock.set(now.plusSeconds(300));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);

    assertThat(copy(d.deal())).as("副本不改").isEqualTo(before);
    assertThat(calcRows(d.deal())).isEqualTo(1);
    assertThat(calcStatus(d.deal())).as("不重新算").isEqualTo(st);
    List<Map<String, Object>> diffs = diffs(d.deal());
    assertThat(diffs).hasSize(1);
    Map<String, Object> diff = diffs.get(0);
    assertThat(diff).containsEntry("party", "MT5").containsEntry("status", "OPEN");
    assertThat(((Number) diff.get("login")).longValue()).isEqualTo(budi);
    assertThat(((Number) diff.get("crm_volume_raw")).longValue()).isEqualTo(10_000);
    assertThat(((Number) diff.get("party_volume_raw")).longValue()).isEqualTo(30_000);
    assertThat(diff.get("customer_id")).isNull();
    assertThat(diff.get("server_day").toString()).isEqualTo(ServerTime.serverDay(d.time()).toString());
    String wall = ServerTime.fromMt5Seconds(d.serverSeconds()).toString();
    assertThat((String) diff.get("detail")).startsWith("同一 deal 号内容不同（登录号、成交量）")
        .contains("crm 副本（已入库、已按它算佣）：登录号 " + budi + "、MT5 时间 " + wall + "、类型 1、成交量 10000")
        .contains("MT5 这次给的（没入库、没算佣）：登录号 " + sari + "、MT5 时间 " + wall + "、类型 1、成交量 30000");
    List<Map<String, Object>> alerts = alerts(d.deal());
    assertThat(alerts).hasSize(1);
    assertThat(alerts.get(0)).containsEntry("level", "HIGH").containsEntry("category", "DEAL_CONFLICT").containsEntry("status", "OPEN")
        .containsEntry("title_zh", "同一 deal 号内容不同：" + d.deal());
    assertThat((String) alerts.get(0).get("body_zh")).contains("（登录号、成交量）").contains("crm 没有入库这次的、也没有重新算佣");
    assertThat(mails(d.deal())).as("安全收件人有信").isEqualTo(1);

    clock.set(now.plusSeconds(600));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(diffs(d.deal())).hasSize(1);
    assertThat(((Number) diffs(d.deal()).get(0).get("seen_count")).intValue()).as("再见到只加次数").isEqualTo(2);
    assertThat(alerts(d.deal())).hasSize(1);
    assertThat(mails(d.deal())).isEqualTo(1);
    // 提醒处理掉以后再见到也不再提醒（差异那条一直在：同一 deal 号只一条）
    jdbc.update("UPDATE mt_alert SET status = 'IGNORED' WHERE open_key = ?", "DEALCONF:" + d.deal());
    clock.set(now.plusSeconds(900));
    fixture.cursorAt(now.minus(java.time.Duration.ofMinutes(30))); // 游标退回去，这一轮的窗口真的又盖到这笔
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(((Number) diffs(d.deal()).get(0).get("seen_count")).intValue()).as("这一轮真的又见到了").isEqualTo(3);
    assertThat(alerts(d.deal())).hasSize(1);
    assertThat(mails(d.deal())).isEqualTo(1);
  }

  @Test
  @DisplayName("crm-deal-conflict#1 只有类型不同也算：记差异、说明里写\"类型\"")
  void actionOnlyDiffers() {
    var d = out(budi, now.minusSeconds(300), 10_000);
    mine.add(d.deal());
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    mt5.replace(new CommissionCalcMt5Fake.Deal(d.deal(), d.login(), d.time(), 0, d.entry(), d.symbol(), d.volume(), d.volumeClosed()));
    clock.set(now.plusSeconds(300));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat((String) diffs(d.deal()).get(0).get("detail")).startsWith("同一 deal 号内容不同（类型）");
    assertThat(alerts(d.deal())).hasSize(1);
  }

  /** 另一个连接先插同号的副本、不提交；拉取那一轮插同号时被这行锁住，等它提交后撞主键 → 按提交了的那份比 */
  void raceWith(CommissionCalcMt5Fake.Deal held) throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (Connection c = dataSource.getConnection()) {
      c.setAutoCommit(false);
      Instant t = held.time();
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO deal_copy (deal, login, position_id, symbol, action, entry, volume_raw, volume_closed_raw, time_server,"
          + " time_utc, server_offset, server_day, symbol_group, seen_after_mt5_utc, raw_json) VALUES (?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, '', ?, '{}')")) {
        ps.setLong(1, held.deal());
        ps.setLong(2, held.login());
        ps.setString(3, held.symbol());
        ps.setInt(4, held.action());
        ps.setInt(5, held.entry());
        ps.setLong(6, held.volume());
        ps.setLong(7, held.volumeClosed());
        ps.setObject(8, ServerTime.fromMt5Seconds(held.serverSeconds()));
        ps.setObject(9, java.time.LocalDateTime.ofInstant(t, java.time.ZoneOffset.UTC));
        ps.setInt(10, ServerTime.offsetHours(t));
        ps.setObject(11, ServerTime.serverDay(t));
        ps.setObject(12, java.time.LocalDateTime.ofInstant(t, java.time.ZoneOffset.UTC));
        ps.executeUpdate();
      }
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO deal_calc (deal, time_utc, calc_status) VALUES (?, ?, 'NOT_COUNTED')")) {
        ps.setLong(1, held.deal());
        ps.setObject(2, java.time.LocalDateTime.ofInstant(t, java.time.ZoneOffset.UTC));
        ps.executeUpdate();
      }
      Future<Outcome> round = pool.submit(() -> ops.runRound().outcome());
      LockWaits.await(env, "deal_copy", 1, List.of(round));
      assertThat(round.isDone()).as("拉取那一轮真的被同号的行锁住了").isFalse();
      c.commit();
      assertThat(round.get(30, TimeUnit.SECONDS)).isEqualTo(Outcome.DONE);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  @DisplayName("crm-deal-conflict#1 并发同号：别的事务先插了同一个 deal 号、晚一步提交——内容不同 → 记差异、提醒各一条；内容相同 → 不报；两种都只留先提交的那份")
  void concurrentSameNumber() throws Exception {
    // 内容不同：先插的是别的账号
    var d = out(budi, now.minusSeconds(300), 10_000);
    mine.add(d.deal());
    raceWith(new CommissionCalcMt5Fake.Deal(d.deal(), sari, d.time(), d.action(), d.entry(), d.symbol(), d.volume(), d.volumeClosed()));
    assertThat(copy(d.deal())).as("留下的是先提交的那份").startsWith(sari + " ");
    assertThat(calcRows(d.deal())).isEqualTo(1);
    assertThat(diffs(d.deal())).hasSize(1);
    assertThat((String) diffs(d.deal()).get(0).get("detail")).startsWith("同一 deal 号内容不同（登录号）");
    assertThat(alerts(d.deal())).hasSize(1);

    // 内容相同：不报
    clock.set(now.plusSeconds(300));
    var same = out(budi, now.plusSeconds(100), 20_000);
    mine.add(same.deal());
    raceWith(same);
    assertThat(copy(same.deal())).startsWith(budi + " ");
    assertThat(diffs(same.deal())).isEmpty();
    assertThat(alerts(same.deal())).isEmpty();
  }
}
