package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.common.trace.CallOrigin;
import app.crm.nightly.api.NightlyOps;
import app.crm.nightly.api.NightlyOps.StepState;
import app.crm.rebate.api.SettlementOps;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * 第 6 批 B6-1 夜间任务链（技术方案 7.2、13.9；任务书 -2 必测 1～4）。造数沿用契约 E / F（{@link CommissionCalcContractSupport}）：
 * budi 两笔 1.00 手 → C 12.00 / B 6.00 / A 2.00。链的第 ①、② 步就是 B5-3 的补拉、日结，这里核对的是"接力、不重做、一把锁、提醒去重"，
 * 每条都看真结果（日结单、钱包、资金单、提醒行、发件箱），不只看步骤状态。并发用闸门（另一条连接拿住这一天的锁行，轮询 data_lock_waits），不靠睡。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b61-nightly"})
@ActiveProfiles("test")
@Import({CommissionCalcContractSupport.Config.class, NightlyChainTest.HookConfig.class, NightlyChainTest.MonitorConfig.class})
class NightlyChainTest extends CommissionCalcContractSupport {
  @Autowired
  NightlyOps nightly;
  @Autowired
  SettlementOps settle;
  @Autowired
  StepHook stepHook;
  @Autowired
  Environment env;
  @Autowired
  CountingMonitor monitor;
  @Autowired
  app.crm.funds.api.FundsHealth funds;

  static final class StepHook implements NightlyOps.StepHook {
    volatile BiConsumer<LocalDate, Integer> action = (d, s) -> {};

    @Override
    public void beforeStep(LocalDate day, int step) {
      action.accept(day, step);
    }
  }

  @TestConfiguration
  static class HookConfig {
    @Bean
    StepHook nightlyStepHook() {
      return new StepHook();
    }
  }

  /** 数第 ④ 步报了几次心跳、能让心跳抛错；其余照真的 MonitorImpl 做（不用 @MockitoSpyBean：另起上下文、多一个连接池，见 CustomerNoClashTest） */
  static final class CountingMonitor implements app.crm.monitor.api.Monitor {
    final app.crm.monitor.api.Monitor real;
    final java.util.concurrent.atomic.AtomicInteger heartbeats = new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
    volatile boolean heartbeatThrows;

    CountingMonitor(app.crm.monitor.api.Monitor real) {
      this.real = real;
    }

    @Override
    public boolean disk(String path, int usedPercent) {
      return real.disk(path, usedPercent);
    }

    @Override
    public Heartbeat heartbeat(LocalDate serverDay) {
      heartbeats.incrementAndGet();
      if (heartbeatThrows) throw new IllegalStateException("模拟：心跳出错");
      return real.heartbeat(serverDay);
    }

    @Override
    public Checks nightlyChecks(LocalDate serverDay) {
      checks.incrementAndGet();
      return real.nightlyChecks(serverDay);
    }

    @Override
    public boolean serverAlert(String kind, String object, String titleZh, String detail) {
      return real.serverAlert(kind, object, titleZh, detail);
    }
  }

  @TestConfiguration
  static class MonitorConfig {
    @Bean
    @org.springframework.context.annotation.Primary
    CountingMonitor countingMonitor(@org.springframework.beans.factory.annotation.Qualifier("monitorImpl") app.crm.monitor.api.Monitor real) {
      return new CountingMonitor(real);
    }
  }

  /** 和契约 F（3～42 年）错开：本类往后挪 45～84 年，仍在 1～2 月；本机库复用时上一次运行留下的这几天先清掉 */
  static final int YEARS = 45 + (int) (SEQ.get() / 1000 % 40);

  LocalDate day;
  final ExecutorService pool = Executors.newFixedThreadPool(2);

  @BeforeEach
  void setDay() {
    now = BASE.atZone(ZoneOffset.UTC).plusYears(YEARS).toInstant().plus(Duration.ofDays(DAY.getAndAdd(4)));
    clock.set(now);
    fixture.cursorAt(now.minus(Duration.ofMinutes(30)));
    day = ServerTime.serverDay(now);
    stepHook.action = (d, s) -> {};
    monitor.heartbeats.set(0);
    monitor.checks.set(0);
    monitor.heartbeatThrows = false;
    clearDays(day.minusDays(1), day.plusDays(4));
  }

  @AfterEach
  void stop() {
    stepHook.action = (d, s) -> {};
    pool.shutdownNow();
    // 本类的提醒发给安全类收件人（alert1、alert2）：别留在发件箱里，免得别的上下文里数安全类邮件的用例 flush 时多数到（同 ClockAlertsDbTest）
    jdbc.update("DELETE FROM mail_outbox WHERE kind IN ('NIGHTLY_ALERT', 'MONITOR_ALERT') AND status = 'PENDING'");
    monitor.heartbeatThrows = false;
    clearDays(day.minusDays(1), day.plusDays(4));
  }

  /** 用迁移账号删这几天的日闸、补拉、明细和链的记录（运行账号没有 DELETE） */
  void clearDays(LocalDate from, LocalDate to) {
    try (Connection c = connect()) {
      for (String t : List.of("day_gate", "settle_run", "refill_seen", "commission_item", "nightly_run", "nightly_day", "nightly_alert", "recon_batch", "recon_diff")) {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + t + " WHERE " + ("commission_item".equals(t) ? "settle_day" : "server_day") + " BETWEEN ? AND ?")) {
          ps.setDate(1, Date.valueOf(from));
          ps.setDate(2, Date.valueOf(to));
          ps.executeUpdate();
        }
      }
      // 第 ④ ⑤ 步的监控提醒（库里别的用例留下对不上的钱包时也会有）和"每天一次"的名额：按这几天的键删
      for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
        for (String type : List.of("MON_HEARTBEAT", "MON_WALLET", "MON_RECHECK")) {
          try (PreparedStatement ps = c.prepareStatement("DELETE FROM mt_alert WHERE open_key = ?")) {
            ps.setString(1, "MON:" + type + ":" + d);
            ps.executeUpdate();
          }
          try (PreparedStatement ps = c.prepareStatement("DELETE FROM monitor_count WHERE kind = ?")) {
            ps.setString(1, "GATE:" + type + ":" + d);
            ps.executeUpdate();
          }
        }
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  Connection connect() throws SQLException {
    return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
  }

  void at(LocalDate d, int h, int m) {
    clock.set(ServerTime.toUtc(d.atTime(h, m), ServerTime.Pass.FIRST));
  }

  void twoDeals() {
    out(w.budi, now.minusSeconds(400), w.eur, 10_000);
    out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(app.crm.rebate.api.CommissionCalcOps.Outcome.DONE);
  }

  BigDecimal walletC() {
    List<BigDecimal> r = jdbc.queryForList("SELECT balance FROM wallet WHERE customer_id = ? AND kind = 'COMMISSION'", BigDecimal.class, w.cCust);
    return r.isEmpty() ? new BigDecimal("0.00") : r.get(0);
  }

  int count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Integer.class, args);
  }

  StepState step(int n) {
    return nightly.status(day).steps().get(n - 1);
  }

  /** 每一步 "状态×次数"，没开始的是 "-" */
  List<String> chain() {
    return nightly.status(day).steps().stream().map(s -> s.status() == null ? "-" : s.status() + "×" + s.attempt()).toList();
  }

  int alerts(String kind) {
    return count("SELECT COUNT(*) FROM nightly_alert WHERE server_day = ? AND kind = ?", Date.valueOf(day), kind);
  }

  /** 发件箱里这一天的夜间链提醒（发给提醒邮箱"MT5 异常"类 + SECURITY_ALERT_EMAILS，测试 profile 里是 alert1、alert2） */
  int mails(String like) {
    return count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'NIGHTLY_ALERT' AND subject LIKE ?", "%" + day + "%" + like + "%");
  }

  // ------------------------------------------------------------------ 主流程

  @Test
  @DisplayName("B7-2 恢复数据待确认：00:20 到了夜间链也不启动（不补拉、不日结、佣金钱包不入账）；闸门关了下一轮照常跑")
  void restorePendingNoStart() {
    twoDeals();
    at(day.plusDays(1), 0, 20);
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 1, UTC_TIMESTAMP(3))");
    try {
      assertThat(nightly.tick()).doesNotContain(day);
      assertThat(nightly.runDay(day)).isFalse();
      assertThat(chain()).containsOnly("-");
      assertThat(settle.of(w.c, day)).isEmpty();
      assertThat(walletC()).isEqualByComparingTo("0.00");
    } finally {
      jdbc.update("DELETE FROM restore_state");
    }
    assertThat(nightly.tick()).contains(day);
    assertThat(walletC()).isEqualByComparingTo("12.00");
  }

  @Test
  @DisplayName("主流程：00:19 不开始；00:20 一轮 ①补拉 → ②日结（C 12.00 入账一次）→ ③对账（MT5 两笔都一致）→ ④业绩（报外部心跳）→ ⑤核对（钱包、重算，只比不改）；再来一轮什么都不重做")
  void mainFlow() {
    twoDeals();
    at(day.plusDays(1), 0, 19);
    assertThat(nightly.tick()).doesNotContain(day);
    assertThat(chain()).containsOnly("-");
    assertThat(settle.of(w.c, day)).isEmpty();

    at(day.plusDays(1), 0, 20);
    assertThat(nightly.tick()).contains(day);
    assertThat(chain()).containsExactly("DONE×1", "DONE×1", "DONE×1", "DONE×1", "DONE×1");
    assertThat(step(2).detail()).isEqualTo("新出日结单 3 张，迟到成交 0 笔");
    assertThat(step(3).detail()).startsWith("MT5：一致 2、差异 0；TopUP 入金：覆盖 0 / ")
        .matches("^.* 个客户、一致 0、差异 0；TopUP 出金：覆盖 0 / \\d+ 张、一致 0、差异 0$");
    assertThat(nightly.status(day).running()).as("做完放锁").isFalse();
    // 真结果：日结单、钱包、资金单、闸
    assertThat(settle.of(w.c, day).orElseThrow().amount()).isEqualByComparingTo("12.00");
    assertThat(walletC()).isEqualByComparingTo("12.00");
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_IN'", w.cCust)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM day_gate WHERE server_day = ?", String.class, Date.valueOf(day))).isEqualTo("CLOSED");

    // 下一分钟再来一轮（定时器 00:20 也到了）：已完成的不重做
    at(day.plusDays(1), 0, 21);
    assertThat(nightly.runDay(day)).isTrue();
    assertThat(chain()).containsExactly("DONE×1", "DONE×1", "DONE×1", "DONE×1", "DONE×1");
    assertThat(walletC()).isEqualByComparingTo("12.00");
    assertThat(alerts("FAILED") + alerts("OVERDUE")).isZero();
  }

  @Test
  @DisplayName("#113 跟进（B6-7 接链）：④ 做完报一次外部心跳（再来一轮不再报）；⑤ 真跑钱包核对 + 重算对比：C 的佣金钱包被改成 13.00（流水 12.00）→ 一条高级提醒发安全类、不自动改；rerun --from 5 不重复提醒不重发信；心跳抛错不挡链")
  void step4HeartbeatAndStep5Checks() throws Exception {
    twoDeals();
    // ⑤ 开始前把 C 的佣金钱包改成和流水对不上（用迁移账号直接改；用例最后改回）
    stepHook.action = (d, s) -> {
      if (s == 5) tamperC("13.00");
    };
    try {
      at(day.plusDays(1), 0, 20);
      assertThat(nightly.tick()).contains(day);
      assertThat(chain()).containsExactly("DONE×1", "DONE×1", "DONE×1", "DONE×1", "DONE×1");
      assertThat(monitor.heartbeats.get()).as("④ 做完报一次").isEqualTo(1);
      assertThat(step(4).detail()).contains("外部心跳没配");
      assertThat(monitor.checks.get()).isEqualTo(1);
      assertThat(step(5).detail()).contains("不一致").contains("佣金重算");
      assertThat(walletC()).as("只比不改").isEqualByComparingTo("13.00");
      String key = "MON:MON_WALLET:" + day;
      long walletId = jdbc.queryForObject("SELECT id FROM wallet WHERE customer_id = ? AND kind = 'COMMISSION'", Long.class, w.cCust);
      assertThat(jdbc.queryForList("SELECT level FROM mt_alert WHERE open_key = ?", String.class, key)).containsExactly("HIGH");
      // 整套跑时库里别的用例也留下对不上的钱包，提醒正文只列前 6 条：C 这一处用 checkCustomer 核对，第 ⑤ 步的数和全库核对一致
      var mine = funds.checkCustomer(w.cCust);
      assertThat(mine.mismatchCount()).isEqualTo(1);
      assertThat(mine.mismatches().get(0).walletId()).isEqualTo(walletId);
      assertThat(step(5).detail()).contains("不一致 " + funds.checkWallets().mismatchCount() + " 处");
      int walletMails = count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND subject LIKE ?", "%钱包核对不一致%" + day + "%");
      assertThat(walletMails).as("安全类两个地址各一封").isEqualTo(2);

      // 再来一轮：全做完了，不再报心跳、不再核对
      at(day.plusDays(1), 0, 21);
      assertThat(nightly.runDay(day)).isTrue();
      assertThat(monitor.heartbeats.get()).isEqualTo(1);
      assertThat(monitor.checks.get()).isEqualTo(1);

      // rerun --from 5：⑤ 再跑一次，同一服务器日不重复提醒、不重发信（确认过也一样）
      jdbc.update("UPDATE mt_alert SET status = 'ACK', ack_by = 1 WHERE open_key = ?", key);
      at(day.plusDays(1), 2, 0);
      nightly.rerun(day, 5, "张三", Map.of());
      assertThat(nightly.tick()).contains(day);
      assertThat(chain()).containsExactly("DONE×1", "DONE×1", "DONE×1", "DONE×1", "DONE×2");
      assertThat(monitor.checks.get()).isEqualTo(2);
      assertThat(monitor.heartbeats.get()).as("只重跑 ⑤，不再报心跳").isEqualTo(1);
      assertThat(count("SELECT COUNT(*) FROM mt_alert WHERE open_key = ?", key)).isEqualTo(1);
      assertThat(count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND subject LIKE ?", "%钱包核对不一致%" + day + "%")).isEqualTo(walletMails);

      // 心跳抛错不挡链：rerun --from 4 → ④ 完成（写明出错）、⑤ 接着做完
      tamperC("12.00");
      monitor.heartbeatThrows = true;
      nightly.rerun(day, 4, "张三", Map.of());
      assertThat(nightly.tick()).contains(day);
      assertThat(chain()).containsExactly("DONE×1", "DONE×1", "DONE×1", "DONE×2", "DONE×3");
      assertThat(step(4).detail()).contains("外部心跳出错（不挡链）");
      assertThat(monitor.heartbeats.get()).isEqualTo(2);
      assertThat(alerts("FAILED")).isZero();
    } finally {
      stepHook.action = (d, s) -> {};
      tamperC("12.00");
    }
  }

  /** 用迁移账号把 C 的佣金钱包余额直接改掉（模拟有人绕过流水改了余额） */
  void tamperC(String balance) {
    try (Connection c = connect(); PreparedStatement ps = c.prepareStatement("UPDATE wallet SET balance = ? WHERE customer_id = ? AND kind = 'COMMISSION'")) {
      ps.setBigDecimal(1, new BigDecimal(balance));
      ps.setLong(2, w.cCust);
      ps.executeUpdate();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  @DisplayName("定时器拉起（kick）在调度线程上跑、来源是后台任务（调 MT5 带 X-Crm-Origin: job），请求线程上为空")
  void kickRunsAsJob() throws Exception {
    twoDeals();
    at(day.plusDays(1), 0, 20);
    CompletableFuture<String> origin = new CompletableFuture<>();
    stepHook.action = (d, s) -> {
      if (d.equals(day) && s == 1) origin.complete(String.valueOf(CallOrigin.current()));
    };
    assertThat(CallOrigin.current()).isNull();
    var run = nightly.kick();
    assertThat(origin.get(30, TimeUnit.SECONDS)).isEqualTo(CallOrigin.JOB);
    run.get(30, TimeUnit.SECONDS);
    assertThat(chain()).containsExactly("DONE×1", "DONE×1", "DONE×1", "DONE×1", "DONE×1");
    assertThat(walletC()).isEqualByComparingTo("12.00");
  }

  // ------------------------------------------------------------------ 必测 1：失败 → 修好 → --from 3

  @Test
  @DisplayName("必测 1：第 ③ 步失败 → 停在 ③（④⑤ 没开始）、一封高级提醒；下一轮不自动重试；修好后 rerun --from 3 → ③④ 接着跑，①② 不重做、C 不重复入账、提醒不重发、审计一条")
  void failThenRerunFrom3() throws Exception {
    twoDeals();
    at(day.plusDays(1), 0, 20);
    stepHook.action = (d, s) -> {
      if (d.equals(day) && s == 3) throw new IllegalStateException("模拟：对账方连不上");
    };
    assertThat(nightly.runDay(day)).isTrue();
    assertThat(chain()).containsExactly("DONE×1", "DONE×1", "FAILED×1", "-", "-");
    assertThat(step(3).error()).contains("模拟：对账方连不上");
    assertThat(walletC()).isEqualByComparingTo("12.00");
    assertThat(alerts("FAILED")).isEqualTo(1);
    // 发给提醒邮箱"MT5 异常"类 + 安全类收件人（测试 profile 的 alert1、alert2；库里别的用例可能留了 MT5 类收件人，所以 ≥ 2）
    int failMails = mails("第 3 步");
    assertThat(failMails).isGreaterThanOrEqualTo(2);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'NIGHTLY_ALERT' AND to_addr = 'alert1@example.test' AND subject LIKE ?", "%" + day + "%第 3 步%")).isEqualTo(1);

    // 下一轮：失败的不自动重试、不重发提醒
    at(day.plusDays(1), 0, 21);
    assertThat(nightly.runDay(day)).isTrue();
    assertThat(chain()).containsExactly("DONE×1", "DONE×1", "FAILED×1", "-", "-");
    assertThat(alerts("FAILED")).isEqualTo(1);

    // 前面没完成不能从后面重跑；D 日没过完不能重跑；--from 只能 1～5
    assertThatThrownBy(() -> nightly.rerun(day, 4, "张三", Map.of())).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("NIGHTLY_EARLIER_NOT_DONE"));
    assertThatThrownBy(() -> nightly.rerun(day.plusDays(1), 1, "张三", Map.of())).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("NIGHTLY_NOT_DUE"));
    assertThatThrownBy(() -> nightly.rerun(day, 0, "张三", Map.of())).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("NIGHTLY_BAD_STEP"));
    assertThatThrownBy(() -> nightly.rerun(day, 6, "张三", Map.of())).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("NIGHTLY_BAD_STEP"));

    // 修好 → 重跑
    stepHook.action = (d, s) -> {};
    at(day.plusDays(1), 2, 0);
    var st = nightly.rerun(day, 3, "张三", Map.of("login", "amos"));
    assertThat(st.steps().stream().map(StepState::status).toList()).containsExactly("DONE", "DONE", "PENDING", null, null);
    // 重跑之后由调用方拉起一轮（接口里是 kick；没拉起，下一分钟的 tick 也会接着跑等着跑的天）
    assertThat(nightly.tick()).contains(day);
    assertThat(chain()).containsExactly("DONE×1", "DONE×1", "DONE×2", "DONE×1", "DONE×1");
    assertThat(step(3).operator()).isEqualTo("张三");
    assertThat(step(1).operator()).as("前面的步骤不动").isNull();
    // 真结果：C 只入账一次、日结单一张；提醒没重发
    assertThat(walletC()).isEqualByComparingTo("12.00");
    assertThat(count("SELECT COUNT(*) FROM settlement WHERE ib_id = ? AND server_day = ?", w.c, Date.valueOf(day))).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_IN'", w.cCust)).isEqualTo(1);
    assertThat(alerts("FAILED")).isEqualTo(1);
    assertThat(mails("第 3 步")).isEqualTo(failMails);
    // 审计一条：经办人、前后
    var a = jdbc.queryForList("SELECT actor_type, actor_name, before_json, after_json FROM audit_log WHERE object_type = 'nightly_run' AND object_id = ? AND action = '夜间任务链·重跑'",
        day.toString());
    assertThat(a).hasSize(1);
    assertThat(a.get(0)).containsEntry("actor_type", "SERVER_CMD").containsEntry("actor_name", "张三");
    assertThat(String.valueOf(a.get(0).get("before_json")).replace(" ", "")).contains("\"3\":\"FAILED\"").contains("\"4\":\"未开始\"");
    assertThat(String.valueOf(a.get(0).get("after_json")).replace(" ", "")).contains("\"from\":3");
  }

  // ------------------------------------------------------------------ 必测 2：两个同时启动只跑一条

  @Test
  @DisplayName("必测 2：定时器和 crm-app 同时启动同一天（闸门：另一条连接拿住这一天的锁行，data_lock_waits 看到两个都在等再放开）→ 一个拿到锁跑、另一个什么都不做；每一步只做一次，C 入账一次")
  void doubleStartRunsOnce() throws Exception {
    twoDeals();
    at(day.plusDays(1), 0, 20);
    jdbc.update("INSERT INTO nightly_day (server_day, started_utc) VALUES (?, UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE server_day = server_day", Date.valueOf(day));
    CountDownLatch inStep1 = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    stepHook.action = (d, s) -> {
      if (!d.equals(day) || s != 1) return;
      inStep1.countDown();
      try {
        if (!release.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("闸门 30 秒没放开");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    };
    Future<Boolean> a;
    Future<Boolean> b;
    try (Connection gate = connect()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("SELECT server_day FROM nightly_day WHERE server_day = ? FOR UPDATE")) {
        ps.setDate(1, Date.valueOf(day));
        ps.executeQuery().close();
      }
      a = pool.submit(() -> nightly.runDay(day));
      b = pool.submit(() -> nightly.runDay(day));
      awaitLockWaits(2, a, b);
      gate.commit();
    }
    // 拿到锁的那个停在第 ① 步里；另一个拿不到锁，马上回 false
    assertThat(inStep1.await(20, TimeUnit.SECONDS)).isTrue();
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (!a.isDone() && !b.isDone()) {
      if (System.nanoTime() > end) throw new AssertionError("20 秒内两个都没回来：拿不到锁的那个没有直接返回（锁没起作用）");
      Thread.sleep(20);
    }
    Future<Boolean> loser = a.isDone() ? a : b;
    Future<Boolean> winner = loser == a ? b : a;
    assertThat(loser.get()).as("拿不到锁的那个").isFalse();
    assertThat(nightly.status(day).running()).isTrue();
    release.countDown();
    assertThat(winner.get(30, TimeUnit.SECONDS)).isTrue();
    assertThat(chain()).containsExactly("DONE×1", "DONE×1", "DONE×1", "DONE×1", "DONE×1");
    assertThat(walletC()).isEqualByComparingTo("12.00");
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_IN'", w.cCust)).isEqualTo(1);
    assertThat(nightly.status(day).running()).isFalse();
  }

  /** 等到至少 n 个事务在等行锁（performance_schema.data_lock_waits；对方先做完了就失败——说明它没排上队） */
  void awaitLockWaits(int n, Future<?>... tasks) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    try (Connection c = connect()) {
      while (true) {
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits");
            ResultSet rs = ps.executeQuery()) {
          rs.next();
          if (rs.getLong(1) >= n) return;
        }
        for (Future<?> t : tasks) if (t.isDone()) throw new AssertionError("有一个没在锁行上排队就做完了：" + t.get());
        if (System.nanoTime() > end) throw new AssertionError("20 秒内没有 " + n + " 个事务在等锁");
        Thread.sleep(20);
      }
    }
  }

  // ------------------------------------------------------------------ 必测 3、4：前一步没完成后面不开始；01:00 提醒一次

  @Test
  @DisplayName("必测 3、4：时钟告警暂停算佣，第 ① 步一直在等 → ②③④ 都不开始、不结不入账；服务器 01:00 第 ④ 步没完成 → 一封高级提醒，再判一次不重发；恢复后接着做完")
  void waitsAndOverdueOnce() throws Exception {
    twoDeals();
    at(day.plusDays(1), 0, 20);
    clockSample(120_000);
    assertThat(nightly.runDay(day)).isTrue();
    assertThat(chain()).containsExactly("RUNNING×1", "-", "-", "-", "-");
    assertThat(step(1).detail()).contains("时钟告警");
    at(day.plusDays(1), 0, 40);
    clockSample(120_000);
    assertThat(nightly.runDay(day)).isTrue();
    assertThat(chain()).as("每分钟接着做第 ① 步，后面的不开始").containsExactly("RUNNING×2", "-", "-", "-", "-");
    assertThat(settle.of(w.c, day)).isEmpty();
    assertThat(walletC()).isEqualByComparingTo("0.00");
    assertThat(alerts("OVERDUE")).isZero();

    // 01:00：第 ④ 步没完成 → 一封提醒（tick 判）；01:05 再判不重发
    at(day.plusDays(1), 1, 0);
    clockSample(120_000);
    nightly.tick();
    assertThat(alerts("OVERDUE")).isEqualTo(1);
    int overdueMails = mails("01:00");
    assertThat(overdueMails).isGreaterThanOrEqualTo(2);
    at(day.plusDays(1), 1, 5);
    clockSample(120_000);
    nightly.tick();
    assertThat(alerts("OVERDUE")).isEqualTo(1);
    assertThat(mails("01:00")).isEqualTo(overdueMails);
    assertThat(chain().get(1)).isEqualTo("-");

    // 时钟恢复 → 下一轮接着做完
    jdbc.update("DELETE FROM clock_sample");
    clockSample(0);
    at(day.plusDays(1), 1, 6);
    assertThat(nightly.runDay(day)).isTrue();
    assertThat(chain()).containsExactly("DONE×5", "DONE×1", "DONE×1", "DONE×1", "DONE×1");
    assertThat(walletC()).isEqualByComparingTo("12.00");
  }
}
