package app.crm.customer.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 打码名（B1，G1 / G6 / G12）：只取第一个字母或数字 + **；不带客户号、邮箱、控制字符、标签 */
class MaskedNameTest {
  @Test
  @DisplayName("姓名第一个字母或数字：Rina → R**、张三 → 张**、9 号 → 9**；首尾空格跳过")
  void 姓名() {
    assertThat(MaskedName.of("Rina Tan", "x@a.test")).isEqualTo("R**");
    assertThat(MaskedName.of("张三", "x@a.test")).isEqualTo("张**");
    assertThat(MaskedName.of("9 号", "x@a.test")).isEqualTo("9**");
    assertThat(MaskedName.of("  rina", "x@a.test")).isEqualTo("r**");
  }

  @Test
  @DisplayName("注入：RLO / LRO 双向控制字符、零宽字符、HTML 标签、引号开头都跳过，只取第一个字母或数字；代理对（𝐀）整个取")
  void 注入() {
    assertThat(MaskedName.of("‮evil", null)).isEqualTo("e**");
    assertThat(MaskedName.of("‭​bob", null)).isEqualTo("b**");
    assertThat(MaskedName.of("<img src=x onerror=alert(1)>", null)).isEqualTo("i**");
    assertThat(MaskedName.of("\"><script>", null)).isEqualTo("s**");
    assertThat(MaskedName.of("𝐀lice", null)).isEqualTo("𝐀**");
  }

  @Test
  @DisplayName("没有可用的姓名用邮箱 @ 前面的第一个字母或数字；都没有回 ***；结果只有 3 个码点（不会带出整段）")
  void 退回邮箱() {
    assertThat(MaskedName.of(null, "Rina@example.test")).isEqualTo("R**");
    assertThat(MaskedName.of("!!! ###", "_9x@example.test")).isEqualTo("9**");
    assertThat(MaskedName.of("", "..@example.test")).isEqualTo("***");
    assertThat(MaskedName.of(null, null)).isEqualTo("***");
    assertThat(MaskedName.of("‮", "@x")).isEqualTo("***");
    assertThat(MaskedName.of("C8M3QZ7KD2X6", null).codePointCount(0, 3)).isEqualTo(3);
    assertThat(MaskedName.of("C8M3QZ7KD2X6", null)).isEqualTo("C**");
  }

  @Test
  @DisplayName("B5-10 打码邮箱（AC-36-03）：rina@example.com → r***@example.com；开头的符号、控制字符跳过；没有 @ 或 @ 前面取不到回 ***")
  void 邮箱() {
    assertThat(MaskedName.email("rina@example.com")).isEqualTo("r***@example.com");
    assertThat(MaskedName.email("_9x@example.test")).isEqualTo("9***@example.test");
    assertThat(MaskedName.email("\u202erina@example.com")).isEqualTo("r***@example.com");
    assertThat(MaskedName.email("..@example.test")).isEqualTo("***");
    assertThat(MaskedName.email("noat")).isEqualTo("***");
    assertThat(MaskedName.email(null)).isEqualTo("***");
  }
}
