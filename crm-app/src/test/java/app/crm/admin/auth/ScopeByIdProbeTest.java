package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.Customers;
import app.crm.recon.api.ReconDiffs;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * crm-batch-b#1（遗留 后台登录与权限 B4，#278 审查 🔴1 的同类第 2 次）：按单号的写接口先核数据范围，再做跟这张单有关的检查。
 * 名下 / 本团队范围的人拿范围外的单号试：响应（状态码 + 整个 body）必须和"没有这张单"一模一样，不能按 409 探出单子存在、什么类型、什么状态；
 * 范围外但存在的记一条"越权访问"，不存在的不记。覆盖：出金改判、划转改判（同一个 rejudge 接口两条分支）、补单入账、解除限制 / 解冻佣金。
 */
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class ScopeByIdProbeTest extends ApprovalTestSupport {
  static final String DIFFS = "/api/admin/recon/diffs/";
  static final long MISSING = 987_654_321L;

  @Autowired ReconDiffs diffs;
  @Autowired Customers customers;

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
  }

  long customer() {
    String email = "probe-" + System.nanoTime() + "@example.test";
    return customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Probe", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
  }

  long diff(String party, String type, long customerId) {
    String ref = "probe-" + System.nanoTime();
    diffs.record(new ReconDiffs.NewDiff(LocalDate.of(2026, 12, 8), party, type, ref, customerId, null, new BigDecimal("10.00"), new BigDecimal("10.00"), "10.00",
        "范围探测"));
    return jdbc.queryForObject("SELECT id FROM recon_diff WHERE party = ? AND diff_type = ? AND ref_no = ?", Long.class, party, type, ref);
  }

  /** 超管建一个名下范围的角色（给定权限点），放一位员工进去，返回已登录的 */
  Who own(List<String> perms) throws Exception {
    Who sa = who("sa", "超管SA");
    long role = body(post("/api/admin/roles", sa, Map.of("name", "探测" + System.nanoTime() % 1_000_000, "dataScope", "OWN", "perms", perms,
        "reason", "测试", "confirm", true)).andExpect(status().isOk())).get("id").asLong();
    Staff t = staff("cs", "范围员");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, t.id());
    return new Who(t, login(t, OFFICE_IP));
  }

  long overreach(Who w) {
    return count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", w.id());
  }

  /** 响应去掉每次都不同的追踪号，其余（状态码、code、message、别的字段）逐字比 */
  record Resp(int status, JsonNode body) {}

  Resp call(String path, Who by, Map<String, ?> req) throws Exception {
    var r = post(path, by, req).andReturn();
    JsonNode b = body(r);
    if (b instanceof tools.jackson.databind.node.ObjectNode o) o.remove("traceId");
    return new Resp(r.getResponse().getStatus(), b);
  }

  /** 范围外的单号和不存在的单号：响应完全一样（404），范围外的多一条越权访问审计，不存在的不记；数据没变 */
  void sameAsMissing(Who by, String outOfScopePath, String missingPath, Map<String, ?> req, Runnable unchanged) throws Exception {
    long all0 = count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权访问'");
    long o0 = overreach(by);
    Resp out = call(outOfScopePath, by, req);
    long o1 = overreach(by);
    Resp miss = call(missingPath, by, req);
    long o2 = overreach(by);
    assertThat(out).as("范围外的单号和不存在的单号响应一模一样：" + outOfScopePath).isEqualTo(miss);
    assertThat(out.status()).as(outOfScopePath).isEqualTo(404);
    assertThat(o1).as("范围外、存在的记一条越权访问").isEqualTo(o0 + 1);
    assertThat(o2).as("不存在的不记").isEqualTo(o0 + 1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权访问'")).as("没记业务审计").isEqualTo(all0);
    unchanged.run();
  }

  String diffStatus(long id) {
    return jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, id);
  }

  @Test
  @DisplayName("出金改判 rejudge：范围外的\"出金退回后又付\"差异、范围外的别的类型差异，和不存在的差异响应一样（404），各记一条越权访问，差异状态不变")
  void withdrawalRejudge() throws Exception {
    Who by = own(List.of("ZJ-06", "ZJ-09"));
    long c = customer();
    long paidAfterRefund = diff(ReconDiffs.PARTY_TOPUP, ReconDiffs.PAYOUT_PAID_AFTER_REFUND, c);
    long otherType = diff(ReconDiffs.PARTY_TOPUP, ReconDiffs.TOPUP_MISSING, c);
    Map<String, String> req = Map.of("reason", "TopUP 付款记录");
    for (long d : List.of(paidAfterRefund, otherType)) {
      sameAsMissing(by, DIFFS + d + "/rejudge", DIFFS + MISSING + "/rejudge", req, () -> assertThat(diffStatus(d)).isEqualTo("OPEN"));
    }
  }

  @Test
  @DisplayName("划转改判 rejudge（\"MT5 有、crm 没完成\"那条分支）：范围外的和不存在的响应一样（404），记越权访问，差异状态不变")
  void transferRejudge() throws Exception {
    Who by = own(List.of("ZJ-06", "ZJ-09"));
    long d = diff(ReconDiffs.PARTY_MT5, ReconDiffs.CRM_NOT_DONE, customer());
    sameAsMissing(by, DIFFS + d + "/rejudge", DIFFS + MISSING + "/rejudge", Map.of("reason", "MT5 成交号"), () -> assertThat(diffStatus(d)).isEqualTo("OPEN"));
  }

  @Test
  @DisplayName("补单入账 makeup：范围外的\"TopUP 有到账、crm 没有\"差异、范围外的别的类型差异，和不存在的响应一样（404），各记一条越权访问，差异状态不变")
  void makeup() throws Exception {
    Who by = own(List.of("ZJ-06", "ZJ-09"));
    long c = customer();
    long missing = diff(ReconDiffs.PARTY_TOPUP, ReconDiffs.TOPUP_MISSING, c);
    long otherType = diff(ReconDiffs.PARTY_TOPUP, ReconDiffs.PAYOUT_PAID_AFTER_REFUND, c);
    for (long d : List.of(missing, otherType)) {
      sameAsMissing(by, DIFFS + d + "/makeup", DIFFS + MISSING + "/makeup", Map.of(), () -> assertThat(diffStatus(d)).isEqualTo("OPEN"));
    }
  }

  @Test
  @DisplayName("补单入账 makeup：差异已经被范围外的人领取过、现在领取人的范围变窄（看不到这位客户）→ 照样 404 + 越权访问，不去 TopUP 查、不入账")
  void makeupRechecksScope() throws Exception {
    Who by = own(List.of("ZJ-06", "ZJ-09"));
    long d = diff(ReconDiffs.PARTY_TOPUP, ReconDiffs.TOPUP_MISSING, customer());
    jdbc.update("UPDATE recon_diff SET status = 'PROCESSING', claimed_by = ?, claimed_at_utc = UTC_TIMESTAMP(3) WHERE id = ?", by.id(), d);
    long funds = count("SELECT COUNT(*) FROM fund_tx");
    sameAsMissing(by, DIFFS + d + "/makeup", DIFFS + MISSING + "/makeup", Map.of(), () -> {
      assertThat(diffStatus(d)).isEqualTo("PROCESSING");
      assertThat(count("SELECT COUNT(*) FROM fund_tx")).as("没入账").isEqualTo(funds);
    });
  }

  long restriction(long customerId, String type, String status) {
    jdbc.update("INSERT INTO restriction (customer_id, type, status, reason, added_by_type, added_by_id, added_by_name, added_at_utc, created_at, updated_at)"
        + " VALUES (?, ?, ?, '测试', 'STAFF', 0, '测试', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", customerId, type, status);
    return jdbc.queryForObject("SELECT MAX(id) FROM restriction WHERE customer_id = ?", Long.class, customerId);
  }

  String restrictionStatus(long id) {
    return jdbc.queryForObject("SELECT status FROM restriction WHERE id = ?", String.class, id);
  }

  @Test
  @DisplayName("解除限制 / 解冻佣金：范围外的已解除限制、范围外的在用限制、走错路径的种类，和不存在的响应一样（404），各记一条越权访问，限制状态不变")
  void restrictionRelease() throws Exception {
    Who by = own(List.of("FK-01", "FK-02", "FY-06"));
    long c = customer();
    long released = restriction(c, "WITHDRAWAL", "RELEASED");
    long active = restriction(c, "WITHDRAWAL", "ACTIVE");
    long freeze = restriction(c, "COMMISSION_FREEZE", "ACTIVE");
    Map<String, Object> req = Map.of("reason", "解除", "confirm", true);
    String base = "/api/admin/risk/restrictions/";
    for (long r : List.of(released, active, freeze)) {
      String st = restrictionStatus(r);
      sameAsMissing(by, base + r + "/release", base + MISSING + "/release", req, () -> assertThat(restrictionStatus(r)).isEqualTo(st));
    }
    String fz = "/api/admin/risk/commission-freezes/";
    for (long r : List.of(released, active, freeze)) {
      String st = restrictionStatus(r);
      sameAsMissing(by, fz + r + "/release", fz + MISSING + "/release", req, () -> assertThat(restrictionStatus(r)).isEqualTo(st));
    }
  }
}
