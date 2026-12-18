package app.crm.kyc.web;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 证件上传的慢速规则（PR #29 第 2 轮 🟡2）：总时长、宽限期后的平均速度；边界两边各一条 */
class UploadPaceTest {
  static final long S = 1_000_000_000L;

  static UploadPace pace() {
    return new UploadPace(0, 120 * S, 10 * S, 10_240);
  }

  @Test
  @DisplayName("宽限期内一个字节都没有也不断；过了宽限期平均低于 10 KB/s 就断")
  void 宽限期() {
    UploadPace p = pace();
    assertThatCode(() -> p.check(10 * S)).doesNotThrowAnyException();
    assertThatThrownBy(() -> p.check(10 * S + 1)).isInstanceOf(UploadPace.TooSlow.class).hasMessageContaining("平均速度");
  }

  @Test
  @DisplayName("平均速度正好 10 KB/s 不断，少 1 个字节就断")
  void 最低速度() throws Exception {
    UploadPace p = pace();
    p.add(10_240 * 20);
    p.check(20 * S);
    UploadPace q = pace();
    q.add(10_240 * 20 - 1);
    assertThatThrownBy(() -> q.check(20 * S)).isInstanceOf(UploadPace.TooSlow.class);
  }

  @Test
  @DisplayName("速度够快，到 120 秒不断，超过 120 秒就断")
  void 总时长() throws Exception {
    UploadPace p = pace();
    p.add(Integer.MAX_VALUE);
    p.check(120 * S);
    assertThatThrownBy(() -> p.check(120 * S + 1)).isInstanceOf(UploadPace.TooSlow.class).hasMessageContaining("120 秒");
  }

  @Test
  @DisplayName("读到头（-1）、没读到（0）不记字节")
  void 不记负数() {
    UploadPace p = pace();
    p.add(-1);
    p.add(0);
    p.add(5);
    org.assertj.core.api.Assertions.assertThat(p.bytes()).isEqualTo(5);
  }

  @Test
  @DisplayName("抛的是 SocketTimeoutException：Tomcat 见到它回 408 并关连接")
  void 异常类型() {
    org.assertj.core.api.Assertions.assertThat(new UploadPace.TooSlow("x")).isInstanceOf(java.net.SocketTimeoutException.class);
  }

  @Test
  @DisplayName("只管 POST /api/portal/kyc：GET 认证页、别的路径、路径后面多东西都不管")
  void 只管上传() {
    org.assertj.core.api.Assertions.assertThat(SlowUploadValve.applies("POST", "/api/portal/kyc")).isTrue();
    org.assertj.core.api.Assertions.assertThat(SlowUploadValve.applies("GET", "/api/portal/kyc")).isFalse();
    org.assertj.core.api.Assertions.assertThat(SlowUploadValve.applies("POST", "/api/portal/kyc/x")).isFalse();
    org.assertj.core.api.Assertions.assertThat(SlowUploadValve.applies("POST", "/api/portal/auth/login")).isFalse();
  }
}
