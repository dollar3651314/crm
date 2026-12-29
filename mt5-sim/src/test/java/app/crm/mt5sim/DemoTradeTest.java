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
 * {@code crm demo-trade}（crm-demo-env#4）的模拟器一侧：POST /sim/demo/trade 造 1 笔已平仓 + 1 笔持仓；能拒的先拒、拒了不留成交。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class DemoTradeTest {
  @LocalServerPort
  int port;
  SimClient c;
  long login;

  @BeforeEach
  void setUp() throws Exception {
    c = new SimClient(port);
    c.sim("/sim/reset");
    c.sim("/sim/clock", "utc", "2026-12-07T10:00:00Z");
    login = c.api("/api/user/add", "group", "real\\standard", "leverage", 100, "name", "Demo Trade", "pass_main", "Main1234", "pass_investor", "Inv12345")
        .path("answer").path("Login").asLong();
    c.sim("/sim/admin/balance", "login", login, "amount", 600.0, "comment", "demo");
  }

  @Test
  void 一笔已平仓一笔持仓_盈亏进余额_成交可查() throws Exception {
    JsonNode a = c.sim("/sim/demo/trade", "login", login, "symbol", "EURUSD", "lots", "0.10", "profit", "12.34", "holdLots", "0.10").path("answer");
    assertThat(a.path("closed").path("profit").asDouble()).isEqualTo(12.34);
    assertThat(a.path("closed").path("priceOpen").asDouble()).isEqualTo(1.085);
    assertThat(a.path("balance").asDouble()).isEqualTo(612.34);
    assertThat(account().path("Balance").asDouble()).isEqualTo(612.34);
    // 成交：开仓 IN、平仓 OUT（计佣只认这笔）、持仓 IN；持仓 1 笔、浮动盈亏 0（按平仓价开）
    JsonNode deals = c.api("/api/deal/get_page", "login", login, "from", 0, "to", Long.MAX_VALUE / 2, "offset", 0, "total", 100).path("answer");
    long trades = 0;
    long outs = 0;
    for (JsonNode d : deals) {
      if (d.path("Action").asInt() > 1) continue;
      trades++;
      if (d.path("Entry").asInt() == 1) {
        outs++;
        assertThat(d.path("Deal").asLong()).isEqualTo(a.path("closed").path("dealOut").asLong());
        assertThat(d.path("Volume").asLong()).isEqualTo(1000);
      }
    }
    assertThat(trades).isEqualTo(3);
    assertThat(outs).isEqualTo(1);
    JsonNode pos = c.api("/api/position/get_page", "login", login, "offset", 0, "total", 100).path("answer");
    assertThat(pos.size()).isEqualTo(1);
    assertThat(pos.get(0).path("Position").asLong()).isEqualTo(a.path("open").path("position").asLong());
    assertThat(pos.get(0).path("PriceOpen").asDouble()).as("持仓按平仓价开（市价接着买）").isEqualTo(a.path("closed").path("priceClose").asDouble());
    assertThat(account().path("Profit").asDouble()).isEqualTo(0.0);

    // 再执行一次：多 1 笔平仓、deal 号新的（crm 按 deal 号去重，旧的不会再算）
    JsonNode b = c.sim("/sim/demo/trade", "login", login, "symbol", "EURUSD", "lots", "0.20", "profit", "-5", "holdLots", "0").path("answer");
    assertThat(b.path("closed").path("dealOut").asLong()).isGreaterThan(a.path("open").path("deal").asLong());
    assertThat(b.path("closed").path("profit").asDouble()).isEqualTo(-5.0);
    assertThat(b.has("open")).isFalse();
    assertThat(account().path("Balance").asDouble()).isEqualTo(607.34);
  }

  @Test
  void 能拒的先拒_拒了不留成交_余额不动() throws Exception {
    // 账号不在模拟器（重启过）→ 404；品种不对 → 400；亏损超过余额、保证金不够 → 409；没有价格的品种 → 400
    assertRefused(404, "模拟器里没有 MT5 账号", login + 999, "EURUSD", "0.10", "1", "0.10");
    assertRefused(400, "模拟器里没有品种", login, "NOPE", "0.10", "1", "0.10");
    assertRefused(409, "超过账户余额", login, "EURUSD", "0.10", "-600.01", "0");
    assertRefused(409, "保证金不够开", login, "EURUSD", "1", "1", "0");
    // 平仓那笔够、留持仓不够（600 + 亏 100 后可用 500，0.5 手按平仓价 1.075 要 537.5）
    assertRefused(409, "平仓后保证金不够留", login, "EURUSD", "0.10", "-100", "0.50");
    assertRefused(400, "平仓价会小于等于 0", login, "EURUSD", "0.01", "-1100", "0");
    assertRefused(400, "要是数", login, "EURUSD", "abc", "1", "0");
    assertRefused(400, "手数要大于 0", login, "EURUSD", "0", "1", "0");
    assertRefused(400, "持仓手数不能是负数", login, "EURUSD", "0.10", "1", "-1");
    c.sim("/sim/symbols", "symbol", "GBPUSD", "path", "Forex\\GBPUSD", "contractSize", 100000.0, "tickValue", 1.0, "digits", 5, "currencyProfit", "USD");
    assertRefused(400, "还没有价格", login, "GBPUSD", "0.10", "1", "0");
    assertThat(c.api("/api/deal/get_page", "login", login, "from", 0, "to", Long.MAX_VALUE / 2, "offset", 0, "total", 100).path("answer").size()).isEqualTo(1); // 只有入金那笔
    assertThat(c.api("/api/position/get_page", "login", login, "offset", 0, "total", 100).path("answer").size()).isZero();
    assertThat(account().path("Balance").asDouble()).isEqualTo(600.0);
  }

  private void assertRefused(int status, String message, long l, String symbol, String lots, String profit, String hold) {
    assertThatThrownBy(() -> c.sim("/sim/demo/trade", "login", l, "symbol", symbol, "lots", lots, "profit", profit, "holdLots", hold))
        .isInstanceOf(SimClient.HttpError.class).hasMessageContaining("HTTP " + status).hasMessageContaining(message);
  }

  private JsonNode account() throws Exception {
    return c.api("/api/user/account/get", "login", login).path("answer");
  }
}
