package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import tools.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 门户「资金记录」（L16，crm-funds-list#1）：{@code GET /api/portal/fund-records}。
 * 只看自己的；七种资金单怎么显示（类型、状态、金额正负）；不给客户看的（子单、没完成的调整、佣金钱包的调整、佣金入账）不出现；
 * 统计卡口径（入金不含冲正、出金只算已完成和付款中、调整不进净入金，R-13-11）；类型 / 状态筛选；默认近 30 天（LB-2）。
 */
class PortalFundRecordsTest extends PortalTestSupport {
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  /** 本类造的客户、资金单在类结束时删掉（arch/LeftoverRowsGuard） */
  @org.junit.jupiter.api.BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @org.junit.jupiter.api.AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  private static final AtomicLong NO = new AtomicLong(System.nanoTime() % 100_000_000L);

  private LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }

  private void tx(long customer, String type, String status, String amount, String extraCols, LocalDateTime at, Object... extra) {
    List<Object> args = new ArrayList<>(List.of("TST" + NO.incrementAndGet(), type, status, customer, amount));
    args.addAll(List.of(extra));
    args.add(at);
    args.add(at);
    String cols = extraCols.isEmpty() ? "" : ", " + extraCols;
    String marks = extraCols.isEmpty() ? "" : ", ?".repeat(extraCols.split(",").length);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount" + cols + ", created_at, updated_at) VALUES (?, ?, ?, ?, ?" + marks + ", ?, ?)",
        args.toArray());
  }

  private Cookie login(String email) throws Exception {
    return postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
  }

  @Test
  @DisplayName("AC-35-09 L16 门户资金记录：只看自己的；各类资金单的类型、状态、正负；统计卡口径；类型 / 状态筛选；默认近 30 天、全部 = 12 个月")
  void records() throws Exception {
    String email = uniqueEmail("l16");
    long me = seedVerifiedCustomer(email, PASSWORD, "SG", now().minusDays(60));
    long other = seedVerifiedCustomer(uniqueEmail("l16-other"), PASSWORD, "SG", now().minusDays(60));
    LocalDateTime t = now().minusHours(1);
    // crm-usdt-wording#1：入金带 TopUP 原始金额 paid_raw；和入账不一样（100.004 → 入账 100.00）才回 paidAmount，一样（50.0 = 50.00）不回
    tx(me, "DEPOSIT", "RECEIVED", "100.00", "to_chain, paid_raw", t, "TRC20", "100.004");
    tx(me, "DEPOSIT", "RECEIVED", "50.00", "reversed, paid_raw", t.minusMinutes(1), 1, "50.0");
    tx(me, "WITHDRAW", "DONE", "30.00", "to_chain", t.minusMinutes(2), "TRC20");
    tx(me, "WITHDRAW", "PENDING", "20.00", "", t.minusMinutes(3));
    tx(me, "WITHDRAW", "REJECTED", "10.00", "", t.minusMinutes(4));
    tx(me, "WALLET_TO_MT5", "DONE", "40.00", "login", t.minusMinutes(5), 5100001L);
    tx(me, "MT5_TO_WALLET", "FAILED", "15.00", "login", t.minusMinutes(6), 5100001L);
    tx(me, "TRANSFER_PARENT", "PARTIAL", "25.00", "login, to_login", t.minusMinutes(7), 5100001L, 5100002L);
    tx(me, "TRANSFER_CHILD", "DONE", "25.00", "login, leg", t.minusMinutes(7), 5100001L, 1);
    tx(me, "ADJUSTMENT", "DONE", "3.00", "wallet_kind, adj_direction, actual_amount, reason", t.minusMinutes(8), "MAIN", "SUBTRACT", "3.00",
        "扣回 MT5 后台多加的余额，对应 DEP-261209-000123\n后面还有很长很长很长很长很长很长很长很长很长很长很长很长很长很长很长很长很长很长的说明");
    tx(me, "ADJUSTMENT", "PENDING", "9.00", "wallet_kind, adj_direction, reason", t.minusMinutes(9), "MAIN", "ADD", "审批中，客户不该看到");
    tx(me, "ADJUSTMENT", "DONE", "9.00", "wallet_kind, adj_direction, reason", t.minusMinutes(10), "COMMISSION", "ADD", "佣金钱包的调整");
    tx(me, "MT5_BALANCE", "DONE", "7.00", "source, reason", t.minusMinutes(11), "ADD", "内部原因不给客户看");
    tx(me, "COMMISSION_IN", "DONE", "8.00", "wallet_kind", t.minusMinutes(12), "COMMISSION");
    tx(me, "DEPOSIT", "RECEIVED", "40.00", "", now().minusDays(40));
    tx(other, "DEPOSIT", "RECEIVED", "999.00", "", t);
    Cookie s = login(email);

    JsonNode r = body(getAs("/api/portal/fund-records", s).andExpect(status().isOk()));
    assertThat(r.get("total").asInt()).as("默认近 30 天：40 天前那笔不在；子单、审批中 / 佣金钱包的调整、佣金入账、别人的都不出现").isEqualTo(10);
    assertThat(r.get("stats").get("depositSum").asString()).as("入金合计不含冲正的").isEqualTo("100.00");
    // crm-batch-b#1（遗留 资金 B9，Amos 01-01 定）：出金合计只算已完成的（以前审核中 / 付款中的也算，是 50.00）
    assertThat(r.get("stats").get("withdrawSum").asString()).as("出金合计只算已完成：审核中、驳回的不算").isEqualTo("30.00");
    assertThat(r.get("stats").get("withdrawCount").asInt()).isEqualTo(1);
    assertThat(r.get("stats").get("net").asString()).as("净入金不含人工调整、MT5 余额调整（R-13-11）").isEqualTo("70.00");
    assertThat(r.get("stats").get("from").asString()).as("回实际起止").isNotBlank();
    List<String> shape = new ArrayList<>();
    for (JsonNode it : r.get("items")) shape.add(it.get("type").asString() + "|" + it.get("state").asString() + "|" + it.get("amount").asString());
    assertThat(shape).as("按时间新 → 旧；出金、钱包 → MT5 为负，MT5 → 钱包、入金为正").containsExactly(
        "DEPOSIT|DONE|100.00", "DEPOSIT|REVERSED|50.00", "WITHDRAW|DONE|-30.00", "WITHDRAW|IN_PROGRESS|-20.00", "WITHDRAW|REJECTED|-10.00",
        "WALLET_TO_MT5|DONE|-40.00", "MT5_TO_WALLET|FAILED|15.00", "TRANSFER_PARENT|PARTIAL|25.00", "ADJUSTMENT|DONE|-3.00",
        "MT5_BALANCE|DONE|7.00");
    JsonNode adj = r.get("items").get(8);
    // crm-batch-b#1（遗留 资金 B11，Amos 01-01 定）：员工填的调整原因不给客户看，门户只写"人工调整"（类型名），接口不回原因
    assertThat(adj.get("note").isNull()).as("人工调整不回原因").isTrue();
    assertThat(r.toString()).as("原因原文不出现在门户回应里").doesNotContain("扣回 MT5 后台多加的余额").doesNotContain("很长很长");
    assertThat(r.get("items").get(9).get("note").isNull()).as("MT5 余额调整不写原因（S-Q25）").isTrue();
    assertThat(r.get("items").get(7).get("toLogin").asLong()).isEqualTo(5100002L);
    assertThat(r.get("items").get(0).get("paidAmount").asString()).as("实付按 TopUP 原始精度，和入金邮件、站内信对得上").isEqualTo("100.004");
    assertThat(r.get("items").get(0).get("amount").asString()).as("金额列仍是入账").isEqualTo("100.00");
    assertThat(r.get("items").get(1).has("paidAmount")).as("实付和入账一样不给").isFalse();
    assertThat(r.get("items").get(2).has("paidAmount")).as("出金没有实付").isFalse();
    assertThat(r.toString()).as("不露单号、自增 id（C162）").doesNotContain("TST").doesNotContain("\"id\"");

    getAs("/api/portal/fund-records?kind=DEPOSIT", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
        .andExpect(jsonPath("$.stats.depositSum").value("100.00")).andExpect(jsonPath("$.stats.withdrawSum").value("0.00"));
    // 🟡14：被驳回的出金是"已驳回"（REJECTED），"失败"只剩划转那一笔
    getAs("/api/portal/fund-records?state=FAILED", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
    getAs("/api/portal/fund-records?state=REJECTED", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.items[0].type").value("WITHDRAW"));
    getAs("/api/portal/fund-records?kind=TRANSFER&state=PARTIAL", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
    getAs("/api/portal/fund-records?span=all", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(11))
        .andExpect(jsonPath("$.stats.depositSum").value("140.00"));
    getAs("/api/portal/fund-records?span=today", s).andExpect(status().isOk());
    getAs("/api/portal/fund-records?kind=BAD", s).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_FILTER"));
    getAs("/api/portal/fund-records?span=90d", s).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_RANGE"));
    getAs("/api/portal/fund-records?from=2024-01-01&to=2026-01-01", s).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("RANGE_TOO_LONG"));
    getAs("/api/portal/fund-records").andExpect(status().isUnauthorized());
  }

  private void callback(long customer, String txid, String handle, String finance, LocalDateTime at) {
    Long fund = jdbc.queryForObject("SELECT MAX(id) FROM fund_tx WHERE customer_id = ? AND type = 'DEPOSIT'", Long.class, customer);
    jdbc.update("INSERT INTO provider_callback (provider, event_id, callback_type, verify_result, handle_result, fund_tx_id, customer_id, chain, txid,"
        + " raw_body, received_at_utc, finance_status) VALUES ('TOPUP', ?, 'deposit', 'VALID', ?, ?, ?, 'TRC20', ?, '{}', ?, ?)",
        "rec-q-" + NO.incrementAndGet(), handle, "ACCEPTED".equals(handle) ? fund : null, customer, txid, at, finance);
  }

  @Test
  @DisplayName("crm-proto-gap-2 H1 门户资金记录搜索：按交易哈希（入金 txid、出金付款哈希，包含、不分大小写）或 MT5 账号（整号）；统计卡按搜到的行算；别人的搜不到；太长 400；入金在途笔数")
  void search() throws Exception {
    String email = uniqueEmail("l16q");
    long me = seedVerifiedCustomer(email, PASSWORD, "SG", now().minusDays(60));
    long other = seedVerifiedCustomer(uniqueEmail("l16q-other"), PASSWORD, "SG", now().minusDays(60));
    LocalDateTime t = now().minusHours(1);
    String depHash = "ab12CD34ef" + NO.incrementAndGet();
    String wdHash = "0x77aa" + NO.incrementAndGet();
    tx(me, "DEPOSIT", "RECEIVED", "100.00", "to_chain", t, "TRC20");
    callback(me, depHash, "ACCEPTED", "NONE", t);
    tx(me, "DEPOSIT", "RECEIVED", "60.00", "to_chain", t.minusMinutes(1), "TRC20");
    tx(me, "WITHDRAW", "DONE", "30.00", "to_chain, paid_raw", t.minusMinutes(2), "TRC20", wdHash);
    tx(me, "WALLET_TO_MT5", "DONE", "40.00", "login", t.minusMinutes(3), 5100031L);
    tx(me, "TRANSFER_PARENT", "DONE", "25.00", "login, to_login", t.minusMinutes(4), 5100032L, 5100031L);
    tx(other, "DEPOSIT", "RECEIVED", "999.00", "to_chain", t, "TRC20");
    callback(other, depHash + "x", "ACCEPTED", "NONE", t);
    Cookie s = login(email);

    JsonNode all = body(getAs("/api/portal/fund-records", s).andExpect(status().isOk()));
    assertThat(all.get("total").asInt()).isEqualTo(5);
    assertThat(all.get("items").get(0).get("txHash").asString()).as("入金带 TopUP 回调的 txid").isEqualTo(depHash);
    assertThat(all.get("items").get(1).has("txHash")).as("没有回调的入金不给哈希").isFalse();
    assertThat(all.get("items").get(2).get("txHash").asString()).as("出金带付款的交易哈希").isEqualTo(wdHash);
    assertThat(all.get("items").get(3).has("txHash")).as("划转没有哈希").isFalse();

    JsonNode dep = body(getAs("/api/portal/fund-records?q=" + depHash.substring(2, 8).toLowerCase(), s).andExpect(status().isOk()));
    assertThat(dep.get("total").asInt()).as("入金哈希的一段，不分大小写：只搜到自己那笔（别人 txid 也含这段，不出现）").isEqualTo(1);
    assertThat(dep.get("items").get(0).get("amount").asString()).isEqualTo("100.00");
    assertThat(dep.get("stats").get("count").asInt()).as("统计卡按搜到的行算").isEqualTo(1);
    assertThat(dep.get("stats").get("depositSum").asString()).isEqualTo("100.00");
    assertThat(dep.get("stats").get("net").asString()).isEqualTo("100.00");
    getAs("/api/portal/fund-records?q=" + wdHash.toUpperCase(), s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.items[0].type").value("WITHDRAW")).andExpect(jsonPath("$.stats.withdrawSum").value("30.00"))
        .andExpect(jsonPath("$.stats.depositSum").value("0.00"));
    getAs("/api/portal/fund-records?q=5100031", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
        .andExpect(jsonPath("$.stats.count").value(2));
    getAs("/api/portal/fund-records?q=5100032", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
    getAs("/api/portal/fund-records?q=510003", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0))
        .andExpect(jsonPath("$.stats.count").value(0));
    getAs("/api/portal/fund-records?q=null", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    getAs("/api/portal/fund-records?q=  ", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(5));
    getAs("/api/portal/fund-records?kind=DEPOSIT&q=" + wdHash, s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    getAs("/api/portal/fund-records?q=" + "z".repeat(129), s).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_FILTER"));
    getAs("/api/portal/fund-records?q=" + "z".repeat(128), s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));

    // 新 14：入金在途（同号不同额进了财务待办、还没处理完）才有数；已处理完的、别人的不算
    getAs("/api/portal/deposit/in-transit", s).andExpect(status().isOk()).andExpect(jsonPath("$.count").value(0));
    callback(me, depHash, "DIFFERENT_AMOUNT", "NOT_CREDITED", t);
    callback(other, depHash + "x", "DIFFERENT_AMOUNT", "PENDING", t);
    getAs("/api/portal/deposit/in-transit", s).andExpect(status().isOk()).andExpect(jsonPath("$.count").value(0));
    callback(me, depHash, "DIFFERENT_AMOUNT", "PENDING", t);
    callback(me, depHash, "DIFFERENT_AMOUNT", "CLAIMED", t);
    getAs("/api/portal/deposit/in-transit", s).andExpect(status().isOk()).andExpect(jsonPath("$.count").value(2));
    getAs("/api/portal/deposit/in-transit").andExpect(status().isUnauthorized());
  }

  @Test
  @DisplayName("crm-batch-b#1（遗留 资金 B11，Amos 01-01 定）：员工在调账里写的任意原因，门户资金记录的接口回应里都不出现（搜这段也搜不到）")
  void staffReasonHidden() throws Exception {
    String email = uniqueEmail("l16r");
    long me = seedVerifiedCustomer(email, PASSWORD, "SG", now().minusDays(60));
    String secret = "内部备注：疑似对冲套利，风控 zq-9X 要求扣回 <b>勿告知</b>";
    tx(me, "ADJUSTMENT", "DONE", "12.00", "wallet_kind, adj_direction, actual_amount, reason", now().minusHours(1), "MAIN", "SUBTRACT", "12.00", secret);
    tx(me, "ADJUSTMENT", "DONE", "5.00", "wallet_kind, adj_direction, actual_amount, reason", now().minusHours(2), "MAIN", "ADD", "5.00", "调账审批通过");
    Cookie s = login(email);
    String all = getAs("/api/portal/fund-records", s).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    assertThat(all).contains("ADJUSTMENT").contains("-12.00").contains("5.00")
        .doesNotContain("疑似对冲").doesNotContain("zq-9X").doesNotContain("勿告知").doesNotContain("调账审批通过");
    getAs("/api/portal/fund-records?q=zq-9X", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
  }

  @Test
  @DisplayName("crm-batch-b#1（遗留 资金 B8）：超过 2000 行时类型筛选、统计卡照样按全部行算（以前先取最近 2000 行再筛，更早的入金不算）")
  void statsBeyondOldCap() throws Exception {
    String email = uniqueEmail("l16big");
    long me = seedVerifiedCustomer(email, PASSWORD, "SG", now().minusDays(60));
    LocalDateTime t = now().minusHours(1);
    tx(me, "DEPOSIT", "RECEIVED", "70.00", "", t.minusHours(5));
    tx(me, "WITHDRAW", "DONE", "20.00", "", t.minusHours(5));
    List<Object[]> batch = new ArrayList<>();
    for (int i = 0; i < 2001; i++) {
      LocalDateTime at = t.minusSeconds(i);
      batch.add(new Object[] {"TST" + NO.incrementAndGet(), "WALLET_TO_MT5", "DONE", me, "1.00", 5100091L, at, at});
    }
    jdbc.batchUpdate("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, login, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", batch);
    Cookie s = login(email);
    JsonNode r = body(getAs("/api/portal/fund-records", s).andExpect(status().isOk()));
    assertThat(r.get("total").asInt()).isEqualTo(2003);
    assertThat(r.get("stats").get("depositSum").asString()).as("最早那笔入金也算进去").isEqualTo("70.00");
    assertThat(r.get("stats").get("withdrawSum").asString()).isEqualTo("20.00");
    assertThat(r.get("stats").get("net").asString()).isEqualTo("50.00");
    assertThat(r.get("items").size()).as("回给页面的行数照旧最多 500").isEqualTo(500);
    assertThat(r.get("truncated").asBoolean()).isTrue();
    JsonNode dep = body(getAs("/api/portal/fund-records?kind=DEPOSIT", s).andExpect(status().isOk()));
    assertThat(dep.get("total").asInt()).as("类型先筛再取行：入金那一笔找得到").isEqualTo(1);
    assertThat(dep.get("items").get(0).get("amount").asString()).isEqualTo("70.00");
    assertThat(dep.get("truncated").asBoolean()).isFalse();
    getAs("/api/portal/fund-records?state=DONE&kind=WITHDRAW", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.stats.withdrawSum").value("20.00"));
  }

  @Test
  @DisplayName("crm-batch-b#1：状态筛选在 SQL 里算（STATE_SQL），和回给页面的状态（toRec）逐个资金单状态一致")
  void sqlStateMatchesRowState() throws Exception {
    String email = uniqueEmail("l16st");
    long me = seedVerifiedCustomer(email, PASSWORD, "SG", now().minusDays(60));
    LocalDateTime t = now().minusHours(1);
    int n = 0;
    for (String st : List.of("PENDING", "PAYING", "WAIT_PAYMENT", "PAYOUT_UNKNOWN", "PENDING_FIN_CONFIRM", "REFUNDED", "DONE", "REJECTED", "WITHDRAWN",
        "FAILED", "FAILED_VOID")) {
      tx(me, "WITHDRAW", st, "1.00", "", t.minusMinutes(n++));
    }
    for (String type : List.of("WALLET_TO_MT5", "MT5_TO_WALLET", "TRANSFER_PARENT")) {
      for (String st : List.of("PENDING", "SENDING", "UNKNOWN", "MANUAL", "DONE", "FAILED", "FAILED_VOID", "PARTIAL", "PARTIAL_DEBT_REPAID")) {
        tx(me, type, st, "1.00", "login", t.minusMinutes(n++), 5100092L);
      }
    }
    tx(me, "DEPOSIT", "RECEIVED", "1.00", "reversed", t.minusMinutes(n++), 1);
    tx(me, "DEPOSIT", "RECEIVED", "1.00", "", t.minusMinutes(n++));
    tx(me, "MT5_BALANCE", "DONE", "1.00", "source", t.minusMinutes(n++), "ADD");
    tx(me, "ADJUSTMENT", "DONE", "1.00", "wallet_kind, adj_direction", t.minusMinutes(n++), "MAIN", "ADD");
    Cookie s = login(email);
    JsonNode all = body(getAs("/api/portal/fund-records", s).andExpect(status().isOk()));
    assertThat(all.get("total").asInt()).isEqualTo(n);
    java.util.Map<String, Integer> byState = new java.util.HashMap<>();
    for (JsonNode it : all.get("items")) byState.merge(it.get("state").asString(), 1, Integer::sum);
    for (String st : app.crm.funds.records.FundRecordsService.STATES) {
      getAs("/api/portal/fund-records?state=" + st, s).andExpect(status().isOk())
          .andExpect(jsonPath("$.total").value(byState.getOrDefault(st, 0)));
    }
  }
}
