package app.crm.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.gateway.GatewayReconnectTest.FakeMt5;
import app.crm.gateway.GatewayReconnectTest.Mode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * crm-gateway-fund-replay#1：断线时网关对 MT5 的资金命令最多只发一次，结果不明就回"不明"，由 crm 走"不明再查"。
 *
 * <p>假 MT5 收到请求后一个字节都不回就断开——这正是 JDK HttpClient 以前会对 GET 自己重发一次的情况（见 {@link NoAutoResend}）。
 */
class GatewayFundReplayTest {
  /** MT5 会改数据的命令：资金类 3 个（{@link Outcomes#FUND}）+ 改密码（不算资金，也只许发一次） */
  static final List<String> WRITES = List.of("trade/balance", "user/add", "user/update", "user/change_password");

  static GatewayProperties props(String url) {
    return new GatewayProperties(url, "", "", Duration.ofSeconds(5),
        List.of("auth/start", "auth/answer", "trade/balance", "user/add", "user/update", "user/change_password", "user/get"));
  }

  @Test
  @DisplayName("资金命令就是这 3 个：trade/balance、user/add、user/update；会改数据的再加 user/change_password（加命令要同时改这里和 Outcomes）")
  void fundCommandsListed() {
    assertThat(Outcomes.FUND).isEqualTo(Set.of("trade/balance", "user/add", "user/update"));
    assertThat(Outcomes.WRITE).containsExactlyInAnyOrderElementsOf(WRITES).containsAll(Outcomes.FUND);
  }

  @Test
  @DisplayName("MT5 收到资金命令（及改密码）后一个字节不回就断开：MT5 只收到 1 次，资金类回不明、改密码回失败（都不重发），会话作废")
  void fundSentOnceWhenPeerDropsWithoutReply() throws Exception {
    for (String cmd : WRITES) {
      try (FakeMt5 fake = new FakeMt5(Map.of("/api/" + cmd, Mode.DROP))) {
        var c = new Mt5Client(props(fake.url()), GatewayReconnectTest.limits(Duration.ofSeconds(5)), false);
        Mt5Client.Result r = c.execute(cmd, Map.of("login", 100001, "amount", 1));
        assertThat(fake.hits("/api/" + cmd)).as(cmd + " MT5 收到几次").isEqualTo(1);
        assertThat(r.outcome()).as(cmd).isEqualTo(Outcomes.FUND.contains(cmd) ? Outcomes.Outcome.UNKNOWN : Outcomes.Outcome.FAILED);
        assertThat(c.sessionReady()).as(cmd).isFalse();
      }
    }
  }

  @Test
  @DisplayName("查询类同样断开：JDK 不再自己重发，只有网关自己的退避重试（1 + 2 次）")
  void queryOnlyRetriedByGateway() throws Exception {
    try (FakeMt5 fake = new FakeMt5(Map.of("/api/user/get", Mode.DROP))) {
      var c = new Mt5Client(props(fake.url()), GatewayReconnectTest.limits(Duration.ofSeconds(5)), false);
      assertThat(c.execute("user/get", Map.of("login", 1)).outcome()).isEqualTo(Outcomes.Outcome.FAILED);
      assertThat(fake.hits("/api/user/get")).isEqualTo(1 + Mt5Client.RETRY_BACKOFF_MS.length);
    }
  }

  @Test
  @DisplayName("自检：这个 JVM 里 JDK HttpClient 对断开的 GET 只发 1 次；两个属性已设")
  void selfCheck() {
    assertThat(System.getProperty(NoAutoResend.RETRY_LIMIT)).isEqualTo("1");
    assertThat(System.getProperty(NoAutoResend.DISABLE_RETRY_CONNECT)).isEqualTo("true");
    assertThat(NoAutoResend.requestsSeenOnBrokenGet()).isEqualTo(1);
  }
}
