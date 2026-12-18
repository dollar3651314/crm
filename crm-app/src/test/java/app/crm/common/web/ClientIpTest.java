package app.crm.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ClientIpTest {
  @Test
  @DisplayName("限流键：IPv4 按整个地址；IPv6 按 /64（技术方案 11.7）；IPv4 映射地址按 IPv4")
  void 限流键() {
    assertThat(ClientIp.rateKey("203.0.113.8")).isEqualTo("203.0.113.8");
    assertThat(ClientIp.rateKey("2001:db8:1:2::1")).isEqualTo("2001:db8:1:2::/64");
    assertThat(ClientIp.rateKey("2001:0db8:0001:0002:ffff:eeee:dddd:cccc")).isEqualTo("2001:db8:1:2::/64");
    assertThat(ClientIp.rateKey("2001:db8:1:3::1")).isEqualTo("2001:db8:1:3::/64");
    assertThat(ClientIp.rateKey("::ffff:198.51.100.7")).isEqualTo("198.51.100.7");
    assertThat(ClientIp.rateKey("not-an-ip")).isEqualTo("not-an-ip");
  }

  @Test
  @DisplayName("汇总一层的限流键：IPv4 按 /24、IPv6 按 /48（PR #8 运维安全复审 🟡4）")
  void 汇总限流键() {
    assertThat(ClientIp.wideKey("203.0.113.8")).isEqualTo("203.0.113.0/24");
    assertThat(ClientIp.wideKey("::ffff:198.51.100.7")).isEqualTo("198.51.100.0/24");
    assertThat(ClientIp.wideKey("2001:db8:1:2::1")).isEqualTo("2001:db8:1::/48");
    assertThat(ClientIp.wideKey("2001:0db8:0001:ffff:ffff:eeee:dddd:cccc")).isEqualTo("2001:db8:1::/48");
    assertThat(ClientIp.wideKey("not-an-ip")).isEqualTo("not-an-ip");
  }
}
