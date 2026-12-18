package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.docno.DocNo;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 契约 B 的替身自检（第 3 批 B3-6，我方写，外包原样放进仓库、不许改；不起 Spring）。
 * 两件事：① 替身照着抄的那几行真实代码还在（mt5-sim、mt-gateway 改了回包，这里先红，替身跟着改）；
 * ② 替身回包的结构和那几行一致（成功带 {@code answer.ticket}、按单号找的键和类型、拒绝和超时的样子）。
 * 案例《假替身不查参数真接口全被拒》第 3 次：B3-5 的假网关成功回包缺 {@code answer.ticket}，漏掉了"直接成功不记 deal 号"。
 */
class ContractMt5FakeSelfCheckTest {
  private static final Path SIM = Path.of("../mt5-sim/src/main/java/app/crm/mt5sim");
  private static final Path GW = Path.of("../mt-gateway/src/main/java/app/crm/gateway");
  private static final Path CLIENT = Path.of("src/main/java/app/crm/mtsync/api/MtGatewayClient.java");

  private static String src(Path p) throws IOException {
    return Files.readString(p);
  }

  @Test
  @DisplayName("出处还在：mt5-sim 成功回 answer.ticket、余额 Action = 2、10019 / 13 的写法；网关 find 的五个键和 Found 的类型；客户端解析回包的写法")
  void 出处没变() throws IOException {
    assertThat(src(SIM.resolve("Mt5Sim.java"))).as("Mt5Sim.balance() 末尾").contains("answer.put(\"ticket\", d.deal);")
        .as("出账超余额回 10019").contains("if (current + amount < -1e-9) throw new Mt5Error(Mt5Error.NO_MONEY")
        .as("备注上限").contains("COMMENT_MAX = 31;");
    assertThat(src(SIM.resolve("Model.java"))).contains("public static final int DEAL_BALANCE = 2;");
    assertThat(src(SIM.resolve("Mt5Error.java"))).contains("NO_MONEY = \"10019 No money\"").contains("NOT_FOUND = \"13 Not found\"");
    assertThat(src(GW.resolve("GatewayController.java")))
        .contains("Map.of(\"ticket\", f.ticket(), \"comment\", f.comment(), \"profit\", f.profit(),")
        .contains("\"action\", f.action(), \"time\", f.time())")
        .contains("m.put(\"outcome\", r.outcome().name());").contains("m.put(\"answer\", r.answer());");
    assertThat(src(GW.resolve("DealFinder.java"))).contains("record Found(long ticket, String comment, double profit, String action, long time)");
    assertThat(src(GW.resolve("Outcomes.java"))).contains("REFUSAL_CODES = Set.of(\"3\", \"13\", \"10019\")");
    assertThat(src(CLIENT))
        .contains("new GatewayResult(outcome, r.path(\"retcode\").asString(null), r.path(\"answer\"),")
        .contains("return new GatewayResult(notSent ? \"REFUSED\" : \"UNKNOWN\", e.code(), null, false, false);")
        .contains("JsonNode found = json.readTree(res.body()).path(\"found\");")
        .contains("out.add(json.convertValue(d, Map.class));");
  }

  @Test
  @DisplayName("替身回包和出处一致：成功 answer.ticket 是数字、ticketOf 取得到；按单号找回五个键、action = \"2\"、profit 是小数；拒绝 / 超时没有 ticket；参数校验同真客户端")
  void 回包结构一致() {
    ContractMt5Fake mt5 = new ContractMt5Fake(Clock.systemUTC());
    mt5.open(5_100_231L, "500.00", "300.00");
    String comment = DocNo.mt5Comment("TRF-261218-000001");
    Instant from = Instant.now().minusSeconds(600);

    GatewayResult ok = mt5.tradeBalance(5_100_231L, new BigDecimal("-100.00"), comment, true);
    assertThat(ok.done()).isTrue();
    assertThat(ok.retcode()).startsWith("0");
    assertThat(ok.answer().get("ticket").isNumber()).as("answer.ticket 是数字（mt5-sim 的 d.deal 是 long）").isTrue();
    assertThat(MtGatewayClient.ticketOf(ok)).isEqualTo(String.valueOf(ok.answer().get("ticket").asLong()));
    assertThat(mt5.balanceOf(5_100_231L)).isEqualByComparingTo("400.00");

    List<Map<String, Object>> found = mt5.findBalanceDeals(5_100_231L, comment, from, Instant.now().plusSeconds(1));
    assertThat(found).hasSize(1);
    Map<String, Object> d = found.get(0);
    assertThat(d.keySet()).containsExactlyInAnyOrder("ticket", "comment", "profit", "action", "time");
    assertThat(d.get("action")).as("DealFinder.Found 的 action 是字符串，余额 = 2").isEqualTo("2");
    assertThat(d.get("profit")).isInstanceOf(Double.class).isEqualTo(-100.0);
    assertThat(d.get("ticket")).isInstanceOf(Number.class);
    assertThat(String.valueOf(d.get("ticket"))).isEqualTo(MtGatewayClient.ticketOf(ok));
    assertThat(d.get("comment")).isEqualTo(comment);
    assertThat(d.get("time")).isInstanceOf(Number.class);
    assertThat(mt5.findBalanceDeals(5_100_231L, comment + "X", from, Instant.now().plusSeconds(1))).as("备注要完全相等").isEmpty();
    assertThat(mt5.findBalanceDeals(5_100_231L, comment, from.minusSeconds(7200), from)).as("时间段之外查不到").isEmpty();

    GatewayResult noMoney = mt5.tradeBalance(5_100_231L, new BigDecimal("-300.01"), DocNo.mt5Comment("TRF-261218-000002"), true);
    assertThat(noMoney.refused()).isTrue();
    assertThat(noMoney.retcode()).startsWith("10019");
    assertThat(MtGatewayClient.ticketOf(noMoney)).isNull();
    assertThat(mt5.balanceOf(5_100_231L)).as("拒绝不动余额").isEqualByComparingTo("400.00");

    mt5.next(5_100_231L, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    String c3 = DocNo.mt5Comment("TRF-261218-000003");
    GatewayResult lost = mt5.tradeBalance(5_100_231L, new BigDecimal("10.00"), c3, false);
    assertThat(lost.unknown()).isTrue();
    assertThat(lost.retcode()).isEqualTo("GATEWAY_TRANSPORT");
    assertThat(MtGatewayClient.ticketOf(lost)).isNull();
    assertThat(mt5.balanceOf(5_100_231L)).as("回包丢了但 MT5 已执行").isEqualByComparingTo("410.00");
    assertThat(mt5.findBalanceDeals(5_100_231L, c3, from, Instant.now().plusSeconds(1))).as("reveal 之前看不见").isEmpty();
    mt5.reveal(5_100_231L);
    assertThat(mt5.findBalanceDeals(5_100_231L, c3, from, Instant.now().plusSeconds(1))).hasSize(1);

    assertThatThrownBy(() -> mt5.tradeBalance(5_100_231L, new BigDecimal("0.00"), c3, false)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> mt5.tradeBalance(5_100_231L, new BigDecimal("1.001"), c3, false)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> mt5.tradeBalance(5_100_231L, new BigDecimal("1.00"), "CRM#" + "9".repeat(28), false))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(mt5.tradeBalance(9_999_999L, new BigDecimal("1.00"), c3, false).retcode()).as("账号不存在回 13").startsWith("13");
    assertThat(mt5.sendsTo(5_100_231L)).extracting(ContractMt5Fake.Send::outcome).containsExactly("DONE", "REFUSED", "UNKNOWN");
  }
}
