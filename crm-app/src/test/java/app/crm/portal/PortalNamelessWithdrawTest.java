package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.kyc.KycSamples;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.internal.KycService;
import app.crm.kyc.internal.KycTestHooks;
import app.crm.testsupport.LockWaits;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * crm-nameless-withdraw#1（#165 复审实测的主流程 🔴）：门户注册不收姓名、KYC 通过也不回写姓名，自己注册的客户 {@code customer.name} 是空的。
 * 以前提交出金时审计经办人 / 审批发起人直接用 {@code customer.name()} → audit_log.actor_name 为 null → 500；撤回同样。
 * 主流程：没有姓名的客户认证通过、钱包有钱 → 门户提交出金 2xx；审计经办人、审批发起人都是客户号（撤回见方法里的说明）。
 */
class PortalNamelessWithdrawTest extends PortalTestSupport {
  private static final String ADDRESS = "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu";

  @Autowired
  KycService kycService;
  @Autowired
  WalletOps walletOps;
  @Autowired
  PlatformTransactionManager txm;
  @Autowired
  Environment env;
  Long reviewer;

  /** 删掉本类建的审核员：申请单上的经办人先置空（客户和申请单照旧留着，见 arch/LeftoverRowsBaseline） */
  @org.junit.jupiter.api.AfterEach
  void deleteReviewer() {
    if (reviewer == null) return;
    jdbc.update("UPDATE kyc_application SET decided_by = NULL WHERE decided_by = ?", reviewer);
    assertThat(jdbc.update("DELETE FROM staff WHERE id = ?", reviewer)).as("审核员删掉了").isEqualTo(1);
    reviewer = null;
  }

  @Test
  @DisplayName("没有姓名的客户（门户注册不收姓名、KYC 通过不回写）：认证、入金后门户提交出金 2xx、冻结 100.00；审计经办人和审批发起人都是客户号。出金码：先被\"低于下限\"拒不用掉码，同一个码两个标签页同时提交只成一笔（另一笔 USED_UP）")
  void namelessCustomerSubmitsAndWithdraws() throws Exception {
    String email = uniqueEmail("nameless-");
    long c = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.ofInstant(T0.minus(Duration.ofDays(30)), ZoneOffset.UTC));
    Cookie session = postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
    assertThat(session).isNotNull();

    // 认证：门户提交 KYC → 审核通过（通过不回写姓名，这是现状，产品决定另排）
    Map<String, String> params = new HashMap<>();
    params.put("docType", "ID_CARD");
    params.put("docNo", "110101199001017799");
    params.put("expiry", "2030-12-31");
    params.put("birthDate", "1990-01-01");
    params.put("country", "TH");
    params.put("nationality", "TH");
    params.put("fullName", KycSamples.NAME);
    params.put("address", KycSamples.ADDRESS);
    params.put("phone", KycSamples.PHONE);
    params.put("terms", Kyc.AGREEMENTS.get("TERMS"));
    params.put("risk", Kyc.AGREEMENTS.get("RISK"));
    Map<String, MockMultipartFile> uploads = Map.of(
        "front", new MockMultipartFile("front", "front.jpg", "image/jpeg", KycSamples.jpeg(8)),
        "back", new MockMultipartFile("back", "back.jpg", "image/jpeg", KycSamples.jpeg(12)),
        "selfie", new MockMultipartFile("selfie", "selfie.jpg", "image/jpeg", KycSamples.jpeg(16)),
        "addressProof", new MockMultipartFile("addressProof", "addr.jpg", "image/jpeg", KycSamples.jpeg(24)));
    postMultipart("/api/portal/kyc", params, uploads, session).andExpect(status().isOk());
    long app = jdbc.queryForObject("SELECT id FROM kyc_application WHERE customer_id = ? ORDER BY id DESC LIMIT 1", Long.class, c);
    // 审核员本类自建自删（#145 复审 🟡2：原来按名字复用"审核员"，靠字母序在前面的 PortalKycB2Test 建好；单独跑时会多留一个员工）
    reviewer = staff("审核员-无名出金-" + java.util.UUID.randomUUID().toString().substring(0, 8));
    KycTestHooks.approve(kycService, app, reviewer);
    assertThat(jdbc.queryForObject("SELECT status FROM customer WHERE id = ?", String.class, c)).as("认证通过").isEqualTo("ACTIVE");
    assertThat(jdbc.queryForObject("SELECT name FROM customer WHERE id = ?", String.class, c)).as("前提：客户没有姓名").isNull();
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, c);

    // 入金（经 WalletOps，带流水）
    new TransactionTemplate(txm).executeWithoutResult(st -> walletOps.credit(c, Wallets.MAIN, new BigDecimal("500.00"), null));

    // 提交出金
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "withdraw"), session).andExpect(status().isOk());
    String code = codeSentTo(email);
    String codeState = "SELECT CONCAT(IF(used_at IS NULL, 'unused', 'used'), '/', tries) FROM customer_email_code WHERE email_lc = ? AND purpose = 'WITHDRAW'"
        + " ORDER BY id DESC LIMIT 1";
    // crm-regression-fix-a#1 X11 / X34：先用这个码提交一笔低于下限的 → 400 WITHDRAW_BELOW_MIN，不建单、码没用掉（以前先核销码，填错金额要重新发码）
    int fundRows = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", Integer.class, c);
    postJson("/api/portal/withdrawals", Map.of("chain", "TRC20", "address", ADDRESS, "amount", "5.00", "code", code, "requestId", "nameless-wdr-min"), session)
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("WITHDRAW_BELOW_MIN"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", Integer.class, c)).as("低于下限：没建单").isEqualTo(fundRows);
    assertThat(jdbc.queryForObject(codeState, String.class, email.toLowerCase())).as("低于下限：码没用掉").isEqualTo("unused/0");
    // 同一个码改对金额，两个标签页同时提交（不同请求编号）：都排在客户行的锁后面（闸门），放开后只有一个建单，另一个 400 CODE_INVALID / USED_UP
    List<String> rids = List.of("nameless-wdr-1", "nameless-wdr-2");
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    List<java.util.concurrent.Future<org.springframework.mock.web.MockHttpServletResponse>> fs = new java.util.ArrayList<>();
    try (java.sql.Connection g = LockWaits.connect(env)) {
      g.setAutoCommit(false);
      try (java.sql.PreparedStatement ps = g.prepareStatement("SELECT id FROM customer WHERE id = ? FOR UPDATE")) {
        ps.setLong(1, c);
        ps.execute();
      }
      for (String rid : rids) {
        fs.add(pool.submit(() -> postJson("/api/portal/withdrawals",
            Map.of("chain", "TRC20", "address", ADDRESS, "amount", "100.00", "code", code, "requestId", rid), session).andReturn().getResponse()));
      }
      long t = LockWaits.threadId(g);
      LockWaits.await(env, t, () -> LockWaits.waitingFor(env, t), 2, fs, "等客户行的出金提交");
      assertThat(fs.stream().filter(java.util.concurrent.Future::isDone).count()).as("闸门没放开时两个提交都在排队").isZero();
      g.rollback();
    } finally {
      pool.shutdown();
    }
    String winner = null;
    JsonNode submitted = null;
    for (int i = 0; i < 2; i++) {
      org.springframework.mock.web.MockHttpServletResponse r = fs.get(i).get();
      if (r.getStatus() == 200) {
        winner = rids.get(i);
        submitted = JSON.readTree(r.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
      } else {
        assertThat(r.getStatus()).as("同一个码的另一笔").isEqualTo(400);
        JsonNode lost = JSON.readTree(r.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(lost.path("code").asString()).isEqualTo("CODE_INVALID");
        assertThat(lost.path("reason").asString()).isEqualTo("USED_UP");
      }
    }
    assertThat(winner).as("正好一笔成功").isNotNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", Integer.class, c)).as("只建一张单").isEqualTo(fundRows + 1);
    assertThat(jdbc.queryForObject(codeState, String.class, email.toLowerCase())).as("提交成功：码用掉了").isEqualTo("used/0");
    assertThat(submitted.path("status").asString()).as("crm-batch-b#1：对外状态码").isEqualTo("REVIEWING");
    long fund = jdbc.queryForObject("SELECT id FROM fund_tx WHERE type = 'WITHDRAW' AND customer_id = ? AND request_id = ?", Long.class, c, winner);
    assertThat(jdbc.queryForObject("SELECT frozen FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", BigDecimal.class, c)).isEqualByComparingTo("100.00");
    assertThat(jdbc.queryForObject("SELECT initiator_name FROM approval WHERE ref_id = ? ORDER BY id DESC LIMIT 1", String.class, String.valueOf(fund)))
        .as("审批发起人：客户号").isEqualTo(no);
    List<String> submitActors = jdbc.queryForList(
        "SELECT DISTINCT actor_name FROM audit_log WHERE actor_type = 'CUSTOMER' AND actor_id = ? AND object_id = ?", String.class, c, String.valueOf(fund));
    assertThat(submitActors).as("提交出金的审计经办人：客户号").containsExactly(no);

    // 撤回待审出金（#165 修好事务后这条路 2xx）：冻结回 0、可用回 500；审批单变已撤回；提交、撤回的审计经办人都是客户号（没有姓名时兜底）
    long approvalId = jdbc.queryForObject("SELECT id FROM approval WHERE ref_id = ? ORDER BY id DESC LIMIT 1", Long.class, String.valueOf(fund));
    String countAudit = "SELECT COUNT(*) FROM audit_log WHERE actor_type = 'CUSTOMER' AND actor_id = ? AND object_type = 'approval' AND object_id = ?";
    int auditBefore = jdbc.queryForObject(countAudit, Integer.class, c, String.valueOf(approvalId));
    JsonNode cancelled = body(postJson("/api/portal/withdrawals/" + winner + "/cancel", Map.of(), session).andExpect(status().is2xxSuccessful()));
    assertThat(cancelled.path("status").asString()).as("crm-batch-b#1：对外状态码").isEqualTo("CANCELLED");
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, fund)).isEqualTo("WITHDRAWN");
    assertThat(jdbc.queryForObject("SELECT frozen FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", BigDecimal.class, c)).as("冻结回 0").isEqualByComparingTo("0");
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", BigDecimal.class, c)).isEqualByComparingTo("500.00");
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, approvalId)).as("审批单撤回").isEqualTo("WITHDRAWN");
    assertThat(jdbc.queryForObject(countAudit, Integer.class, c, String.valueOf(approvalId))).as("撤回记了审计（对象是审批单）").isGreaterThan(auditBefore);
    List<String> allActors = jdbc.queryForList("SELECT DISTINCT actor_name FROM audit_log WHERE actor_type = 'CUSTOMER' AND actor_id = ?"
        + " AND ((object_type = 'fund_tx' AND object_id = ?) OR (object_type = 'approval' AND object_id = ?))", String.class, c, String.valueOf(fund), String.valueOf(approvalId));
    assertThat(allActors).as("提交、撤回的审计经办人都是客户号").containsExactly(no);
  }
}
