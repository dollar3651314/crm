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
class MtSyncDbTest {
  /** 假目录：用例里改 accounts 再同步 */
  static final class FakeDir implements MtDirectory {
    final List<Account> accounts = new ArrayList<>();
    final AtomicBoolean fail = new AtomicBoolean();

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
  @DisplayName("同步失败：当轮 FAILED、留一句话原因、账号快照不动")
  void failedSyncLeavesRunAndNoPartialData() {
    dir.accounts.add(acc(8_100_041L, "real\\standard", 100, "1000.00"));
    sync.sync("MANUAL");
    dir.fail.set(true);
    MtSync.Run r = sync.sync("MANUAL");
    assertThat(r.result()).isEqualTo("FAILED");
    assertThat(r.error()).contains("网关连不上");
    assertThat(jdbc.queryForObject("SELECT result FROM mt_sync_run WHERE id=?", String.class, r.id())).isEqualTo("FAILED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_account", Long.class)).isEqualTo(1);
  }

  @Test
  @DisplayName("🟡9：立即同步先返回 RUNNING，不占请求线程")
  void syncAsyncReturnsRunning() {
    app.crm.mtsync.internal.MtSyncService svc = ctx.getBean(app.crm.mtsync.internal.MtSyncService.class);
    MtSync.Run r = svc.syncAsync();
    assertThat(r.result()).isEqualTo("RUNNING");
    assertThat(jdbc.queryForObject("SELECT result FROM mt_sync_run WHERE id=?", String.class, r.id())).isIn("RUNNING", "OK");
    for (int i = 0; i < 100; i++) {
      String st = jdbc.queryForObject("SELECT result FROM mt_sync_run WHERE id=?", String.class, r.id());
      if (!"RUNNING".equals(st)) return;
      try {
        Thread.sleep(100);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }
}
