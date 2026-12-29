package app.crm.mtsync.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-mt5-sync-guard#1 账号数异常的判断（纯函数，边界逐个钉住；连库的三种情况在 MtSyncDbTest） */
class SyncCountAnomalyTest {

  @Test
  @DisplayName("拉到 0 个：crm 有 ≥1 个 → 异常；crm 也是 0 个（刚建库）→ 不异常")
  void zero() {
    assertThat(MtSyncService.anomaly(0, 0, null, 1, 1)).isEqualTo("本轮从 MT5 拉到 0 个账号，crm 里有 1 个");
    assertThat(MtSyncService.anomaly(0, 0, null, 0, 0)).isNull();
    assertThat(MtSyncService.anomaly(0, 0, 9, 0, 0)).as("上次 9 个、crm 现在 0 个：crm 没有可丢的").isNull();
  }

  @Test
  @DisplayName("少一半：上次成功 ≥4 个、这轮 crm 管的 ×2 < 上次、且确有 crm 的账号没给 → 异常；正好一半、上次 3 个、一个没少都不算")
  void half() {
    assertThat(MtSyncService.anomaly(10, 3, 8, 8, 5)).isEqualTo("本轮拉到 3 个账号，比上次成功的 8 个少了一半以上");
    assertThat(MtSyncService.anomaly(10, 4, 8, 8, 4)).as("4 × 2 = 8 正好一半").isNull();
    assertThat(MtSyncService.anomaly(10, 1, 4, 4, 3)).as("上次正好 4 个").isNotNull();
    assertThat(MtSyncService.anomaly(10, 1, 3, 3, 2)).as("上次 3 个（少于 4）不判少一半").isNull();
    assertThat(MtSyncService.anomaly(10, 1, null, 3, 2)).as("从没成功过").isNull();
    assertThat(MtSyncService.anomaly(10, 3, 8, 3, 0)).as("crm 的账号一个不少（crm 这边行变少），不是 MT5 取数出错").isNull();
    assertThat(MtSyncService.anomaly(10, 3, 8, 4, 1)).as("少 1 个也够").isNotNull();
  }

  @Test
  @DisplayName("消失的账号列表：最多列 20 个，多的写\"等 N 个\"；没有写\"无\"")
  void list() {
    assertThat(MtSyncService.listLogins(List.of())).isEqualTo("无");
    assertThat(MtSyncService.listLogins(List.of(1L, 2L))).isEqualTo("1、2");
    List<Long> many = new ArrayList<>();
    for (long i = 1; i <= 21; i++) many.add(i);
    assertThat(MtSyncService.listLogins(many.subList(0, 20))).endsWith("、20").doesNotContain("等");
    assertThat(MtSyncService.listLogins(many)).endsWith("、20 等 21 个").doesNotContain("、21");
  }
}
