package app.crm.admin.auth;

import app.crm.kyc.KycSamples;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.internal.KycService;
import app.crm.sales.api.SalesRules;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 后台 {@code /api/admin/kyc}（第 2 轮 🟡9、🟡2）：
 * <ul>
 *   <li>权限点：看审核页、驳回要 SP-02，看证件 KH-03，重置驳回次数 KH-04，撤销认证 KH-13；没有的 403，库、审计、文件都不变；有的照常做并记审计；</li>
 *   <li>驳回项、原因的长度：和 V9 的列长一致，超长在入口 400，不撞库 500，也不留下半截驳回项；</li>
 *   <li>真并发（闸门 + data_lock_waits）：第 3 次驳回 vs 重置驳回次数（以前 5 次测 5 次死锁回 500）、通过 vs 驳回、提交 vs 驳回。</li>
 * </ul>
 */
class AdminKycTest extends ApprovalTestSupport {
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);

  @Autowired
  KycService kyc;
  @Autowired
  Customers customers;
  @Autowired
  Wallets wallets;
  @Autowired
  SalesRules sales;
  @Autowired
  OpsController opsController;

  /** 这套上下文自己的服务器命令令牌（不读文件，见 OpsController.tokenForTests） */
  String opsToken() {
    return opsController.tokenForTests();
  }

  long customer() {
    String email = "kyc-admin" + SEQ.incrementAndGet() + "@example.test";
    LocalDateTime at = LocalDateTime.parse("2026-01-01T00:00:00");
    long id = customers.create(new Customers.NewCustomer(email, email, "x", "TH", "李四", null, null, "NATURAL", null, "127.0.0.1", at));
    customers.markEmailVerified(id, at);
    wallets.createBoth(id);
    sales.firstSegment(id, null, "TH", java.time.LocalDateTime.of(2026, 12, 1, 3, 0));
    return id;
  }

  Kyc.Submit idCard() {
    Map<String, Kyc.Upload> m = new LinkedHashMap<>();
    for (String k : List.of("ID_FRONT", "ID_BACK")) {
      m.put(k, new Kyc.Upload(k, "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 9, 8, 7, (byte) k.length()}));
    }
    return KycSamples.of("ID_CARD", "11010119900101" + (1000 + SEQ.incrementAndGet() % 9000), "2030-12-31", "1990-01-01", "TH", "TH", m);
  }

  /** 交一份；上一份被驳回时按 B2 补件：只重传被驳回的那几项文件（G5） */
  long submit(long customerId) {
    List<String> rejected = jdbc.queryForList("SELECT r.item FROM kyc_reject_item r WHERE r.application_id = (SELECT a.id FROM kyc_application a"
        + " WHERE a.customer_id = ? AND a.status = 'REJECTED' AND a.version_no = (SELECT MAX(b.version_no) FROM kyc_application b WHERE b.customer_id = ?))",
        String.class, customerId, customerId);
    if (rejected.isEmpty()) return kyc.submit(customerId, idCard(), "198.51.100.7");
    return kyc.submit(customerId, KycSamples.resubmitFiles(KycSamples.files(rejected.toArray(String[]::new))), "198.51.100.7");
  }

  long approvalOf(long applicationId) {
    return count("SELECT id FROM approval WHERE type = 'KYC' AND ref_id = ?", String.valueOf(applicationId));
  }

  long firstDoc(long applicationId) {
    return count("SELECT MIN(id) FROM kyc_doc WHERE application_id = ?", applicationId);
  }

  long kycAudits(String action) {
    return count("SELECT COUNT(*) FROM audit_log WHERE action = ?", action);
  }

  long rejectItems(long applicationId) {
    return count("SELECT COUNT(*) FROM kyc_reject_item WHERE application_id = ?", applicationId);
  }

  String appStatus(long applicationId) {
    return jdbc.queryForObject("SELECT status FROM kyc_application WHERE id = ?", String.class, applicationId);
  }

  Map<String, Object> customerRow(long id) {
    return jdbc.queryForMap("SELECT status, kyc_locked, kyc_verified_at FROM customer WHERE id = ?", id);
  }

  ResultActions getKyc(String path, Who by) throws Exception {
    return mvc.perform(get(path).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(by.c()));
  }

  static Map<String, Object> rejectBody(String item, String code, String text, String reason) {
    Map<String, Object> i = new LinkedHashMap<>();
    i.put("item", item);
    i.put("reasonCode", code);
    i.put("reasonText", text);
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("items", List.of(i));
    b.put("reason", reason);
    return b;
  }

  @Test
  @DisplayName("AC-02-05 🟡9 权限点：没有 SP-02 / KH-03 / KH-04 / KH-13 的（财务）一律 403，认证单、客户、驳回项、审计都不变")
  void 没有权限点一律403() throws Exception {
    Who fn = who("fn", "财务小张");
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    long doc = firstDoc(app);
    Map<String, Object> custBefore = customerRow(cid);
    long viewAudits = kycAudits("查看证件");
    long revokeAudits = kycAudits("撤销认证");
    long resetAudits = kycAudits("重置 KYC 驳回次数");
    long rejectAudits = audits(approval);

    getKyc("/api/admin/kyc/" + app, fn).andExpect(status().isForbidden());
    getKyc("/api/admin/kyc/" + app + "/doc/" + doc, fn).andExpect(status().isForbidden());
    assertThat(kycAudits("查看证件")).as("没看到就不记查看证件").isEqualTo(viewAudits);
    post("/api/admin/kyc/approvals/" + approval + "/reject", fn, rejectBody("ID_FRONT", "UNREADABLE", "看不清", "看不清")).andExpect(status().isForbidden());
    assertThat(rejectItems(app)).isZero();
    assertThat(appStatus(app)).isEqualTo("SUBMITTED");
    assertThat(statusOf(approval)).isEqualTo("PENDING");
    assertThat(audits(approval)).isEqualTo(rejectAudits);
    post("/api/admin/kyc/customers/" + cid + "/revoke", fn, Map.of("reason", "测试")).andExpect(status().isForbidden());
    assertThat(kycAudits("撤销认证")).isEqualTo(revokeAudits);
    post("/api/admin/kyc/customers/" + cid + "/reset-reject", fn).andExpect(status().isForbidden());
    assertThat(kycAudits("重置 KYC 驳回次数")).isEqualTo(resetAudits);
    assertThat(customerRow(cid)).isEqualTo(custBefore);
  }

  @Test
  @DisplayName("B2：KYC 单不能走审批中心的通用驳回（只有一段文字、没有驳回项）——400 REJECT_ITEMS_REQUIRED，审批单、认证单、站内信都不变；以前会变成\"驳回了但没有要补的项\"，客户什么都不传就能再交一版")
  void 通用驳回不收KYC() throws Exception {
    Who cs = who("cs", "客服小通");
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    post("/api/admin/approvals/" + approval + "/claim", cs).andExpect(status().isOk());
    long auditsBefore = audits(approval);
    post("/api/admin/approvals/" + approval + "/reject", cs, Map.of("reason", "材料不全")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REJECT_ITEMS_REQUIRED"));
    assertThat(statusOf(approval)).as("还是领取着、没结束").isEqualTo("CLAIMED");
    assertThat(audits(approval)).as("不记驳回审计").isEqualTo(auditsBefore);
    assertThat(appStatus(app)).isEqualTo("SUBMITTED");
    assertThat(rejectItems(app)).isZero();
    assertThat(count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-06'", cid)).isZero();
    // 逐项驳回照常
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("SELFIE", "UNREADABLE", null, null)).andExpect(status().isOk());
    assertThat(appStatus(app)).isEqualTo("REJECTED");
  }

  @Test
  @DisplayName("AC-02-05、AC-02-07（重置驳回次数记一条审计、次数清零） 🟡9 有权限点的（客服）：看审核页、看证件（每次记审计）、逐项驳回（审批单 REJECTED、驳回项入库、客户收到 E-06）、重置、撤销都记审计")
  void 有权限点照常做并记审计() throws Exception {
    Who cs = who("cs", "客服小王");
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);

    getKyc("/api/admin/kyc/" + app, cs).andExpect(status().isOk()).andExpect(jsonPath("$.customerName").value("李四"))
        .andExpect(jsonPath("$.approvalNo").isNotEmpty());
    long viewAudits = kycAudits("查看证件");
    getKyc("/api/admin/kyc/" + app + "/doc/" + firstDoc(app), cs).andExpect(status().isOk());
    getKyc("/api/admin/kyc/" + app + "/doc/" + firstDoc(app), cs).andExpect(status().isOk());
    assertThat(kycAudits("查看证件")).as("看一次记一次").isEqualTo(viewAudits + 2);

    post("/api/admin/approvals/" + approval + "/claim", cs).andExpect(status().isOk());
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", "UNREADABLE", "照片看不清", "正面看不清")).andExpect(status().isOk());
    assertThat(statusOf(approval)).isEqualTo("REJECTED");
    assertThat(appStatus(app)).isEqualTo("REJECTED");
    assertThat(rejectItems(app)).isEqualTo(1);
    assertThat(audits(approval, "驳回")).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-06'", cid)).isEqualTo(1);

    long resetAudits = kycAudits("重置 KYC 驳回次数");
    post("/api/admin/kyc/customers/" + cid + "/reset-reject", cs).andExpect(status().isOk());
    assertThat(kycAudits("重置 KYC 驳回次数")).isEqualTo(resetAudits + 1);
    assertThat(count("SELECT MAX(reject_count) FROM kyc_application WHERE customer_id = ?", cid)).isZero();

    // 通过后再撤销
    long app2 = submit(cid);
    long approval2 = approvalOf(app2);
    post("/api/admin/approvals/" + approval2 + "/claim", cs).andExpect(status().isOk());
    post("/api/admin/approvals/" + approval2 + "/approve", cs).andExpect(status().isOk());
    assertThat(customerRow(cid).get("status")).isEqualTo("ACTIVE");
    long revokeAudits = kycAudits("撤销认证");
    post("/api/admin/kyc/customers/" + cid + "/revoke", cs, Map.of("reason", "证件是别人的")).andExpect(status().isOk());
    assertThat(kycAudits("撤销认证")).isEqualTo(revokeAudits + 1);
    assertThat(customerRow(cid).get("status")).isEqualTo("REGISTERED");
  }

  @Test
  @DisplayName("🟡9 驳回项、原因长度和 V9 列长一致：项名 33 字、原因代码 33 字、补充说明 501 字、汇总原因 501 字、没写原因、没勾项都 400，不留半截驳回项")
  void 驳回项长度() throws Exception {
    Who cs = who("cs", "客服小李");
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    post("/api/admin/approvals/" + approval + "/claim", cs).andExpect(status().isOk());
    long auditsBefore = audits(approval);
    String s33 = "A".repeat(33);
    String t501 = "字".repeat(501);
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody(s33, "UNREADABLE", "x", "x")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REJECT_ITEM_INVALID"));
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", s33, "x", "x")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REJECT_REASON_INVALID"));
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", "UNREADABLE", t501, "x")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REJECT_REASON_INVALID"));
    // B2：原因码只认清单（以前任何字母数字都收）；请求里的总原因 reason 不再使用（后端生成），原来这里断言它超长 400，改成断言清单外的码 400
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", "BLURRY", "x", "x")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REJECT_REASON_INVALID"));
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("SELFIE_X", "UNREADABLE", "x", "x")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REJECT_ITEM_INVALID"));
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", " ", " ", "x")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REJECT_REASON_REQUIRED"));
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, Map.of("items", List.of(), "reason", "x")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REJECT_ITEMS_REQUIRED"));
    assertThat(rejectItems(app)).as("被拒的都不留驳回项").isZero();
    assertThat(statusOf(approval)).isEqualTo("CLAIMED");
    assertThat(appStatus(app)).isEqualTo("SUBMITTED");
    assertThat(audits(approval)).isEqualTo(auditsBefore);
    // 刚好到上限的能过：补充说明 500（B2 起项和原因码只认清单，长度上限只剩补充说明；请求里的汇总原因不再使用，写多长都不影响）
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", "OTHER", "字".repeat(500), "字".repeat(501)))
        .andExpect(status().isOk());
    assertThat(rejectItems(app)).isEqualTo(1);
  }

  /** 一位客服领好这张单，返回客服 */
  Who claimed(long approval, String name) throws Exception {
    Who cs = who("cs", name);
    post("/api/admin/approvals/" + approval + "/claim", cs).andExpect(status().isOk());
    return cs;
  }

  /** 累计驳回到 2 次，再交第 3 份、领好，返回 [客户, 第 3 份, 审批单] */
  long[] twoRejections(Who cs) throws Exception {
    long cid = customer();
    for (int i = 0; i < 2; i++) {
      long app = submit(cid);
      long approval = approvalOf(app);
      post("/api/admin/approvals/" + approval + "/claim", cs).andExpect(status().isOk());
      post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", "UNREADABLE", "看不清", "看不清")).andExpect(status().isOk());
    }
    long app = submit(cid);
    long approval = approvalOf(app);
    post("/api/admin/approvals/" + approval + "/claim", cs).andExpect(status().isOk());
    return new long[] {cid, app, approval};
  }

  @Test
  @DisplayName("🟡2 真并发：第 3 次驳回先排队、重置驳回次数后排队（闸门卡认证单），两个都 200，不死锁；驳回先生效（单子 REJECTED），重置在后把锁打开、累计驳回次数清零")
  void 第三次驳回对重置_驳回在前() throws Exception {
    Who cs = who("cs", "客服甲");
    long[] x = twoRejections(cs);
    var r = race("SELECT a.id FROM kyc_application a WHERE a.id = ? FOR UPDATE OF a", x[1],
        () -> post("/api/admin/kyc/approvals/" + x[2] + "/reject", cs, rejectBody("ID_BACK", "UNREADABLE", "看不清", "看不清")).andReturn(),
        () -> post("/api/admin/kyc/customers/" + x[0] + "/reset-reject", cs).andReturn());
    assertThat(r).as("改前：死锁，输的一方 409 STATE_CHANGED（审查实测 5 次 5 次）").extracting(Object::toString).containsExactly("200 OK", "200 OK");
    assertThat(appStatus(x[1])).isEqualTo("REJECTED");
    // 客户行先被驳回拿到：驳回做完（第 3 次，锁上）后重置才进来，重置把锁打开、次数清零
    assertThat(customerRow(x[0]).get("kyc_locked")).isEqualTo(false);
    assertThat(count("SELECT MAX(reject_count) FROM kyc_application WHERE customer_id = ?", x[0])).isZero();
  }

  @Test
  @DisplayName("🟡2 真并发：重置驳回次数先排队、第 3 次驳回后排队，两个都 200；重置在前，驳回只算 1 次、不锁")
  void 第三次驳回对重置_重置在前() throws Exception {
    Who cs = who("cs", "客服乙");
    long[] x = twoRejections(cs);
    var r = race("SELECT a.id FROM kyc_application a WHERE a.id = ? FOR UPDATE OF a", x[1],
        () -> post("/api/admin/kyc/customers/" + x[0] + "/reset-reject", cs).andReturn(),
        () -> post("/api/admin/kyc/approvals/" + x[2] + "/reject", cs, rejectBody("ID_BACK", "UNREADABLE", "看不清", "看不清")).andReturn());
    assertThat(r).extracting(Object::toString).containsExactly("200 OK", "200 OK");
    assertThat(customerRow(x[0]).get("kyc_locked")).isEqualTo(false);
    assertThat(count("SELECT reject_count FROM kyc_application WHERE id = ?", x[1])).isEqualTo(1);
  }

  @Test
  @DisplayName("🟡9 真并发：同一张单通过和驳回同时提交，只有一个生效（另一个 409），没有 500；客户状态和单子一致")
  void 通过对驳回() throws Exception {
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    Who cs = claimed(approval, "客服丙");
    var r = race("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", cid,
        () -> post("/api/admin/approvals/" + approval + "/approve", cs).andReturn(),
        () -> post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", "UNREADABLE", "看不清", "看不清")).andReturn());
    assertThat(r.get(0).toString()).isEqualTo("200 OK");
    assertThat(r.get(1).status()).as(r.toString()).isEqualTo(409);
    assertThat(appStatus(app)).isEqualTo("APPROVED");
    assertThat(statusOf(approval)).isEqualTo("APPROVED");
    assertThat(customerRow(cid).get("status")).isEqualTo("ACTIVE");
    assertThat(rejectItems(app)).as("输的一方不留驳回项").isZero();
  }

  /**
   * 锁顺序机器检查初跑查出的 A 类（Amos 2026-12-12 定改代码）：KYC 驳回接口以前自己先锁 客户行 → 认证单 → 审批单，再进审批中心又锁一遍；
   * 通过 / 驳回交回处理器时又重锁认证单。现在由审批中心锁一次、把锁住的认证单（KycService.ReviewLock）交回处理器。
   * 真并发两个方向各 5 轮（闸门卡客户行）：先排队的生效，另一个 409 FINISHED，没有 500、不死锁；单子、审批单、客户状态、驳回项一致。
   * <p>这组和下面"驳回对重置"五轮只防回归、证明不了修复（PR #24 联合审查 🟡2：在 staging 旧代码上也全过——旧写法重锁的是本事务已锁着的同一行，
   * 碰不出死锁）；旧写法由 {@code LockOrderTest}（锁顺序机器检查）拦。能证明修复的是"批量领取单号交错"那条（旧代码 5 轮 5 次死锁）。
   */
  void approveVsReject(boolean approveFirst) throws Exception {
    for (int i = 0; i < 5; i++) {
      // 每轮清一次限次计数（登录、接受邀请按 IP 每分钟限次，5 轮会超）
      redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
        c.serverCommands().flushDb();
        return null;
      });
      long cid = customer();
      long app = submit(cid);
      long approval = approvalOf(app);
      Who cs = claimed(approval, "客服锁序" + i);
      Object custBefore = customerRow(cid).get("status");
      java.util.concurrent.Callable<Object> approve = () -> post("/api/admin/approvals/" + approval + "/approve", cs).andReturn();
      java.util.concurrent.Callable<Object> reject = () -> post("/api/admin/kyc/approvals/" + approval + "/reject", cs,
          rejectBody("ID_FRONT", "UNREADABLE", "看不清", "看不清")).andReturn();
      var r = race("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", cid, approveFirst ? approve : reject, approveFirst ? reject : approve);
      String round = "第 " + (i + 1) + " 轮 " + r;
      assertThat(r.get(0).toString()).as(round).isEqualTo("200 OK");
      assertThat(r.get(1).status()).as(round).isEqualTo(409);
      assertThat(r.get(1).code()).as(round + "：后到的一方看到单子已结束（PR #24 联合审查 🟡2，精确到错误码）").isEqualTo("FINISHED");
      assertThat(appStatus(app)).as(round).isEqualTo(approveFirst ? "APPROVED" : "REJECTED");
      assertThat(statusOf(approval)).as(round).isEqualTo(approveFirst ? "APPROVED" : "REJECTED");
      assertThat(customerRow(cid).get("status")).as(round).isEqualTo(approveFirst ? "ACTIVE" : custBefore);
      assertThat(rejectItems(app)).as(round + "：驳回项只在驳回生效时留下").isEqualTo(approveFirst ? 0 : 1);
    }
  }

  @Test
  @DisplayName("A 类（锁顺序机器检查初跑）：通过在前、驳回在后，5 轮：通过生效、驳回 409，不死锁、不留驳回项")
  void 通过对驳回_五轮_通过在前() throws Exception {
    approveVsReject(true);
  }

  @Test
  @DisplayName("A 类（锁顺序机器检查初跑）：驳回在前、通过在后，5 轮：驳回生效、通过 409，不死锁")
  void 通过对驳回_五轮_驳回在前() throws Exception {
    approveVsReject(false);
  }

  /** 第 3 次驳回 vs 重置驳回次数，两个方向各 5 轮（闸门卡认证单）：两个都 200，不死锁；结果按谁先排队 */
  void rejectVsReset(boolean rejectFirst) throws Exception {
    for (int i = 0; i < 5; i++) {
      // 每轮清一次限次计数（登录、接受邀请按 IP 每分钟限次，5 轮会超）
      redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
        c.serverCommands().flushDb();
        return null;
      });
      Who cs = who("cs", "客服锁序重置" + i);
      long[] x = twoRejections(cs);
      java.util.concurrent.Callable<Object> reject = () -> post("/api/admin/kyc/approvals/" + x[2] + "/reject", cs,
          rejectBody("ID_BACK", "UNREADABLE", "看不清", "看不清")).andReturn();
      java.util.concurrent.Callable<Object> reset = () -> post("/api/admin/kyc/customers/" + x[0] + "/reset-reject", cs).andReturn();
      var r = race("SELECT a.id FROM kyc_application a WHERE a.id = ? FOR UPDATE OF a", x[1], rejectFirst ? reject : reset, rejectFirst ? reset : reject);
      String round = "第 " + (i + 1) + " 轮 " + r;
      assertThat(r).as(round).extracting(Object::toString).containsExactly("200 OK", "200 OK");
      assertThat(appStatus(x[1])).as(round).isEqualTo("REJECTED");
      assertThat(customerRow(x[0]).get("kyc_locked")).as(round).isEqualTo(false);
      if (rejectFirst) assertThat(count("SELECT MAX(reject_count) FROM kyc_application WHERE customer_id = ?", x[0])).as(round).isZero();
      else assertThat(count("SELECT reject_count FROM kyc_application WHERE id = ?", x[1])).as(round).isEqualTo(1);
    }
  }

  @Test
  @DisplayName("A 类（锁顺序机器检查初跑）：第 3 次驳回在前、重置驳回次数在后，5 轮：两个都 200，不死锁，重置在后把锁打开、次数清零")
  void 驳回对重置_五轮_驳回在前() throws Exception {
    rejectVsReset(true);
  }

  @Test
  @DisplayName("A 类（锁顺序机器检查初跑）：重置驳回次数在前、第 3 次驳回在后，5 轮：两个都 200，不死锁，驳回只算 1 次、不锁")
  void 驳回对重置_五轮_重置在前() throws Exception {
    rejectVsReset(false);
  }

  /** 交一份认证、领好、驳回，返回这张（已结束的）审批单 */
  long rejectedApproval(long cid, Who cs) throws Exception {
    long approval = approvalOf(submit(cid));
    post("/api/admin/approvals/" + approval + "/claim", cs).andExpect(status().isOk());
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", "UNREADABLE", "看不清", "看不清")).andExpect(status().isOk());
    return approval;
  }

  org.springframework.test.web.servlet.MvcResult claimBatch(Who k, List<Long> ids) {
    try {
      return post("/api/admin/approvals/claim-batch", k, Map.of("ids", ids)).andReturn();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * PR #24 联合审查 🟡1（锁顺序检查"循环只走一遍"漏报的存量）：批量领取以前在<b>一个事务里</b>按单号逐张"锁业务单 → 锁审批单"，
   * 第二张单的客户行排在第一张单的审批单之后（循环第二圈回头锁低层）。两个客户 X、Y 各有一张已驳回的旧单和一张新交的单，单号 X1 &lt; Y1 &lt; X2 &lt; Y2；
   * K1 批量领 [X1, Y2]、K2 批量领 [Y1, X2]：K1 拿着客户 X 等客户 Y，K2 拿着客户 Y 等客户 X → 死锁（旧代码 5 轮 5 次，输的一方整批回 409 STATE_CHANGED）。
   * 闸门卡 X1 的审批单：K1 锁好客户 X、认证单 X1 后在闸门上排队；K2 锁好客户 Y、做完 Y1，到 X2 去等客户 X；两个都在等锁后放开闸门。
   * 现在每张单单独一个事务（ApprovalAdminService.claimBatch），一个事务里只锁一张单的业务单和审批单：两个都 200，各领到 1 张、跳过 1 张（AC-16-52 的语义）。
   */
  @Test
  @DisplayName("🟡1 真并发 5 轮：两个批量领取单号交错（[X1, Y2] 和 [Y1, X2]，X1、Y1 已驳回），每张单单独一个事务、不死锁：两个都 200，各领到 1 张、跳过 1 张（旧代码一个事务锁多张 → 死锁 409）")
  void 批量领取单号交错不死锁() throws Exception {
    for (int i = 0; i < 5; i++) {
      redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
        c.serverCommands().flushDb();
        return null;
      });
      Who cs = who("cs", "客服驳回" + i);
      Who k1 = who("cs", "客服批量甲" + i);
      Who k2 = who("cs", "客服批量乙" + i);
      long x = customer();
      long y = customer();
      long x1 = rejectedApproval(x, cs);
      long y1 = rejectedApproval(y, cs);
      long x2 = approvalOf(submit(x));
      long y2 = approvalOf(submit(y));
      assertThat(List.of(x1, y1, x2, y2)).as("单号 X1 < Y1 < X2 < Y2").isSorted();
      var ra = new java.util.concurrent.atomic.AtomicReference<org.springframework.test.web.servlet.MvcResult>();
      var rb = new java.util.concurrent.atomic.AtomicReference<org.springframework.test.web.servlet.MvcResult>();
      List<Res> r = race("SELECT a.id FROM approval a WHERE a.id = ? FOR UPDATE OF a", x1,
          () -> ra.updateAndGet(o -> claimBatch(k1, List.of(x1, y2))), () -> rb.updateAndGet(o -> claimBatch(k2, List.of(y1, x2))));
      String round = "第 " + (i + 1) + " 轮 " + r;
      assertThat(r).as(round + "：不死锁（死锁时输的一方整批回滚成 409 STATE_CHANGED）").extracting(Object::toString).containsExactly("200 OK", "200 OK");
      for (var n : List.of(body(ra.get()), body(rb.get()))) {
        assertThat(n.get("claimed").asInt()).as(round).isEqualTo(1);
        assertThat(n.get("skipped").asInt()).as(round).isEqualTo(1);
      }
      assertThat(claimedBy(y2)).as(round).isEqualTo(k1.id());
      assertThat(claimedBy(x2)).as(round).isEqualTo(k2.id());
      assertThat(statusOf(x1)).as(round).isEqualTo("REJECTED");
      assertThat(statusOf(y1)).as(round).isEqualTo("REJECTED");
      assertThat(audits(x2, "领取")).as(round).isEqualTo(1);
      assertThat(audits(y2, "领取")).as(round).isEqualTo(1);
    }
  }

  // ------------------------------------------------------------------ PR #24 联合审查 🟡3：KYC 驳回走和"通过"同一条路径（ApprovalDecisions）

  /** 驳回被拒后什么都没留下：没有驳回项、认证单还是 SUBMITTED、审批单不是 REJECTED、驳回审计条数没变（rejectAudits 是被拒之前读的）、没有 E-06 */
  void noRejectSideEffects(long cid, long app, long approval, long rejectAudits, String why) {
    assertThat(rejectItems(app)).as(why + "：不留驳回项").isZero();
    assertThat(appStatus(app)).as(why).isEqualTo("SUBMITTED");
    assertThat(statusOf(approval)).as(why).isNotEqualTo("REJECTED");
    assertThat(audits(approval, "驳回")).as(why).isEqualTo(rejectAudits);
    assertThat(count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-06'", cid)).as(why).isZero();
  }

  /** 超管新建一个带 SP-01、SP-02（KYC 的审核权限点）的角色，放一位员工进去、领好这张单 */
  record Custom(long role, Who t) {}

  Custom reviewerInNewRole(Who sa, long approval) throws Exception {
    long role = body(post("/api/admin/roles", sa, Map.of("name", "认证审核员" + System.nanoTime() % 1_000_000, "dataScope", "ALL", "perms",
        List.of("SP-01", "SP-02", "KH-01"), "reason", "测试", "confirm", true)).andExpect(status().isOk())).get("id").asLong();
    Staff t = staff("cs", "认证审核员T");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, t.id());
    Who w = new Who(t, login(t, OFFICE_IP));
    post("/api/admin/approvals/" + approval + "/claim", w).andExpect(status().isOk());
    return new Custom(role, w);
  }

  @Test
  @DisplayName("🟡3 驳回前审批人被禁用（禁用先排队、驳回后排队，闸门卡审批人的员工行）：驳回在锁审批人时等禁用提交、看到已禁用 → 401，什么都不留（以前不锁审批人，照样驳回成功）")
  void 驳回前审批人被禁用() throws Exception {
    Who sa = who("sa", "超管禁用");
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    Custom c = reviewerInNewRole(sa, approval);
    long rejectAudits = audits(approval, "驳回");
    List<Res> r = race("SELECT s.id FROM staff s WHERE s.id = ? FOR UPDATE OF s", c.t().id(),
        () -> post("/api/admin/staff/" + c.t().id() + "/disable", sa, req()).andReturn(),
        () -> post("/api/admin/kyc/approvals/" + approval + "/reject", c.t(), rejectBody("ID_FRONT", "UNREADABLE", "看不清", "看不清")).andReturn());
    assertThat(r).as("禁用成功；驳回看到已禁用").extracting(Object::toString).containsExactly("200 OK", "401 UNAUTHORIZED");
    noRejectSideEffects(cid, app, approval, rejectAudits, "被禁用的人驳回");
    assertThat(statusOf(approval)).as("禁用把他手上的单放回待领取").isEqualTo("PENDING");
    assertThat(lastReleaseWhy(approval)).isEqualTo("STAFF_DISABLED");
  }

  @Test
  @DisplayName("🟡3 驳回前审批人被降权（收回 SP-02 先排队、驳回后排队，闸门卡角色行）：驳回在锁角色行时等编辑提交、按新权限点看不到这张单 → 404，什么都不留（以前用请求上下文里的旧权限点照样驳回）")
  void 驳回前审批人被降权() throws Exception {
    Who sa = who("sa", "超管降权");
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    Custom c = reviewerInNewRole(sa, approval);
    String name = jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, c.role());
    int v = jdbc.queryForObject("SELECT version FROM role WHERE id = ?", Integer.class, c.role());
    Map<String, Object> edit = Map.of("name", name, "dataScope", "ALL", "perms", List.of("SP-01", "KH-01"), "version", v, "reason", "收回认证审核", "confirm", true);
    long rejectAudits = audits(approval, "驳回");
    List<Res> r = race("SELECT r.id FROM role r WHERE r.id = ? FOR UPDATE OF r", c.role(), () -> post("/api/admin/roles/" + c.role(), sa, edit).andReturn(),
        () -> post("/api/admin/kyc/approvals/" + approval + "/reject", c.t(), rejectBody("ID_FRONT", "UNREADABLE", "看不清", "看不清")).andReturn());
    assertThat(r).as("编辑角色成功；驳回按新权限点看不到这张单").extracting(Object::toString).containsExactly("200 OK", "404 NOT_FOUND");
    noRejectSideEffects(cid, app, approval, rejectAudits, "降权后驳回");
    assertThat(statusOf(approval)).isEqualTo("PENDING");
    assertThat(lastReleaseWhy(approval)).isEqualTo("PERM_CHANGED");
  }

  @Test
  @DisplayName("AC-36-05 直接查库和磁盘：证件号只存密文（库里整行搜不到 E 开头的证件号，只有后 4 位）；证件文件在磁盘上是密文（搜不到上传时的明文标记）")
  void 证件号和证件文件都是密文() throws Exception {
    String docNo = "E" + (10_000_000 + SEQ.incrementAndGet() * 7919 % 89_000_000);
    byte[] mark = ("PLAINTEXT-MARK-" + docNo).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    Map<String, Kyc.Upload> files = new LinkedHashMap<>();
    for (String k : List.of("ID_FRONT", "ID_BACK")) {
      byte[] b = new byte[4 + mark.length];
      b[0] = (byte) 0xFF;
      b[1] = (byte) 0xD8;
      b[2] = (byte) 0xFF;
      b[3] = (byte) 0xE0;
      System.arraycopy(mark, 0, b, 4, mark.length);
      files.put(k, new Kyc.Upload(k, "image/jpeg", b));
    }
    long cid = customer();
    long app = kyc.submit(cid, KycSamples.of("ID_CARD", docNo, "2030-12-31", "1990-01-01", "TH", "TH", files), "198.51.100.7");
    Map<String, Object> row = jdbc.queryForMap("SELECT * FROM kyc_application WHERE id = ?", app);
    String latin = docNo.toLowerCase(java.util.Locale.ROOT);
    for (Map.Entry<String, Object> e : row.entrySet()) {
      Object v = e.getValue();
      String text = v instanceof byte[] x ? new String(x, java.nio.charset.StandardCharsets.ISO_8859_1) : String.valueOf(v);
      assertThat(text.toLowerCase(java.util.Locale.ROOT)).as("kyc_application." + e.getKey()).doesNotContain(latin);
    }
    assertThat(row.get("doc_no_last4")).isEqualTo(docNo.substring(docNo.length() - 4));
    java.nio.file.Path dir = java.nio.file.Path.of(kyc.orphans().dir());
    String needle = new String(mark, java.nio.charset.StandardCharsets.ISO_8859_1);
    List<String> keys = jdbc.queryForList("SELECT d.file_key FROM kyc_doc d WHERE d.application_id = ? AND d.kind IN ('ID_FRONT', 'ID_BACK')", String.class, app);
    assertThat(keys).hasSize(2);
    for (String k : keys) {
      assertThat(new String(java.nio.file.Files.readAllBytes(dir.resolve(k)), java.nio.charset.StandardCharsets.ISO_8859_1)).as(k).doesNotContain(needle);
    }
  }

  @Test
  @DisplayName("AC-36-07 证件文件接口：不带登录 401、不给文件；有 KH-03 的客服登录后才拿得到（页面上没有下载按钮见 KycReview.test）")
  void 证件文件不带登录被拒() throws Exception {
    long cid = customer();
    long app = submit(cid);
    long doc = firstDoc(app);
    mvc.perform(get("/api/admin/kyc/" + app + "/doc/" + doc).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    })).andExpect(status().isUnauthorized());
    Who cs = claimed(approvalOf(app), "客服看图");
    getKyc("/api/admin/kyc/" + app + "/doc/" + doc, cs).andExpect(status().isOk());
  }

  @Test
  @DisplayName("B8-5（07 页第 4 节第 4 条）证件文件换 ID 读别人的：用自己能看的申请单号配别人的文件号 → 404、不给文件、不记\"查看证件\"；两边各自配对照常 200")
  void 证件文件换ID读别人的() throws Exception {
    // #145 残留行检查：本用例（B8-5 新加）造的客户、员工、资金单用例结束删掉，不进存量名单
    app.crm.arch.LeftoverRowsGuard.Marks rowMarks = app.crm.arch.TestRows.mark();
    try {
      long a = submit(customer());
      long b = submit(customer());
      long docA = firstDoc(a), docB = firstDoc(b);
      Who cs = claimed(approvalOf(a), "客服看图");
      Integer before = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'kyc_doc' AND object_id = ?", Integer.class, String.valueOf(docB));
      var r = getKyc("/api/admin/kyc/" + a + "/doc/" + docB, cs).andExpect(status().isNotFound()).andReturn();
      assertThat(r.getResponse().getContentAsByteArray().length).as("不给文件内容").isLessThan(200);
      assertThat(r.getResponse().getContentAsString()).contains("DOC_NOT_FOUND");
      getKyc("/api/admin/kyc/" + b + "/doc/" + docA, cs).andExpect(status().isNotFound());
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'kyc_doc' AND object_id = ?", Integer.class, String.valueOf(docB)))
          .as("没记查看").isEqualTo(before);
      getKyc("/api/admin/kyc/" + a + "/doc/" + docA, cs).andExpect(status().isOk());
      getKyc("/api/admin/kyc/" + b + "/doc/" + docB, cs).andExpect(status().isOk());
  
    } finally {
      app.crm.arch.TestRows.deleteSince(rowMarks);
    }
  }

  @Test
  @DisplayName("AC-02-06 AC-37-05 Budi 已用同一证件号认证、Rina 护照国籍在不接受名单（IR）：审核页回 duplicateSuspected + Budi 的客户号、nationalityExcluded = IR；不自动拒，K1 照样能通过")
  void 疑似重复和证件国家在名单() throws Exception {
    String docNo = "E" + (10_000_000 + SEQ.incrementAndGet() * 7919 % 89_000_000);
    long budi = customer();
    long budiApp = kyc.submit(budi, KycSamples.of("ID_CARD", docNo, "2030-12-31", "1990-01-01", "TH", "TH", idCard().files()), "198.51.100.7");
    long budiApproval = approvalOf(budiApp);
    Who k0 = claimed(budiApproval, "客服K0");
    post("/api/admin/approvals/" + budiApproval + "/approve", k0).andExpect(status().isOk());
    String budiNo = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, budi);
    long rina = customer();
    long rinaApp = kyc.submit(rina, KycSamples.of("ID_CARD", docNo, "2030-12-31", "1990-01-01", "TH", "IR", idCard().files()), "198.51.100.7");
    long approval = approvalOf(rinaApp);
    Who k1 = claimed(approval, "客服K1");
    getKyc("/api/admin/kyc/" + rinaApp, k1).andExpect(status().isOk())
        .andExpect(jsonPath("$.duplicateSuspected").value(true)).andExpect(jsonPath("$.duplicateCustomerNo").value(budiNo))
        .andExpect(jsonPath("$.nationalityExcluded").value("IR"));
    post("/api/admin/approvals/" + approval + "/approve", k1).andExpect(status().isOk());
    assertThat(statusOf(approval)).isEqualTo("APPROVED");
  }

  @Test
  @DisplayName("AC-02-60 AC-14-57 K1 领取了认证单，超管把 K1 的角色改成没有 SP-02 的\"客服助理\"（还有 SP-01）：单子同一事务回到待领取（释放原因 PERM_CHANGED），K2 能领；K1 再驳回被拒，驳回项、审计都不留")
  void 改角色去掉认证审核权限时释放() throws Exception {
    Who sa = who("sa", "超管改角色");
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    Who k1 = claimed(approval, "客服K1");
    assertThat(statusOf(approval)).isEqualTo("CLAIMED");
    long helper = body(post("/api/admin/roles", sa, Map.of("name", "客服助理" + System.nanoTime() % 1_000_000, "dataScope", "ALL", "perms", List.of("SP-01", "KH-01"),
        "reason", "测试", "confirm", true)).andExpect(status().isOk())).get("id").asLong();
    long rejectAudits = audits(approval, "驳回");
    post("/api/admin/staff/" + k1.id() + "/role", sa, Map.of("roleId", helper, "reason", "转岗", "confirm", true)).andExpect(status().isOk());
    assertThat(statusOf(approval)).as("改角色那一刻放回待领取").isEqualTo("PENDING");
    assertThat(lastReleaseWhy(approval)).isEqualTo("PERM_CHANGED");
    post("/api/admin/kyc/approvals/" + approval + "/reject", k1, rejectBody("ID_FRONT", "UNREADABLE", "看不清", "看不清")).andExpect(status().isForbidden());
    noRejectSideEffects(cid, app, approval, rejectAudits, "改角色后驳回");
    claimed(approval, "客服K2");
    assertThat(statusOf(approval)).isEqualTo("CLAIMED");
  }

  @Test
  @DisplayName("🟡3 审批人档案关联的客户号就是被审的客户（领取之后才关联上）：驳回 403 SELF_CUSTOMER，什么都不留（以前关联客户号传 null，自己的单也能驳）")
  void 驳回自己作为客户的单() throws Exception {
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    Who cs = claimed(approval, "客服本人");
    jdbc.update("UPDATE staff SET linked_customer_id = ? WHERE id = ?", cid, cs.id());
    long rejectAudits = audits(approval, "驳回");
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", "UNREADABLE", "看不清", "看不清")).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("SELF_CUSTOMER"));
    noRejectSideEffects(cid, app, approval, rejectAudits, "驳回自己的单");
    assertThat(statusOf(approval)).isEqualTo("CLAIMED");
  }

  @Test
  @DisplayName("AC-02-54 🟡3 领取正好满 30 分钟时驳回：409 CLAIM_EXPIRED，单子放回待领取这一步落库（一条释放审计、TIMEOUT），没有驳回项（写了一半的驳回不保存），K2 能领（以前整个事务回滚，释放没落库）")
  void 驳回时领取已过期() throws Exception {
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    Who cs = claimed(approval, "客服过期");
    clock.set(clock.instant().plus(java.time.Duration.ofMinutes(30)));
    Who k = relogin(cs);
    long rejectAudits = audits(approval, "驳回");
    post("/api/admin/kyc/approvals/" + approval + "/reject", k, rejectBody("ID_FRONT", "UNREADABLE", "看不清", "看不清")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("CLAIM_EXPIRED"));
    noRejectSideEffects(cid, app, approval, rejectAudits, "过期后驳回");
    assertThat(statusOf(approval)).as("放回待领取落库了").isEqualTo("PENDING");
    assertThat(claimedBy(approval)).isNull();
    assertThat(audits(approval, "释放")).isEqualTo(1);
    assertThat(lastReleaseWhy(approval)).isEqualTo("TIMEOUT");
    claimed(approval, "客服K2接手");
    assertThat(statusOf(approval)).as("AC-02-54：K2 能领").isEqualTo("CLAIMED");
  }

  @Test
  @DisplayName("🟡3 → B2：请求里的总原因不再使用——带控制字符、方向控制符也进不了审批单和客户的信；审批单记后端按清单生成的中文总原因，客户的信是中英两份")
  void 驳回原因有控制字符() throws Exception {
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    Who cs = claimed(approval, "客服字符");
    String email = jdbc.queryForObject("SELECT email FROM customer WHERE id = ?", String.class, cid);
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", "UNREADABLE", "看不清", "看不清\u202E请联系 evil@x.test"))
        .andExpect(status().isOk());
    assertThat(statusOf(approval)).isEqualTo("REJECTED");
    assertThat(jdbc.queryForObject("SELECT result_reason FROM approval WHERE id = ?", String.class, approval)).isEqualTo("证件正面：看不清");
    String body = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'CUST_KYC_REJECTED' AND to_addr = ? ORDER BY id DESC LIMIT 1", String.class,
        email);
    assertThat(body).contains("证件正面：看不清（看不清）").contains("ID front: Unreadable (看不清)").doesNotContain("\u202E").doesNotContain("evil@x.test");
  }

  @Test
  @DisplayName("PR #25 🟡2 逐项原因会给客户看：驳回项、原因代码只许英文字母数字下划线，补充说明和驳回原因同一套字符规则（控制字符、方向控制符、零宽字、叠字都 400），什么都不留；补充说明可以换行")
  void 逐项原因有控制字符() throws Exception {
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    Who cs = claimed(approval, "客服逐项");
    long rejectAudits = audits(approval, "驳回");
    long all = audits(approval);
    String[][] bad = {
        {"ID_FRONT\u202E", "UNREADABLE", "看不清", "REJECT_ITEM_INVALID"},
        {"ID FRONT", "UNREADABLE", "看不清", "REJECT_ITEM_INVALID"},
        {"身份证正面", "UNREADABLE", "看不清", "REJECT_ITEM_INVALID"},
        {"ID_FRONT", "BLUR\u0007", "看不清", "REJECT_REASON_INVALID"},
        {"ID_FRONT", "UNREADABLE\u200B", "看不清", "REJECT_REASON_INVALID"},
        {"ID_FRONT", "UNREADABLE", "看不清\u202E请联系", "REJECT_REASON_INVALID"},
        {"ID_FRONT", "UNREADABLE", "看\u0000不清", "REJECT_REASON_INVALID"},
        {"ID_FRONT", "UNREADABLE", "看\u200B不清", "REJECT_REASON_INVALID"},
        {"ID_FRONT", "UNREADABLE", "a\u0301\u0301\u0301\u0301", "REJECT_REASON_INVALID"},
        {"ID_FRONT", "UNREADABLE", "第一行\u2028第二行", "REJECT_REASON_INVALID"},
    };
    for (String[] b : bad) {
      post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody(b[0], b[1], b[2], "看不清")).andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value(b[3]));
    }
    noRejectSideEffects(cid, app, approval, rejectAudits, "逐项原因有坏字符");
    assertThat(audits(approval)).as("被拒的都不记审计").isEqualTo(all);
    assertThat(statusOf(approval)).isEqualTo("CLAIMED");
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", "UNREADABLE", "第一行\r\n第二行", "看不清")).andExpect(status().isOk());
    assertThat(statusOf(approval)).isEqualTo("REJECTED");
    assertThat(jdbc.queryForObject("SELECT reason_text FROM kyc_reject_item WHERE application_id = ?", String.class, app)).contains("第二行");
  }

  @Test
  @DisplayName("🟡9 真并发：同一客户两个标签页同时提交认证，一个成功、一个 409 KYC_PENDING，只有一张单、一张审批单")
  void 并发提交() throws Exception {
    long cid = customer();
    java.util.concurrent.Callable<Object> one = () -> {
      try {
        return kyc.submit(cid, idCard(), "198.51.100.7");
      } catch (app.crm.common.error.BizException e) {
        return e.code();
      }
    };
    try (java.sql.Connection gate = dataSource.getConnection()) {
      gate.setAutoCommit(false);
      try (var ps = gate.prepareStatement("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c")) {
        ps.setLong(1, cid);
        ps.execute();
      }
      var f1 = pool.submit(one);
      awaitQueued(1, "第一个提交等客户行");
      var f2 = pool.submit(one);
      awaitQueued(2, "第二个提交排在后面", f2);
      gate.rollback();
      List<Object> got = List.of(f1.get(30, java.util.concurrent.TimeUnit.SECONDS), f2.get(30, java.util.concurrent.TimeUnit.SECONDS));
      assertThat(got.get(0)).isInstanceOf(Long.class);
      assertThat(got.get(1)).isEqualTo("KYC_PENDING");
    }
    assertThat(count("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", cid)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM approval a JOIN kyc_application k ON a.ref_id = CAST(k.id AS CHAR) AND a.type = 'KYC' WHERE k.customer_id = ?", cid))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("第 2 轮 🟡10 孤儿证件文件核对：没有库记录的 .enc、写到一半的 .tmp、最近 10 分钟内的、库里有但磁盘上没有的各列一类；只列出，一个文件都不删；入口要令牌；🟢7 证件文件权限 600")
  void 孤儿证件文件只列出不删除() throws Exception {
    clock.set(java.time.Instant.now());
    long app = submit(customer());
    List<String> keys = jdbc.queryForList("SELECT file_key FROM kyc_doc WHERE application_id = ? ORDER BY id", String.class, app);
    assertThat(keys).as("B2：身份证正反 + 自拍 + 地址证明").hasSize(4);
    java.nio.file.Path dir = java.nio.file.Path.of(kyc.orphans().dir());
    for (String k : keys) {
      assertThat(java.nio.file.Files.getPosixFilePermissions(dir.resolve(k))).as("🟢7 只有属主能读写")
          .isEqualTo(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    }
    String tag = Long.toHexString(System.nanoTime());
    java.nio.file.Path orphan = dir.resolve("orphan" + tag + ".enc");
    java.nio.file.Path half = dir.resolve("half" + tag + ".enc.tmp");
    java.nio.file.Path fresh = dir.resolve("fresh" + tag + ".enc");
    java.nio.file.attribute.FileTime hourAgo = java.nio.file.attribute.FileTime.from(clock.instant().minus(java.time.Duration.ofHours(1)));
    for (java.nio.file.Path p : List.of(orphan, half, fresh)) java.nio.file.Files.write(p, new byte[] {1, 2, 3});
    java.nio.file.Files.setLastModifiedTime(orphan, hourAgo);
    java.nio.file.Files.setLastModifiedTime(half, hourAgo);
    java.nio.file.Path gone = dir.resolve(keys.get(1));
    byte[] goneBytes = java.nio.file.Files.readAllBytes(gone);
    java.nio.file.Files.delete(gone);
    try {
      Kyc.OrphanReport r = kyc.orphans();
      assertThat(r.noRow()).contains(orphan.getFileName().toString()).doesNotContain(keys.get(0), half.getFileName().toString(), fresh.getFileName().toString());
      assertThat(r.temp()).contains(half.getFileName().toString()).doesNotContain(orphan.getFileName().toString());
      assertThat(r.recent()).contains(fresh.getFileName().toString()).doesNotContain(orphan.getFileName().toString());
      assertThat(r.missing()).contains(keys.get(1)).doesNotContain(keys.get(0));
      assertThat(java.nio.file.Files.exists(orphan) && java.nio.file.Files.exists(half) && java.nio.file.Files.exists(fresh)).as("只列出，不删除").isTrue();
      // 服务器命令的入口：令牌对才回清单；令牌不对 404，同样不删
      var ok = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/ops/kyc-orphans").header("X-Crm-Ops", opsToken())
          .contentType("application/json").content("{}")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
      assertThat(ok).contains(orphan.getFileName().toString(), half.getFileName().toString(), keys.get(1)).doesNotContain("\"" + keys.get(0) + "\"");
      mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/ops/kyc-orphans").header("X-Crm-Ops", "wrong")
          .contentType("application/json").content("{}")).andExpect(status().isNotFound());
      assertThat(java.nio.file.Files.exists(orphan) && java.nio.file.Files.exists(half) && java.nio.file.Files.exists(fresh)).isTrue();
    } finally {
      java.nio.file.Files.write(gone, goneBytes);
      for (java.nio.file.Path p : List.of(orphan, half, fresh)) java.nio.file.Files.deleteIfExists(p);
    }
  }

  static Map<String, Object> item(String item, String code, String text) {
    Map<String, Object> i = new LinkedHashMap<>();
    i.put("item", item);
    i.put("reasonCode", code);
    i.put("reasonText", text);
    return i;
  }

  @Test
  @DisplayName("AC-02-55（后端：原因码为空 / 不在清单 → 400，不写库、不 500）B2 驳回清单：原因码必填、只认清单（全角、零宽、土耳其 ı / İ 转大写后\"变成\"清单里的码都拦）；驳回项只认这种证件有的、同一项两次拦；选\"其他\"要写说明；都不留驳回项、不发信；小写照收；审批单记后端生成的总原因")
  void 驳回清单校验() throws Exception {
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    Who cs = claimed(approval, "客服清单");
    long rejectAudits = audits(approval, "驳回");
    java.util.List<Object[]> bad = new java.util.ArrayList<>();
    bad.add(new Object[] {List.of(item("SELFIE", null, "x")), "REJECT_REASON_REQUIRED"});
    bad.add(new Object[] {List.of(item("SELFIE", "", "x")), "REJECT_REASON_REQUIRED"});
    bad.add(new Object[] {List.of(item("SELFIE", "BLURRY", "x")), "REJECT_REASON_INVALID"});
    bad.add(new Object[] {List.of(item("SELFIE", "\uFF35NREADABLE", "x")), "REJECT_REASON_INVALID"});
    bad.add(new Object[] {List.of(item("SELFIE", "UNREADABLE\u200B", "x")), "REJECT_REASON_INVALID"});
    bad.add(new Object[] {List.of(item("SELFIE", "M\u0131SMATCH", "x")), "REJECT_REASON_INVALID"});
    bad.add(new Object[] {List.of(item("PASSPORT", "UNREADABLE", "x")), "REJECT_ITEM_INVALID"});
    bad.add(new Object[] {List.of(item("PHOTO", "UNREADABLE", "x")), "REJECT_ITEM_INVALID"});
    bad.add(new Object[] {List.of(item("SELF\u0131E", "UNREADABLE", "x")), "REJECT_ITEM_INVALID"});
    bad.add(new Object[] {List.of(item("SELF\u0130E", "UNREADABLE", "x")), "REJECT_ITEM_INVALID"});
    bad.add(new Object[] {List.of(item(null, "UNREADABLE", "x")), "REJECT_ITEM_INVALID"});
    bad.add(new Object[] {List.of(item("SELFIE", "UNREADABLE", null), item("selfie", "EXPIRED", null)), "REJECT_ITEM_INVALID"});
    bad.add(new Object[] {List.of(item("SELFIE", "OTHER", null)), "REJECT_REASON_REQUIRED"});
    bad.add(new Object[] {List.of(item("SELFIE", "OTHER", "   ")), "REJECT_REASON_REQUIRED"});
    bad.add(new Object[] {List.of(item("ID_FRONT", "UNREADABLE", null), item("SELFIE", "OTHER", "")), "REJECT_REASON_REQUIRED"});
    for (Object[] b : bad) {
      Map<String, Object> body = new LinkedHashMap<>();
      body.put("items", b[0]);
      post("/api/admin/kyc/approvals/" + approval + "/reject", cs, body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(b[1]));
    }
    Map<String, Object> nullItem = new LinkedHashMap<>();
    nullItem.put("items", java.util.Arrays.asList((Object) null));
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, nullItem).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REJECT_ITEM_INVALID"));
    noRejectSideEffects(cid, app, approval, rejectAudits, "清单外的项 / 码");
    assertThat(statusOf(approval)).isEqualTo("CLAIMED");
    assertThat(count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'CUST_KYC_REJECTED' AND to_addr = (SELECT email FROM customer WHERE id = ?)", cid)).isZero();

    // 审核页（G8）：文件清单、驳回次数、姓名
    getKyc("/api/admin/kyc/" + app, cs).andExpect(status().isOk()).andExpect(jsonPath("$.docs.length()").value(4))
        .andExpect(jsonPath("$.docs[2].kind").value("SELFIE")).andExpect(jsonPath("$.rejectCount").value(0))
        .andExpect(jsonPath("$.fullName").value(KycSamples.NAME));

    Map<String, Object> ok = new LinkedHashMap<>();
    ok.put("items", List.of(item(" selfie ", "other", "请露出整张脸"), item("id_front", "unreadable", null)));
    ok.put("reason", "前端拼的总原因不再使用");
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, ok).andExpect(status().isOk());
    assertThat(jdbc.queryForList("SELECT CONCAT(item, ' ', reason_code) FROM kyc_reject_item WHERE application_id = ? ORDER BY item", String.class, app))
        .containsExactly("ID_FRONT UNREADABLE", "SELFIE OTHER");
    assertThat(jdbc.queryForObject("SELECT result_reason FROM approval WHERE id = ?", String.class, approval)).isEqualTo("证件正面：看不清；自拍：其他");
  }

  @Test
  @DisplayName("B2 驳回清单和前端要核对的写法：两张表的码、顺序定死（前端 kycReject.ts 读 KycReject.java 核对；这里改了前端那条也要改）")
  void 驳回清单定死() {
    assertThat(app.crm.kyc.api.KycReject.ITEMS).extracting(app.crm.kyc.api.KycReject.Label::code)
        .containsExactly("ID_FRONT", "ID_BACK", "PASSPORT", "SELFIE", "ADDRESS_PROOF", "PROFILE");
    assertThat(app.crm.kyc.api.KycReject.REASONS).extracting(app.crm.kyc.api.KycReject.Label::code)
        .containsExactly("UNREADABLE", "EXPIRED", "MISMATCH", "MISSING", "COUNTRY_EXCLUDED", "OTHER");
    assertThat(app.crm.kyc.api.KycReject.itemsFor("ID_CARD")).containsExactly("ID_FRONT", "ID_BACK", "SELFIE", "ADDRESS_PROOF", "PROFILE");
    assertThat(app.crm.kyc.api.KycReject.itemsFor("PASSPORT")).containsExactly("PASSPORT", "SELFIE", "ADDRESS_PROOF", "PROFILE");
  }
  @Test
  @DisplayName("档案缺口 AC-36-01：有 KH-03 的（客服）点\"看完整号码\"拿到交的那个证件号，每次记一条高危审计\"查看证件\"（看了什么：完整证件号）；没有 KH-03 的（财务）403、不记；档案块只给后 4 位")
  void ac3601看完整证件号() throws Exception {
    Who cs = who("cs", "客服看号");
    Who fn = who("fn", "财务看号");
    long cid = customer();
    String docNo = "11010119900101" + (1000 + SEQ.incrementAndGet() % 9000);
    Map<String, Kyc.Upload> m = new LinkedHashMap<>();
    for (String k : List.of("ID_FRONT", "ID_BACK")) m.put(k, KycSamples.upload(k));
    long app = kyc.submit(cid, KycSamples.of("ID_CARD", docNo, "2030-12-31", "1990-01-01", "TH", "TH", m), "198.51.100.7");

    getKyc("/api/admin/kyc/customers/" + cid + "/archive", cs).andExpect(status().isOk())
        .andExpect(jsonPath("$.kyc.last4").value(docNo.substring(docNo.length() - 4)))
        .andExpect(jsonPath("$.kyc.status").value("SUBMITTED"));
    String q = "SELECT COUNT(*) FROM audit_log WHERE action = '查看证件' AND object_type = 'kyc_application' AND object_id = ?"
        + " AND high_risk = 1 AND JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.what')) = '完整证件号'";
    long viewed = kycAudits("查看证件");
    post("/api/admin/kyc/customers/" + cid + "/doc-no", fn).andExpect(status().isForbidden());
    assertThat(kycAudits("查看证件")).as("被拒不记").isEqualTo(viewed);
    assertThat(count(q, String.valueOf(app))).isZero();
    post("/api/admin/kyc/customers/" + cid + "/doc-no", cs).andExpect(status().isOk()).andExpect(jsonPath("$.docNo").value(docNo));
    post("/api/admin/kyc/customers/" + cid + "/doc-no", cs).andExpect(status().isOk());
    assertThat(count(q, String.valueOf(app))).as("看一次记一次").isEqualTo(2);
  }

  @Test
  @DisplayName("档案缺口 AC-36-09：清理证件资料要 KH-18（客服 403）、原因必填（400 REASON_REQUIRED）；超管写原因清理后证件文件标已清理、证件号没了（再看 410 DOC_PURGED）、档案留\"曾认证\"，记一条高危审计\"清理证件资料\"带原因；再清 409 ALREADY_PURGED。crm-a-batch#3：认证通过和禁用同时，禁用不被冲掉")
  void ac3609清理证件资料() throws Exception {
    Who cs = who("cs", "客服清理");
    Who sa = who("sa", "超管清理");
    long cid = customer();
    long app = submit(cid);
    long approval = approvalOf(app);
    post("/api/admin/approvals/" + approval + "/claim", cs).andExpect(status().isOk());
    // crm-a-batch#3（#144 审查 🟡4）：禁用和认证通过同时（闸门卡客户行；超管禁用先排队、客服通过后排队）→ 两个都 200，客户还是禁用；认证时刻照记（AC-02-59）。
    // 这是防回退用例：现有写法里 lockForReview 先锁客户行，原来"先普通读状态再写"的写法在这个顺序下也读到禁用（#293 审查 🟡1 实测区分不出新旧代码）；
    // 防的是以后有人去掉 / 挪后那把锁、又按旧值写 status。放在这个用例里是为了不多建员工（LeftoverRowsGuard）
    var r = race("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c", cid,
        () -> post("/api/admin/customers/" + cid + "/disable", sa, Map.of("reason", "风控要求禁用")).andReturn(),
        () -> post("/api/admin/approvals/" + approval + "/approve", cs).andReturn());
    assertThat(r.toString()).isEqualTo("[200 OK, 200 OK]");
    assertThat(customerRow(cid).get("status")).as("禁用没被认证通过冲掉").isEqualTo("DISABLED");
    assertThat(customerRow(cid).get("kyc_verified_at")).as("认证时刻照记").isNotNull();
    String q = "SELECT COUNT(*) FROM audit_log WHERE action = '清理证件资料' AND object_type = 'customer' AND object_id = ? AND high_risk = 1";
    long docs = count("SELECT COUNT(*) FROM kyc_doc WHERE application_id = ? AND purged_at IS NULL", app);
    assertThat(docs).isPositive();

    long purgeAudits = kycAudits("清理证件资料");
    post("/api/admin/kyc/customers/" + cid + "/purge", cs, Map.of("reason", "客户要求")).andExpect(status().isForbidden());
    assertThat(count("SELECT COUNT(*) FROM kyc_doc WHERE application_id = ? AND purged_at IS NULL", app)).as("没有 KH-18：文件不动").isEqualTo(docs);
    assertThat(kycAudits("清理证件资料")).as("没有 KH-18：不记").isEqualTo(purgeAudits);
    post("/api/admin/kyc/customers/" + cid + "/purge", sa, Map.of("reason", "  ")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REASON_REQUIRED"));
    assertThat(count("SELECT COUNT(*) FROM kyc_doc WHERE application_id = ? AND purged_at IS NULL", app)).as("没写原因：文件不动").isEqualTo(docs);
    assertThat(kycAudits("清理证件资料")).as("没写原因：不记").isEqualTo(purgeAudits);

    post("/api/admin/kyc/customers/" + cid + "/purge", sa, Map.of("reason", "客户销户满 5 年")).andExpect(status().isOk())
        .andExpect(jsonPath("$.files").value((int) docs));
    assertThat(count("SELECT COUNT(*) FROM kyc_doc WHERE application_id = ? AND purged_at IS NULL", app)).isZero();
    assertThat(count("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ? AND (LENGTH(doc_no_enc) > 0 OR doc_no_last4 <> '')", cid)).isZero();
    assertThat(count(q, String.valueOf(cid))).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT reason FROM audit_log WHERE action = '清理证件资料' AND object_id = ? ORDER BY id DESC LIMIT 1", String.class,
        String.valueOf(cid))).isEqualTo("客户销户满 5 年");
    long viewed = kycAudits("查看证件");
    post("/api/admin/kyc/customers/" + cid + "/doc-no", sa).andExpect(status().isGone()).andExpect(jsonPath("$.code").value("DOC_PURGED"));
    assertThat(kycAudits("查看证件")).as("看不到就不记查看证件").isEqualTo(viewed);
    getKyc("/api/admin/kyc/customers/" + cid + "/archive", sa).andExpect(status().isOk())
        .andExpect(jsonPath("$.kyc.purgedAt").isNotEmpty()).andExpect(jsonPath("$.kyc.verifiedAt").isNotEmpty())
        .andExpect(jsonPath("$.kyc.last4").doesNotExist());
    assertThat(customerRow(cid).get("kyc_verified_at")).as("曾认证记录不动").isNotNull();
    long purgedOnce = kycAudits("清理证件资料");
    post("/api/admin/kyc/customers/" + cid + "/purge", sa, Map.of("reason", "再清一次")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("ALREADY_PURGED"));
    assertThat(kycAudits("清理证件资料")).as("再清不再记").isEqualTo(purgedOnce);
  }
}
