package app.crm.mtsync;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.mtsync.api.MtDirectory;
import app.crm.mtsync.api.MtSync;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * B2-2 同步与提醒（技术方案 04-2 / 04-3）：
 * 建档不告警、外部改余额立即红、本方操作不告警、黄提醒 1 小时合并、同步失败留 FAILED。
 * 用假 {@link MtDirectory}，真 MySQL，不依赖网关和真实 MT5。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-mt-sync")
@ActiveProfiles("test")
@app.crm.arch.RestoresSharedRows({"mt_group", "mt_symbol"})
class MtSyncDbTest {
  /** 假目录：用例里改 accounts 再同步 */
  static final class FakeDir implements MtDirectory {
    final List<Account> accounts = new ArrayList<>();
    final AtomicBoolean fail = new AtomicBoolean();
    /** 设了就在取账号时停住，直到放行（AC-08-57：手动同步"还在跑"） */
    volatile java.util.concurrent.CountDownLatch hold;
    final java.util.concurrent.CountDownLatch[] entered = {new java.util.concurrent.CountDownLatch(1)};

    @Override
    public List<Group> groups() {
      if (fail.get()) throw new IllegalStateException("网关连不上");
      return List.of(new Group("real\\standard", "USD"), new Group("demo\\standard", "USD"));
    }

    /** crm-proto-gap-2 H16：设了就按它给品种（用例里换品种、改合约大小再同步），没设照原来的两个 */
    volatile List<Symbol> symbolsOverride;

    @Override
    public List<Symbol> symbols() {
      List<Symbol> o = symbolsOverride;
      if (o != null) return o;
      return List.of(new Symbol("EURUSD", "Euro vs US Dollar", "Forex\\Major", 5), new Symbol("XAUUSD", "Gold", "Metals", 2));
    }

    @Override
    public List<Account> accounts() {
      if (fail.get()) throw new IllegalStateException("网关连不上");
      java.util.concurrent.CountDownLatch h = hold;
      if (h != null) {
        entered[0].countDown();
        try {
          h.await(20, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return List.copyOf(accounts);
    }
  }

  /**
   * crm-clock-millis#1：平时和生产一样（{@link app.crm.common.time.ClockConfig#clock()}），用例里可以钉到某个带亚毫秒的时刻，用完放开。
   * 别的用例照常走真实时间。
   */
  static final class PinnableClock extends java.time.Clock {
    final java.time.Clock base = new app.crm.common.time.ClockConfig().clock();
    volatile java.time.Instant pinned;

    @Override
    public java.time.Instant instant() {
      java.time.Instant p = pinned;
      return p != null ? p : base.instant();
    }

    @Override
    public java.time.ZoneId getZone() {
      return java.time.ZoneOffset.UTC;
    }

    @Override
    public java.time.Clock withZone(java.time.ZoneId zone) {
      return this;
    }
  }

  @TestConfiguration
  static class Cfg {
    @Bean
    @Primary
    FakeDir fakeDir() {
      return new FakeDir();
    }

    @Bean
    @Primary
    PinnableClock pinnableClock() {
      return new PinnableClock();
    }
  }

  @Autowired
  MtSync sync;
  @Autowired
  FakeDir dir;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  org.springframework.context.ApplicationContext ctx;
  @Autowired
  PinnableClock clock;

  @BeforeEach
  void clean() {
    jdbc.update("DELETE FROM mt_change");
    jdbc.update("DELETE FROM mt_alert");
    jdbc.update("DELETE FROM mt_account");
    jdbc.update("DELETE FROM mt_sync_run");
    dir.accounts.clear();
    dir.fail.set(false);
    dir.symbolsOverride = null;
    clock.pinned = null;
  }

  @AfterEach
  void cleanAfter() {
    clean();
  }

  private static MtDirectory.Account acc(long login, String group, int lev, String bal) {
    return new MtDirectory.Account(login, group, lev, new BigDecimal(bal), BigDecimal.ZERO, LocalDateTime.of(2026, 12, 1, 0, 0));
  }

  @Test
  @DisplayName("第一次同步只建档：组、品种、账号落库，不把老账号报成新出现")
  void firstSyncSeedsWithoutAlerts() {
    dir.accounts.add(acc(8_100_001L, "real\\standard", 100, "1000.00"));
    dir.accounts.add(acc(8_100_002L, "real\\standard", 200, "2000.00"));
    MtSync.Run r = sync.sync("MANUAL");
    assertThat(r.result()).isEqualTo("OK");
    assertThat(r.accounts()).isEqualTo(2);
    assertThat(r.groups()).isEqualTo(2);
    assertThat(r.symbols()).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_account", Long.class)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_group", Long.class)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_symbol", Long.class)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Long.class)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change", Long.class)).isZero();
    assertThat(jdbc.queryForObject("SELECT result FROM mt_sync_run WHERE id=?", String.class, r.id())).isEqualTo("OK");
  }

  @Test
  @DisplayName("MT5 外部直接改余额：不告警（🔴C 规则：余额走日对账），快照更新")
  void externalBalanceChangeIsHighAlert() {
    dir.accounts.add(acc(8_100_011L, "real\\standard", 100, "1000.00"));
    sync.sync("MANUAL");
    dir.accounts.set(0, acc(8_100_011L, "real\\standard", 100, "1500.00"));
    MtSync.Run r = sync.sync("MANUAL");
    assertThat(r.changes()).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change WHERE login=8100011", Long.class)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Long.class)).isZero();
    assertThat(jdbc.queryForObject("SELECT balance FROM mt_account WHERE login=8100011", BigDecimal.class)).isEqualByComparingTo("1500.00");
  }

  @Test
  @DisplayName("本方改杠杆先记 CRM，同步看到同样变化只认账不告警")
  void localChangeIsAcknowledged() {
    dir.accounts.add(acc(8_100_021L, "real\\standard", 100, "1000.00"));
    sync.sync("MANUAL");
    sync.noteLocalChange("LEVERAGE", 8_100_021L, "leverage", "100", "200", "LEV-261213-000001");
    dir.accounts.set(0, acc(8_100_021L, "real\\standard", 200, "1000.00"));
    MtSync.Run r = sync.sync("MANUAL");
    assertThat(r.changes()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Long.class)).isZero();
    var row = jdbc.queryForMap("SELECT source, status, order_ref FROM mt_change WHERE login=8100021");
    assertThat(row.get("source")).isEqualTo("CRM");
    assertThat(row.get("status")).isEqualTo("ACK");
    assertThat(row.get("order_ref")).isEqualTo("LEV-261213-000001");
  }

  @Test
  @DisplayName("AC-15-52 R-15-08：crm 发 update 的同时比对任务跑到这个账号——在途那一轮 MT5 还是旧值、下一轮已是新值，两轮都不出提醒、不记 MT5 侧修改（source=MT5 的变更、\"记录 MT5 变更\"审计都没有），档案黄条的数据源是空的")
  void inFlightLocalChangeNeverFlagged() {
    dir.accounts.add(acc(8_100_025L, "real\\standard", 100, "1000.00"));
    sync.sync("MANUAL");
    long auditBefore = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action='记录 MT5 变更'", Long.class);
    // crm 已登记本方修改、update 还在路上：这一轮 MT5 里仍是 1:100
    sync.noteLocalChange("LEVERAGE", 8_100_025L, "leverage", "100", "200", "LEV-261216-000052");
    assertThat(sync.sync("MANUAL").changes()).isZero();
    // update 落地后的下一轮：看到 1:200，认成本方修改
    dir.accounts.set(0, acc(8_100_025L, "real\\standard", 200, "1000.00"));
    sync.sync("MANUAL");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Long.class)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change WHERE login=8100025 AND source='MT5'", Long.class)).isZero();
    assertThat(jdbc.queryForObject("SELECT status FROM mt_change WHERE login=8100025 AND source='CRM'", String.class)).isEqualTo("ACK");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action='记录 MT5 变更'", Long.class)).isEqualTo(auditBefore);
  }

  @Test
  @DisplayName("黄提醒 1 小时内同类合并到一条，变更都指向主提醒")
  void mediumAlertsMerge() {
    dir.accounts.add(acc(8_100_031L, "real\\standard", 100, "1000.00"));
    dir.accounts.add(acc(8_100_032L, "real\\standard", 100, "1000.00"));
    sync.sync("MANUAL");
    dir.accounts.set(0, acc(8_100_031L, "real\\standard", 200, "1000.00"));
    dir.accounts.set(1, acc(8_100_032L, "real\\standard", 300, "1000.00"));
    MtSync.Run r = sync.sync("MANUAL");
    assertThat(r.changes()).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE level='MEDIUM'", Long.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change WHERE alert_id = (SELECT id FROM mt_alert)", Long.class)).isEqualTo(2);
  }

  @Test
  @DisplayName("AC-08-04 同步失败：当轮 FAILED、留一句话原因、账号快照不动；后台顶部红条读的\"最近一轮\"是这条失败；恢复后再跑一轮成功，最近一轮变 OK（红条消失，前端见 MtPage.test）")
  void failedSyncLeavesRunAndNoPartialData() {
    dir.accounts.add(acc(8_100_041L, "real\\standard", 100, "1000.00"));
    sync.sync("MANUAL");
    dir.fail.set(true);
    MtSync.Run r = sync.sync("MANUAL");
    assertThat(r.result()).isEqualTo("FAILED");
    assertThat(r.error()).contains("网关连不上");
    assertThat(jdbc.queryForObject("SELECT result FROM mt_sync_run WHERE id=?", String.class, r.id())).isEqualTo("FAILED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_account", Long.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT result FROM mt_sync_run ORDER BY id DESC LIMIT 1", String.class)).as("红条看的最近一轮").isEqualTo("FAILED");
    dir.fail.set(false);
    MtSync.Run ok = sync.sync("SCHEDULE");
    assertThat(ok.result()).isEqualTo("OK");
    assertThat(jdbc.queryForObject("SELECT result FROM mt_sync_run ORDER BY id DESC LIMIT 1", String.class)).as("恢复后最近一轮成功").isEqualTo("OK");
  }

  @Test
  @DisplayName("🟡9：立即同步先返回 RUNNING，不占请求线程")
  void syncAsyncReturnsRunning() {
    app.crm.mtsync.internal.MtSyncService svc = ctx.getBean(app.crm.mtsync.internal.MtSyncService.class);
    MtSync.Run r = svc.syncAsync();
    assertThat(r.result()).isEqualTo("RUNNING");
    assertThat(jdbc.queryForObject("SELECT result FROM mt_sync_run WHERE id=?", String.class, r.id())).isIn("RUNNING", "OK");
    String st = "RUNNING";
    for (int i = 0; i < 100 && "RUNNING".equals(st); i++) {
      try {
        Thread.sleep(100);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
      st = jdbc.queryForObject("SELECT result FROM mt_sync_run WHERE id=?", String.class, r.id());
    }
    assertThat(st).as("后台线程跑完：这一轮 OK（10 秒内）").isEqualTo("OK");
    assertThat(jdbc.queryForObject("SELECT finished_at IS NOT NULL FROM mt_sync_run WHERE id=?", Boolean.class, r.id())).isTrue();
    // 跑完互斥标记复位：再点一次照样能同步
    assertThat(sync.sync("MANUAL").result()).isEqualTo("OK");
  }

  @Test
  @DisplayName("AC-08-57 O1 点了立即同步还在跑，定时任务到点：这一轮跳过，变更记录有一条\"跳过（手动同步进行中）\"（kind SYNC、field schedule、SKIPPED），不会两个同时跑；手动那轮照常跑完")
  void scheduleSkipsWhileManualRuns() throws Exception {
    app.crm.mtsync.internal.MtSyncService svc = ctx.getBean(app.crm.mtsync.internal.MtSyncService.class);
    dir.entered[0] = new java.util.concurrent.CountDownLatch(1);
    dir.hold = new java.util.concurrent.CountDownLatch(1);
    try {
      MtSync.Run manual = svc.syncAsync();
      assertThat(dir.entered[0].await(10, java.util.concurrent.TimeUnit.SECONDS)).as("手动同步已经在取账号").isTrue();
      MtSync.Run sched = sync.sync("SCHEDULE");
      assertThat(sched.result()).isEqualTo("SKIPPED");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_sync_run WHERE trigger_kind='SCHEDULE'", Long.class)).as("定时那轮没开跑").isZero();
      var row = jdbc.queryForMap("SELECT kind, field, after_value, source, status FROM mt_change WHERE kind='SYNC' AND field='schedule'");
      assertThat(row).containsEntry("after_value", "SKIPPED").containsEntry("source", "CRM").containsEntry("status", "ACK");
      dir.hold.countDown();
      String st = "RUNNING";
      for (int i = 0; i < 100 && "RUNNING".equals(st); i++) {
        Thread.sleep(100);
        st = jdbc.queryForObject("SELECT result FROM mt_sync_run WHERE id=?", String.class, manual.id());
      }
      assertThat(st).isEqualTo("OK");
    } finally {
      dir.hold.countDown();
      dir.hold = null;
    }
  }

  @Test
  @DisplayName("🟡9：立即同步落 RUNNING 失败时互斥标记复位（finally），下一次不会一直 409 SYNC_RUNNING")
  void syncAsyncResetsFlagWhenInsertFails() {
    org.springframework.transaction.PlatformTransactionManager txm = ctx.getBean(org.springframework.transaction.PlatformTransactionManager.class);
    java.util.concurrent.atomic.AtomicBoolean broken = new java.util.concurrent.atomic.AtomicBoolean(true);
    JdbcTemplate flaky = new JdbcTemplate(jdbc.getDataSource()) {
      @Override
      public int update(String sql, Object... args) {
        if (broken.get() && sql.startsWith("INSERT INTO mt_sync_run")) throw new org.springframework.dao.TransientDataAccessResourceException("库暂时写不进");
        return super.update(sql, args);
      }
    };
    app.crm.mtsync.internal.MtSyncService svc = new app.crm.mtsync.internal.MtSyncService(flaky, dir, ctx.getBean(app.crm.common.audit.Audit.class),
        java.time.Clock.systemUTC(), txm, ctx.getBean(app.crm.mtsync.internal.GroupSegments.class), ctx.getBean(app.crm.mtsync.api.MtAlerts.class),
        ctx.getBean(app.crm.mtsync.api.GroupCoverage.class), ctx.getBean(app.crm.recon.api.ReconDiffs.class),
        ctx.getBean(app.crm.mtsync.internal.MtBaselineService.class));
    org.assertj.core.api.Assertions.assertThatThrownBy(svc::syncAsync).isInstanceOf(org.springframework.dao.TransientDataAccessResourceException.class);
    // 没复位的话这里是 409 SYNC_RUNNING
    org.assertj.core.api.Assertions.assertThatThrownBy(svc::syncAsync).isInstanceOf(org.springframework.dao.TransientDataAccessResourceException.class);
    broken.set(false);
    assertThat(svc.sync("MANUAL").result()).isEqualTo("OK");
  }

  @Test
  @DisplayName("🔴B：建档按组写我方账号类型码；MT5 后台改组后类型码跟着换（不是我方类型的组 → 空）")
  void typeCodeFollowsGroup() {
    dir.accounts.add(acc(8_100_051L, "real\\standard", 100, "0"));
    sync.sync("MANUAL");
    assertThat(jdbc.queryForObject("SELECT account_type_code FROM mt_account WHERE login=8100051", String.class)).isEqualTo("STANDARD");
    dir.accounts.set(0, acc(8_100_051L, "real\\ecn", 100, "0"));
    sync.sync("MANUAL");
    assertThat(jdbc.queryForObject("SELECT account_type_code FROM mt_account WHERE login=8100051", String.class)).isEqualTo("ECN");
    dir.accounts.set(0, acc(8_100_051L, "demo\\standard", 100, "0"));
    sync.sync("MANUAL");
    assertThat(jdbc.queryForObject("SELECT account_type_code FROM mt_account WHERE login=8100051", String.class)).isNull();
  }

  @Test
  @DisplayName("🟡8：受管 = 在我方类型的组里 或 已在 mt_account 里——老账号被挪到别的组照样比对报黄；不认识又不在受管组的不管")
  void managedFilterKeepsKnownAccounts() {
    dir.accounts.add(acc(8_100_061L, "real\\standard", 100, "0"));
    sync.sync("MANUAL");
    dir.accounts.set(0, acc(8_100_061L, "demo\\standard", 100, "0"));
    dir.accounts.add(acc(8_100_062L, "demo\\standard", 100, "0"));
    MtSync.Run r = sync.sync("MANUAL");
    assertThat(r.changes()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT group_name FROM mt_account WHERE login=8100061", String.class)).isEqualTo("demo\\standard");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change WHERE login=8100061 AND kind='GROUP' AND source='MT5'", Long.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change WHERE login=8100062", Long.class)).as("不受管的新号不记").isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_account WHERE login=8100062", Long.class)).isZero();
  }

  @Test
  @DisplayName("🟡8：受管组里不认识的账号每轮只留一条没处理的 RECON 记录，处理掉以后再出现才再记")
  void reconRowsAreNotDuplicated() {
    dir.accounts.add(acc(8_100_071L, "real\\standard", 100, "0"));
    sync.sync("MANUAL");
    dir.accounts.add(acc(8_100_072L, "real\\standard", 100, "0"));
    sync.sync("MANUAL");
    sync.sync("MANUAL");
    sync.sync("MANUAL");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change WHERE login=8100072 AND source='RECON'", Long.class)).isEqualTo(1);
    jdbc.update("UPDATE mt_change SET status='ACK' WHERE login=8100072");
    sync.sync("MANUAL");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change WHERE login=8100072 AND source='RECON' AND status='NEW'", Long.class)).isEqualTo(1);
  }

  /** 第 6 批 B6-2：用一个自己的时钟另建同步服务，能把两轮放在两个服务器日（证明跨日也只一条靠 open_login 唯一键，不是靠同一天的唯一键） */
  app.crm.mtsync.internal.MtSyncService syncAt(app.crm.testsupport.MutableClock clock) {
    return new app.crm.mtsync.internal.MtSyncService(jdbc, dir, ctx.getBean(app.crm.common.audit.Audit.class), clock,
        ctx.getBean(org.springframework.transaction.PlatformTransactionManager.class), ctx.getBean(app.crm.mtsync.internal.GroupSegments.class),
        ctx.getBean(app.crm.mtsync.api.MtAlerts.class), ctx.getBean(app.crm.mtsync.api.GroupCoverage.class), ctx.getBean(app.crm.recon.api.ReconDiffs.class),
        ctx.getBean(app.crm.mtsync.internal.MtBaselineService.class));
  }

  void clearUnknownDiffs() {
    jdbc.update("DELETE FROM recon_diff WHERE diff_type = 'UNKNOWN_LOGIN' AND login IN (5100999, 7000001)");
  }

  @Test
  @DisplayName("AC-08-06 AC-08-60 B6-2：受管组里 MT5 有、crm 没有的账号 5100999 → 对账差异\"crm 没有这个账号\"1 条、crm 不建档；crm 不管的组 demo\\x 的 7000001 不出差异；"
      + "第二天再跑一轮 5100999 还在 → 仍只 1 条（次数 2）")
  void unknownLoginBecomesOneReconDiff() {
    clearUnknownDiffs();
    try {
      app.crm.testsupport.MutableClock clock = new app.crm.testsupport.MutableClock(java.time.Instant.parse("2031-03-03T10:00:00Z"));
      app.crm.mtsync.internal.MtSyncService svc = syncAt(clock);
      dir.accounts.add(acc(8_100_081L, "real\\standard", 100, "0"));
      svc.sync("MANUAL");
      dir.accounts.add(acc(5_100_999L, "real\\standard", 100, "0"));
      dir.accounts.add(acc(7_000_001L, "demo\\x", 100, "0"));
      assertThat(svc.sync("MANUAL").result()).isEqualTo("OK");
      assertThat(jdbc.queryForList("SELECT CONCAT(party, ' ', diff_type, ' ', ref_no, ' ', login, ' ', status, ' ', server_day, ' ', seen_count) FROM recon_diff"
          + " WHERE login IN (5100999, 7000001)", String.class)).containsExactly("MT5 UNKNOWN_LOGIN 5100999 5100999 OPEN 2031-03-03 1");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_account WHERE login IN (5100999, 7000001)", Long.class)).as("crm 不新建账号").isZero();

      clock.set(java.time.Instant.parse("2031-03-04T10:00:00Z"));
      assertThat(svc.sync("MANUAL").result()).isEqualTo("OK");
      assertThat(jdbc.queryForList("SELECT CONCAT(diff_type, ' ', ref_no, ' ', server_day, ' ', seen_count) FROM recon_diff WHERE login IN (5100999, 7000001)", String.class))
          .as("连续两轮（跨日）只有 1 条").containsExactly("UNKNOWN_LOGIN 5100999 2031-03-03 2");
    } finally {
      clearUnknownDiffs();
    }
  }

  // ------------------------------------------------------------------ crm-mt5-sync-guard#1 拉到的账号数异常 / 个别账号消失

  /** 先成功同步一轮 n 个账号（8_200_000 + i，余额 100 + i），回登录号 */
  private List<Long> seedAccounts(int n) {
    List<Long> logins = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      long l = 8_200_000L + i;
      dir.accounts.add(acc(l, "real\\standard", 100, (100 + i) + ".00"));
      logins.add(l);
    }
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    return logins;
  }

  private long count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Long.class, args);
  }

  private void clearGuardMails() {
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND (subject LIKE '%MT5 同步账号数异常%' OR subject LIKE '%MT5 里找不到%')");
  }

  private long guardMails(String like) {
    return count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND to_addr = 'alert1@example.test' AND subject LIKE ?", "%" + like + "%");
  }

  @Test
  @DisplayName("crm-mt5-sync-guard#1 空列表：crm 有 9 个账号、这轮 MT5 一个都没给 → 这轮\"失败\"、原因\"账号数异常\"（不记成功·账号 0）；余额、组、杠杆一个不改、不记变更；"
      + "9 个都标\"取不到\"；高级提醒 1 条（MT5 异常 + 安全收件人有信）；再空一轮仍只 1 条提醒；MT5 恢复后同步成功、取不到清掉、余额照新值")
  void emptyListIsAnomaly() {
    clearGuardMails();
    try {
      List<Long> logins = seedAccounts(9);
      long changes0 = count("SELECT COUNT(*) FROM mt_change");
      dir.accounts.clear();
      MtSync.Run r = sync.sync("SCHEDULE");
      assertThat(r.result()).isEqualTo("FAILED");
      assertThat(r.error()).startsWith("账号数异常：本轮从 MT5 拉到 0 个账号，crm 里有 9 个").contains("这一轮作废").contains("8200000、8200001");
      assertThat(jdbc.queryForObject("SELECT CONCAT(result, ' ', accounts) FROM mt_sync_run WHERE id=?", String.class, r.id())).isEqualTo("FAILED 0");
      assertThat(count("SELECT COUNT(*) FROM mt_account WHERE balance = 100 + (login - 8200000) AND group_name = 'real\\\\standard' AND leverage = 100")).as("镜像一个不改").isEqualTo(9);
      assertThat(count("SELECT COUNT(*) FROM mt_change")).as("不记变更").isEqualTo(changes0);
      assertThat(count("SELECT COUNT(*) FROM mt_account WHERE missing_since IS NOT NULL")).as("9 个都标取不到").isEqualTo(9);
      assertThat(jdbc.queryForList("SELECT CONCAT(level, ' ', category, ' ', status) FROM mt_alert", String.class)).containsExactly("HIGH SYNC_COUNT OPEN");
      assertThat(jdbc.queryForObject("SELECT body_zh FROM mt_alert", String.class)).contains("拉到 0 个账号").contains("crm 里 9 个").contains("未同步 / 取不到");
      // crm-review#50 🟢1：后台已改标"MT5 缺失"，正文不能再写"门户和后台都显示未同步"
      assertThat(jdbc.queryForObject("SELECT body_zh FROM mt_alert", String.class)).contains("后台标\"MT5 缺失\"，门户余额显示\"未同步 / 取不到\"").doesNotContain("门户和后台");
      assertThat(jdbc.queryForObject("SELECT body_en FROM mt_alert", String.class)).contains("the admin marks them \"Missing in MT5\"");
      assertThat(count("SELECT COUNT(*) FROM mt_alert WHERE mailed_at IS NOT NULL")).isEqualTo(1);
      assertThat(guardMails("MT5 同步账号数异常")).as("安全收件人收到高级提醒").isEqualTo(1);
      assertThat(sync.accountsOf(0L)).isEmpty();

      // 再空一轮：还是失败，提醒还是 1 条（同一件事待处理时只一条），信不重发
      assertThat(sync.sync("SCHEDULE").result()).isEqualTo("FAILED");
      assertThat(count("SELECT COUNT(*) FROM mt_alert")).isEqualTo(1);
      assertThat(guardMails("MT5 同步账号数异常")).isEqualTo(1);

      // MT5 恢复：成功、取不到清掉、余额是新值
      for (Long l : logins) dir.accounts.add(acc(l, "real\\standard", 100, "555.00"));
      MtSync.Run ok = sync.sync("SCHEDULE");
      assertThat(ok.result()).isEqualTo("OK");
      assertThat(ok.accounts()).isEqualTo(9);
      assertThat(count("SELECT COUNT(*) FROM mt_account WHERE missing_since IS NULL AND balance = 555")).isEqualTo(9);
    } finally {
      clearGuardMails();
    }
  }

  @Test
  @DisplayName("crm-mt5-sync-guard#1 少一半：上次成功 8 个、这轮只给 3 个（其中一个余额变了）→ 失败、\"账号数异常\"；给了的 3 个余额也不改（整轮作废）；没给的 5 个标取不到、给了的不标；"
      + "正好一半（8 → 4）不算异常，走个别消失")
  void halfMissingIsAnomaly() {
    clearGuardMails();
    try {
      List<Long> logins = seedAccounts(8);
      dir.accounts.clear();
      dir.accounts.add(acc(logins.get(0), "real\\standard", 100, "999.00"));
      dir.accounts.add(acc(logins.get(1), "real\\standard", 100, "101.00"));
      dir.accounts.add(acc(logins.get(2), "real\\standard", 100, "102.00"));
      MtSync.Run r = sync.sync("SCHEDULE");
      assertThat(r.result()).isEqualTo("FAILED");
      assertThat(r.error()).startsWith("账号数异常：本轮拉到 3 个账号，比上次成功的 8 个少了一半以上");
      assertThat(jdbc.queryForObject("SELECT balance FROM mt_account WHERE login=?", BigDecimal.class, logins.get(0))).as("整轮作废：给了的也不改").isEqualByComparingTo("100.00");
      assertThat(jdbc.queryForList("SELECT login FROM mt_account WHERE missing_since IS NOT NULL ORDER BY login", Long.class)).isEqualTo(logins.subList(3, 8));
      assertThat(jdbc.queryForList("SELECT category FROM mt_alert", String.class)).containsExactly("SYNC_COUNT");

      // 正好一半：4 个 → 不算异常，成功；还没回来的 4 个继续标取不到，上一轮的"账号数异常"提醒里已经列过，不再一个个提醒（只在新标上时提醒一次）
      dir.accounts.add(acc(logins.get(3), "real\\standard", 100, "103.00"));
      MtSync.Run half = sync.sync("SCHEDULE");
      assertThat(half.result()).as("4 * 2 == 8 不算少一半以上").isEqualTo("OK");
      assertThat(jdbc.queryForObject("SELECT balance FROM mt_account WHERE login=?", BigDecimal.class, logins.get(0))).isEqualByComparingTo("999.00");
      assertThat(jdbc.queryForList("SELECT login FROM mt_account WHERE missing_since IS NOT NULL ORDER BY login", Long.class)).isEqualTo(logins.subList(4, 8));
      assertThat(count("SELECT COUNT(*) FROM mt_alert WHERE category = 'MT5_GONE'")).isZero();
      assertThat(jdbc.queryForList("SELECT category FROM mt_alert", String.class)).containsExactly("SYNC_COUNT");
      // 第 5 个这轮也没了（之前在）：新标上 → 单独提醒 1 条
      dir.accounts.removeIf(a -> a.login() == logins.get(3));
      dir.accounts.add(acc(logins.get(4), "real\\standard", 100, "104.00"));
      assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
      assertThat(jdbc.queryForList("SELECT title_zh FROM mt_alert WHERE category = 'MT5_GONE'", String.class)).containsExactly("MT5 里找不到 1 个账号：" + logins.get(3));
    } finally {
      clearGuardMails();
    }
  }

  @Test
  @DisplayName("crm-mt5-sync-guard#1 个别账号消失（超出要求，阈值以下）：8 个里少 1 个 → 这轮成功、别的照常更新；消失的标取不到、余额快照留着；高级提醒 1 条（安全收件人有信）；"
      + "下一轮还没有 → 提醒还是 1 条、起始时刻不变；再出现 → 清掉；账号很少（上次 3 个）只剩 1 个也不算整轮异常")
  void singleAccountGoneIsMarkedNotAnomaly() {
    clearGuardMails();
    try {
      List<Long> logins = seedAccounts(8);
      long gone = logins.get(5);
      dir.accounts.removeIf(a -> a.login() == gone);
      dir.accounts.set(0, acc(logins.get(0), "real\\standard", 100, "777.00"));
      MtSync.Run r = sync.sync("SCHEDULE");
      assertThat(r.result()).isEqualTo("OK");
      assertThat(r.accounts()).isEqualTo(7);
      assertThat(jdbc.queryForObject("SELECT balance FROM mt_account WHERE login=?", BigDecimal.class, logins.get(0))).isEqualByComparingTo("777.00");
      assertThat(jdbc.queryForList("SELECT login FROM mt_account WHERE missing_since IS NOT NULL", Long.class)).containsExactly(gone);
      assertThat(jdbc.queryForObject("SELECT balance FROM mt_account WHERE login=?", BigDecimal.class, gone)).as("快照留着（不删）").isEqualByComparingTo("105.00");
      assertThat(jdbc.queryForList("SELECT CONCAT(level, ' ', category, ' ', status, ' ', title_zh) FROM mt_alert", String.class))
          .containsExactly("HIGH MT5_GONE OPEN MT5 里找不到 1 个账号：" + gone);
      assertThat(guardMails("MT5 里找不到 1 个账号：" + gone)).isEqualTo(1);
      // crm-batch-b#1（Amos 01-01 定）：后台标成"MT5 缺失"、提醒运维、不自动删除；正文写明
      assertThat(jdbc.queryForObject("SELECT body_zh FROM mt_alert WHERE category = 'MT5_GONE'", String.class)).contains("后台标成\"MT5 缺失\"").contains("不自动删除");
      assertThat(jdbc.queryForObject("SELECT body_en FROM mt_alert WHERE category = 'MT5_GONE'", String.class)).contains("\"Missing in MT5\"").contains("not deleted automatically");
      LocalDateTime since = jdbc.queryForObject("SELECT missing_since FROM mt_account WHERE login=?", LocalDateTime.class, gone);

      assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
      assertThat(count("SELECT COUNT(*) FROM mt_alert")).as("同一个账号待处理时只一条").isEqualTo(1);
      assertThat(guardMails("MT5 里找不到 1 个账号：" + gone)).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT missing_since FROM mt_account WHERE login=?", LocalDateTime.class, gone)).as("起始时刻不变").isEqualTo(since);

      dir.accounts.add(acc(gone, "real\\standard", 100, "333.00"));
      assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
      assertThat(count("SELECT COUNT(*) FROM mt_account WHERE missing_since IS NOT NULL")).as("再出现就清掉").isZero();
      assertThat(jdbc.queryForObject("SELECT balance FROM mt_account WHERE login=?", BigDecimal.class, gone)).isEqualByComparingTo("333.00");
    } finally {
      clearGuardMails();
    }
  }

  @Test
  @DisplayName("#226 审查 🟡2、🟡3：同一轮消失 2 个 → 合成一条高级提醒、一封信（列出两个登录号）；MT5 侧禁用（DISABLED）的账号 MT5 没给不算消失、不标取不到")
  void goneInOneRoundIsOneAlertAndDisabledIgnored() {
    clearGuardMails();
    try {
      List<Long> logins = seedAccounts(8);
      long disabled = logins.get(7);
      jdbc.update("UPDATE mt_account SET status = 'DISABLED' WHERE login = ?", disabled);
      dir.accounts.removeIf(a -> a.login() == logins.get(5) || a.login() == logins.get(6) || a.login() == disabled);
      assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
      assertThat(jdbc.queryForList("SELECT login FROM mt_account WHERE missing_since IS NOT NULL ORDER BY login", Long.class))
          .as("禁用的不标").containsExactly(logins.get(5), logins.get(6));
      assertThat(jdbc.queryForList("SELECT title_zh FROM mt_alert WHERE category = 'MT5_GONE'", String.class))
          .containsExactly("MT5 里找不到 2 个账号：" + logins.get(5) + "、" + logins.get(6));
      assertThat(guardMails("MT5 里找不到 2 个账号")).as("一封信").isEqualTo(1);
      assertThat(guardMails("MT5 里找不到")).isEqualTo(1);

      // crm 里剩下的全是禁用的、MT5 一个没给：crm 的（ACTIVE）账号数是 0，不算"拉到 0 个"异常
      jdbc.update("UPDATE mt_account SET status = 'DISABLED'");
      dir.accounts.clear();
      assertThat(sync.sync("SCHEDULE").result()).as("只剩禁用账号时空列表不作废").isEqualTo("OK");
      assertThat(count("SELECT COUNT(*) FROM mt_alert WHERE category = 'SYNC_COUNT'")).isZero();
    } finally {
      clearGuardMails();
    }
  }

  @Test
  @DisplayName("crm-mt5-sync-guard#1 账号很少：上次成功 3 个、这轮只剩 1 个 → 不算整轮异常（少于 4 个不判少一半），成功、另 2 个标取不到")
  void fewAccountsNotHalfRule() {
    clearGuardMails();
    try {
      List<Long> logins = seedAccounts(3);
      dir.accounts.removeIf(a -> a.login() != logins.get(0));
      assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
      assertThat(jdbc.queryForList("SELECT login FROM mt_account WHERE missing_since IS NOT NULL ORDER BY login", Long.class)).isEqualTo(logins.subList(1, 3));
      assertThat(count("SELECT COUNT(*) FROM mt_alert WHERE category = 'SYNC_COUNT'")).isZero();
    } finally {
      clearGuardMails();
    }
  }

  @Test
  @DisplayName("crm-mt5-sync-guard#1 accountsOf 带 missingSince：同步时找不到的账号有值，正常的是 null（门户、后台据此显示\"未同步 / 取不到\"）")
  void accountsOfCarriesMissingSince() {
    clearGuardMails();
    try {
      List<Long> logins = seedAccounts(5);
      jdbc.update("UPDATE mt_account SET customer_id = 987654321 WHERE login IN (?, ?)", logins.get(0), logins.get(1));
      dir.accounts.removeIf(a -> a.login() == logins.get(1));
      assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
      List<java.util.Map<String, Object>> rows = sync.accountsOf(987654321L);
      assertThat(rows).extracting(m -> m.get("login")).containsExactly(logins.get(0), logins.get(1));
      assertThat(rows.get(0).get("missingSince")).isNull();
      assertThat(rows.get(1).get("missingSince")).isInstanceOf(LocalDateTime.class);
    } finally {
      clearGuardMails();
    }
  }

  /** crm-clock-millis#1：不足半毫秒的时刻（DATETIME(3) 会往下舍） */
  static final java.time.Instant SUB_MILLI = java.time.Instant.parse("2026-01-01T00:00:00.000400Z");

  long liveSymbols() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_symbol WHERE deleted_at IS NULL AND symbol IN ('EURUSD', 'XAUUSD')", Long.class);
  }

  @Test
  @DisplayName("crm-clock-millis#1 定时同步：时钟钉在 …:00.000400，同步后 2 个品种都在（deleted_at IS NULL），synced_at 是整毫秒")
  void scheduledSyncAtSubMilliKeepsSymbols() {
    try {
      clock.pinned = SUB_MILLI;
      assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
      assertThat(liveSymbols()).as("同一轮刚写的品种不能被标成已删除").isEqualTo(2);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_symbol WHERE symbol IN ('EURUSD', 'XAUUSD') AND synced_at = '2026-01-01 00:00:00.000'", Long.class))
          .isEqualTo(2);
      clock.pinned = SUB_MILLI.plusSeconds(5);
      assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
      assertThat(liveSymbols()).isEqualTo(2);
    } finally {
      clock.pinned = null;
      assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    }
  }

  @Test
  @DisplayName("crm-clock-millis#1 后台立即同步（后台线程那条路）：时钟钉在 …:00.000400，跑完后 2 个品种都在")
  void manualSyncAtSubMilliKeepsSymbols() {
    try {
      clock.pinned = SUB_MILLI;
      app.crm.mtsync.internal.MtSyncService svc = ctx.getBean(app.crm.mtsync.internal.MtSyncService.class);
      MtSync.Run r = svc.syncAsync();
      String st = "RUNNING";
      for (int i = 0; i < 100 && "RUNNING".equals(st); i++) {
        try {
          Thread.sleep(100);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
        st = jdbc.queryForObject("SELECT result FROM mt_sync_run WHERE id=?", String.class, r.id());
      }
      assertThat(st).isEqualTo("OK");
      assertThat(liveSymbols()).as("同一轮刚写的品种不能被标成已删除").isEqualTo(2);
    } finally {
      clock.pinned = null;
      assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    }
  }

  // ------------------------------------------------------------ crm-proto-gap-2 H16：合约大小、新增、有变化

  @Autowired
  app.crm.mtsync.web.AdminMtController mtController;

  static MtDirectory.Symbol sym(String name, String desc, String path, int digits, String contract) {
    return new MtDirectory.Symbol(name, desc, path, digits, contract == null ? null : new BigDecimal(contract));
  }

  java.util.Map<String, Object> row(String symbol) {
    return jdbc.queryForMap("SELECT contract_size, first_seen_at, changed_at FROM mt_symbol WHERE symbol = ?", symbol);
  }

  /** 后台产品列表全部（一页 50 条装得下） */
  app.crm.common.web.Paging.Page<java.util.Map<String, Object>> list() {
    return mtController.symbols(50, null);
  }

  /** 统计卡 = 列表里逐行数：新增 = 标了 isNew 的行，有变化 = 标了 changed 的行，产品 = 行数 */
  static void statsMatchRows(app.crm.common.web.Paging.Page<java.util.Map<String, Object>> page, String label) {
    assertThat(page.next()).as(label + "：一页装得下").isNull();
    long fresh = page.items().stream().filter(r -> Boolean.TRUE.equals(r.get("isNew"))).count();
    long changed = page.items().stream().filter(r -> Boolean.TRUE.equals(r.get("changed"))).count();
    assertThat(((Number) page.stats().get("total")).longValue()).as(label + "：产品 = 行数").isEqualTo(page.items().size());
    assertThat(((Number) page.stats().get("fresh")).longValue()).as(label + "：新增 = 标了新增的行").isEqualTo(fresh);
    assertThat(((Number) page.stats().get("changed")).longValue()).as(label + "：有变化 = 标了有变化的行").isEqualTo(changed);
  }

  static java.util.Map<String, Object> item(app.crm.common.web.Paging.Page<java.util.Map<String, Object>> page, String symbol) {
    return page.items().stream().filter(r -> symbol.equals(r.get("symbol"))).findFirst().orElseThrow();
  }

  @Test
  @DisplayName("crm-proto-gap-2 H16：合约大小落库并在产品列表显示；第一次建档不算新增，之后新出现的算新增；说明 / 路径 / 小数位 / 合约大小变了算有变化；"
      + "合约大小这一轮没读到不抹掉、不算变化；统计卡近 30 天 = 列表里标了的行；31 天前的不算")
  void contractSizeNewAndChanged() {
    jdbc.update("DELETE FROM mt_symbol");
    try {
      contractSizeNewAndChangedBody();
    } finally {
      // 别的用例按整表数 EURUSD / XAUUSD 两条：自己加的品种删掉（类结束时 RestoresSharedRows 再按开始时的快照改回）
      jdbc.update("DELETE FROM mt_symbol WHERE symbol NOT IN ('EURUSD', 'XAUUSD')");
    }
  }

  private void contractSizeNewAndChangedBody() {
    java.time.Instant t0 = java.time.Instant.parse("2026-12-01T00:00:00Z");
    clock.pinned = t0;
    // ① 第一次建档（镜像是空的）：两个品种都不算新增
    dir.symbolsOverride = List.of(sym("EURUSD", "Euro vs US Dollar", "Forex\\Major", 5, "100000"), sym("XAUUSD", "Gold", "Metals", 2, "100"));
    assertThat(sync.sync("MANUAL").result()).isEqualTo("OK");
    assertThat(row("EURUSD").get("contract_size")).isEqualTo(new BigDecimal("100000.0000"));
    assertThat(row("EURUSD").get("first_seen_at")).as("第一次建档不记新增").isNull();
    assertThat(row("XAUUSD").get("changed_at")).isNull();
    app.crm.common.web.Paging.Page<java.util.Map<String, Object>> p1 = list();
    statsMatchRows(p1, "建档后");
    assertThat(p1.stats().get("fresh")).isEqualTo(0L);
    assertThat(p1.stats().get("changed")).isEqualTo(0L);
    assertThat(item(p1, "EURUSD").get("contractSize")).isEqualTo("100000");
    assertThat(item(p1, "XAUUSD").get("contractSize")).isEqualTo("100");

    // ② 一天后：新出现 GBPUSD（算新增）；XAUUSD 合约大小改了（算有变化）；EURUSD 这一轮没读到合约大小（不抹掉、不算变化）
    java.time.Instant t1 = t0.plusSeconds(86_400);
    clock.pinned = t1;
    dir.symbolsOverride = List.of(sym("EURUSD", "Euro vs US Dollar", "Forex\\Major", 5, null), sym("XAUUSD", "Gold", "Metals", 2, "50"),
        sym("GBPUSD", "Pound vs US Dollar", "Forex\\Major", 5, "100000"));
    assertThat(sync.sync("MANUAL").result()).isEqualTo("OK");
    LocalDateTime t1Utc = LocalDateTime.ofInstant(t1, java.time.ZoneOffset.UTC);
    assertThat(row("GBPUSD").get("first_seen_at")).isEqualTo(t1Utc);
    assertThat(row("GBPUSD").get("changed_at")).as("新出现的不算有变化").isNull();
    assertThat(row("XAUUSD").get("changed_at")).isEqualTo(t1Utc);
    assertThat(row("XAUUSD").get("contract_size")).isEqualTo(new BigDecimal("50.0000"));
    assertThat(row("EURUSD").get("contract_size")).as("没读到合约大小不抹掉").isEqualTo(new BigDecimal("100000.0000"));
    assertThat(row("EURUSD").get("changed_at")).as("没读到合约大小不算变化").isNull();
    app.crm.common.web.Paging.Page<java.util.Map<String, Object>> p2 = list();
    statsMatchRows(p2, "第二轮");
    assertThat(p2.stats().get("fresh")).isEqualTo(1L);
    assertThat(p2.stats().get("changed")).isEqualTo(1L);
    assertThat(item(p2, "GBPUSD").get("isNew")).isEqualTo(true);
    assertThat(item(p2, "XAUUSD").get("changed")).isEqualTo(true);
    assertThat(item(p2, "EURUSD").get("changed")).isEqualTo(false);

    // ③ 说明、路径、小数位各改一个：都算有变化；同样的值再同步一次：时刻不动
    java.time.Instant t2 = t1.plusSeconds(3_600);
    clock.pinned = t2;
    dir.symbolsOverride = List.of(sym("EURUSD", "Euro / US Dollar", "Forex\\Major", 5, "100000"), sym("XAUUSD", "Gold", "Metals\\Spot", 2, "50"),
        sym("GBPUSD", "Pound vs US Dollar", "Forex\\Major", 3, "100000"));
    assertThat(sync.sync("MANUAL").result()).isEqualTo("OK");
    LocalDateTime t2Utc = LocalDateTime.ofInstant(t2, java.time.ZoneOffset.UTC);
    for (String s : List.of("EURUSD", "XAUUSD", "GBPUSD")) assertThat(row(s).get("changed_at")).as(s + " 变了").isEqualTo(t2Utc);
    clock.pinned = t2.plusSeconds(60);
    assertThat(sync.sync("MANUAL").result()).isEqualTo("OK");
    for (String s : List.of("EURUSD", "XAUUSD", "GBPUSD")) assertThat(row(s).get("changed_at")).as(s + " 没变就不动").isEqualTo(t2Utc);
    app.crm.common.web.Paging.Page<java.util.Map<String, Object>> p3 = list();
    statsMatchRows(p3, "第三轮");
    assertThat(p3.stats().get("changed")).isEqualTo(3L);

    // ④ 31 天以后：新增、有变化都过了近 30 天，统计和行标都是 0
    clock.pinned = t2.plusSeconds(31L * 86_400);
    app.crm.common.web.Paging.Page<java.util.Map<String, Object>> p4 = list();
    statsMatchRows(p4, "31 天后");
    assertThat(p4.stats().get("fresh")).isEqualTo(0L);
    assertThat(p4.stats().get("changed")).isEqualTo(0L);
  }
}
