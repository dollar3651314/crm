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

    @Override
    public List<Symbol> symbols() {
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

  @TestConfiguration
  static class Cfg {
    @Bean
    @Primary
    FakeDir fakeDir() {
      return new FakeDir();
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

  @BeforeEach
  void clean() {
    jdbc.update("DELETE FROM mt_change");
    jdbc.update("DELETE FROM mt_alert");
    jdbc.update("DELETE FROM mt_account");
    jdbc.update("DELETE FROM mt_sync_run");
    dir.accounts.clear();
    dir.fail.set(false);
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
        ctx.getBean(app.crm.mtsync.api.GroupCoverage.class), ctx.getBean(app.crm.recon.api.ReconDiffs.class));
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
        ctx.getBean(app.crm.mtsync.api.MtAlerts.class), ctx.getBean(app.crm.mtsync.api.GroupCoverage.class), ctx.getBean(app.crm.recon.api.ReconDiffs.class));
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
}
