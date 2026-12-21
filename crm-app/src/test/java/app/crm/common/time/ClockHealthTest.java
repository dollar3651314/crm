package app.crm.common.time;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** B147 时钟样本健康（技术方案 10.5 末段，N4 默认）：纯计算的边界，"超过"才算，正好等于不算。 */
class ClockHealthTest {
  static final Instant NOW = Instant.parse("2026-12-09T08:00:00Z");

  static ClockSamples.Sample at(String utc, long skewMs) {
    return new ClockSamples.Sample(LocalDateTime.parse(utc), 10, skewMs);
  }

  @Test
  @DisplayName("一条样本都没有：算旧（要提醒），不暂停算佣")
  void 没样本() {
    ClockHealth.Status s = ClockHealth.judge(NOW, List.of());
    assertThat(s.stale()).isTrue();
    assertThat(s.calcPaused()).isFalse();
    assertThat(s.latestAtUtc()).isNull();
  }

  @Test
  @DisplayName("旧：最近一条离现在正好 10 分钟不算旧，多 1 毫秒算旧；旧只提醒、不暂停算佣")
  void 旧() {
    assertThat(ClockHealth.judge(NOW, List.of(at("2026-12-09T07:50:00", 0))).stale()).isFalse();
    ClockHealth.Status s = ClockHealth.judge(NOW, List.of(at("2026-12-09T07:49:59.999", 0)));
    assertThat(s.stale()).isTrue();
    assertThat(s.calcPaused()).isFalse();
  }

  @Test
  @DisplayName("偏差：绝对值正好 60 秒不暂停，60.001 秒（正负都算）暂停算佣")
  void 偏差() {
    assertThat(ClockHealth.judge(NOW, List.of(at("2026-12-09T07:59:30", 60_000))).calcPaused()).isFalse();
    assertThat(ClockHealth.judge(NOW, List.of(at("2026-12-09T07:59:30", -60_000))).calcPaused()).isFalse();
    ClockHealth.Status plus = ClockHealth.judge(NOW, List.of(at("2026-12-09T07:59:30", 60_001)));
    assertThat(plus.skewTooLarge()).isTrue();
    assertThat(plus.calcPaused()).isTrue();
    assertThat(ClockHealth.judge(NOW, List.of(at("2026-12-09T07:59:30", -60_001))).calcPaused()).isTrue();
  }

  @Test
  @DisplayName("跳变：最近两条偏差差正好 30 秒不暂停，30.001 秒（变大变小都算）暂停；只看最近两条，跳变后再来一条一致的就恢复；只有一条不判跳变")
  void 跳变() {
    assertThat(ClockHealth.judge(NOW, List.of(at("2026-12-09T07:59:30", 35_000), at("2026-12-09T07:58:30", 5_000))).calcPaused()).isFalse();
    ClockHealth.Status up = ClockHealth.judge(NOW, List.of(at("2026-12-09T07:59:30", 35_001), at("2026-12-09T07:58:30", 5_000)));
    assertThat(up.jumped()).isTrue();
    assertThat(up.jumpMs()).isEqualTo(30_001);
    assertThat(up.skewTooLarge()).isFalse();
    assertThat(up.calcPaused()).isTrue();
    assertThat(ClockHealth.judge(NOW, List.of(at("2026-12-09T07:59:30", -25_001), at("2026-12-09T07:58:30", 5_000))).calcPaused()).isTrue();
    // 跳变之后又来一条和新值一致的：恢复（只看最近两条，第三条不看）
    assertThat(ClockHealth.judge(NOW, List.of(at("2026-12-09T07:59:50", 35_200), at("2026-12-09T07:59:30", 35_001), at("2026-12-09T07:58:30", 5_000))).calcPaused())
        .isFalse();
    ClockHealth.Status one = ClockHealth.judge(NOW, List.of(at("2026-12-09T07:59:30", 35_001)));
    assertThat(one.jumped()).isFalse();
    assertThat(one.jumpMs()).isNull();
  }
}
