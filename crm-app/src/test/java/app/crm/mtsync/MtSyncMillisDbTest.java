package app.crm.mtsync;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.mtsync.api.MtSync;
import app.crm.mtsync.internal.MtSyncService;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * crm-clock-millis#1 回归：时钟停在不足半毫秒的时刻（…:30.000400），同步写进去的品种不能在同一轮被标成"已删除"。
 * 以前 "现在" 带亚毫秒，DATETIME(3) 把 synced_at 舍成 …:30.000，{@code synced_at < now} 成立 → 刚写的品种当场标删除，
 * 返佣选项里没有产品组（CI e2e-demo"30 秒内没同步到 MT5 组和品种"，d3d953af / d104794c）。定时同步和后台"立即同步"两条路都核。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-mt-sync-millis")
@ActiveProfiles("test")
@Import({MtSyncDbTest.Cfg.class, TestClockConfig.class})
@app.crm.arch.RestoresSharedRows({"mt_group", "mt_symbol"})
class MtSyncMillisDbTest {
  static final Instant SUB_MILLI = Instant.parse("2026-12-29T21:20:30.000400Z");

  @Autowired
  MtSync sync;
  @Autowired
  MtSyncService service;
  @Autowired
  MutableClock clock;
  @Autowired
  JdbcTemplate jdbc;

  @BeforeEach
  void clean() {
    jdbc.update("DELETE FROM mt_change");
    jdbc.update("DELETE FROM mt_alert");
    jdbc.update("DELETE FROM mt_account");
    jdbc.update("DELETE FROM mt_sync_run");
    jdbc.update("DELETE FROM mt_symbol");
    jdbc.update("DELETE FROM mt_group");
    clock.set(SUB_MILLI);
  }

  @AfterEach
  void cleanAfter() {
    jdbc.update("DELETE FROM mt_change");
    jdbc.update("DELETE FROM mt_alert");
    jdbc.update("DELETE FROM mt_sync_run");
  }

  long liveSymbols() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_symbol WHERE deleted_at IS NULL", Long.class);
  }

  @Test
  @DisplayName("定时同步：时钟停在 …:30.000400，同步后 2 个品种都在（deleted_at IS NULL），synced_at 是整毫秒")
  void scheduledSyncKeepsSymbols() {
    MtSync.Run r = sync.sync("SCHEDULE");
    assertThat(r.result()).isEqualTo("OK");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_group", Long.class)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_symbol", Long.class)).isEqualTo(2);
    assertThat(liveSymbols()).as("同一轮刚写的品种不能被标成已删除").isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_symbol WHERE synced_at = '2026-12-29 21:20:30.000'", Long.class)).isEqualTo(2);
    // 下一轮还在亚毫秒时刻：照样都在
    clock.set(SUB_MILLI.plusSeconds(5));
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    assertThat(liveSymbols()).isEqualTo(2);
  }

  @Test
  @DisplayName("后台立即同步（后台线程那条路）：时钟停在 …:30.000400，跑完后 2 个品种都在")
  void manualSyncKeepsSymbols() throws Exception {
    MtSync.Run r = service.syncAsync(null);
    String result = "RUNNING";
    for (int i = 0; i < 200 && "RUNNING".equals(result); i++) {
      Thread.sleep(50);
      result = jdbc.queryForObject("SELECT result FROM mt_sync_run WHERE id=?", String.class, r.id());
    }
    assertThat(result).isEqualTo("OK");
    assertThat(liveSymbols()).as("同一轮刚写的品种不能被标成已删除").isEqualTo(2);
  }
}
