package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 界面改版 PR2（《改版需求说明-后端展示项》第 2 节）：客户列表"认证通过率"、客户档案"累计出金 / MT5 净值 / 风险与限制"（{@code GET /api/admin/customers/{id}/summary}）。
 * 累计出金只算 WITHDRAW + DONE；风险与限制列生效中的限制、欠款、出金审批中；范围同档案：销售只看自己名下客户，别人的 404（记越权审计），没有 KH-01 403；
 * MT5 净值要 KH-15（没有就不回这一项）。MT5 取数的加法（部分取不到、全取不到）在 {@code CustomerSummaryServiceTest} 用替身核。
 */
class CustomerSummaryTest extends AdminTestSupport {
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);
  private static final String IP = "203.0.113.28";
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  @BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  String role(String scope, String... perms) {
    String code = "sum-" + scope.toLowerCase() + "-" + SEQ.incrementAndGet();
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?, ?, ?, 0, 'ACTIVE', UTC_TIMESTAMP(3))", code, code, scope);
    for (String p : perms) jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?, ?)", roleId(code), p);
    return code;
  }

  long customer(long salesId, boolean verified) {
    String n = "SUM" + SEQ.incrementAndGet();
    Instant at = clock.instant().minusSeconds(86_400L * 40);
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source,"
        + " email_verified_at, kyc_verified_at, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        n, n.toLowerCase() + "@example.test", n.toLowerCase() + "@example.test", "档案二期" + n, "x", "SG", "ACTIVE", salesId, "自然流量",
        Timestamp.from(at), verified ? Timestamp.from(at) : null, Timestamp.from(at), Timestamp.from(at));
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, n);
  }

  void withdraw(long customerId, String amount, String status) {
    Timestamp at = Timestamp.from(clock.instant().minusSeconds(3600));
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, created_at, updated_at) VALUES (?, 'WITHDRAW', ?, ?, ?, 'MAIN', ?, ?)",
        "SUMW" + SEQ.incrementAndGet(), status, customerId, new BigDecimal(amount), at, at);
  }

  void restriction(long customerId, String type, String status, String reason) {
    Timestamp at = Timestamp.from(clock.instant().minusSeconds(7200));
    jdbc.update("INSERT INTO restriction (customer_id, type, status, reason, added_by_type, added_by_name, added_at_utc, released_at_utc, release_reason,"
        + " created_at, updated_at) VALUES (?, ?, ?, ?, 'STAFF', '风控', ?, ?, ?, ?, ?)", customerId, type, status, reason, at,
        "RELEASED".equals(status) ? at : null, "RELEASED".equals(status) ? "解除" : null, at, at);
  }

  JsonNode summary(Cookie c, long id) throws Exception {
    return body(getAs("/api/admin/customers/" + id + "/summary", IP, c).andExpect(status().isOk()));
  }

  @Test
  @DisplayName("档案 summary 主流程：累计出金只算已完成（待审批、驳回、撤回不算）；风险与限制 = 生效中的限制（已解除的不列）+ 欠款 + 出金审批中；"
      + "没有 KH-15 不回 MT5 一项，有 KH-15 没账号是 0 个、0.00")
  void 主流程() throws Exception {
    Staff a = staff(role("OWN", "KH-01"), "档案二期甲");
    Staff a15 = staff(role("ALL", "KH-01", "KH-15"), "档案二期全15"); // 要看得到甲名下的客户：全部范围
    long c = customer(a.id(), true);
    withdraw(c, "10.00", "DONE");
    withdraw(c, "15.50", "DONE");
    withdraw(c, "7.00", "PENDING");
    withdraw(c, "99.00", "REJECTED");
    withdraw(c, "88.00", "WITHDRAWN");
    restriction(c, "WITHDRAWAL", "ACTIVE", "疑似套利");
    restriction(c, "OPEN_ACCOUNT_BAN", "RELEASED", "早就解除了");
    jdbc.update("INSERT INTO wallet (customer_id, kind, balance, frozen, debt, created_at, updated_at) VALUES (?, 'MAIN', 0.00, 0.00, 12.00, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", c);

    JsonNode s = summary(login(a, IP), c);
    assertThat(s.get("withdrawTotal").asString()).as("10 + 15.5，不算待审批 7、驳回 99、撤回 88").isEqualTo("25.50");
    assertThat(s.has("mt5")).as("没有 KH-15 不回 MT5").isFalse();
    List<String> risks = s.get("risks").valueStream().map(r -> r.get("kind").asString() + ":" + (r.has("type") ? r.get("type").asString() : "")
        + ":" + (r.has("amount") ? r.get("amount").asString() : "") + ":" + (r.has("count") ? r.get("count").asLong() : "")).toList();
    assertThat(risks).containsExactly("RESTRICTION:WITHDRAWAL::", "DEBT::12.00:", "WITHDRAW_PENDING::7.00:1");
    assertThat(s.get("risks").get(0).get("reason").asString()).isEqualTo("疑似套利");
    assertThat(s.get("risks").get(0).get("since").asString()).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}");

    JsonNode s15 = summary(login(a15, IP), c);
    assertThat(s15.get("mt5").get("count").asInt()).isZero();
    assertThat(s15.get("mt5").get("equity").asString()).isEqualTo("0.00");

  }

  @Test
  @DisplayName("档案 summary 的范围：销售乙看甲名下的客户 404 并记越权审计；不存在的客户 404；没有 KH-01 403；全部范围看得到")
  void 范围() throws Exception {
    Staff a = staff(role("OWN", "KH-01"), "档案二期范围甲");
    Staff b = staff(role("OWN", "KH-01"), "档案二期范围乙");
    Staff all = staff(role("ALL", "KH-01"), "档案二期范围全");
    Staff none = staff(role("ALL", "ZJ-02"), "档案二期无权");
    long c = customer(a.id(), false);
    withdraw(c, "5.00", "DONE");
    Cookie cb = login(b, IP);
    long denied = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'customer' AND object_id = ? AND action = '越权访问'"
        + " AND JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.api')) = 'GET /api/admin/customers/{id}/summary'", Long.class, String.valueOf(c));
    getAs("/api/admin/customers/" + c + "/summary", IP, cb).andExpect(status().isNotFound());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'customer' AND object_id = ? AND action = '越权访问'"
        + " AND JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.api')) = 'GET /api/admin/customers/{id}/summary'", Long.class, String.valueOf(c)))
        .as("越权记一条审计").isEqualTo(denied + 1);
    getAs("/api/admin/customers/999999999/summary", IP, cb).andExpect(status().isNotFound());
    Cookie cn = login(none, IP);
    getAs("/api/admin/customers/" + c + "/summary", IP, cn).andExpect(status().isForbidden());
    assertThat(summary(login(all, IP), c).get("withdrawTotal").asString()).isEqualTo("5.00");
    assertThat(summary(login(a, IP), c).get("risks")).as("没有风险或限制：空列表").isEmpty();
  }

  @Test
  @DisplayName("客户列表认证通过率 = 已认证 ÷ 总数（同范围、同筛选），一位小数；名下一个客户都没有 → null；别人名下的不算")
  void 认证通过率() throws Exception {
    Staff a = staff(role("OWN", "KH-01"), "档案二期率甲");
    Staff b = staff(role("OWN", "KH-01"), "档案二期率乙");
    Staff empty = staff(role("OWN", "KH-01"), "档案二期率空");
    customer(a.id(), true);
    customer(a.id(), false);
    customer(a.id(), false);
    customer(b.id(), true);
    JsonNode la = body(getAs("/api/admin/customers?size=10&span=all", IP, login(a, IP)).andExpect(status().isOk()));
    assertThat(la.get("total").asLong()).isEqualTo(3);
    assertThat(la.get("stats").get("verified").asLong()).isEqualTo(1);
    assertThat(la.get("stats").get("verifiedRate").asString()).as("1 ÷ 3").isEqualTo("33.3");
    JsonNode lv = body(getAs("/api/admin/customers?size=10&span=all&verified=true", IP, login(b, IP)).andExpect(status().isOk()));
    assertThat(lv.get("stats").get("verifiedRate").asString()).as("乙只有 1 个已认证：100.0").isEqualTo("100.0");
    JsonNode le = body(getAs("/api/admin/customers?size=10&span=all", IP, login(empty, IP)).andExpect(status().isOk()));
    assertThat(le.get("stats").get("verifiedRate").isNull()).as("总数 0 → null（页面\"—\"）").isTrue();
  }
}
