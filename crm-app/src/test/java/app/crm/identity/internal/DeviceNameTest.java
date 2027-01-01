package app.crm.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-batch-b#1（遗留客户与门户 3）：登录记录的"设备"按 User-Agent 认"浏览器 / 系统"。真实 UA 样本，按顺序容易认错的（Edge / 微信 / 三星里也有 Chrome）都列上 */
class DeviceNameTest {
  @Test
  @DisplayName("常见浏览器和系统认得出；Edge、Opera、微信、三星浏览器不误认成 Chrome，Chrome 不误认成 Safari")
  void common() {
    assertThat(DeviceName.of("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"))
        .isEqualTo("Chrome / Windows");
    assertThat(DeviceName.of("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"))
        .isEqualTo("Edge / Windows");
    assertThat(DeviceName.of("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Safari/605.1.15"))
        .isEqualTo("Safari / macOS");
    assertThat(DeviceName.of("Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Mobile/15E148 Safari/604.1"))
        .isEqualTo("Safari / iPhone");
    assertThat(DeviceName.of("Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/131.0.6778.73 Mobile/15E148 Safari/604.1"))
        .isEqualTo("Chrome / iPhone");
    assertThat(DeviceName.of("Mozilla/5.0 (Linux; Android 14; SM-S918B) AppleWebKit/537.36 (KHTML, like Gecko) SamsungBrowser/26.0 Chrome/122.0.0.0 Mobile Safari/537.36"))
        .isEqualTo("Samsung Internet / Android");
    assertThat(DeviceName.of("Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36 MicroMessenger/8.0.50"))
        .isEqualTo("WeChat / Android");
    assertThat(DeviceName.of("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 OPR/115.0.0.0"))
        .isEqualTo("Opera / Windows");
    assertThat(DeviceName.of("Mozilla/5.0 (X11; Ubuntu; Linux x86_64; rv:133.0) Gecko/20100101 Firefox/133.0")).isEqualTo("Firefox / Linux");
    assertThat(DeviceName.of("Mozilla/5.0 (iPad; CPU OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) FxiOS/133.0 Mobile/15E148 Safari/605.1.15"))
        .isEqualTo("Firefox / iPad");
    assertThat(DeviceName.of("Mozilla/5.0 (X11; CrOS x86_64 14541.0.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")).isEqualTo("Chrome / ChromeOS");
  }

  @Test
  @DisplayName("没有 UA → null（页面显示\"—\"）；认不出的那一半写 Other；超长的截到 64 个字符（和列宽一致）")
  void edges() {
    assertThat(DeviceName.of(null)).isNull();
    assertThat(DeviceName.of("   ")).isNull();
    assertThat(DeviceName.of("curl/8.5.0")).isEqualTo("Other / Other");
    assertThat(DeviceName.of("Java-http-client/25")).isEqualTo("Other / Other");
    assertThat(DeviceName.of("x".repeat(5000) + " Chrome/1 Windows")).isEqualTo("Chrome / Windows");
    assertThat(DeviceName.MAX).isEqualTo(64);
    assertThat("Samsung Internet / ChromeOS".length()).as("最长的组合也放得下").isLessThanOrEqualTo(DeviceName.MAX);
  }
}
