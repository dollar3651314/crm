package app.crm.monitor.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import app.crm.mtsync.api.MtGatewayClient;
import app.crm.mtsync.api.MtSync;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * crm-batch-b#1（遗留 B 档 MT5同步与网关第 3 条，#280 审查 🟡1）：从没同步成功过时，"同步太久没成功"的正文不写分钟数、原因按"从没成功过"写。
 * 以前 lastOk 为空时 age 用起算点算：首轮失败 1 次报"已经 0 分钟没有成功"，首轮前手动同步失败报"-57 分钟"，说明写"上次成功已超过 3 小时"。
 * 不连库：共用库里别的用例留下的 OK 同步记录会让 lastOkAt 有值，造不出"从没成功过"，所以 MtSync 用替身，MonitorRules 只记下要发的文字。
 * 周期 15 分钟（3 轮 = 45 分钟）、首轮延迟 1 分钟、兜底 3 小时，同生产默认。
 */
class SyncStaleTextUnitTest {
  static final Instant T0 = Instant.parse("2032-05-06T07:10:00Z");

  final List<MonitorRules.Text> sent = new ArrayList<>();
  final MonitorRules rules = new MonitorRules(null, null) {
    @Override
    boolean on(String type, String object, Route route, Text text) {
      sent.add(text);
      return true;
    }

    @Override
    boolean off(String type, String object) {
      return false;
    }
  };
  final MtSync sync = mock(MtSync.class);

  SyncStaleCheck at(Instant now) {
    return new SyncStaleCheck(rules, sync, mock(MtGatewayClient.class), Clock.fixed(now, ZoneOffset.UTC), 900_000L, 60_000L, 10_800_000L);
  }

  @Test
  @DisplayName("从没成功过、首轮失败 1 次（兜底触发）：标题和正文写“从没成功过”，不写“0 分钟”，也不写“上次成功已超过 3 小时”")
  void neverOkFirstRunFailed() {
    when(sync.lastOkAt()).thenReturn(Optional.empty());
    when(sync.failedSince(any(LocalDateTime.class))).thenReturn(true);
    SyncStaleCheck c = at(T0);
    c.startedAt(T0.minusSeconds(90)); // 启动 90 秒，首轮（启动 + 1 分钟）已失败
    c.check(true);
    assertThat(sent).hasSize(1);
    MonitorRules.Text t = sent.get(0);
    assertThat(t.titleZh()).isEqualTo("MT5 账号同步从没成功过");
    assertThat(t.bodyZh()).contains("从没成功过").contains("服务启动后的同步已经失败过")
        .doesNotContain("分钟没有成功").doesNotContain("上次成功已超过").doesNotContain("最近一次成功");
    assertThat(t.bodyEn()).contains("has never succeeded").doesNotContain("last success").doesNotContain("minutes (threshold");
  }

  @Test
  @DisplayName("从没成功过、首轮还没到就手动同步失败：不出现负的分钟数")
  void neverOkManualBeforeFirstRun() {
    when(sync.lastOkAt()).thenReturn(Optional.empty());
    when(sync.failedSince(any(LocalDateTime.class))).thenReturn(true);
    SyncStaleCheck c = at(T0);
    c.startedAt(T0.plus(Duration.ofMinutes(56))); // 首轮定在 57 分钟后（起算点在未来）：以前正文是"-57 分钟"
    c.check(true);
    assertThat(sent).hasSize(1);
    assertThat(sent.get(0).bodyZh()).doesNotContainPattern("-\\d").contains("从没成功过");
  }

  @Test
  @DisplayName("从没成功过、首轮之后 45 分钟还没成功（不是兜底）：写“第一轮该跑的时刻之后超过 45 分钟”，不写分钟数的“已经 N 分钟”")
  void neverOkPastLimit() {
    when(sync.lastOkAt()).thenReturn(Optional.empty());
    when(sync.failedSince(any(LocalDateTime.class))).thenReturn(false);
    SyncStaleCheck c = at(T0);
    c.startedAt(T0.minus(Duration.ofMinutes(47)));
    c.check(true);
    assertThat(sent).hasSize(1);
    assertThat(sent.get(0).bodyZh()).contains("从没成功过").contains("超过 45 分钟（3 轮）还没成功").doesNotContain("已经");
  }

  @Test
  @DisplayName("有过成功：照旧写“已经 N 分钟没有成功”和最近一次成功的时刻（从那次算，不是从起算点算）")
  void hadOk() {
    Instant ok = T0.minus(Duration.ofHours(4));
    when(sync.lastOkAt()).thenReturn(Optional.of(LocalDateTime.ofInstant(ok, ZoneOffset.UTC)));
    when(sync.failedSince(any(LocalDateTime.class))).thenReturn(true);
    SyncStaleCheck c = at(T0);
    c.startedAt(T0.minusSeconds(90));
    c.check(true);
    assertThat(sent).hasSize(1);
    assertThat(sent.get(0).titleZh()).isEqualTo("MT5 账号同步超过 45 分钟没成功");
    assertThat(sent.get(0).bodyZh()).contains("已经 240 分钟没有成功").contains("上次成功已超过 3 小时").contains("最近一次成功：2032-05-06T03:10 UTC");
  }
}
