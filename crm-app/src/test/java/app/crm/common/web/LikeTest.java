package app.crm.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-accept-fix#1 🟢1：LIKE 关键字转义（转义符 !，SQL 写 LIKE ? + Like.ESCAPE） */
class LikeTest {
  @Test
  @DisplayName("escape：% _ ! 各加一个 !（! 先转，不会把后加的 ! 再转一次），别的字（含反斜杠）原样；contains 两头加 %、去首尾空白")
  void escape() {
    assertThat(Like.escape("a%b_c!d\\e")).isEqualTo("a!%b!_c!!d\\e");
    assertThat(Like.escape("100%")).isEqualTo("100!%");
    assertThat(Like.escape("")).isEmpty();
    assertThat(Like.contains("  x_y  ", 1)).isEqualTo("%x!_y%");
    assertThat(Like.contains(" ", 1)).isNull();
    assertThat(Like.ESCAPE).isEqualTo(" ESCAPE '!'");
  }
}
