package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.kyc.KycSamples;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.internal.KycService;
import app.crm.sales.api.SalesRules;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * 审批中心按客户数据范围过滤（crm-scope-fix#1 第 1 项；第 1 批 D4-1 遗留）：一张单涉及的客户都在看的人的数据范围（全部 / 本团队 / 名下）里才看得到、才能领、才能审；
 * 不涉及客户的类型（这里用测试类型 TEST）只按权限点。范围外的单：列表、角标、首页待办都不算；详情、领取、批量领取、放弃、通过、驳回（含 KYC 专用驳回）、
 * KYC 审核页、看证件一律 404（和没有这张单一样），单子状态、审批步骤、审计条数都不变。全部范围的人照旧看全部。
 */
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class ApprovalScopeTest extends ApprovalTestSupport {
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);

  @Autowired
  KycService kyc;
  @Autowired
  Customers customers;
  @Autowired
  Wallets wallets;
  @Autowired
  SalesRules sales;

  /** 只带 SP-01、SP-02（KYC 审核）、KH-03（看证件）的自建角色，数据范围 scope；返回角色代码 */
  String role(String scope) {
    return role(scope, "SP-01", "SP-02", "KH-03");
  }

  /** 只带给定权限点的自建角色，数据范围 scope；返回角色代码 */
  String role(String scope, String... perms) {
    String code = "scp_" + scope.toLowerCase() + "_" + SEQ.incrementAndGet() % 1_000_000;
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?,?,?, 0, 'ACTIVE', UTC_TIMESTAMP(3))", code, code, scope);
    long id = roleId(code);
    for (String p : perms) jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?,?)", id, p);
    return code;
  }

  /** 一位客户（销售 salesId），邮箱已验证、有钱包；返回客户 id */
  long customerOf(Long salesId) {
    String email = "kyc-scope" + SEQ.incrementAndGet() + "@example.test";
    LocalDateTime at = LocalDateTime.parse("2026-01-01T00:00:00");
    long id = customers.create(new Customers.NewCustomer(email, email, "x", "TH", "范围客户", null, null, "NATURAL", null, "127.0.0.1", at));
    customers.markEmailVerified(id, at);
    wallets.createBoth(id);
    sales.firstSegment(id, null, "TH", java.time.LocalDateTime.of(2026, 12, 1, 3, 0));
    jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", salesId, id);
    return id;
  }

  /** 一位客户（销售 salesId）交一份 KYC，返回认证单号 */
  long kycOf(Long salesId) {
    long id = customerOf(salesId);
    Map<String, Kyc.Upload> m = new LinkedHashMap<>();
    for (String k : List.of("ID_FRONT", "ID_BACK")) {
      m.put(k, new Kyc.Upload(k, "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 9, 8, 7, (byte) k.length()}));
    }
    return kyc.submit(id, KycSamples.of("ID_CARD", "11010119900101" + (1000 + SEQ.incrementAndGet() % 9000), "2030-12-31", "1990-01-01", "TH", "TH", m),
        "198.51.100.7");
  }

  long approvalOf(long applicationId) {
    return count("SELECT id FROM approval WHERE type = 'KYC' AND ref_id = ?", String.valueOf(applicationId));
  }

  List<Long> ids(JsonNode list) {
    List<Long> out = new ArrayList<>();
    for (JsonNode r : list.get("rows")) out.add(r.get("id").asLong());
    return out;
  }

  /** 首页待办里"待领取审批单"那一条的张数（没有这一条为 0） */
  long todoCount(Who w) throws Exception {
    for (JsonNode n : body(getAs("/api/admin/home/todos", OFFICE_IP, w.c()).andExpect(status().isOk())).get("items")) {
      if ("/approvals".equals(n.get("link").asString())) return Long.parseLong(n.get("titleZh").asString().replaceAll("\\D", ""));
    }
    return 0;
  }

  /** 这张单的全部痕迹：状态、领取人、审批步骤数、审计条数 */
  List<Object> trace(long approval) {
    return List.of(statusOf(approval), String.valueOf(claimedBy(approval)), steps(approval), audits(approval));
  }

  long docViews() {
    return count("SELECT COUNT(*) FROM audit_log WHERE action = '查看证件'");
  }

  long team(Who sa, String name) throws Exception {
    return body(post("/api/admin/teams", sa, Map.of("name", name, "reason", "建团队", "confirm", true)).andExpect(status().isOk())).get("id").asLong();
  }

  void setTeam(Who sa, long staffId, long teamId) throws Exception {
    post("/api/admin/staff/" + staffId + "/team", sa, Map.of("teamId", teamId, "reason", "调团队", "confirm", true)).andExpect(status().isOk());
  }

  @Test
  @DisplayName("名下（OWN）：自己名下客户的 KYC 单看得到、能领能审；别人名下的单列表、角标、首页待办都不算，详情 / 领取 / 批量领取 / 通过 / 驳回 / 放弃 / "
      + "KYC 审核页 / 看证件一律 404，单子、步骤、审计、查看证件审计都不变；不涉及客户的 TEST 单照旧按权限点看到；全部范围的客服两张都看得到")
  void 名下只看自己的客户() throws Exception {
    String own = role("OWN");
    Who me = who(own, "名下审核人");
    Who other = who(own, "别的销售");
    Who cs = who("cs", "全部范围客服");
    long myApp = kycOf(me.id());
    long otherApp = kycOf(other.id());
    long mine = approvalOf(myApp);
    long theirs = approvalOf(otherApp);
    long test = newApproval(cs);

    // 列表（两个标签）、角标、首页待办：只有自己名下的和 TEST 单
    assertThat(ids(getOk("/api/admin/approvals?tab=mine", me))).contains(mine, test).doesNotContain(theirs);
    assertThat(ids(getOk("/api/admin/approvals?tab=all", me))).contains(mine, test).doesNotContain(theirs);
    JsonNode badge = getOk("/api/admin/approvals/badge", me);
    assertThat(badge.get("n").asLong()).as("能领的：自己名下的 KYC + TEST").isEqualTo(2);
    assertThat(badge.get("mine").asLong()).isEqualTo(2);
    assertThat(todoCount(me)).isEqualTo(2);
    // 全部范围：两张都看得到
    assertThat(ids(getOk("/api/admin/approvals?tab=all", cs))).contains(mine, theirs);
    assertThat(getOk("/api/admin/approvals/badge", cs).get("n").asLong()).isEqualTo(2);

    // 按单号访问：范围外一律 404，什么都不变
    List<Object> before = trace(theirs);
    long views = docViews();
    getAs("/api/admin/approvals/" + theirs, OFFICE_IP, me.c()).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
    post("/api/admin/approvals/" + theirs + "/claim", me).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
    assertThat(trace(theirs)).as("领取被拦：没领到、没写步骤和审计").isEqualTo(before);
    getAs("/api/admin/kyc/" + otherApp, OFFICE_IP, me.c()).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("KYC_NOT_FOUND"));
    long doc = count("SELECT MIN(doc_id) FROM kyc_doc_use WHERE application_id = ?", otherApp);
    getAs("/api/admin/kyc/" + otherApp + "/doc/" + doc, OFFICE_IP, me.c()).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("DOC_NOT_FOUND"));
    assertThat(docViews()).as("范围外看证件：不解密、不记查看证件审计").isEqualTo(views);

    // 批量领取：范围外那张记 NOT_FOUND 跳过，自己名下的照常领到
    JsonNode batch = body(post("/api/admin/approvals/claim-batch", me, Map.of("ids", List.of(theirs, mine))).andExpect(status().isOk()));
    assertThat(batch.get("claimed").asInt()).isEqualTo(1);
    assertThat(batch.toString()).contains("NOT_FOUND");
    assertThat(claimedBy(mine)).isEqualTo(me.id());
    assertThat(trace(theirs)).isEqualTo(before);

    // 别人（全部范围）领着的范围外单：通过、驳回、KYC 驳回、放弃都 404，不是 409；单子还在客服手里
    post("/api/admin/approvals/" + theirs + "/claim", cs).andExpect(status().isOk());
    List<Object> claimed = trace(theirs);
    post("/api/admin/approvals/" + theirs + "/approve", me).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
    post("/api/admin/approvals/" + theirs + "/reject", me, Map.of("reason", "材料不全")).andExpect(status().isNotFound());
    post("/api/admin/kyc/approvals/" + theirs + "/reject", me, AdminKycTest.rejectBody("SELFIE", "UNREADABLE", null, null)).andExpect(status().isNotFound());
    // #278 审查 🔴1：KYC 专用驳回在核范围之前做逐项检查，范围外的人能用 400 / 404 的区别探出单子存在、证件类型（PASSPORT 回 400 = 身份证）。
    // 现在不管驳回项写什么，范围外和"没有这张单"回的一字不差（状态、错误码、文案），单子、驳回项、审计都不变
    long noSuch = count("SELECT COALESCE(MAX(id), 0) FROM approval") + 100000;
    long audits = count("SELECT COUNT(*) FROM audit_log");
    for (Map<String, Object> bad : List.of(AdminKycTest.rejectBody("BOGUS", "UNREADABLE", null, null), AdminKycTest.rejectBody("PASSPORT", "UNREADABLE", null, null),
        AdminKycTest.rejectBody("ID_FRONT", "BOGUS", null, null), AdminKycTest.rejectBody("SELFIE", "", null, null),
        AdminKycTest.rejectBody("SELFIE", "OTHER", null, null))) {
      String out = post("/api/admin/kyc/approvals/" + theirs + "/reject", me, bad).andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
      String missing = post("/api/admin/kyc/approvals/" + noSuch + "/reject", me, bad).andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
      assertThat(out).as("范围外和不存在一字不差：%s", bad).isEqualTo(missing);
    }
    assertThat(trace(theirs)).isEqualTo(claimed);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("探测不写审计").isEqualTo(audits);
    post("/api/admin/approvals/" + theirs + "/release", me, Map.of("reason", "放弃")).andExpect(status().isNotFound());
    assertThat(trace(theirs)).isEqualTo(claimed);
    assertThat(count("SELECT COUNT(*) FROM kyc_reject_item WHERE application_id = ?", otherApp)).isZero();
    assertThat(statusOf(theirs)).isEqualTo("CLAIMED");

    // 发起人自己总看得到自己发起的单（员工发起的调账等，客户后来改了归属也要能看、能撤回）：把另一张范围外的单的发起人改成 me 来模拟
    long third = approvalOf(kycOf(other.id()));
    getAs("/api/admin/approvals/" + third, OFFICE_IP, me.c()).andExpect(status().isNotFound());
    jdbc.update("UPDATE approval SET initiator_type = 'STAFF', initiator_id = ? WHERE id = ?", me.id(), third);
    assertThat(getOk("/api/admin/approvals/" + third, me).get("id").asLong()).isEqualTo(third);
    assertThat(ids(getOk("/api/admin/approvals?tab=all", me))).contains(third);

    // 范围内照常：详情、审核页、看证件、通过
    assertThat(getOk("/api/admin/approvals/" + mine, me).get("id").asLong()).isEqualTo(mine);
    assertThat(getOk("/api/admin/kyc/" + myApp, me).get("customerId").asLong()).isPositive();
    long myDoc = count("SELECT MIN(doc_id) FROM kyc_doc_use WHERE application_id = ?", myApp);
    getAs("/api/admin/kyc/" + myApp + "/doc/" + myDoc, OFFICE_IP, me.c()).andExpect(status().isOk());
    assertThat(docViews()).isEqualTo(views + 1);
    post("/api/admin/approvals/" + mine + "/approve", me).andExpect(status().isOk());
    assertThat(statusOf(mine)).isEqualTo("APPROVED");
  }

  /** 直接插 n 张待领取的调账审批单（客户 customerId、截止 deadlineHours 小时后、系统发起），返回单号前缀；造量用，收尾由 stowOldApprovals 撤回 */
  String bulkAdjustments(int n, long customerId, int deadlineHours) {
    String tag = "APR-PG" + (SEQ.incrementAndGet() % 1_000_000) + "-";
    jdbc.update("INSERT INTO approval (approval_no, type, ref_id, summary, payload_json, initiator_type, initiator_id, initiator_name, status, deadline_at_utc, created_at)"
        + " WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < ?)"
        + " SELECT CONCAT(?, i), 'ADJUSTMENT', CONCAT('pg', i), '翻页造量', JSON_OBJECT('customerId', ?), 'SYSTEM', NULL, '系统', 'PENDING',"
        + " TIMESTAMPADD(HOUR, ?, UTC_TIMESTAMP(3)), UTC_TIMESTAMP(3) FROM n", n, tag, customerId, deadlineHours);
    return tag;
  }

  @Test
  @DisplayName("#278 审查 🟡1：列表最多 500 张、按页取再过滤——范围外 1000 张排在前面，名下那张在第 3 页照样列出；名下凑够 601 张时列表正好 500 张、角标 601、首页待办 601")
  void 列表翻页() throws Exception {
    String own = role("OWN", "SP-01", "ZJ-08");
    Who me = who(own, "翻页审核人");
    Who other = who(own, "翻页别的销售");
    long mineC = customerOf(me.id());
    long theirC = customerOf(other.id());
    bulkAdjustments(1000, theirC, 1);
    String mineTag = bulkAdjustments(1, mineC, 2);
    long mine = count("SELECT id FROM approval WHERE approval_no = ?", mineTag + "1");
    List<Long> first = ids(getOk("/api/admin/approvals?tab=mine", me));
    assertThat(first).as("前 1000 张都是范围外的，名下那张在第 3 页").containsExactly(mine);
    assertThat(getOk("/api/admin/approvals/badge", me).get("n").asLong()).isEqualTo(1);

    bulkAdjustments(600, mineC, 3);
    List<Long> full = ids(getOk("/api/admin/approvals?tab=mine", me));
    assertThat(full).hasSize(500).contains(mine).doesNotHaveDuplicates();
    assertThat(getOk("/api/admin/approvals/badge", me).get("n").asLong()).isEqualTo(601);
    assertThat(todoCount(me)).isEqualTo(601);
  }

  @Test
  @DisplayName("#278 审查 🟡2：我的待办里\"我领着的\"那一半（标签数 mine、早于时间段的 olderMine）也按范围数：客户改归别人以后都不算了")
  void 我领着的按范围数() throws Exception {
    String own = role("OWN", "SP-01", "ZJ-08");
    Who me = who(own, "领着审核人");
    Who other = who(own, "领着别的销售");
    long c1 = customerOf(me.id());
    long c2 = customerOf(me.id());
    long a1 = count("SELECT id FROM approval WHERE approval_no = ?", bulkAdjustments(1, c1, 5) + "1");
    long a2 = count("SELECT id FROM approval WHERE approval_no = ?", bulkAdjustments(1, c2, 5) + "1");
    // 造量的单没有真的调账单，领取锁业务单会失败：直接写成"我领着"（领取 30 分钟内有效）
    jdbc.update("UPDATE approval SET status = 'CLAIMED', claimed_by = ?, claimed_by_name = ?, claimed_at = UTC_TIMESTAMP(3) WHERE id IN (?, ?)", me.id(), "领着审核人", a1, a2);
    // 两张都算"早于近 30 天"
    jdbc.update("UPDATE approval SET created_at = TIMESTAMPADD(DAY, -60, UTC_TIMESTAMP(3)) WHERE id IN (?, ?)", a1, a2);
    JsonNode badge = getOk("/api/admin/approvals/badge", me);
    assertThat(badge.get("n").asLong()).isZero();
    assertThat(badge.get("mine").asLong()).as("领着的 2 张").isEqualTo(2);
    assertThat(getOk("/api/admin/approvals?tab=mine&span=30d", me).get("olderMine").asLong()).isEqualTo(2);

    jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", other.id(), c2);
    badge = getOk("/api/admin/approvals/badge", me);
    assertThat(badge.get("mine").asLong()).as("客户改归别人：领着的那张也不算了").isEqualTo(1);
    assertThat(getOk("/api/admin/approvals?tab=mine&span=30d", me).get("olderMine").asLong()).isEqualTo(1);
    assertThat(ids(getOk("/api/admin/approvals?tab=mine&span=all", me))).contains(a1).doesNotContain(a2);
  }

  @Test
  @DisplayName("本团队（TEAM）：同队同事名下客户的单看得到、能领；别的团队的 404、列表和角标不算；没有团队的 TEAM 退成只看本人")
  void 本团队看同队() throws Exception {
    String teamRole = role("TEAM");
    String ownRole = role("OWN");
    Who sa = who("sa", "范围超管");
    // 队长先不登录：团队成员每次请求都重读（AdminAuthService.teamOf），这里只是为了只登录一次——同一 30 秒里重登会撞 2FA 防重放
    Staff leadStaff = staff(teamRole, "队长");
    Staff mate = staff(ownRole, "同队销售");
    Staff outsider = staff(ownRole, "别队销售");
    Who loner = who(teamRole, "没团队的主管");
    long t1 = team(sa, "范围一组" + SEQ.incrementAndGet());
    long t2 = team(sa, "范围二组" + SEQ.incrementAndGet());
    setTeam(sa, leadStaff.id(), t1);
    setTeam(sa, mate.id(), t1);
    setTeam(sa, outsider.id(), t2);
    Who lead = new Who(leadStaff, login(leadStaff, OFFICE_IP));
    long mateA = approvalOf(kycOf(mate.id()));
    long outA = approvalOf(kycOf(outsider.id()));

    assertThat(ids(getOk("/api/admin/approvals?tab=all", lead))).contains(mateA).doesNotContain(outA);
    assertThat(getOk("/api/admin/approvals/badge", lead).get("n").asLong()).isEqualTo(1);
    List<Object> before = trace(outA);
    post("/api/admin/approvals/" + outA + "/claim", lead).andExpect(status().isNotFound());
    getAs("/api/admin/approvals/" + outA, OFFICE_IP, lead.c()).andExpect(status().isNotFound());
    assertThat(trace(outA)).isEqualTo(before);
    post("/api/admin/approvals/" + mateA + "/claim", lead).andExpect(status().isOk());
    assertThat(claimedBy(mateA)).isEqualTo(lead.id());

    // 没有团队：只看本人名下（两张都不是）
    assertThat(ids(getOk("/api/admin/approvals?tab=all", loner))).doesNotContain(mateA, outA);
    assertThat(getOk("/api/admin/approvals/badge", loner).get("n").asLong()).isZero();
    post("/api/admin/approvals/" + outA + "/claim", loner).andExpect(status().isNotFound());
    assertThat(trace(outA)).isEqualTo(before);
  }

  @Test
  @DisplayName("发起人豁免 + 不涉及客户的单：名下范围的员工给自己名下客户发起调账，客户后来改归别人，发起人照样看得到详情、能撤回（列表只列自己能审的类型，原来就这样）；"
      + "同样只看名下、能审调账的别人 404；不涉及客户的 TEST 单，名下范围的审核人详情、领取都照常")
  void 发起人和不涉及客户的单() throws Exception {
    Who adjuster = who(role("OWN", "SP-01", "ZJ-07"), "调账发起人");
    Who reviewer = who(role("OWN", "SP-01", "ZJ-08"), "名下审核人");
    Who outsider = who(role("OWN", "SP-01"), "接手的销售");
    Who cs = who("cs", "建测试单的客服");
    long c = customerOf(adjuster.id());
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, c);
    long adj = body(post("/api/admin/funds/adjustments", adjuster, Map.of("customerNo", no, "walletKind", "MAIN", "direction", "ADD", "amount",
        new java.math.BigDecimal("10.00"), "source", "NORMAL", "reason", "范围用例")).andExpect(status().isOk())).get("id").asLong();
    long aid = count("SELECT id FROM approval WHERE type = 'ADJUSTMENT' AND ref_id = ?", String.valueOf(adj));
    jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", outsider.id(), c);

    getAs("/api/admin/approvals/" + aid, OFFICE_IP, reviewer.c()).andExpect(status().isNotFound());
    assertThat(ids(getOk("/api/admin/approvals?tab=all", reviewer))).doesNotContain(aid);
    assertThat(getOk("/api/admin/approvals/" + aid, adjuster).get("id").asLong()).as("发起人：客户改了归属也看得到").isEqualTo(aid);
    post("/api/admin/approvals/" + aid + "/withdraw", adjuster).andExpect(status().isOk());
    assertThat(statusOf(aid)).isEqualTo("WITHDRAWN");

    long test = newApproval(cs);
    assertThat(getOk("/api/admin/approvals/" + test, reviewer).get("id").asLong()).as("不涉及客户：只按权限点").isEqualTo(test);
    post("/api/admin/approvals/" + test + "/claim", reviewer).andExpect(status().isOk());
    assertThat(claimedBy(test)).isEqualTo(reviewer.id());
  }

  @Test
  @DisplayName("KYC 撤销认证（KH-13）、重置驳回次数（KH-04）核数据范围（B6-11b ④）：名下范围对别人的客户 404 CUSTOMER_NOT_FOUND，认证、驳回次数、审计都不变；"
      + "自己名下的照常往下走（重置 200；没有已通过的认证撤销回 409，说明过了范围这一关）")
  void 撤销认证和重置核范围() throws Exception {
    Who me = who(role("OWN", "KH-13", "KH-04"), "名下客服");
    Who other = who(role("OWN"), "别的销售");
    long mine = customerOf(me.id());
    long theirs = customerOf(other.id());
    jdbc.update("UPDATE customer SET kyc_verified_at = ? WHERE id = ?", LocalDateTime.parse("2026-01-02T00:00:00"), theirs);
    long audits0 = count("SELECT COUNT(*) FROM audit_log WHERE object_id = ?", String.valueOf(theirs));
    Map<String, Object> before = jdbc.queryForMap("SELECT kyc_verified_at, kyc_locked, status FROM customer WHERE id = ?", theirs);
    post("/api/admin/kyc/customers/" + theirs + "/revoke", me, Map.of("reason", "越权试试")).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("CUSTOMER_NOT_FOUND"));
    post("/api/admin/kyc/customers/" + theirs + "/reset-reject", me).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("CUSTOMER_NOT_FOUND"));
    assertThat(jdbc.queryForMap("SELECT kyc_verified_at, kyc_locked, status FROM customer WHERE id = ?", theirs)).isEqualTo(before);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_id = ?", String.valueOf(theirs))).isEqualTo(audits0);

    post("/api/admin/kyc/customers/" + mine + "/reset-reject", me).andExpect(status().isOk());
    Map<String, Object> mineBefore = jdbc.queryForMap("SELECT kyc_verified_at, kyc_locked, status FROM customer WHERE id = ?", mine);
    long mineAudits = count("SELECT COUNT(*) FROM audit_log WHERE action = '撤销认证' AND object_id = ?", String.valueOf(mine));
    post("/api/admin/kyc/customers/" + mine + "/revoke", me, Map.of("reason", "名下的")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("NO_APPROVED_KYC"));
    assertThat(jdbc.queryForMap("SELECT kyc_verified_at, kyc_locked, status FROM customer WHERE id = ?", mine)).as("409 也什么都没改").isEqualTo(mineBefore);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '撤销认证' AND object_id = ?", String.valueOf(mine))).isEqualTo(mineAudits);
  }
}
