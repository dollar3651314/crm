package app.crm.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-pwd-notify#1："密码已修改"通知里的 IP 大致范围：IPv4 到 /24、IPv6 到 /48，不写完整 IP；取不到的（空、不是 IP 字面量）回 null，信里写"未知" */
class PasswordNoticeIpAreaUnitTest {
  @Test
  @DisplayName("IPv4 写 /24、IPv6 写 /48；空和不是 IP 的回 null")
  void 大致范围() {
    assertThat(PortalAuthService.ipArea("203.0.113.57")).isEqualTo("203.0.113.0/24");
    assertThat(PortalAuthService.ipArea("2001:db8:1:2:3:4:5:6")).isEqualTo("2001:db8:1::/48");
    assertThat(PortalAuthService.ipArea(null)).isNull();
    assertThat(PortalAuthService.ipArea("unknown")).isNull();
    assertThat(PortalAuthService.ipArea("203.0.113.0/24")).as("已经是范围写法的也不认（不是 IP 字面量）").isNull();
  }
}
