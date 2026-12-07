package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;

/**
 * B 阶段要走通的全流程：开户 → 入金（外部单号防重复，含"超时但其实已入账"）→ 成交产生 deal
 * → 按时间段拉 deal 算返佣 → 出金（含可用保证金不够）。时钟定在 2026-12-07 10:00 UTC（冬令，服务器 GMT+2）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class FullFlowTest {
  @LocalServerPort
  int port;
  SimClient c;
  static final long DAY = 86400;

  @BeforeEach
  void setUp() throws Exception {
    c = new SimClient(port);
    c.sim("/sim/reset");
    c.sim("/sim/clock", "utc", "2026-12-07T10:00:00Z");
  }

  @Test
  void 开户_入金_成交_返佣_出金() throws Exception {
    ExampleGateway gw = new ExampleGateway(c, 500);

    // 1. 开户（登录握手只是走个形式，模拟器不校验）
    assertThat(SimClient.done(c.api("/api/auth/start", "version", 1, "agent", "crm", "login", 1, "type", "manager"))).isTrue();
    JsonNode user = c.api("/api/user/add", "group", "real\\standard", "leverage", 100, "name", "Test Client",
        "pass_main", "Main1234", "pass_investor", "Inv12345");
    assertThat(SimClient.done(user)).isTrue();
    long login = user.path("answer").path("Login").asLong();
    assertThat(login).isEqualTo(100001);
    assertThat(c.api("/api/user/get", "login", login).path("answer").path("Group").asString()).isEqualTo("real\\standard");

    // 2. 入金 2000：模拟器先入账、1.5 秒后才回，网关 0.5 秒超时 → 网关按备注查到已入账，不重复调用
    c.sim("/sim/faults", "path", "/api/trade/balance", "mode", "delay_after", "delayMs", 1500, "times", 1);
    long ticket = gw.balance(login, 2000, "DEP0001");
    assertThat(ticket).isPositive();
    assertThat(gw.timeouts()).isEqualTo(1); // 确实超时了
    assertThat(gw.mt5Calls()).isEqualTo(1);
    // 支付渠道重复回调同一笔：还是同一个 deal，不会多入账
    assertThat(gw.balance(login, 2000, "DEP0001")).isEqualTo(ticket);
    assertThat(balance(login)).isEqualTo(2000.0);
    assertThat(gw.deals(login, 0, Long.MAX_VALUE / 2).stream().filter(d -> d.path("Action").asInt() == 2).count()).isEqualTo(1);

    // 3. 客户交易：EURUSD 买 1 手 1.10000 → 1.10500 平（+500）；XAUUSD 卖 0.5 手 2000 → 1990 平（+500）
    long p1 = c.sim("/sim/trade/open", "login", login, "symbol", "EURUSD", "side", "buy", "lots", 1.0, "price", 1.1)
        .path("answer").path("PositionID").asLong();
    JsonNode closeRes = c.sim("/sim/trade/close", "position", p1, "price", 1.105);
    assertThat(SimClient.done(closeRes)).as(closeRes.toString()).isTrue();
    JsonNode out1 = closeRes.path("answer");
    assertThat(out1.path("Entry").asInt()).isEqualTo(1);
    assertThat(out1.path("Profit").asDouble()).isEqualTo(500.0);
    long p2 = c.sim("/sim/trade/open", "login", login, "symbol", "XAUUSD", "side", "sell", "lots", 0.5, "price", 2000.0)
        .path("answer").path("PositionID").asLong();
    c.sim("/sim/trade/close", "position", p2, "price", 1990.0);
    assertThat(balance(login)).isEqualTo(3000.0);
    // deal 的 Time 是 MT5 服务器时间（冬令 GMT+2）
    long utc = java.time.Instant.parse("2026-12-07T10:00:00Z").getEpochSecond();
    assertThat(out1.path("Time").asLong()).isEqualTo(utc + 2 * 3600);

    // 4. 返佣：按服务器时间的"一天"拉 deal，每手 7 美元，只算平仓 → 1.5 手 = 10.5
    long serverNow = c.api("/api/time/server").path("answer").path("Time").asLong();
    long dayStart = serverNow - Math.floorMod(serverNow, DAY);
    assertThat(gw.rebate(login, dayStart, dayStart + DAY - 1, 7)).isEqualTo(10.5);
    // 第二天再交易 1 手：前一天的返佣不变，第二天单独算
    c.sim("/sim/clock", "advanceSeconds", DAY);
    long p3 = c.sim("/sim/trade/open", "login", login, "symbol", "EURUSD", "side", "sell", "lots", 1.0, "price", 1.1)
        .path("answer").path("PositionID").asLong();
    c.sim("/sim/trade/close", "position", p3, "price", 1.1);
    assertThat(gw.rebate(login, dayStart, dayStart + DAY - 1, 7)).isEqualTo(10.5);
    assertThat(gw.rebate(login, dayStart + DAY, dayStart + 2 * DAY - 1, 7)).isEqualTo(7.0);
    // 返佣入账到 IB 的 MT5 账号（示例：前一天的 10.5，单号按"返佣日 + 客户"唯一）
    long ib = c.api("/api/user/add", "group", "real\\standard", "leverage", 100, "pass_main", "IbMain123", "pass_investor", "IbInv1234")
        .path("answer").path("Login").asLong();
    assertThat(gw.balance(ib, 10.5, "RB1207-" + login)).isPositive();
    assertThat(gw.balance(ib, 10.5, "RB1207-" + login)).isPositive();
    assertThat(balance(ib)).isEqualTo(10.5);

    // 5. 出金 300（带可用保证金检查）→ 余额 2700；出 5000 → 10019 钱不够
    assertThat(gw.balance(login, -300, "WD0001")).isPositive();
    assertThat(balance(login)).isEqualTo(2700.0);
    JsonNode tooMuch = c.api("/api/trade/balance", "login", login, "type", 2, "balance", -5000, "comment", "CRM#WD0002", "check_margin", 1);
    assertThat(tooMuch.path("retcode").asString()).isEqualTo("10019 No money");
    // 有持仓占用保证金：1 手 EURUSD @1.1、杠杆 100 → 保证金 1100，可用 1600，出 2000 失败
    long p4 = c.sim("/sim/trade/open", "login", login, "symbol", "EURUSD", "side", "buy", "lots", 1.0, "price", 1.1)
        .path("answer").path("PositionID").asLong();
    assertThat(c.api("/api/position/get_total", "login", login).path("answer").path("total").asInt()).isEqualTo(1);
    JsonNode marginFail = c.api("/api/trade/balance", "login", login, "type", 2, "balance", -2000, "comment", "CRM#WD0003", "check_margin", 1);
    assertThat(marginFail.path("retcode").asString()).isEqualTo("10019 No money");
    c.sim("/sim/trade/close", "position", p4, "price", 1.1);
    assertThat(gw.balance(login, -2000, "WD0003")).isPositive();
    assertThat(balance(login)).isEqualTo(700.0);
  }

  @Test
  void 改组_改杠杆_改密码() throws Exception {
    long login = c.api("/api/user/add", "group", "demo\\standard", "leverage", 100, "pass_main", "Main1234", "pass_investor", "Inv12345")
        .path("answer").path("Login").asLong();
    JsonNode upd = c.api("/api/user/update", "login", login, "group", "real\\ecn", "leverage", 200);
    assertThat(upd.path("answer").path("Group").asString()).isEqualTo("real\\ecn");
    assertThat(upd.path("answer").path("Leverage").asInt()).isEqualTo(200);
    assertThat(c.api("/api/user/update", "login", login, "group", "no\\such").path("retcode").asString()).isEqualTo("3 Invalid parameters");
    assertThat(c.api("/api/user/get", "login", 999).path("retcode").asString()).isEqualTo("13 Not found");
    // 改主密码后旧密码不对、新密码对；弱密码拒绝
    assertThat(SimClient.done(c.api("/api/user/change_password", "login", login, "type", "main", "password", "NewPass99"))).isTrue();
    assertThat(SimClient.done(c.api("/api/user/check_password", "login", login, "type", "main", "password", "Main1234"))).isFalse();
    assertThat(SimClient.done(c.api("/api/user/check_password", "login", login, "type", "main", "password", "NewPass99"))).isTrue();
    assertThat(c.api("/api/user/change_password", "login", login, "type", "main", "password", "short").path("retcode").asString())
        .isEqualTo("3 Invalid parameters");
    // 金额不能是 Infinity / NaN / 0
    for (String bad : new String[] {"Infinity", "-Infinity", "NaN", "0"}) {
      assertThat(c.api("/api/trade/balance", "login", login, "type", 2, "balance", bad, "comment", "CRM#X").path("retcode").asString())
          .isEqualTo("3 Invalid parameters");
    }
    // 备注超长（crm 单号要控制在 31 个字符内）
    assertThat(c.api("/api/trade/balance", "login", login, "type", 2, "balance", 10, "comment", "X".repeat(32)).path("retcode").asString())
        .isEqualTo("3 Invalid parameters");
  }

  private double balance(long login) throws Exception {
    return c.api("/api/user/account/get", "login", login).path("answer").path("Balance").asDouble();
  }
}
