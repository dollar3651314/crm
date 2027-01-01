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
    return call("POST", path, by, req);
  }

  Resp call(String method, String path, Who by, Map<String, ?> req) throws Exception {
    var r = ("DELETE".equals(method)
        ? mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(path).with(x -> {
          x.setRemoteAddr(OFFICE_IP);
          return x;
        }).cookie(by.c()))
        : post(path, by, req)).andReturn();
    JsonNode b = body(r);
    if (b instanceof tools.jackson.databind.node.ObjectNode o) o.remove("traceId");
    return new Resp(r.getResponse().getStatus(), b);
  }

  /** 范围外的单号和不存在的单号：响应完全一样（404），范围外的多一条越权访问审计，不存在的不记；数据没变 */
  void sameAsMissing(Who by, String outOfScopePath, String missingPath, Map<String, ?> req, Runnable unchanged) throws Exception {
    probe("POST", by, outOfScopePath, missingPath, req, true, unchanged);
  }

  /**
   * 通用探测（crm-batch-b#3，{@link app.crm.arch.ScopeProbeRegistryTest} 登记的用例都走这里）：范围外的单号和不存在的单号各调一次，响应一模一样（404），
   * 数据不变、没记业务审计；{@code overreachAudit} 为真的接口另核范围外的记一条"越权访问"、不存在的不记（为假的见遗留：这几个接口范围外不记越权审计）
   */
  void probe(String method, Who by, String outOfScopePath, String missingPath, Map<String, ?> req, boolean overreachAudit, Runnable unchanged) throws Exception {
    long all0 = count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权访问'");
    long o0 = overreach(by);
    Resp out = call(method, outOfScopePath, by, req);
    long o1 = overreach(by);
    Resp miss = call(method, missingPath, by, req);
    long o2 = overreach(by);
    assertThat(out).as("范围外的单号和不存在的单号响应一模一样：" + method + " " + outOfScopePath).isEqualTo(miss);
    assertThat(out.status()).as(outOfScopePath).isEqualTo(404);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权访问'")).as("没记业务审计：" + outOfScopePath).isEqualTo(all0);
    unchanged.run();
    if (!overreachAudit) {
      assertThat(o2).as("不存在的不记越权访问").isEqualTo(o1);
      return;
    }
    assertThat(o1).as("范围外、存在的记一条越权访问").isEqualTo(o0 + 1);
    assertThat(o2).as("不存在的不记").isEqualTo(o0 + 1);
  }

  String diffStatus(long id) {
    return jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, id);
  }

  @app.crm.arch.ScopeProbe({"POST /api/admin/recon/diffs/{id}/rejudge"})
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

  @app.crm.arch.ScopeProbe({"POST /api/admin/recon/diffs/{id}/rejudge"})
  @Test
  @DisplayName("划转改判 rejudge（\"MT5 有、crm 没完成\"那条分支）：范围外的和不存在的响应一样（404），记越权访问，差异状态不变")
  void transferRejudge() throws Exception {
    Who by = own(List.of("ZJ-06", "ZJ-09"));
    long d = diff(ReconDiffs.PARTY_MT5, ReconDiffs.CRM_NOT_DONE, customer());
    sameAsMissing(by, DIFFS + d + "/rejudge", DIFFS + MISSING + "/rejudge", Map.of("reason", "MT5 成交号"), () -> assertThat(diffStatus(d)).isEqualTo("OPEN"));
  }

  @app.crm.arch.ScopeProbe({"POST /api/admin/recon/diffs/{id}/makeup"})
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

  @app.crm.arch.ScopeProbe({"POST /api/admin/recon/diffs/{id}/makeup"})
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

  @app.crm.arch.ScopeProbe({"POST /api/admin/risk/restrictions/{id}/release", "POST /api/admin/risk/commission-freezes/{id}/release"})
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

  // ---------------------------------------------------------------- crm-batch-b#3：按单号写接口逐个探测（登记在 arch/ScopeProbeRegistryTest）

  /**
   * 正向对照（#335 审查 🟡3）：把这位客户临时划到员工名下，同一个接口再调一次，回的不是 404（也不是 500），证明上面"范围外 = 不存在"比的是一张真实有效的单，
   * 不是测试数据本身就找不到。范围内这一次会真的执行（或被状态检查拒），所以放在每个用例所有探测之后；调完把归属改回去
   */
  void inScopeFound(Who by, long customerId, String method, String path, Map<String, ?> req) throws Exception {
    Long was = jdbc.queryForObject("SELECT sales_id FROM customer WHERE id = ?", Long.class, customerId);
    jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", by.id(), customerId);
    try {
      Resp r = call(method, path, by, req);
      assertThat(r.status()).as("范围内再调一次不是 404 / 500（测试数据有效）：" + method + " " + path + " → " + r.body()).isNotEqualTo(404).isBetween(200, 499);
    } finally {
      jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", was, customerId);
    }
  }

  /** 名下范围、带这批接口要的权限点的员工（没有一位客户归他，所以下面造的客户都在他范围外） */
  Who prober() throws Exception {
    return own(List.of("ZJ-03", "ZJ-04", "ZJ-05", "ZJ-06", "ZJ-07", "ZJ-08", "ZJ-09", "FK-01", "FK-02", "FY-06", "KH-01", "KH-03", "KH-04", "KH-06", "KH-07",
        "KH-10", "KH-11", "KH-12", "KH-13", "KH-18", "XS-02", "SP-01", "SP-02"));
  }

  String one(String sql, Object... args) {
    return jdbc.queryForObject(sql, String.class, args);
  }

  @Test
  @app.crm.arch.ScopeProbe({"POST /api/admin/recon/diffs/{id}/claim", "POST /api/admin/recon/diffs/{id}/release", "POST /api/admin/recon/diffs/{id}/acknowledge",
      "POST /api/admin/recon/diffs/{id}/close"})
  @DisplayName("对账差异的领取 / 放弃 / 确认 / 关闭：范围外的差异和不存在的响应一样（404），各记一条越权访问，差异状态、领取人不变")
  void reconDiffActions() throws Exception {
    Who by = prober();
    long d = diff(ReconDiffs.PARTY_TOPUP, ReconDiffs.TOPUP_MISSING, customer());
    Runnable same = () -> assertThat(one("SELECT CONCAT(status, '/', COALESCE(claimed_by, '-')) FROM recon_diff WHERE id = ?", d)).isEqualTo("OPEN/-");
    probe("POST", by, DIFFS + d + "/claim", DIFFS + MISSING + "/claim", Map.of(), true, same);
    probe("POST", by, DIFFS + d + "/release", DIFFS + MISSING + "/release", Map.of(), true, same);
    probe("POST", by, DIFFS + d + "/acknowledge", DIFFS + MISSING + "/acknowledge", Map.of("reason", "确认"), true, same);
    probe("POST", by, DIFFS + d + "/close", DIFFS + MISSING + "/close", Map.of("reason", "关闭"), true, same);
    long dc = count("SELECT customer_id FROM recon_diff WHERE id = ?", d);
    inScopeFound(by, dc, "POST", DIFFS + d + "/claim", Map.of());
    inScopeFound(by, dc, "POST", DIFFS + d + "/release", Map.of());
    inScopeFound(by, dc, "POST", DIFFS + d + "/acknowledge", Map.of("reason", "确认"));
    inScopeFound(by, dc, "POST", DIFFS + d + "/close", Map.of("reason", "关闭"));
  }

  @Test
  @app.crm.arch.ScopeProbe({"POST /api/admin/funds/deposit-exceptions/{id}/claim", "POST /api/admin/funds/deposit-exceptions/{id}/not-credit",
      "POST /api/admin/funds/deposit-exceptions/{id}/adjustment"})
  @DisplayName("入金回调待财务的领取 / 标不入账 / 发起补差调账：范围外的回调和不存在的响应一样（404），回调、资金单不变（这三个接口范围外不记越权访问，见遗留）")
  void depositExceptions() throws Exception {
    Who by = prober();
    long c = customer();
    jdbc.update("INSERT INTO provider_callback (provider, event_id, callback_type, verify_result, handle_result, customer_id, paid_amount, raw_body, received_at_utc)"
        + " VALUES ('TOPUP', ?, 'deposit', 'VALID', 'DIFFERENT_AMOUNT', ?, 12.00, '{}', UTC_TIMESTAMP(3))", "probe-" + System.nanoTime(), c);
    long cb = count("SELECT MAX(id) FROM provider_callback WHERE customer_id = ?", c);
    String base = "/api/admin/funds/deposit-exceptions/";
    String before = one("SELECT CONCAT(COALESCE(finance_status, '-'), '/', COALESCE(claimed_by, '-')) FROM provider_callback WHERE id = ?", cb);
    long funds = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", c);
    Runnable same = () -> {
      assertThat(one("SELECT CONCAT(COALESCE(finance_status, '-'), '/', COALESCE(claimed_by, '-')) FROM provider_callback WHERE id = ?", cb)).isEqualTo(before);
      assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", c)).isEqualTo(funds);
    };
    probe("POST", by, base + cb + "/claim", base + MISSING + "/claim", Map.of(), false, same);
    probe("POST", by, base + cb + "/not-credit", base + MISSING + "/not-credit", Map.of("reason", "不入账"), false, same);
    probe("POST", by, base + cb + "/adjustment", base + MISSING + "/adjustment", Map.of("reason", "补差"), false, same);
  }

  /** 插一张资金单（状态直接写好，只为按单号探测），返回 id */
  long fund(String type, long customerId, String status) {
    String no = "PRB-" + System.nanoTime() % 1_000_000_000_000L;
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, created_at, updated_at) VALUES (?,?,?,?, 10.00, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
        no, type, status, customerId);
    return count("SELECT id FROM fund_tx WHERE tx_no = ?", no);
  }

  String fundStatus(long id) {
    return one("SELECT status FROM fund_tx WHERE id = ?", id);
  }

  @Test
  @app.crm.arch.ScopeProbe({"POST /api/admin/funds/restore-check/items/{id}/checked", "POST /api/admin/funds/restore-check/withdrawals/{id}/verdict"})
  @DisplayName("恢复核对的标已核对 / 出金结论：范围外的资金单和不存在的响应一样（404），各记一条越权访问（#328 审查 🟢2），没写核对记录、状态不变")
  void restoreCheck() throws Exception {
    Who by = prober();
    long c = customer();
    long adj = fund("ADJUSTMENT", c, "APPROVED_WAITING");
    long wd = fund("WITHDRAW", c, "PENDING_FIN_CONFIRM");
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 0, UTC_TIMESTAMP(3))");
    try {
      String base = "/api/admin/funds/restore-check/";
      long checks = count("SELECT COUNT(*) FROM restore_payout_check");
      Runnable same = () -> {
        assertThat(fundStatus(adj)).isEqualTo("APPROVED_WAITING");
        assertThat(fundStatus(wd)).isEqualTo("PENDING_FIN_CONFIRM");
        assertThat(count("SELECT COUNT(*) FROM restore_payout_check")).isEqualTo(checks);
      };
      probe("POST", by, base + "items/" + adj + "/checked", base + "items/" + MISSING + "/checked", Map.of("note", "看过了"), true, same);
      probe("POST", by, base + "withdrawals/" + wd + "/verdict", base + "withdrawals/" + MISSING + "/verdict",
          Map.of("verdict", "PAID", "topupRef", "TU-1", "checkedAt", "2026-12-01 00:00:00", "txHash", "0xabc"), true, same);
    } finally {
      jdbc.update("DELETE FROM restore_state");
    }
  }

  @Test
  @app.crm.arch.ScopeProbe({"POST /api/admin/funds/withdrawals/{id}/refund"})
  @DisplayName("出金退回钱包：范围外的付款异常出金单和不存在的响应一样（404），记越权访问，单子不变")
  void withdrawalRefund() throws Exception {
    Who by = prober();
    long wd = fund("WITHDRAW", customer(), "PAYOUT_UNKNOWN");
    probe("POST", by, "/api/admin/funds/withdrawals/" + wd + "/refund", "/api/admin/funds/withdrawals/" + MISSING + "/refund",
        Map.of("reason", "退回", "manualCheckResult", "TopUP 查无"), true, () -> assertThat(fundStatus(wd)).isEqualTo("PAYOUT_UNKNOWN"));
    inScopeFound(by, count("SELECT customer_id FROM fund_tx WHERE id = ?", wd), "POST", "/api/admin/funds/withdrawals/" + wd + "/refund",
        Map.of("reason", "退回", "manualCheckResult", "TopUP 查无"));
  }

  @Test
  @app.crm.arch.ScopeProbe({"POST /api/admin/funds/adjustments/{id}/ack-exec-failed"})
  @DisplayName("#346 复审 crm-review#83 🟡1 调账执行失败标已核：范围外的执行失败调账和不存在的响应一样（404），记越权访问，没有已核审计")
  void adjustmentAck() throws Exception {
    Who by = prober();
    long adj = fund("ADJUSTMENT", customer(), "EXEC_FAILED");
    String base = "/api/admin/funds/adjustments/";
    Runnable same = () -> {
      assertThat(fundStatus(adj)).isEqualTo("EXEC_FAILED");
      assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = '调账执行失败已核'", String.valueOf(adj))).isZero();
    };
    probe("POST", by, base + adj + "/ack-exec-failed", base + MISSING + "/ack-exec-failed", Map.of("note", "核过了"), true, same);
    inScopeFound(by, count("SELECT customer_id FROM fund_tx WHERE id = ?", adj), "POST", base + adj + "/ack-exec-failed", Map.of("note", ""));
  }

  @Test
  @app.crm.arch.ScopeProbe({"POST /api/admin/funds/transfers/{id}/mark-done", "POST /api/admin/funds/transfers/{id}/mark-failed",
      "POST /api/admin/funds/transfers/{id}/pick-deal"})
  @DisplayName("划转单标完成 / 标失败 / 同单号多笔选一笔：范围外的待人工划转单和不存在的响应一样（404），各记一条越权访问，单子不变、不建选择")
  void transferMarks() throws Exception {
    Who by = prober();
    long tcust = customer();
    wallets.createBoth(tcust);
    long t = fund("WALLET_TO_MT5", tcust, "MANUAL");
    String base = "/api/admin/funds/transfers/";
    Runnable same = () -> assertThat(fundStatus(t)).isEqualTo("MANUAL");
    probe("POST", by, base + t + "/mark-done", base + MISSING + "/mark-done", Map.of("reason", "MT5 有", "confirm", true), true, same);
    probe("POST", by, base + t + "/mark-failed", base + MISSING + "/mark-failed", Map.of("reason", "MT5 没有", "confirm", true), true, same);
    long tc = count("SELECT customer_id FROM fund_tx WHERE id = ?", t);
    inScopeFound(by, tc, "POST", base + t + "/mark-done", Map.of("reason", "MT5 有", "confirm", true));
    // 资金第 4 条：选一笔（不是多笔的待人工单，范围内回 409 NOT_DUP、不查 MT5；范围外和不存在都 404，不建选择）
    Map<String, Object> pick = Map.of("ticket", "9001", "reason", "选第一笔", "confirm", true);
    probe("POST", by, base + t + "/pick-deal", base + MISSING + "/pick-deal", pick, true, () -> {
      same.run();
      assertThat(count("SELECT COUNT(*) FROM transfer_dup_pick WHERE fund_tx_id = ?", t)).isZero();
    });
    inScopeFound(by, tc, "POST", base + t + "/mark-failed", Map.of("reason", "MT5 没有", "confirm", true));
    inScopeFound(by, tc, "POST", base + t + "/pick-deal", pick);
  }

  @Test
  @app.crm.arch.ScopeProbe({"POST /api/admin/customers/{id}/disable", "POST /api/admin/customers/{id}/enable", "POST /api/admin/customers/{id}/notes",
      "POST /api/admin/customers/{id}/follow-ups", "POST /api/admin/customers/{id}/tags", "DELETE /api/admin/customers/{id}/tags/{tagId}",
      "POST /api/admin/customers/{id}/withdraw-addresses/block"})
  @DisplayName("客户档案上的禁用 / 启用 / 备注 / 跟进 / 加标签 / 去标签 / 拉黑出金地址：范围外的客户和不存在的响应一样（404），客户状态、备注、跟进、标签不变")
  void customerActions() throws Exception {
    Who by = prober();
    long c = customer();
    String base = "/api/admin/customers/";
    String before = one("SELECT status FROM customer WHERE id = ?", c);
    Runnable same = () -> {
      assertThat(one("SELECT status FROM customer WHERE id = ?", c)).isEqualTo(before);
      assertThat(count("SELECT COUNT(*) FROM customer_note WHERE customer_id = ?", c)).isZero();
      assertThat(count("SELECT COUNT(*) FROM customer_follow_up WHERE customer_id = ?", c)).isZero();
      assertThat(count("SELECT COUNT(*) FROM customer_tag_link WHERE customer_id = ?", c)).isZero();
    };
    probe("POST", by, base + c + "/disable", base + MISSING + "/disable", Map.of("reason", "禁用"), true, same);
    probe("POST", by, base + c + "/enable", base + MISSING + "/enable", Map.of("reason", "启用"), true, same);
    probe("POST", by, base + c + "/notes", base + MISSING + "/notes", Map.of("content", "备注"), true, same);
    probe("POST", by, base + c + "/follow-ups", base + MISSING + "/follow-ups", Map.of("content", "跟进"), false, same);
    probe("POST", by, base + c + "/tags", base + MISSING + "/tags", Map.of("tagIds", List.of(1)), false, same);
    probe("DELETE", by, base + c + "/tags/1", base + MISSING + "/tags/1", Map.of(), false, same);
    probe("POST", by, base + c + "/withdraw-addresses/block", base + MISSING + "/withdraw-addresses/block", Map.of("ref", 1, "reason", "拉黑"), true, same);
  }

  @Test
  @app.crm.arch.ScopeProbe({"POST /api/admin/kyc/customers/{customerId}/revoke", "POST /api/admin/kyc/customers/{customerId}/reset-reject",
      "POST /api/admin/kyc/customers/{customerId}/doc-no", "POST /api/admin/kyc/customers/{customerId}/purge"})
  @DisplayName("KYC 撤销认证 / 重置驳回次数 / 看证件号 / 清理证件资料：范围外的客户和不存在的响应一样（404），客户 KYC 状态不变")
  void kycCustomers() throws Exception {
    Who by = prober();
    // 有一份 KYC 的客户（没有 KYC 的客户范围内也回 404 KYC_NOT_FOUND，正向对照就证明不了什么）
    long c = count("SELECT customer_id FROM kyc_application WHERE id = ?", kycOf());
    jdbc.update("UPDATE approval SET status = 'WITHDRAWN' WHERE type = 'KYC' AND ref_id IN (SELECT CAST(id AS CHAR) FROM kyc_application WHERE customer_id = ?)", c);
    String base = "/api/admin/kyc/customers/";
    String before = one("SELECT CONCAT(status, '/', kyc_locked, '/', COALESCE(kyc_verified_at, '-')) FROM customer WHERE id = ?", c);
    Runnable same = () -> assertThat(one("SELECT CONCAT(status, '/', kyc_locked, '/', COALESCE(kyc_verified_at, '-')) FROM customer WHERE id = ?", c)).isEqualTo(before);
    probe("POST", by, base + c + "/revoke", base + MISSING + "/revoke", Map.of("reason", "撤销"), false, same);
    probe("POST", by, base + c + "/reset-reject", base + MISSING + "/reset-reject", Map.of(), false, same);
    probe("POST", by, base + c + "/doc-no", base + MISSING + "/doc-no", Map.of(), false, same);
    probe("POST", by, base + c + "/purge", base + MISSING + "/purge", Map.of("reason", "清理"), false, same);
    inScopeFound(by, c, "POST", base + c + "/doc-no", Map.of());
    inScopeFound(by, c, "POST", base + c + "/reset-reject", Map.of());
    inScopeFound(by, c, "POST", base + c + "/revoke", Map.of("reason", "撤销"));
    inScopeFound(by, c, "POST", base + c + "/purge", Map.of("reason", "清理"));
  }

  @Test
  @app.crm.arch.ScopeProbe({"POST /api/admin/approvals/{id}/claim", "POST /api/admin/approvals/{id}/release", "POST /api/admin/approvals/{id}/approve",
      "POST /api/admin/approvals/{id}/reject", "POST /api/admin/approvals/{id}/withdraw", "POST /api/admin/kyc/approvals/{approvalId}/reject"})
  @DisplayName("审批单的领取 / 放弃 / 通过 / 驳回 / 撤回、KYC 专用驳回：涉及范围外客户的审批单和不存在的响应一样（404），单子状态、步骤不变（审批中心范围外不记越权访问，见遗留）")
  void approvals() throws Exception {
    Who by = prober();
    long app = kycOf();
    long a = count("SELECT id FROM approval WHERE type = 'KYC' AND ref_id = ?", String.valueOf(app));
    try {
      Runnable same = () -> {
        assertThat(statusOf(a)).isEqualTo("PENDING");
        assertThat(claimedBy(a)).isNull();
        assertThat(steps(a)).isZero();
      };
      String base = "/api/admin/approvals/";
      probe("POST", by, base + a + "/claim", base + MISSING + "/claim", Map.of(), false, same);
      probe("POST", by, base + a + "/release", base + MISSING + "/release", Map.of("reason", "放弃"), false, same);
      probe("POST", by, base + a + "/approve", base + MISSING + "/approve", Map.of(), false, same);
      probe("POST", by, base + a + "/reject", base + MISSING + "/reject", Map.of("reason", "驳回"), false, same);
      probe("POST", by, base + a + "/withdraw", base + MISSING + "/withdraw", Map.of("reason", "撤回"), false, same);
      probe("POST", by, "/api/admin/kyc/approvals/" + a + "/reject", "/api/admin/kyc/approvals/" + MISSING + "/reject",
          AdminKycTest.rejectBody("SELFIE", "UNREADABLE", null, null), false, same);
    } finally {
      jdbc.update("UPDATE approval SET status = 'WITHDRAWN' WHERE id = ?", a);
    }
  }

  @Autowired app.crm.kyc.internal.KycService kyc;
  @Autowired app.crm.funds.api.Wallets wallets;

  /** 一位不归任何销售的客户交一份 KYC（会生成一张 KYC 审批单），返回认证单号 */
  long kycOf() {
    long id = customer();
    customers.markEmailVerified(id, LocalDateTime.of(2026, 12, 1, 3, 0));
    Map<String, app.crm.kyc.api.Kyc.Upload> m = new java.util.LinkedHashMap<>();
    for (String k : List.of("ID_FRONT", "ID_BACK")) {
      m.put(k, new app.crm.kyc.api.Kyc.Upload(k, "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 9, 8, 7, (byte) k.length()}));
    }
    return kyc.submit(id, app.crm.kyc.KycSamples.of("ID_CARD", "11010119900101" + (1000 + System.nanoTime() % 9000), "2030-12-31", "1990-01-01", "TH", "TH", m),
        "198.51.100.7");
  }

  @Test
  @DisplayName("#328 审查 🟢4 正向：名下范围的员工对自己名下客户照常能解除限制（200、限制已解除），不记越权访问")
  void ownScopeCanRelease() throws Exception {
    Who by = own(List.of("FK-01", "FK-02"));
    long c = customer();
    wallets.createBoth(c);
    jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", by.id(), c);
    long r = restriction(c, "WITHDRAWAL", "ACTIVE");
    long o0 = overreach(by);
    post("/api/admin/risk/restrictions/" + r + "/release", by, Map.of("reason", "核查完毕", "confirm", true)).andExpect(status().isOk());
    assertThat(restrictionStatus(r)).isEqualTo("RELEASED");
    assertThat(overreach(by)).isEqualTo(o0);
  }
}
