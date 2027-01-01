package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.CustomerNo;
import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.kyc.KycSamples;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.internal.KycService;
import app.crm.sales.api.SalesRules;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 第 6 批 B6-10 通知缺口补齐（说明书 32 的 AC-32-01）：每条都走真的业务动作（审批中心接口、后台接口、定时任务的同一个方法），
 * 断言通知真的生成——收件人、事件号、参数（前端按语言拼的中英文案变量）；拒绝 / 不该发的路径断言"一条都没有"（只数本用例造的收件人）。
 * 和 ApprovalTestSupport 同一套上下文（不另起，令牌文件沿用 AdminTestSupport 的）。
 */
class NotifyGapsTest extends ApprovalTestSupport {
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Autowired
  KycService kyc;
  @Autowired
  Customers customers;
  @Autowired
  Wallets wallets;
  @Autowired
  SalesRules salesRules;

  // ------------------------------------------------------------------ 造数和读通知

  /** 新客户（邮箱已验证、两只钱包）；salesId / parentIbId 可空 */
  long customer(String name, Long salesId, Long parentIbId) {
    String email = "b610-" + SEQ.incrementAndGet() + "@example.test";
    LocalDateTime at = LocalDateTime.parse("2026-01-01T00:00:00");
    long id = customers.create(new Customers.NewCustomer(email, email, "x", "TH", name, parentIbId, salesId, parentIbId == null ? "NATURAL" : "IB", null,
        "127.0.0.1", at));
    customers.markEmailVerified(id, at);
    wallets.createBoth(id);
    return id;
  }

  Kyc.Submit idCard() {
    Map<String, Kyc.Upload> m = new LinkedHashMap<>();
    for (String k : List.of("ID_FRONT", "ID_BACK")) {
      m.put(k, new Kyc.Upload(k, "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 9, 8, 7, (byte) k.length()}));
    }
    return KycSamples.of("ID_CARD", "11010119900101" + (1000 + SEQ.incrementAndGet() % 9000), "2030-12-31", "1990-01-01", "TH", "TH", m);
  }

  /** 交一份认证，返回它的审批单 id */
  long kycApproval(long customerId) {
    long app = kyc.submit(customerId, idCard(), "198.51.100.7");
    return count("SELECT id FROM approval WHERE type = 'KYC' AND ref_id = ?", String.valueOf(app));
  }

  /** 发给这位员工的站内信（按事件号），每条是 params 解析后的 JSON，按 id 排 */
  List<JsonNode> staffNotices(long staffId, String event) {
    return jdbc.queryForList("SELECT params_json FROM staff_notice WHERE recipient_staff_id = ? AND event_code = ? ORDER BY id", String.class, staffId, event).stream()
        .map(JSON::readTree).toList();
  }

  long staffNoticeCount(long staffId) {
    return count("SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id = ?", staffId);
  }

  /** 客户（含 IB）门户站内信：事件号、中文正文、英文正文 */
  List<Map<String, Object>> customerNotices(long customerId) {
    return jdbc.queryForList("SELECT event, title_zh, title_en, body_zh, body_en FROM customer_notice WHERE customer_id = ? ORDER BY id", customerId);
  }

  String customerNo(long customerId) {
    return CustomerNo.display(customers.get(customerId).no());
  }

  static Map<String, Object> rejectBody(String item, String code, String text) {
    Map<String, Object> i = new LinkedHashMap<>();
    i.put("item", item);
    i.put("reasonCode", code);
    i.put("reasonText", text);
    return Map.of("items", List.of(i), "reason", text);
  }

  // ------------------------------------------------------------------ E-05 / E-06（KYC 通过 / 驳回 → 销售、上级 IB）

  @Test
  @DisplayName("E-05 KYC 通过：销售收到后台站内信（客户号），上级 IB 收到门户站内信（只有打码名、没有客户号），客户自己照常收到")
  void kyc通过通知销售和上级IB() throws Exception {
    Who cs = who("cs", "客服 E05");
    Who sales = who("sl", "销售 E05");
    long ib = customer("上级 IB", null, null);
    long cid = customer("王小明", sales.id(), ib);
    long approval = kycApproval(cid);

    post("/api/admin/approvals/" + approval + "/claim", cs).andExpect(status().isOk());
    post("/api/admin/approvals/" + approval + "/approve", cs).andExpect(status().isOk());

    List<JsonNode> toSales = staffNotices(sales.id(), "E-05");
    assertThat(toSales).hasSize(1);
    assertThat(toSales.get(0).get("customerNo").asString()).isEqualTo(customerNo(cid));
    assertThat(toSales.get(0).get("result").asString()).isEqualTo("APPROVED");
    assertThat(jdbc.queryForObject("SELECT CONCAT(type, '|', object_type, '|', object_id) FROM staff_notice WHERE recipient_staff_id = ? AND event_code = 'E-05'",
        String.class, sales.id())).isEqualTo("CUSTOMER|customer|" + cid);
    assertThat(staffNoticeCount(cs.id())).as("审核的客服不收（E-05 类型自己发通知，不发 E-39）").isZero();

    List<Map<String, Object>> toIb = customerNotices(ib);
    assertThat(toIb).hasSize(1);
    assertThat(toIb.get(0)).containsEntry("event", "E-05").containsEntry("title_zh", "名下客户认证已通过").containsEntry("title_en", "Referral verified");
    assertThat((String) toIb.get(0).get("body_zh")).contains("王**").doesNotContain("王小明").doesNotContain(customerNo(cid));
    assertThat((String) toIb.get(0).get("body_en")).contains("王**").doesNotContain(customers.get(cid).no());
    assertThat(customerNotices(cid)).extracting(m -> m.get("event")).containsExactly("E-05");
  }

  @Test
  @DisplayName("E-06 KYC 驳回：销售收到带中英原因的站内信；上级 IB 不收（说明书只写销售）")
  void kyc驳回通知销售不通知IB() throws Exception {
    Who cs = who("cs", "客服 E06");
    Who sales = who("sl", "销售 E06");
    long ib = customer("上级 IB", null, null);
    long cid = customer("李四", sales.id(), ib);
    long approval = kycApproval(cid);

    post("/api/admin/approvals/" + approval + "/claim", cs).andExpect(status().isOk());
    post("/api/admin/kyc/approvals/" + approval + "/reject", cs, rejectBody("ID_FRONT", "UNREADABLE", "正面反光")).andExpect(status().isOk());

    List<JsonNode> toSales = staffNotices(sales.id(), "E-06");
    assertThat(toSales).hasSize(1);
    JsonNode p = toSales.get(0);
    assertThat(p.get("customerNo").asString()).isEqualTo(customerNo(cid));
    assertThat(p.get("result").asString()).isEqualTo("REJECTED");
    assertThat(p.get("reason").asString()).contains("看不清").contains("正面反光");
    assertThat(p.get("reasonEn").asString()).contains("Unreadable").contains("正面反光");
    assertThat(customerNotices(ib)).as("E-06 不通知上级 IB").isEmpty();
    assertThat(customerNotices(cid)).extracting(m -> m.get("event")).containsExactly("E-06");
  }

  @Test
  @DisplayName("E-05 / E-06 不该发的：没有销售、销售已禁用（TZ-7）、客户已禁用（TZ-7，客户和销售都不发）、通过接口被拒（不是认领人）都没有销售站内信")
  void kyc通知不该发的() throws Exception {
    Who cs = who("cs", "客服 E05N");
    Who other = who("cs", "别的客服 E05N");
    Who sales = who("sl", "销售 E05N");

    // 没有销售、没有上级：只有客户自己那条
    long lone = customer("独行", null, null);
    long a1 = kycApproval(lone);
    post("/api/admin/approvals/" + a1 + "/claim", cs).andExpect(status().isOk());
    post("/api/admin/approvals/" + a1 + "/approve", cs).andExpect(status().isOk());
    assertThat(count("SELECT COUNT(*) FROM staff_notice WHERE event_code = 'E-05' AND object_id = ?", String.valueOf(lone))).isZero();
    assertThat(customerNotices(lone)).hasSize(1);

    // 销售已禁用
    Staff gone = staff("sl", "离职销售 E05N", "DISABLED");
    long c2 = customer("张三", gone.id(), null);
    long a2 = kycApproval(c2);
    post("/api/admin/approvals/" + a2 + "/claim", cs).andExpect(status().isOk());
    post("/api/admin/approvals/" + a2 + "/approve", cs).andExpect(status().isOk());
    assertThat(staffNoticeCount(gone.id())).isZero();

    // 客户在审核期间被禁用：驳回不发客户、也不发销售
    long c3 = customer("赵六", sales.id(), null);
    long a3 = kycApproval(c3);
    jdbc.update("UPDATE customer SET status = 'DISABLED' WHERE id = ?", c3);
    post("/api/admin/approvals/" + a3 + "/claim", cs).andExpect(status().isOk());
    post("/api/admin/kyc/approvals/" + a3 + "/reject", cs, rejectBody("ID_FRONT", "UNREADABLE", "看不清")).andExpect(status().isOk());
    assertThat(statusOf(a3)).isEqualTo("REJECTED");
    assertThat(customerNotices(c3)).isEmpty();

    // 不是认领人去通过：409，单子没动，销售没收到
    long c4 = customer("钱七", sales.id(), null);
    long a4 = kycApproval(c4);
    post("/api/admin/approvals/" + a4 + "/claim", cs).andExpect(status().isOk());
    long auditBefore = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ?", String.valueOf(a4));
    post("/api/admin/approvals/" + a4 + "/approve", other).andExpect(status().isConflict());
    assertThat(statusOf(a4)).isEqualTo("CLAIMED");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ?", String.valueOf(a4))).as("非领取人通过被拒：审批单的审计不多").isEqualTo(auditBefore);
    assertThat(staffNoticeCount(sales.id())).as("c3 被禁用、c4 没通过：这位销售一条都没有").isZero();
  }

  // ------------------------------------------------------------------ E-03（分到销售 / 进待分配池）

  /** 待分配池现在几个客户（和待办同一口径：没有销售、没被禁用） */
  long pool() {
    return count("SELECT COUNT(*) FROM customer WHERE sales_id IS NULL AND status <> 'DISABLED'");
  }

  JsonNode todos(Who w) throws Exception {
    return getOk("/api/admin/home/todos", w);
  }

  static List<JsonNode> todosOf(JsonNode body, String source) {
    return body.get("items").valueStream().filter(n -> source.equals(n.get("source").asString())).toList();
  }

  @Test
  @DisplayName("E-03 分到销售：注册时第一段（推广码所属销售）→ 这位销售收到站内信（客户号、来源）；进待分配池 → 没有站内信，运营首页待办『待分配池有 N 个客户』，分掉后数字跟着减")
  void 分到销售和进池() throws Exception {
    Who sales = who("sl", "销售 E03");
    Who op = who("op", "运营 E03");
    Who cs = who("cs", "客服 E03");
    long cid = customer("新客户", null, null);
    assertThat(salesRules.firstSegment(cid, sales.id(), "TH", java.time.LocalDateTime.of(2026, 12, 1, 3, 0))).isEqualTo(sales.id());
    List<JsonNode> got = staffNotices(sales.id(), "E-03");
    assertThat(got).hasSize(1);
    assertThat(got.get(0).get("customerNo").asString()).isEqualTo(customerNo(cid));
    assertThat(got.get(0).get("source").asString()).isEqualTo(SalesRules.PROMO);

    // 进池：国家没有规则、没有默认销售 → 销售为空，没有任何 E-03
    long before = pool();
    long pooled = customer("池里的", null, null);
    assertThat(salesRules.firstSegment(pooled, null, "ZZ", java.time.LocalDateTime.of(2026, 12, 1, 3, 0))).isNull();
    assertThat(count("SELECT COUNT(*) FROM staff_notice WHERE event_code = 'E-03' AND object_id = ?", String.valueOf(pooled))).isZero();
    assertThat(pool()).isEqualTo(before + 1);
    List<JsonNode> todo = todosOf(todos(op), "SALES_POOL");
    assertThat(todo).hasSize(1);
    assertThat(todo.get(0).get("titleZh").asString()).isEqualTo("待分配池有 " + pool() + " 个客户还没分销售");
    assertThat(todo.get(0).get("titleEn").asString()).isEqualTo(pool() + (pool() == 1 ? " customer is" : " customers are") + " waiting for a sales rep");
    assertThat(todo.get(0).get("link").asString()).isEqualTo("/assign");
    assertThat(todosOf(todos(cs), "SALES_POOL")).as("客服没有 XS-04：看不到").isEmpty();
    // 禁用的客户不算
    long gone = customer("禁用的", null, null);
    salesRules.firstSegment(gone, null, "ZZ", java.time.LocalDateTime.of(2026, 12, 1, 3, 0));
    jdbc.update("UPDATE customer SET status = 'DISABLED' WHERE id = ?", gone);
    assertThat(todosOf(todos(op), "SALES_POOL").get(0).get("titleZh").asString()).isEqualTo("待分配池有 " + (before + 1) + " 个客户还没分销售");
    // 分掉（E-33 也发给新销售）→ 待办消失
    post("/api/admin/customers/assign", op, Map.of("customerIds", List.of(pooled), "salesId", sales.id(), "reason", "分池里的")).andExpect(status().isOk());
    assertThat(pool()).isEqualTo(before);
    if (before == 0) assertThat(todosOf(todos(op), "SALES_POOL")).isEmpty();
    else assertThat(todosOf(todos(op), "SALES_POOL").get(0).get("titleZh").asString()).isEqualTo("待分配池有 " + before + " 个客户还没分销售");
    assertThat(staffNotices(sales.id(), "E-33")).extracting(n -> n.get("customerNo").asString()).containsExactly(customerNo(pooled));
  }

  // ------------------------------------------------------------------ E-33（运营分配 / 批量改销售）、E-34（离职交接）

  @Test
  @DisplayName("E-33 批量改销售：新销售每个客户一条（客户号），原销售不收；改回同一个销售、放回待分配池、被拒（销售已停用 400、改前销售对不上 409）都不发")
  void 改销售通知新销售() throws Exception {
    Who op = who("op", "运营 E33");
    Who a = who("sl", "销售甲 E33");
    Who b = who("sl", "销售乙 E33");
    long c1 = customer("客户一", a.id(), null);
    long c2 = customer("客户二", a.id(), null);
    post("/api/admin/customers/assign", op, Map.of("customerIds", List.of(c1, c2), "salesId", b.id(), "reason", "调整")).andExpect(status().isOk());
    List<JsonNode> toB = staffNotices(b.id(), "E-33");
    assertThat(toB).extracting(n -> n.get("customerNo").asString()).containsExactlyInAnyOrder(customerNo(c1), customerNo(c2));
    assertThat(jdbc.queryForList("SELECT object_id FROM staff_notice WHERE recipient_staff_id = ? AND event_code = 'E-33' ORDER BY object_id", String.class, b.id()))
        .containsExactlyInAnyOrder(String.valueOf(c1), String.valueOf(c2));
    assertThat(staffNoticeCount(a.id())).as("原销售不收（团队内转移两位都收随团队功能做）").isZero();

    // 改回同一个销售：不发（先拨钟，生效时刻不同、站内信的 sourceKey 不同，不靠去重挡住）
    clock.advance(java.time.Duration.ofSeconds(1));
    post("/api/admin/customers/assign", op, Map.of("customerIds", List.of(c1), "salesId", b.id(), "reason", "原样")).andExpect(status().isOk());
    // 放回待分配池：不发给任何人
    post("/api/admin/customers/assign", op, Map.of("customerIds", List.of(c2), "reason", "放回池")).andExpect(status().isOk());
    assertThat(staffNotices(b.id(), "E-33")).hasSize(2);
    // 被拒：停用的销售、改前销售对不上
    Staff off = staff("sl", "停用销售 E33", "DISABLED");
    post("/api/admin/customers/assign", op, Map.of("customerIds", List.of(c1), "salesId", off.id(), "reason", "x")).andExpect(status().isBadRequest());
    post("/api/admin/customers/assign", op, Map.of("customerIds", List.of(c1), "salesId", a.id(), "reason", "x", "expectedSales", Map.of(String.valueOf(c1), a.id())))
        .andExpect(status().isConflict());
    assertThat(staffNoticeCount(a.id())).as("409 整批回滚，甲还是没有").isZero();
    assertThat(staffNoticeCount(off.id())).isZero();
  }

  @Test
  @DisplayName("E-34 离职交接：接手人收到一条（原销售名字、交过来几个客户、几个 IB）；名下没有客户也没有 IB 的交接不发；交接给自己被拒不发")
  void 离职交接通知接手人() throws Exception {
    Who op = who("sa", "超管 E34");
    Who from = who("sl", "离职销售 E34");
    Who to = who("sl", "接手销售 E34");
    customer("客户甲", from.id(), null);
    customer("客户乙", from.id(), null);
    post("/api/admin/customers/handover", op, Map.of("fromStaff", from.id(), "toStaff", to.id(), "reason", "离职")).andExpect(status().isOk());
    List<JsonNode> got = staffNotices(to.id(), "E-34");
    assertThat(got).hasSize(1);
    assertThat(got.get(0).get("from").asString()).isEqualTo("离职销售 E34");
    assertThat(got.get(0).get("customers").asString()).isEqualTo("2");
    assertThat(got.get(0).get("ibs").asString()).isEqualTo("0");
    // 再交一次：名下已经没有了 → 不发（先拨钟，sourceKey 不同，不靠去重挡住）
    clock.advance(java.time.Duration.ofSeconds(1));
    post("/api/admin/customers/handover", op, Map.of("fromStaff", from.id(), "toStaff", to.id(), "reason", "再交")).andExpect(status().isOk());
    assertThat(staffNotices(to.id(), "E-34")).hasSize(1);
    post("/api/admin/customers/handover", op, Map.of("fromStaff", to.id(), "toStaff", to.id(), "reason", "自己")).andExpect(status().isBadRequest());
    assertThat(staffNoticeCount(to.id())).isEqualTo(1);
    assertThat(staffNoticeCount(from.id())).isZero();
  }

  // ------------------------------------------------------------------ E-46 / E-47（调账通过；出金见 WithdrawalN13DbTest）

  long adjustment(Who f1, long c, String amount) throws Exception {
    return body(post("/api/admin/funds/adjustments", f1, Map.of("customerNo", customers.get(c).no(), "walletKind", "MAIN", "direction", "ADD", "amount",
        new BigDecimal(amount), "source", "NORMAL", "reason", "N13 用例")).andExpect(status().isOk())).get("id").asLong();
  }

  long approveAdjustment(long adj, Who approver) throws Exception {
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'ADJUSTMENT' AND ref_id = ? ORDER BY id DESC LIMIT 1", Long.class, String.valueOf(adj));
    post("/api/admin/approvals/" + aid + "/claim", approver).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", approver).andExpect(status().isOk());
    return aid;
  }

  List<String> n13(String key) {
    return jdbc.queryForList("SELECT to_addr FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? ORDER BY to_addr", String.class, "%" + key + "%");
  }

  @Test
  @DisplayName("E-46 调账通过 9,000.00 → 安全提醒收件人各一封（单号、金额）；4,999.99 不发；驳回的 6,000.00 不发；E-47 同一审批人当天累计跨过 20,000 发一封")
  void 调账大额提醒() throws Exception {
    Who f1 = who("fn", "财务 E46 发起");
    Who f2 = who("fn", "财务 E46 审批");
    long c = customer("调账客户", null, null);
    long big = approveAdjustment(adjustment(f1, c, "9000.00"), f2);
    long small = approveAdjustment(adjustment(f1, c, "4999.99"), f2);
    String bigNo = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, big);
    String smallNo = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, small);
    assertThat(n13(bigNo)).containsExactly("alert1@example.test", "alert2@example.test");
    assertThat(jdbc.queryForObject("SELECT subject FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? LIMIT 1", String.class, "%" + bigNo + "%"))
        .contains("大额审批通过：调账审批").contains("9000.00 USDT");
    assertThat(n13(smallNo)).isEmpty();

    long rej = adjustment(f1, c, "6000.00");
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'ADJUSTMENT' AND ref_id = ?", Long.class, String.valueOf(rej));
    post("/api/admin/approvals/" + aid + "/claim", f2).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/reject", f2, Map.of("reason", "不调")).andExpect(status().isOk());
    assertThat(n13(jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, aid))).isEmpty();

    String who = "员工号 " + f2.id() + "）";
    assertThat(n13(who)).as("13,999.99：还没到").isEmpty();
    approveAdjustment(adjustment(f1, c, "6000.01"), f2);
    assertThat(n13("跨过 20,000 USDT：财务 E46 审批（" + who)).containsExactly("alert1@example.test", "alert2@example.test");
  }

  @Test
  @DisplayName("E-47『当天』按服务器日（可设定时钟）：服务器日 23:59:59 通过 15,000.00、次日 00:00:00 再通过 15,000.00 → 分两天各 15,000.00、都不发；次日再通过 6,000.00 → 次日累计 21,000.00 跨过 20,000 发一封")
  void e47按服务器日换日() throws Exception {
    java.time.LocalDate d = java.time.LocalDate.of(2026, 12, 9);
    Who f1 = who("fn", "财务 E47 发起");
    Who f2 = who("fn", "财务 E47 审批");
    long c = customer("换日客户", null, null);
    String who = "员工号 " + f2.id() + "）";
    // 12 月服务器时区 GMT+2：23:59:59 = 21:59:59Z（UTC 还是 12-09），00:00:00 = 22:00:00Z（UTC 也还是 12-09）
    clock.set(app.crm.common.time.ServerTime.toUtc(d.atTime(23, 59, 59), null));
    f1 = relogin(f1);
    f2 = relogin(f2);
    approveAdjustment(adjustment(f1, c, "15000.00"), f2);
    clock.set(app.crm.common.time.ServerTime.toUtc(d.plusDays(1).atStartOfDay(), null));
    approveAdjustment(adjustment(f1, c, "15000.00"), f2);
    assertThat(jdbc.queryForList("SELECT CONCAT(server_day, '=', total) FROM approval_day_total WHERE reviewer_id = ? ORDER BY server_day", String.class, f2.id()))
        .as("分两天累计").containsExactly("2026-12-09=15000.00", "2026-12-10=15000.00");
    assertThat(n13(who)).as("两天各 15,000.00，都没到 20,000").isEmpty();
    clock.advance(java.time.Duration.ofMinutes(1));
    approveAdjustment(adjustment(f1, c, "6000.00"), f2);
    assertThat(n13("跨过 20,000 USDT：财务 E47 审批（" + who)).containsExactly("alert1@example.test", "alert2@example.test");
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? LIMIT 1", String.class, "%" + who + "%"))
        .contains("服务器日 2026-12-10").contains("合计 21,000.00 USDT");
  }

  // ------------------------------------------------------------------ 首页待办 SALES_POOL 和分配页列表同口径（TZ-9）

  /** 只带给定权限点、给定数据范围的角色，返回角色代码 */
  String role(String prefix, String scope, String... perms) {
    String code = prefix + "_" + SEQ.incrementAndGet();
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?,?,?, 0, 'ACTIVE', UTC_TIMESTAMP(3))", code, code, scope);
    long id = roleId(code);
    for (String p : perms) jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?,?)", id, p);
    return code;
  }

  long poolListTotal(Who w) throws Exception {
    return getOk("/api/admin/customers?unassigned=true&size=10", w).get("total").asLong();
  }

  @Test
  @DisplayName("SALES_POOL 待办和分配页列表『未分配』同一口径（TZ-9）：两边数字相等，禁用的客户两边都不算；只看名下的人（XS-04 + KH-01、范围 OWN）列表 0、没有待办；有 XS-04 没有 KH-01 没有待办")
  void 待分配池待办和列表同口径() throws Exception {
    Who op = who("op", "运营 池口径");
    String tag = "池口径" + SEQ.incrementAndGet();
    long pooled = customer(tag + "甲", null, null);
    long gone = customer(tag + "乙", null, null);
    jdbc.update("UPDATE customer SET status = 'DISABLED' WHERE id = ?", gone);
    long listed = poolListTotal(op);
    assertThat(listed).as("列表口径 = 没有销售、没被禁用").isEqualTo(pool());
    List<JsonNode> todo = todosOf(todos(op), "SALES_POOL");
    assertThat(todo).hasSize(1);
    assertThat(todo.get(0).get("titleZh").asString()).isEqualTo("待分配池有 " + listed + " 个客户还没分销售");
    JsonNode found = getOk("/api/admin/customers?unassigned=true&size=50&q=" + tag, op);
    assertThat(found.get("items").valueStream().map(n -> n.get("id").asLong()).toList()).as("禁用的不在列表里").containsExactly(pooled);
    // crm-accept-fix#1 🟢1：客户列表按姓名前缀搜，关键字里的 _ % 按字面找（以前 "池口径N_" 把"甲"当成 _ 匹配上、"%池口径N" 等于不带 %）
    assertThat(getOk("/api/admin/customers?unassigned=true&size=50&q=" + tag + "_", op).get("items").size()).as("_ 不当通配").isZero();
    assertThat(getOk("/api/admin/customers?unassigned=true&size=50&q=%" + tag, op).get("items").size()).as("% 不当通配").isZero();
    assertThat(getOk("/api/admin/customers?unassigned=true&size=50&q=" + tag + "甲", op).get("items").size()).as("正常前缀照旧").isOne();

    Who mine = who(role("pool_own", "OWN", "XS-04", "KH-01"), "只看名下 池口径");
    assertThat(poolListTotal(mine)).as("只看名下：池里的客户不在范围内").isZero();
    assertThat(todosOf(todos(mine), "SALES_POOL")).as("只看名下：没有全库的待分配数").isEmpty();
    Who noList = who(role("pool_nolist", "ALL", "XS-04"), "没有列表权限 池口径");
    assertThat(todosOf(todos(noList), "SALES_POOL")).as("没有 KH-01 进不了分配页的列表").isEmpty();
  }
}
