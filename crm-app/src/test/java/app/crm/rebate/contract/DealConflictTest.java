package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * crm-deal-conflict#1：拉成交时遇到 deal_copy 里已有的 deal 号——内容相同（重叠窗口的正常重复）照旧跳过、不报；内容不同（登录号、时间、类型、成交量
 * 任一不同）副本不改、不入库、不算佣，记一条对账差异 DEAL_CONFLICT（两边内容写进说明）+ 一条高级提醒，同一份冲突只一条；并发插同号也一样。
 * crm-deal-conflict#2（#228 审查）：提醒写不上差异也回滚、下一轮补发（🟡1）；标已处理后 MT5 又给了另一份内容，新记一条再提醒（🟡2）。
 * 排信用 {@link MockitoSpyBean}，本来就另用一个令牌文件、另起上下文。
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
  @MockitoSpyBean
  app.crm.notify.api.TemplateMailer mailer;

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
      jdbc.update("DELETE FROM recon_diff WHERE diff_type = 'DEAL_CONFLICT' AND (ref_no = ? OR ref_no LIKE ?)", String.valueOf(d), d + "#%");
      jdbc.update("DELETE FROM mt_alert WHERE open_key = ? OR open_key LIKE ?", "DEALCONF:" + d, "DEALCONF:" + d + "#%");
      jdbc.update("DELETE FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND (subject LIKE ? OR subject LIKE ?)", "%同一 deal 号内容不同：" + d,
          "%同一 deal 号内容不同：" + d + "#%");
    }
    jdbc.update("DELETE FROM mt_alert WHERE category = 'DEAL_CONFLICT' AND created_at >= ? AND created_at < ?", java.time.LocalDateTime.ofInstant(now, java.time.ZoneOffset.UTC),
        java.time.LocalDateTime.ofInstant(now.plus(java.time.Duration.ofDays(1)), java.time.ZoneOffset.UTC));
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

  /** 这个 deal 号的全部冲突差异（第 1 份关联号 = deal 号，以后 deal号#2…）：关联号 状态 次数 MT5 这次的成交量 */
  List<String> allDiffs(long deal) {
    return jdbc.queryForList("SELECT CONCAT(ref_no, ' ', status, ' ', seen_count, ' ', party_volume_raw) FROM recon_diff WHERE diff_type = 'DEAL_CONFLICT'"
        + " AND (ref_no = ? OR ref_no LIKE ?) ORDER BY id", String.class, String.valueOf(deal), deal + "#%");
  }

  /** 这个 deal 号的全部冲突提醒：open_key 级别 */
  List<String> allAlerts(long deal) {
    return jdbc.queryForList("SELECT CONCAT(open_key, ' ', level) FROM mt_alert WHERE open_key = ? OR open_key LIKE ? ORDER BY id", String.class,
        "DEALCONF:" + deal, "DEALCONF:" + deal + "#%");
  }

  /** 这个用例这一天里写的全部"同一 deal 号内容不同"提醒（不管 open_key：挡住"没新记也去提醒"一类写到别的键上的） */
  long conflictAlertsToday() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = 'DEAL_CONFLICT' AND created_at >= ? AND created_at < ?", Long.class,
        java.time.LocalDateTime.ofInstant(now, java.time.ZoneOffset.UTC), java.time.LocalDateTime.ofInstant(now.plus(java.time.Duration.ofDays(1)), java.time.ZoneOffset.UTC));
  }

  /** 拉一轮，游标退回去让窗口一定盖到这几笔 */
  void roundAgain(int minutes) {
    clock.set(now.plusSeconds(minutes * 60L));
    fixture.cursorAt(now.minus(java.time.Duration.ofMinutes(30)));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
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
    assertThat(conflictAlertsToday()).isZero();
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
    assertThat(conflictAlertsToday()).as("别的键上也没有").isEqualTo(1);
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

  @Test
  @DisplayName("crm-deal-conflict#2（#228 审查 🟡1）：提醒排信失败一次 → 差异也不留（同一事务回滚）、副本不动；下一轮再见到补记差异、补发提醒和信")
  void alertFailureIsRetriedNextRound() {
    var d = out(budi, now.minusSeconds(300), 10_000);
    mine.add(d.deal());
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    String before = copy(d.deal());
    mt5.replace(new CommissionCalcMt5Fake.Deal(d.deal(), sari, d.time(), d.action(), d.entry(), d.symbol(), d.volume(), d.volumeClosed()));
    doThrow(new org.springframework.dao.DataAccessResourceFailureException("发件箱写失败（测试注入）")).doCallRealMethod().when(mailer)
        .alertList(eq(app.crm.notify.api.TemplateKey.MONITOR_ALERT), any(), any());
    roundAgain(5);
    assertThat(diffs(d.deal())).as("提醒没写上，差异一起回滚").isEmpty();
    assertThat(alerts(d.deal())).isEmpty();
    assertThat(mails(d.deal())).isZero();
    assertThat(copy(d.deal())).as("副本不动").isEqualTo(before);
    assertThat(calcRows(d.deal())).isEqualTo(1);

    roundAgain(10);
    assertThat(allDiffs(d.deal())).containsExactly(d.deal() + " OPEN 1 " + d.volume());
    assertThat(allAlerts(d.deal())).containsExactly("DEALCONF:" + d.deal() + " HIGH");
    assertThat(mails(d.deal())).as("补发了信").isEqualTo(1);
    assertThat(copy(d.deal())).isEqualTo(before);
  }

  @Test
  @DisplayName("crm-deal-conflict#2（#228 审查 🟡2）：标已处理后同一份冲突再出现只加次数、不提醒；MT5 又给了另一份内容 → 新记一条（deal号#2，待处理）、再提醒一次；"
      + "又变回上一份以前的内容也算和上次不同（#3）")
  void newContentAfterDoneIsRaisedAgain() {
    var d = out(budi, now.minusSeconds(300), 10_000);
    mine.add(d.deal());
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    var b = new CommissionCalcMt5Fake.Deal(d.deal(), sari, d.time(), d.action(), d.entry(), d.symbol(), d.volume(), d.volumeClosed());
    mt5.replace(b);
    roundAgain(5);
    assertThat(allDiffs(d.deal())).containsExactly(d.deal() + " OPEN 1 10000");
    jdbc.update("UPDATE recon_diff SET status = 'DONE', handle_method = 'CLOSE' WHERE diff_type = 'DEAL_CONFLICT' AND ref_no = ?", String.valueOf(d.deal()));
    jdbc.update("UPDATE mt_alert SET status = 'IGNORED' WHERE open_key = ?", "DEALCONF:" + d.deal());

    roundAgain(10);
    assertThat(allDiffs(d.deal())).as("同一份冲突：只加次数").containsExactly(d.deal() + " DONE 2 10000");
    assertThat(allAlerts(d.deal())).hasSize(1);

    mt5.replace(new CommissionCalcMt5Fake.Deal(d.deal(), sari, d.time(), d.action(), d.entry(), d.symbol(), 30_000, 30_000));
    roundAgain(15);
    assertThat(allDiffs(d.deal())).as("另一份内容：已处理的不动，新记一条待处理的").containsExactly(d.deal() + " DONE 2 10000", d.deal() + "#2 OPEN 1 30000");
    assertThat(allAlerts(d.deal())).containsExactly("DEALCONF:" + d.deal() + " HIGH", "DEALCONF:" + d.deal() + "#2 HIGH");
    assertThat(jdbc.queryForObject("SELECT detail FROM recon_diff WHERE diff_type = 'DEAL_CONFLICT' AND ref_no = ?", String.class, d.deal() + "#2"))
        .startsWith("同一 deal 号内容不同（登录号、成交量）").contains("MT5 这次给的（没入库、没算佣）：登录号 " + sari).contains("成交量 30000");
    assertThat(jdbc.queryForObject("SELECT title_zh FROM mt_alert WHERE open_key = ?", String.class, "DEALCONF:" + d.deal() + "#2"))
        .isEqualTo("同一 deal 号内容不同：" + d.deal() + "#2");
    assertThat(copy(d.deal())).as("副本一直不改").startsWith(budi + " 1 10000 ");

    roundAgain(20);
    assertThat(allDiffs(d.deal())).containsExactly(d.deal() + " DONE 2 10000", d.deal() + "#2 OPEN 2 30000");
    assertThat(allAlerts(d.deal())).hasSize(2);

    mt5.replace(b);
    roundAgain(25);
    assertThat(allDiffs(d.deal())).as("和上次记的（#2）不同").containsExactly(d.deal() + " DONE 2 10000", d.deal() + "#2 OPEN 2 30000", d.deal() + "#3 OPEN 1 10000");
    assertThat(allAlerts(d.deal())).hasSize(3);
    assertThat(conflictAlertsToday()).as("别的键上也没有").isEqualTo(3);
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
