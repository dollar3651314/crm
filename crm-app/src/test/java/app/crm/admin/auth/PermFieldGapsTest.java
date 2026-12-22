package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.kyc.KycSamples;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.internal.KycService;
import app.crm.payment.deposit.DepositAddressService;
import app.crm.payment.deposit.TopUpCallbackService;
import app.crm.payment.fake.FakeTopUp;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * 返回体按权限点分块（B6-8 口径总核"发现 5"实测出的口子，单独修）：接口入口只守了"能不能进"（KH-01 / KH-02 / KH-17），
 * 返回里归别的权限点管的字段（KH-15 交易账号、KH-06 钱包地址、KH-05 KYC 审核结果）原样给了。
 * 主流程：缺该权限点的真实预置角色调接口 → 返回里没有该字段（或按 LB-11 打码）→ 有权限的预置角色照常看到。
 * 反例都断言整份返回体里找不到原文（不只断言 200、不只看一个字段名）。只用假 TopUP（FakeTopUp）。
 */
@org.springframework.test.context.TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-perm-field-gaps")
class PermFieldGapsTest extends ApprovalTestSupport {
  static final String TRON_ADDRESS = "Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv";
  static volatile Clock now = Clock.systemUTC();
  static final FakeTopUp TOPUP = new FakeTopUp("pg-key", "pg-secret", new Clock() {
    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now.instant();
    }
  });

  static {
    TOPUP.start();
  }

  @DynamicPropertySource
  static void topup(DynamicPropertyRegistry r) {
    r.add("crm.payment.topup.url", TOPUP::baseUrl);
    r.add("crm.payment.topup.key", () -> "pg-key");
    r.add("crm.payment.topup.secret", () -> "pg-secret");
  }

  @Autowired TopUpCallbackService callback;
  @Autowired DepositAddressService addresses;
  @Autowired Customers customers;
  @Autowired Wallets wallets;
  @Autowired WithdrawalPayoutOps withdrawals;
  @Autowired KycService kyc;

  /** 本用例插的交易账号（测试自己清） */
  final List<Long> logins = new ArrayList<>();

  @BeforeEach
  void setUpTopUp() {
    now = clock;
    TOPUP.reset();
  }

  @AfterEach
  void cleanOwn() {
    for (Long l : logins) {
      jdbc.update("DELETE FROM mt_change WHERE login = ?", l);
      jdbc.update("DELETE FROM mt_account WHERE login = ?", l);
    }
    now = Clock.systemUTC();
  }

  // ---------------------------------------------------------------- 造数据

  /** 一个客户：钱包经 TopUP 入金 1000，名下销售是 {@code sales} */
  long customer(Who sales) {
    String email = "pg-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "TH", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    customers.markEmailVerified(id, LocalDateTime.of(2026, 12, 1, 3, 0));
    jdbc.update("UPDATE customer SET status = 'ACTIVE', sales_id = ? WHERE id = ?", sales.id(), id);
    addresses.address(id, "TRC20");
    wallets.createBoth(id);
    String address = jdbc.queryForObject("SELECT address FROM deposit_address WHERE customer_id = ? AND chain = 'TRC20'", String.class, id);
    FakeTopUp.Callback cb = TOPUP.deposit("tron", address, "1000.00").orElseThrow();
    callback.handle(cb.body(), cb.headers());
    return id;
  }

  /** 交一份 KYC，客服领取、通过（接口） */
  void kycApproved(long cid) throws Exception {
    Map<String, Kyc.Upload> files = new LinkedHashMap<>();
    for (String k : List.of("ID_FRONT", "ID_BACK")) {
      files.put(k, new Kyc.Upload(k, "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 9, 8, 7, (byte) k.length()}));
    }
    String docNo = "PG" + (10_000_000 + System.nanoTime() % 89_000_000);
    long app = kyc.submit(cid, KycSamples.of("ID_CARD", docNo, "2030-12-31", "1990-01-01", "TH", "TH", files), "198.51.100.7");
    long approval = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'KYC' AND ref_id = ?", Long.class, String.valueOf(app));
    Who k = who("cs", "客服审核员");
    post("/api/admin/approvals/" + approval + "/claim", k).andExpect(status().isOk());
    post("/api/admin/approvals/" + approval + "/approve", k).andExpect(status().isOk());
  }

  long account(long cid) {
    long login = 970_000_000L + System.nanoTime() % 1_000_000;
    jdbc.update("INSERT INTO mt_account (customer_id, login, group_name, leverage, status, synced_at) VALUES (?, ?, 'pg-grp', 100, 'ACTIVE', NOW(3))", cid, login);
    jdbc.update("INSERT INTO mt_change (kind, login, field, before_value, after_value, source, severity, detected_at) VALUES ('LEVERAGE', ?, 'leverage', '100', '500', 'MT5', 'MEDIUM', ?)",
        login, LocalDateTime.of(2026, 12, 8, 8, 0));
    logins.add(login);
    return login;
  }

  MockHttpServletResponse raw(String path, Who by) throws Exception {
    return mvc.perform(get(path).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(by.c())).andReturn().getResponse();
  }

  /** 本人有没有这个权限点（取自 /me，证明用的确实是"缺 / 有该权限点的预置角色"） */
  boolean has(Who w, String perm) throws Exception {
    for (JsonNode p : getOk("/api/admin/me", w).get("perms")) if (perm.equals(p.asString())) return true;
    return false;
  }

  Who team(Who sa, Who... members) throws Exception {
    long team = body(post("/api/admin/teams", sa, Map.of("name", "pg-" + System.nanoTime(), "reason", "权限分块用例", "confirm", true))
        .andExpect(status().isOk())).get("id").asLong();
    for (Who m : members) post("/api/admin/staff/" + m.id() + "/team", sa, Map.of("teamId", team, "reason", "权限分块用例", "confirm", true)).andExpect(status().isOk());
    return sa;
  }

  /** 超管新建一个角色（给定数据范围、权限点），放一位员工进去，返回已登录的 */
  Who inRole(String scope, List<String> perms) throws Exception {
    Who sa = who("sa", "超管SA");
    long role = body(post("/api/admin/roles", sa, Map.of("name", "分块" + System.nanoTime() % 1_000_000, "dataScope", scope, "perms", perms,
        "reason", "测试", "confirm", true)).andExpect(status().isOk())).get("id").asLong();
    Staff t = staff("cs", "自建角色员工");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, t.id());
    return new Who(t, login(t, OFFICE_IP));
  }

  // ---------------------------------------------------------------- 用例

  @Test
  @DisplayName("KH-15：销售主管（有 KH-01、没有 KH-15）看本团队客户详情，返回里没有交易账号和 MT5 改动；销售（有 KH-15）照常看到")
  void 交易账号只给KH15() throws Exception {
    Who sa = who("sa", "超管");
    Who sl = who("sl", "销售S");
    Who slm = who("slm", "主管M");
    team(sa, sl, slm);
    assertThat(has(slm, "KH-01")).as("主管能进客户详情").isTrue();
    assertThat(has(slm, "KH-15")).as("主管确实没有 KH-15").isFalse();
    assertThat(has(sl, "KH-15")).isTrue();
    long c = customer(sl);
    long login = account(c);

    MockHttpServletResponse denied = raw("/api/admin/customers/" + c, slm);
    assertThat(denied.getStatus()).as("能进档案（KH-01）").isEqualTo(200);
    JsonNode d = JSON.readTree(denied.getContentAsString());
    assertThat(d.get("customerNo").asString()).as("概况照常").isNotBlank();
    assertThat(d.has("accounts")).as("没有 KH-15：交易账号整块不回").isFalse();
    assertThat(d.has("mt5Changes")).as("没有 KH-15：MT5 改动整块不回").isFalse();
    assertThat(denied.getContentAsString()).as("整份返回里找不到登录号").doesNotContain(String.valueOf(login));

    JsonNode ok = getOk("/api/admin/customers/" + c, sl);
    assertThat(ok.get("accounts").get(0).get("login").asLong()).as("有 KH-15 照常看到").isEqualTo(login);
    assertThat(ok.get("mt5Changes").get(0).get("login").asLong()).isEqualTo(login);
  }

  @Test
  @DisplayName("KH-06 + LB-11 + 数据范围：自建角色（ZJ-01、范围名下、没有 KH-06）看名下客户出金，列表和详情地址都只留前 6 后 4、详情不回审批 payload；"
      + "列表看得到的单详情也看得到（以前详情 404），别的销售的单两边都看不到；财务（有 KH-06）详情看到完整地址，列表照样前 6 后 4")
  void 出金地址只给KH06() throws Exception {
    // B6-12：出金列表改守 ZJ-01，预置角色里有 ZJ-01 的都有 KH-06，所以"能进列表、没有 KH-06"改用自建角色（原来用的是销售 + KH-17）
    Who sl = inRole("OWN", List.of("ZJ-01"));
    Who other = who("sl", "销售T");
    Who f1 = who("fn", "财务F1");
    assertThat(has(sl, "ZJ-01")).as("能进出金列表").isTrue();
    assertThat(has(sl, "KH-06")).as("确实没有 KH-06").isFalse();
    assertThat(has(f1, "KH-06")).isTrue();
    long c = customer(sl);
    long c2 = customer(other);
    WithdrawalPayoutOps.View w = withdrawals.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("100.00"), "pg-" + System.nanoTime());
    WithdrawalPayoutOps.View w2 = withdrawals.submit(c2, "TRC20", TRON_ADDRESS, new BigDecimal("100.00"), "pg-" + System.nanoTime());
    String masked = TRON_ADDRESS.substring(0, 6) + "…" + TRON_ADDRESS.substring(TRON_ADDRESS.length() - 4);

    MockHttpServletResponse list = raw("/api/admin/funds/withdrawals?size=50", sl);
    assertThat(list.getStatus()).isEqualTo(200);
    assertThat(list.getContentAsString()).as("列表整份返回里没有完整地址").doesNotContain(TRON_ADDRESS);
    JsonNode mine = null;
    for (JsonNode it : JSON.readTree(list.getContentAsString()).get("items")) {
      assertThat(it.get("id").asLong()).as("别的销售的单不在列表里").isNotEqualTo(w2.id());
      if (it.get("id").asLong() == w.id()) mine = it;
    }
    assertThat(mine).as("名下的单在列表里").isNotNull();
    assertThat(mine.get("address").asString()).as("LB-11 前 6 后 4").isEqualTo(masked);

    MockHttpServletResponse detail = raw("/api/admin/funds/withdrawals/" + w.id(), sl);
    assertThat(detail.getStatus()).as("列表看得到的单，详情也看得到").isEqualTo(200);
    assertThat(detail.getContentAsString()).as("详情整份返回（含审批 payload）里没有完整地址").doesNotContain(TRON_ADDRESS);
    JsonNode dj = JSON.readTree(detail.getContentAsString());
    assertThat(dj.get("address").asString()).isEqualTo(masked);
    assertThat(dj.get("approval").has("payload_json")).as("审批 payload 不回").isFalse();
    assertThat(dj.get("riskFlags").isArray()).as("风险标记照常给").isTrue();
    long auditBefore = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ?", Long.class, sl.id());
    assertThat(raw("/api/admin/funds/withdrawals/" + w2.id(), sl).getStatus()).as("范围外的单详情 404").isEqualTo(404);
    // #122 审查 🟡2：范围外的单和客户、划转、差异同一口径（AC-31-02），404 之外记一条"越权访问"（原来这里断言"不写审计"是错的期望）
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ?", Long.class, sl.id()))
        .as("范围外看详情：多一条审计").isEqualTo(auditBefore + 1);
    assertThat(jdbc.queryForMap("SELECT category, object_type, object_id, action, ip FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ?"
        + " ORDER BY id DESC LIMIT 1", sl.id()))
        .containsEntry("category", "账号与权限").containsEntry("object_type", "fund_tx").containsEntry("object_id", String.valueOf(w2.id()))
        .containsEntry("action", "越权访问").containsEntry("ip", OFFICE_IP);

    JsonNode fl = getOk("/api/admin/funds/withdrawals/" + w.id(), f1);
    assertThat(fl.get("address").asString()).as("有 KH-06 看完整地址").isEqualTo(TRON_ADDRESS);
    assertThat(fl.get("approval").get("payload_json").asString()).contains(TRON_ADDRESS);
    JsonNode seen = null;
    String after = null;
    do { // 财务看全部：本机库里攒的单多，翻页找本单
      JsonNode page = getOk("/api/admin/funds/withdrawals?size=50" + (after == null ? "" : "&after=" + after), f1);
      for (JsonNode it : page.get("items")) if (it.get("id").asLong() == w.id()) seen = it;
      after = page.path("next").isNull() || page.path("next").isMissingNode() ? null : page.get("next").asString();
    } while (seen == null && after != null);
    assertThat(seen).as("财务列表里有本单").isNotNull();
    assertThat(seen.get("address").asString()).as("LB-11：列表一律前 6 后 4，有 KH-06 也一样").isEqualTo(masked);
  }

  @Test
  @DisplayName("KH-05：销售（有 KH-02、没有 KH-05）看名下已认证客户的 KYC 档案，只有个人资料和证件号后 4 位，没有审核结果、审核人、驳回次数；客服（有 KH-05）照常看到")
  void KYC审核结果只给KH05() throws Exception {
    Who sl = who("sl", "销售S");
    Who cs = who("cs", "客服C");
    assertThat(has(sl, "KH-02")).as("销售能进 KYC 档案").isTrue();
    assertThat(has(sl, "KH-05")).as("销售确实没有 KH-05").isFalse();
    long c = customer(sl);
    kycApproved(c);

    MockHttpServletResponse denied = raw("/api/admin/kyc/customers/" + c + "/archive", sl);
    assertThat(denied.getStatus()).isEqualTo(200);
    JsonNode k = JSON.readTree(denied.getContentAsString()).get("kyc");
    assertThat(k.get("last4").asString()).as("证件号打码（KH-02）照常").hasSize(4);
    assertThat(k.get("docType").asString()).isEqualTo("ID_CARD");
    for (String f : List.of("status", "decidedAt", "decidedByName", "rejectCount", "verifiedAt", "verifiedByName")) {
      assertThat(k.has(f)).as("没有 KH-05：%s 不回", f).isFalse();
    }
    assertThat(denied.getContentAsString()).as("整份返回里没有审核结果和审核人").doesNotContain("APPROVED").doesNotContain("客服审核员");

    JsonNode ok = getOk("/api/admin/kyc/customers/" + c + "/archive", cs).get("kyc");
    assertThat(ok.get("status").asString()).as("有 KH-05 照常看到").isEqualTo("APPROVED");
    assertThat(ok.get("decidedByName").asString()).isEqualTo("客服审核员");
    assertThat(ok.get("rejectCount").asInt()).isZero();
  }
}
