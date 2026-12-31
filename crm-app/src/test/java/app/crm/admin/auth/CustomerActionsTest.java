package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.customer.internal.CustomerActionsService;
import app.crm.funds.api.WithdrawalPayoutOps;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import tools.jackson.databind.JsonNode;

/**
 * B6-11b 客户档案：备注（KH-10）、银行和钱包地址 + 停用出金地址（KH-06、KH-07★）、禁用 / 解禁客户（KH-12★）。
 * 依据：流程 20 客户档案；说明书 31、01（禁用 → 回原状态）、36 的 MG-2、33 的 SJ-2；原型 内部后台.html 备注、银行和钱包地址标签，addrStop、custBan 两个高危弹窗。
 * 权限两个方向都核（沿用 FundListPermTest / CustomerBlocksTest 写法）：7 个预置角色真登录，有该权限点（取自本人 /me）的放行，没有的 403 FORBIDDEN 并记越权访问；
 * 写的接口用不存在的客户号核：放行 = 404（过了权限点、没有这位客户），拒 = 403，所以不会真的改到别人。数据范围：名下的自建角色看别人的客户 404 + 越权访问。
 */
class CustomerActionsTest extends ApprovalTestSupport {
  static final List<String> PRESETS = List.of("sa", "cs", "op", "fn", "rk", "sl", "slm");
  static final String TRON = "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu";
  static final String TRON2 = "TJRabPrwbZy45sbavfcjinPJC18kjpRTv8";
  static final String ETH = "0x52908400098527886E0F7030069857D2E4169EE7";

  @Autowired Customers customers;
  @Autowired CustomerActionsService actions;
  @Autowired WithdrawalPayoutOps payouts;
  @Autowired org.springframework.core.env.Environment env;

  final List<Long> custIds = new ArrayList<>();
  final List<Long> fundTx = new ArrayList<>();

  @AfterEach
  void cleanOwn() {
    for (Long id : fundTx) jdbc.update("DELETE FROM fund_tx WHERE id = ?", id);
    for (Long c : custIds) {
      jdbc.update("DELETE FROM withdraw_address_block WHERE customer_id = ?", c);
      jdbc.update("DELETE FROM customer_notice WHERE customer_id = ? AND event = 'E-51'", c);
      jdbc.update("DELETE FROM mail_outbox WHERE kind = 'CUST_WITHDRAW_ADDRESS_DISABLED' AND to_addr = (SELECT email FROM customer WHERE id = ?)", c);
    }
  }

  long customer(Long salesId, boolean verified) {
    String email = "ca-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "TH", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    jdbc.update("UPDATE customer SET status = ?, sales_id = ?, kyc_verified_at = ? WHERE id = ?", verified ? "ACTIVE" : "REGISTERED", salesId,
        verified ? Timestamp.valueOf(LocalDateTime.of(2026, 12, 2, 3, 0)) : null, id);
    custIds.add(id);
    return id;
  }

  void withdrawal(long cid, String chain, String address, LocalDateTime at) {
    String no = "CAW" + System.nanoTime();
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, to_chain, to_address, created_at, updated_at)"
        + " VALUES (?, 'WITHDRAW', 'DONE', ?, ?, 'MAIN', ?, ?, ?, ?)", no, cid, new BigDecimal("50.00"), chain, address, Timestamp.valueOf(at), Timestamp.valueOf(at));
    fundTx.add(jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, no));
  }

  LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).withNano(0);
  }

  MockHttpServletResponse raw(String path, Who by) throws Exception {
    return mvc.perform(get(path).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(by.c())).andReturn().getResponse();
  }

  MockHttpServletResponse rawPost(String path, Who by, Object body) throws Exception {
    return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(by.c()).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body))).andReturn().getResponse();
  }

  JsonNode okPost(String path, Who by, Object body) throws Exception {
    MockHttpServletResponse r = rawPost(path, by, body);
    assertThat(r.getStatus()).as(path + " " + r.getContentAsString()).isEqualTo(200);
    return JSON.readTree(r.getContentAsString());
  }

  String code(MockHttpServletResponse r) throws Exception {
    return JSON.readTree(r.getContentAsString()).path("code").asString();
  }

  boolean has(Who w, String perm) throws Exception {
    for (JsonNode p : getOk("/api/admin/me", w).get("perms")) if (perm.equals(p.asString())) return true;
    return false;
  }

  long denials(Who w) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", Long.class, w.id());
  }

  /** 这位客户的审计条数（被拒的写不该多出审计） */
  long audits(long cid) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'customer' AND object_id = ?", Long.class, String.valueOf(cid));
  }

  /** 地址列表里某条链那一行的 ref（停用时传回去） */
  long ref(long cid, Who by, String chain) throws Exception {
    for (JsonNode it : getOk("/api/admin/customers/" + cid + "/withdraw-addresses", by).get("items")) {
      if (chain.equals(it.get("chain").asString())) return it.get("ref").asLong();
    }
    throw new AssertionError("地址列表里没有 " + chain);
  }

  /** 停用的请求体：按 ref，不带地址原文 */
  static Map<String, Object> blockBody(long ref, String reason) {
    return Map.of("ref", ref, "reason", reason);
  }

  JsonNode lastAudit(long cid, String action) throws Exception {
    Map<String, Object> m = jdbc.queryForMap("SELECT high_risk, reason, before_json, after_json FROM audit_log WHERE object_type = 'customer' AND object_id = ? AND action = ?"
        + " ORDER BY id DESC LIMIT 1", String.valueOf(cid), action);
    Map<String, Object> out = new LinkedHashMap<>(m);
    return JSON.valueToTree(out);
  }

  Who inRole(String scope, List<String> perms) throws Exception {
    Who sa = who("sa", "超管SA");
    long role = body(post("/api/admin/roles", sa, Map.of("name", "档案b" + System.nanoTime() % 1_000_000, "dataScope", scope, "perms", perms,
        "reason", "测试", "confirm", true)).andExpect(MockMvcResultMatchers.status().isOk())).get("id").asLong();
    Staff t = staff("cs", "档案b员工");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, t.id());
    return new Who(t, login(t, OFFICE_IP));
  }

  @Test
  @DisplayName("B6-11b 主流程·备注：客服写备注（去首尾空格），列表新的在前、写的人和时间；空的、超 500 字的拦下；记审计「写备注」；没有改和删的接口；钱包地址打码（LB-11）")
  void 备注() throws Exception {
    Who cs = who("cs", "客服C");
    long c = customer(null, true);
    okPost("/api/admin/customers/" + c + "/notes", cs, Map.of("content", "  客户要求周末不打电话  "));
    okPost("/api/admin/customers/" + c + "/notes", cs, Map.of("content", "第二条"));
    JsonNode n = getOk("/api/admin/customers/" + c + "/notes?size=20", cs);
    assertThat(n.get("total").asLong()).isEqualTo(2);
    assertThat(n.get("items").get(0).get("content").asString()).as("新的在前").isEqualTo("第二条");
    assertThat(n.get("items").get(1).get("content").asString()).as("去首尾空格").isEqualTo("客户要求周末不打电话");
    assertThat(n.get("items").get(0).get("staffName").asString()).isEqualTo("客服C");
    assertThat(n.get("items").get(0).get("at").asString()).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}");
    long auditsBefore = audits(c);
    MockHttpServletResponse blank = rawPost("/api/admin/customers/" + c + "/notes", cs, Map.of("content", "   "));
    assertThat(blank.getStatus()).isEqualTo(400);
    assertThat(code(blank)).isEqualTo("NOTE_REQUIRED");
    MockHttpServletResponse longOne = rawPost("/api/admin/customers/" + c + "/notes", cs, Map.of("content", "长".repeat(501)));
    assertThat(code(longOne)).isEqualTo("NOTE_TOO_LONG");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_note WHERE customer_id = ?", Long.class, c)).as("拦下的不写").isEqualTo(2);
    assertThat(audits(c)).as("拦下的不记审计").isEqualTo(auditsBefore);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'customer' AND object_id = ? AND action = '写备注'", Long.class, String.valueOf(c)))
        .isEqualTo(2);
    // 翻页：再放 9 条更早的，共 11 条；每页 10 条，第二页是最早那条
    for (int k = 1; k <= 9; k++) {
      jdbc.update("INSERT INTO customer_note (customer_id, staff_id, staff_name, content, created_at) VALUES (?, ?, '客服C', ?, ?)", c, cs.id(), "旧" + k,
          Timestamp.valueOf(now().minusDays(k)));
    }
    JsonNode p1 = getOk("/api/admin/customers/" + c + "/notes?size=10", cs);
    assertThat(p1.get("total").asLong()).isEqualTo(11);
    assertThat(p1.get("items")).hasSize(10);
    JsonNode p2 = getOk("/api/admin/customers/" + c + "/notes?size=10&after=" + p1.get("next").asString(), cs);
    assertThat(p2.get("items")).hasSize(1);
    assertThat(p2.get("items").get(0).get("content").asString()).isEqualTo("旧9");
    assertThat(p2.get("next").isNull()).isTrue();
    // LB-11（crm-scope-fix#3，#283 审查 🟡2）：备注里的钱包地址列表上只留前 6 后 4，库里原文不动
    String raw = "客户说新钱包是 Tvd9ER MQiVtGxUa8hzkc1kY3ZFmvt CeSZv";
    okPost("/api/admin/customers/" + c + "/notes", cs, Map.of("content", raw));
    assertThat(getOk("/api/admin/customers/" + c + "/notes?size=10", cs).get("items").get(0).get("content").asString()).isEqualTo("客户说新钱包是 Tvd9ER…eSZv");
    assertThat(jdbc.queryForObject("SELECT content FROM customer_note WHERE customer_id = ? ORDER BY id DESC LIMIT 1", String.class, c)).isEqualTo(raw);
  }

  @Test
  @DisplayName("B6-11b 主流程·出金地址：财务看这位客户出金用过的地址（一个链 + 地址一行、首次使用、新的在前；地址只给前 6 后 4，有 KH-06 也一样，crm-scope-fix#1），"
      + "按 ref 停用一个（原因必填、高危审计、审计里地址也打码），列表显示已停用；客户再往这个地址出金被拦，0x 地址换大小写也拦；别人的、不是出金单的 ref 404")
  void 出金地址() throws Exception {
    Who fn = who("fn", "财务F");
    long c = customer(null, true);
    long other = customer(null, true);
    LocalDateTime t = now();
    withdrawal(c, "TRC20", TRON, t.minusDays(3));
    withdrawal(c, "TRC20", TRON, t.minusDays(1));
    withdrawal(c, "ERC20", ETH, t.minusDays(2));
    withdrawal(other, "TRC20", TRON2, t.minusDays(1));

    JsonNode l = getOk("/api/admin/customers/" + c + "/withdraw-addresses", fn);
    assertThat(l.get("items")).as("同一个地址两张单算一行；别的客户的不在").hasSize(2);
    assertThat(l.get("items").get(0).get("chain").asString()).as("首次使用新的在前").isEqualTo("ERC20");
    assertThat(l.get("items").get(1).get("address").asString()).as("有 KH-06 也只看前 6 后 4（LB-11、#144 审查 🟡1）").isEqualTo("TPL3gG…Wcxu");
    assertThat(l.get("items").get(0).get("address").asString()).isEqualTo("0x5290…9EE7");
    assertThat(l.toString()).doesNotContain(TRON).doesNotContain(ETH).doesNotContain(ETH.toLowerCase()).doesNotContain(TRON2);
    long ethRef = ref(c, fn, "ERC20");
    long otherRef = ref(other, fn, "TRC20");

    long addrAudits = audits(c);
    MockHttpServletResponse noReason = rawPost("/api/admin/customers/" + c + "/withdraw-addresses/block", fn, blockBody(ethRef, " "));
    assertThat(code(noReason)).isEqualTo("REASON_REQUIRED");
    MockHttpServletResponse notUsed = rawPost("/api/admin/customers/" + c + "/withdraw-addresses/block", fn, blockBody(otherRef, "疑似盗号"));
    assertThat(notUsed.getStatus()).as("别人的出金单不能停").isEqualTo(404);
    assertThat(code(notUsed)).isEqualTo("ADDRESS_NOT_FOUND");
    assertThat(notUsed.getContentAsString()).doesNotContain(TRON2);
    for (Map<String, Object> bad : List.of(blockBody(0L, "疑似盗号"), Map.<String, Object>of("reason", "疑似盗号"),
        Map.<String, Object>of("chain", "ERC20", "address", ETH, "reason", "旧写法按地址"))) {
      MockHttpServletResponse r = rawPost("/api/admin/customers/" + c + "/withdraw-addresses/block", fn, bad);
      assertThat(r.getStatus()).as("没有这张出金单、没带 ref、按地址原文（旧写法）都 404：" + bad).isEqualTo(404);
    }
    assertThat(audits(c)).as("拦下的不记审计").isEqualTo(addrAudits);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdraw_address_block WHERE customer_id = ?", Long.class, c)).as("拦下的不写").isEqualTo(0);
    JsonNode blocked = okPost("/api/admin/customers/" + c + "/withdraw-addresses/block", fn, blockBody(ethRef, "疑似盗号"));
    assertThat(blocked.toString()).as("返回里不带地址").doesNotContain(ETH).doesNotContain(ETH.toLowerCase());
    MockHttpServletResponse again = rawPost("/api/admin/customers/" + c + "/withdraw-addresses/block", fn, blockBody(ethRef, "再停"));
    assertThat(code(again)).as("已停用的 409").isEqualTo("ADDRESS_ALREADY_BLOCKED");
    JsonNode a = lastAudit(c, "停用出金地址");
    assertThat(a.get("high_risk").asBoolean()).isTrue();
    assertThat(a.get("reason").asString()).isEqualTo("疑似盗号");
    assertThat(a.get("after_json").asString()).as("审计里地址前 6 后 4，带 ref").contains("0x5290…9EE7").contains(String.valueOf(ethRef))
        .doesNotContain(ETH).doesNotContain(ETH.toLowerCase());

    String email = customers.get(c).email();
    Map<String, Object> mail = jdbc.queryForMap("SELECT subject, body FROM mail_outbox WHERE to_addr = ? AND kind = 'CUST_WITHDRAW_ADDRESS_DISABLED'", email);
    assertThat(mail.get("body").toString()).as("E-51 邮件：地址前 6 后 4，不带原因").contains("ERC20").contains("0x5290…9EE7").doesNotContain(ETH).doesNotContain("疑似盗号");
    String notice = jdbc.queryForObject("SELECT body_zh FROM customer_notice WHERE customer_id = ? AND event = 'E-51'", String.class, c);
    assertThat(notice).contains("0x5290…9EE7").contains("在途的出金不受影响").doesNotContain("疑似盗号");

    JsonNode l2 = getOk("/api/admin/customers/" + c + "/withdraw-addresses", fn);
    assertThat(l2.get("items").get(0).get("blocked").asBoolean()).isTrue();
    assertThat(l2.get("items").get(1).get("blocked").asBoolean()).isFalse();

    for (String addr : List.of(ETH, ETH.toLowerCase())) {
      assertThatThrownBy(() -> payouts.submit(c, "ERC20", addr, new BigDecimal("100.00"), "rid-" + System.nanoTime())).isInstanceOf(BizException.class)
          .extracting(e -> ((BizException) e).code()).as("门户出金：停用的地址被拦（" + addr + "）").isEqualTo("WITHDRAW_ADDRESS_BLOCKED");
    }
    // 客户已禁用：停用照做，E-51 两样都不发（TZ-7，AC-32-10）
    withdrawal(c, "TRC20", TRON2, t.minusHours(1));
    jdbc.update("UPDATE customer SET status = 'DISABLED' WHERE id = ?", c);
    okPost("/api/admin/customers/" + c + "/withdraw-addresses/block", fn, blockBody(jdbc.queryForObject(
        "SELECT MIN(id) FROM fund_tx WHERE customer_id = ? AND type = 'WITHDRAW' AND to_address = ?", Long.class, c, TRON2), "客户已禁用"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-51'", Long.class, c)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND kind = 'CUST_WITHDRAW_ADDRESS_DISABLED'", Long.class, email)).isEqualTo(1);
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", c);
    assertThatThrownBy(() -> payouts.submit(other, "ERC20", ETH, new BigDecimal("100.00"), "rid-" + System.nanoTime())).as("停用只对这位客户")
        .satisfies(e -> assertThat(e instanceof BizException b && "WITHDRAW_ADDRESS_BLOCKED".equals(b.code())).isFalse());
  }

  /** 提交出金，返回错误码（没被拒返回 "OK"；被拒于别的原因返回那个码） */
  String submitCode(long cid, String chain, String addr) {
    try {
      payouts.submit(cid, chain, addr, new BigDecimal("100.00"), "rid-" + System.nanoTime());
      return "OK";
    } catch (BizException e) {
      return e.code();
    }
  }

  @Test
  @DisplayName("B6-11b #144 审查 🔴1：0x 地址在 EVM 链之间是同一个钱包——停 ERC20 后 BSC 填同一地址（大小写不同也算）被拦，反过来停 BSC 后 ERC20 也拦；TRC20 不受影响；列表里同地址的两条链都标已停用；另一条链上再停 409")
  void 链族同地址都拦() throws Exception {
    Who fn = who("fn", "财务链族");
    LocalDateTime t = now();
    long a = customer(null, true);
    withdrawal(a, "ERC20", ETH, t.minusDays(2));
    withdrawal(a, "BSC", ETH, t.minusDays(1));
    withdrawal(a, "TRC20", TRON, t.minusDays(1));
    okPost("/api/admin/customers/" + a + "/withdraw-addresses/block", fn, blockBody(ref(a, fn, "ERC20"), "疑似盗号"));
    assertThat(submitCode(a, "BSC", ETH)).as("停 ERC20 → BSC 同地址").isEqualTo("WITHDRAW_ADDRESS_BLOCKED");
    assertThat(submitCode(a, "BSC", ETH.toLowerCase())).as("停 ERC20 → BSC 同地址（小写）").isEqualTo("WITHDRAW_ADDRESS_BLOCKED");
    assertThat(submitCode(a, "TRC20", TRON)).as("TRC20 不受影响").isNotEqualTo("WITHDRAW_ADDRESS_BLOCKED");
    JsonNode l = getOk("/api/admin/customers/" + a + "/withdraw-addresses", fn);
    for (JsonNode it : l.get("items")) {
      assertThat(it.get("blocked").asBoolean()).as(it.get("chain").asString() + " 的停用标记").isEqualTo(!"TRC20".equals(it.get("chain").asString()));
    }
    long before = jdbc.queryForObject("SELECT COUNT(*) FROM withdraw_address_block WHERE customer_id = ?", Long.class, a);
    long auditsBefore = audits(a);
    MockHttpServletResponse again = rawPost("/api/admin/customers/" + a + "/withdraw-addresses/block", fn, blockBody(ref(a, fn, "BSC"), "再停"));
    assertThat(again.getStatus()).as("同链族已停用：409").isEqualTo(409);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdraw_address_block WHERE customer_id = ?", Long.class, a)).isEqualTo(before);
    assertThat(audits(a)).as("被拒不写审计").isEqualTo(auditsBefore);

    long b = customer(null, true);
    withdrawal(b, "BSC", ETH, t.minusDays(1));
    okPost("/api/admin/customers/" + b + "/withdraw-addresses/block", fn, blockBody(ref(b, fn, "BSC"), "疑似盗号"));
    assertThat(submitCode(b, "ERC20", ETH)).as("反向：停 BSC → ERC20 同地址").isEqualTo("WITHDRAW_ADDRESS_BLOCKED");
    assertThat(submitCode(b, "TRC20", TRON)).as("TRC20 不受影响").isNotEqualTo("WITHDRAW_ADDRESS_BLOCKED");
  }

  @Test
  @DisplayName("B6-11b #144 审查 🟡2：customer_note 只增——运行账号 UPDATE / DELETE 没有权限被拒；迁移账号改删被触发器拒；行原样不动")
  void 备注只增() throws Exception {
    long c = customer(null, true);
    jdbc.update("INSERT INTO customer_note (customer_id, staff_id, staff_name, content, created_at) VALUES (?, 1, '测试', '原文', ?)", c, Timestamp.valueOf(now()));
    long id = jdbc.queryForObject("SELECT MAX(id) FROM customer_note WHERE customer_id = ?", Long.class, c);
    assertThatThrownBy(() -> jdbc.update("UPDATE customer_note SET content = '改' WHERE id = ?", id)).rootCause().hasMessageContaining("UPDATE command denied");
    assertThatThrownBy(() -> jdbc.update("DELETE FROM customer_note WHERE id = ?", id)).rootCause().hasMessageContaining("DELETE command denied");
    try (java.sql.Connection conn = java.sql.DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", "")); java.sql.Statement st = conn.createStatement()) {
      for (String sql : new String[] {"UPDATE customer_note SET content = '改' WHERE id = " + id, "DELETE FROM customer_note WHERE id = " + id}) {
        assertThatThrownBy(() -> st.executeUpdate(sql)).as(sql).hasMessageContaining("customer_note is append-only");
      }
    }
    assertThat(jdbc.queryForObject("SELECT content FROM customer_note WHERE id = ?", String.class, id)).isEqualTo("原文");
  }

  @Test
  @DisplayName("B6-11b 主流程·禁用 / 解禁（R-01-15 / 16，AC-01-68 / 69）：客服禁用（原因必填、高危审计、会话当场全部失效、已禁用的 409）；解禁弹窗拿到禁用时间、经办人、原因；解禁按那一刻的认证结果回已认证 / 已注册、会话不恢复、不通知客户，不是禁用的 409")
  void 禁用解禁() throws Exception {
    Who cs = who("cs", "客服C");
    long verified = customer(null, true);
    long registered = customer(null, false);
    LocalDateTime t = now();
    jdbc.update("INSERT INTO customer_session (token_hash, customer_id, issued_at, last_seen_at, expires_at) VALUES (?, ?, ?, ?, ?)",
        String.format("%064d", verified), verified, Timestamp.valueOf(t), Timestamp.valueOf(t), Timestamp.valueOf(t.plusDays(7)));
    MockHttpServletResponse noReason = rawPost("/api/admin/customers/" + verified + "/disable", cs, Map.of("reason", ""));
    assertThat(code(noReason)).isEqualTo("REASON_REQUIRED");
    assertThat(okPost("/api/admin/customers/" + verified + "/disable", cs, Map.of("reason", " 客户要求注销 ")).get("status").asString()).isEqualTo("DISABLED");
    assertThat(customers.get(verified).status()).isEqualTo(Customers.DISABLED);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_session WHERE customer_id = ? AND revoked_at IS NULL", Long.class, verified))
        .as("确认那一刻会话全部失效（不等客户下一次请求）").isZero();
    JsonNode a = lastAudit(verified, "禁用客户");
    assertThat(a.get("high_risk").asBoolean()).isTrue();
    assertThat(a.get("reason").asString()).isEqualTo("客户要求注销");
    assertThat(code(rawPost("/api/admin/customers/" + verified + "/disable", cs, Map.of("reason", "再禁")))).isEqualTo("ALREADY_DISABLED");
    okPost("/api/admin/customers/" + registered + "/disable", cs, Map.of("reason", "疑似欺诈"));

    JsonNode info = getOk("/api/admin/customers/" + verified + "/disable-info", cs);
    assertThat(info.get("status").asString()).isEqualTo("DISABLED");
    assertThat(info.get("verified").asBoolean()).isTrue();
    assertThat(info.get("disabled").get("actorName").asString()).isEqualTo("客服C");
    assertThat(info.get("disabled").get("reason").asString()).isEqualTo("客户要求注销");
    assertThat(info.get("disabled").get("at").asString()).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}");

    // AC-01-69：禁用期间认证通过 → 解禁回已认证（按解禁那一刻）
    jdbc.update("UPDATE customer SET kyc_verified_at = ? WHERE id = ?", Timestamp.valueOf(t), registered);
    long notices = jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id IN (?, ?)", Long.class, verified, registered);
    assertThat(code(rawPost("/api/admin/customers/" + verified + "/enable", cs, Map.of("reason", " ")))).isEqualTo("REASON_REQUIRED");
    assertThat(okPost("/api/admin/customers/" + verified + "/enable", cs, Map.of("reason", "核实无误")).get("status").asString()).isEqualTo(Customers.ACTIVE);
    assertThat(okPost("/api/admin/customers/" + registered + "/enable", cs, Map.of("reason", "核实无误")).get("status").asString()).isEqualTo(Customers.ACTIVE);
    JsonNode u = lastAudit(verified, "解禁客户");
    assertThat(u.get("high_risk").asBoolean()).isTrue();
    assertThat(u.get("reason").asString()).isEqualTo("核实无误");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_session WHERE customer_id = ? AND revoked_at IS NULL", Long.class, verified)).as("会话不恢复").isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id IN (?, ?)", Long.class, verified, registered)).as("不通知客户")
        .isEqualTo(notices);
    assertThat(code(rawPost("/api/admin/customers/" + verified + "/enable", cs, Map.of("reason", "再解")))).isEqualTo("NOT_DISABLED");
    // 没认证的回已注册（直接核服务，免得再造一位客户）
    long plain = customer(null, false);
    AdminContext ctx = new AdminContext(cs.id(), "客服C", "cs@example.test", "cs", java.util.Set.of("KH-12"), OFFICE_IP, "hash", false, "ALL");
    actions.disable(ctx, plain, "测试");
    assertThat(actions.enable(ctx, plain, "核实无误").get("status")).isEqualTo(Customers.REGISTERED);
    jdbc.update("DELETE FROM customer_session WHERE customer_id = ?", verified);
  }

  @Test
  @DisplayName("B6-11b 两个方向：7 个预置角色真登录——有 KH-06 / KH-07 / KH-10 / KH-12 的放行，没有的 403 FORBIDDEN 并记越权访问；钉住说明书 31 的预置分配")
  void 预置角色两个方向() throws Exception {
    long c = customer(null, true);
    long missing = 9_000_000_000L + System.nanoTime() % 1_000_000;
    record Ep(String perm, boolean write, String path) {}
    List<Ep> eps = List.of(new Ep("KH-06", false, "/api/admin/customers/" + c + "/withdraw-addresses"),
        new Ep("KH-07", true, "/api/admin/customers/" + missing + "/withdraw-addresses/block"),
        new Ep("KH-10", false, "/api/admin/customers/" + c + "/notes?size=20"),
        new Ep("KH-10", true, "/api/admin/customers/" + missing + "/notes"),
        new Ep("KH-12", true, "/api/admin/customers/" + missing + "/disable"),
        new Ep("KH-12", true, "/api/admin/customers/" + missing + "/enable"),
        new Ep("KH-12", false, "/api/admin/customers/" + c + "/disable-info"));
    Map<String, Object> body = Map.of("chain", "TRC20", "address", TRON, "reason", "核权限", "content", "核权限");
    List<String> bad = new ArrayList<>();
    Map<String, Who> by = new HashMap<>();
    for (String role : PRESETS) {
      Who w = who(role, "档案b" + role); // 每个角色只登录一次（同一 IP 登录有频率限制）
      by.put(role, w);
      boolean all = "sa".equals(role) || "ALL".equals(jdbc.queryForObject("SELECT data_scope FROM role WHERE code = ?", String.class, role));
      for (Ep e : eps) {
        boolean allowed = has(w, e.perm());
        long before = denials(w);
        MockHttpServletResponse r = e.write() ? rawPost(e.path(), w, body) : raw(e.path(), w);
        String where = role + " " + e.perm() + (e.write() ? " 写" : " 看");
        if (allowed) {
          int want = e.write() ? 404 : all ? 200 : 404;
          if (r.getStatus() != want) bad.add(where + "：该放行（" + want + "），实际 " + r.getStatus());
        } else if (r.getStatus() != 403) bad.add(where + "：该拒（403），实际 " + r.getStatus());
        else if (!"FORBIDDEN".equals(code(r))) bad.add(where + "：错误码不是 FORBIDDEN");
        else if (denials(w) != before + 1) bad.add(where + "：没记越权访问");
      }
    }
    assertThat(bad).isEmpty();
    for (String role : List.of("fn", "cs", "rk")) assertThat(has(by.get(role), "KH-06")).as(role + " 有 KH-06").isTrue();
    assertThat(has(by.get("fn"), "KH-07")).as("财务有 KH-07").isTrue();
    assertThat(has(by.get("cs"), "KH-07")).as("客服没有 KH-07").isFalse();
    for (String role : List.of("cs", "op", "rk", "fn", "sl", "slm")) assertThat(has(by.get(role), "KH-10")).as(role + " 有 KH-10").isTrue();
    assertThat(has(by.get("cs"), "KH-12")).as("客服有 KH-12").isTrue();
    assertThat(has(by.get("fn"), "KH-12")).as("财务没有 KH-12").isFalse();
    assertThat(customers.get(c).status()).as("核权限没改到真客户").isEqualTo(Customers.ACTIVE);
    // 预置角色有 KH-01 的都有 KH-10，分不出"看备注守的是 KH-10 还是 KH-01"：自建一个只有 KH-01 的角色，三个看的接口都该 403
    Who only01 = inRole("ALL", List.of("KH-01"));
    for (String path : List.of("/notes?size=20", "/withdraw-addresses", "/disable-info")) {
      long before = denials(only01);
      assertThat(raw("/api/admin/customers/" + c + path, only01).getStatus()).as("只有 KH-01 看 " + path).isEqualTo(403);
      assertThat(denials(only01)).as("记越权访问").isEqualTo(before + 1);
    }
  }

  @Test
  @DisplayName("B6-11b 数据范围：名下范围的自建角色（KH-06/07/10/12）对名下客户放行，对别人的客户看和写都 404 + 越权访问，什么都没改")
  void 数据范围() throws Exception {
    Who mine = inRole("OWN", List.of("KH-01", "KH-06", "KH-07", "KH-10", "KH-12"));
    long own = customer(mine.id(), true);
    long theirs = customer(null, true);
    withdrawal(theirs, "TRC20", TRON2, now().minusDays(1));
    assertThat(raw("/api/admin/customers/" + own + "/notes?size=20", mine).getStatus()).isEqualTo(200);
    assertThat(raw("/api/admin/customers/" + own + "/withdraw-addresses", mine).getStatus()).isEqualTo(200);
    okPost("/api/admin/customers/" + own + "/notes", mine, Map.of("content", "名下的能写"));
    List<String> bad = new ArrayList<>();
    String base = "/api/admin/customers/" + theirs;
    for (String[] e : List.of(new String[] {"GET", base + "/notes?size=20"}, new String[] {"GET", base + "/withdraw-addresses"},
        new String[] {"POST", base + "/notes"}, new String[] {"POST", base + "/withdraw-addresses/block"}, new String[] {"POST", base + "/disable"}, new String[] {"POST", base + "/enable"}, new String[] {"GET", base + "/disable-info"})) {
      long before = denials(mine);
      MockHttpServletResponse r = "GET".equals(e[0]) ? raw(e[1], mine) : rawPost(e[1], mine, Map.of("content", "越权", "chain", "TRC20", "address", TRON2, "reason", "越权"));
      if (r.getStatus() != 404) bad.add(e[0] + " " + e[1] + "：该 404，实际 " + r.getStatus());
      if (r.getContentAsString().contains(TRON2)) bad.add(e[1] + "：返回里有对方的地址");
      if (denials(mine) != before + 1) bad.add(e[1] + "：没记越权访问");
    }
    assertThat(bad).isEmpty();
    assertThat(customers.get(theirs).status()).isEqualTo(Customers.ACTIVE);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_note WHERE customer_id = ?", Long.class, theirs)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdraw_address_block WHERE customer_id = ?", Long.class, theirs)).isZero();
  }
}
