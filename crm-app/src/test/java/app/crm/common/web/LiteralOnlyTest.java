package app.crm.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.auth.IpRanges;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * crm-arch-hardening#2：解析 IP 一律用 {@code InetAddress.ofLiteral}（只认 IP 字面量、永远不查 DNS），不再用 {@code getByName}（传主机名会去查 DNS）。
 * 对外 I/O 允许清单（OutboundGateUsedTest）里已不允许 getByName；这里核对行为：字面量（含数字简写）照常，主机名（localhost、ip6-localhost、三个点的域名）不再被解析成地址。
 */
class LiteralOnlyTest {
  @Test
  @DisplayName("IpRanges：IPv4 / IPv6 字面量照常；像主机名的（三个点但不是数字）、localhost 不算地址")
  void ipRanges() {
    IpRanges r = IpRanges.parse("203.0.113.0/24, 2001:db8:1::/48").orElseThrow();
    assertThat(r.contains("203.0.113.9")).isTrue();
    assertThat(r.contains("2001:db8:1:2::1")).isTrue();
    assertThat(r.contains("::ffff:203.0.113.9")).as("IPv4 映射的 IPv6 按 IPv4").isTrue();
    assertThat(r.contains("198.51.100.1")).isFalse();
    assertThat(IpRanges.parse("ops.example.test.invalid")).as("三个点的主机名：以前会去查 DNS").isEmpty();
    assertThat(IpRanges.parse("a.b.c.d/24")).isEmpty();
    assertThat(IpRanges.parse("127.0.0.1/8").orElseThrow().contains("localhost")).as("localhost 不当成 127.0.0.1").isFalse();
  }

  @Test
  @DisplayName("ClientIp：字面量照常（数字简写 127.1 也是字面量，ofLiteral 照样认成 127.0.0.1，不查 DNS）")
  void clientIp() {
    assertThat(ClientIp.rateKey("127.1")).isEqualTo("127.0.0.1");
    assertThat(ClientIp.wideKey("127.1")).isEqualTo("127.0.0.0/24");
    assertThat(ClientIp.rateKey("203.0.113.8")).isEqualTo("203.0.113.8");
    assertThat(ClientIp.wideKey("2001:db8:1:2::1")).isEqualTo("2001:db8:1::/48");
  }

  @Test
  @DisplayName("TrustedProxies：不可靠来源只按字面量比；localhost 不当成 127.0.0.1；IPv4 映射地址照常认")
  void trustedProxies() {
    TrustedProxies t = new TrustedProxies("", "127.0.0.1");
    assertThat(t.unreliable("127.0.0.1")).isTrue();
    assertThat(t.unreliable("::ffff:127.0.0.1")).isTrue();
    assertThat(t.unreliable("localhost")).isFalse();
    assertThat(t.unreliable("127.1")).as("数字简写是字面量").isTrue();
    assertThat(t.unreliable("ip6-localhost")).isFalse();
  }
}
