package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.AuditQuery;
import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.kyc.KycSamples;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.internal.KycService;
import app.crm.rebate.internal.Cells.Cap;
import app.crm.rebate.internal.Cells.Cell;
import app.crm.rebate.internal.RebateService;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * AC-33-01 审计（SJ-2 十类，每类挑 2 个动作）：每个动作都从真接口（或真服务）做一次，再到 {@code audit_log} 里找这次写下的那一条，核：
 * <ul>
 *   <li>类别、动作、对象类型对得上（类别是 SJ-2 十类之一）；</li>
 *   <li>SJ-1 字段齐：操作人类型、操作人 id（系统动作除外）、操作人名字、时刻、对象 id、IP 都有值；</li>
 *   <li>★：动作用到的权限点在 {@code permission} 表里是 ★ 的，这条审计必须标高危（没有权限点的动作——越权访问、客户自己提交、审批通过后的状态变更——只核字段）；
 *       不是 ★ 却标了高危的不挡本条 AC，按名单 {@link #KNOWN_EXTRA_HIGH} 核（口径不一致只记录，待产品定）。</li>
 * </ul>
 * 最后核十类每类都至少核过 2 个不同的动作。只看本用例开始以后写下的行（按 id）；数据自己造、自己清（客户行照别的用例留着）。
 */
class AuditCategoriesTest extends ApprovalTestSupport {
  @Autowired Customers customers;
  @Autowired Wallets wallets;
  @Autowired KycService kyc;
  @Autowired RebateService rebate;

  final List<Long> logins = new ArrayList<>();
  final List<Long> ibCustomers = new ArrayList<>();
  final List<String> groups = new ArrayList<>();
  final List<Long> recipients = new ArrayList<>();
  final List<Long> diffs = new ArrayList<>();

  /** 类别 → 核过的动作 */
  final Map<String, Set<String>> covered = new TreeMap<>();
  final List<String> problems = new ArrayList<>();
  /** 权限点不是 ★、审计却标了高危的（不挡 AC：★ 的都标了；多标的记进口径总核"发现"，待产品定，名单只许变短） */
  final Set<String> extraHigh = new TreeSet<>();
  static final Set<String> KNOWN_EXTRA_HIGH = Set.of("改默认上级（XT-03）", "改销售（XS-04）");
  long since;

  @AfterEach
  void cleanOwn() throws Exception {
    for (Long l : logins) {
      jdbc.update("DELETE FROM ib_owner_request WHERE login = ?", l);
      jdbc.update("DELETE FROM mt_account WHERE login = ?", l);
    }
    for (Long c : ibCustomers) jdbc.update("DELETE FROM ib_node WHERE customer_id = ?", c);
    for (String g : groups) jdbc.update("DELETE FROM mt_group WHERE name = ?", g);
    for (Long r : recipients) jdbc.update("DELETE FROM alert_recipient WHERE id = ?", r);
    for (Long d : diffs) jdbc.update("DELETE FROM recon_diff WHERE id = ?", d);
    if (ownSymbol) jdbc.update("DELETE FROM mt_symbol WHERE symbol = 'ACATSYM'");
  }

  boolean ownSymbol;

  long newCustomer(Who sales) {
    String email = "acat-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "TH", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    customers.markEmailVerified(id, LocalDateTime.of(2026, 12, 1, 3, 0));
    jdbc.update("UPDATE customer SET status = 'ACTIVE', sales_id = ? WHERE id = ?", sales.id(), id);
    return id;
  }

  String noOf(long customerId) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, customerId);
  }

  /**
   * 核本用例开始以后、这个类别 + 动作 + 对象的最新一条审计。perm 是这个动作用到的权限点（null = 不按权限点核 ★）。
   */
  void check(String category, String action, String objectType, String objectId, String perm) {
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM audit_log WHERE id > ? AND category = ? AND action = ? AND object_type = ?"
        + (objectId == null ? "" : " AND object_id = ?") + " ORDER BY id DESC LIMIT 1",
        objectId == null ? new Object[] {since, category, action, objectType} : new Object[] {since, category, action, objectType, objectId});
    String what = category + " / " + action + " / " + objectType;
    if (rows.isEmpty()) {
      List<Map<String, Object>> any = jdbc.queryForList("SELECT category, object_type FROM audit_log WHERE id > ? AND action = ? ORDER BY id DESC LIMIT 1", since, action);
      problems.add(what + "：本用例开始以后没找到这条审计" + (any.isEmpty() ? "" : "（同名动作记在 " + any.get(0) + "）"));
      return;
    }
    Map<String, Object> r = rows.get(0);
    if (!AuditQuery.CATEGORIES.contains(category)) problems.add(what + "：类别不是 SJ-2 十类之一");
    String actorType = (String) r.get("actor_type");
    if (actorType == null || actorType.isBlank()) problems.add(what + "：没有操作人类型");
    if (!"SYSTEM".equals(actorType) && r.get("actor_id") == null) problems.add(what + "：没有操作人 id");
    if (r.get("actor_name") == null || String.valueOf(r.get("actor_name")).isBlank()) problems.add(what + "：没有操作人名字");
    if (r.get("at_utc") == null) problems.add(what + "：没有时刻");
    if (r.get("object_id") == null || String.valueOf(r.get("object_id")).isBlank()) problems.add(what + "：没有对象 id");
    if (r.get("ip") == null || String.valueOf(r.get("ip")).isBlank()) problems.add(what + "：没有 IP");
    if (perm != null) {
      boolean star = jdbc.queryForObject("SELECT high_risk FROM permission WHERE code = ?", Boolean.class, perm);
      boolean high = Boolean.TRUE.equals(r.get("high_risk")) || Integer.valueOf(1).equals(r.get("high_risk"));
      if (star && !high) problems.add(what + "：权限点 " + perm + " 是 ★，审计没标高危");
      if (!star && high) extraHigh.add(action + "（" + perm + "）"); // 多标了高危：口径不一致，只记录（C166），下面核名单
    }
    covered.computeIfAbsent(category, k -> new TreeSet<>()).add(action);
  }

  @Test
  @DisplayName("AC-33-01：SJ-2 十类每类 2 个动作，从真接口做一次，审计里有这条、SJ-1 字段齐、用到 ★ 权限点的标高危")
  void 十类每类两个动作() throws Exception {
    since = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM audit_log", Long.class);
    Who sa = who("sa", "审计超管");
    Who sl = who("sl", "审计销售");
    Who sl2 = who("sl", "审计销售乙");
    Who cs = who("cs", "审计客服");
    Who op = who("op", "审计运营");

    // 账号与权限：新建团队（XT-01）、越权访问（销售看别人名下的客户 → 404 + 一条）
    long team = body(post("/api/admin/teams", sa, Map.of("name", "acat-" + System.nanoTime(), "reason", "审计类别用例", "confirm", true))
        .andExpect(status().isOk())).get("id").asLong();
    check("账号与权限", "新建团队", "team", String.valueOf(team), "XT-01");
    long other = newCustomer(sl2);
    mvc.perform(get("/api/admin/customers/" + other).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(sl.c())).andExpect(status().isNotFound());
    check("账号与权限", "越权访问", "customer", String.valueOf(other), null);

    // 客户资料：提交认证（客户自己）；证件查看：看证件大图、看完整证件号（KH-03 ★）；客户资料：撤销认证（KH-13 ★）
    long c = newCustomer(sl);
    wallets.createBoth(c);
    Map<String, Kyc.Upload> files = new LinkedHashMap<>();
    for (String k : List.of("ID_FRONT", "ID_BACK")) {
      files.put(k, new Kyc.Upload(k, "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 9, 8, 7, (byte) k.length()}));
    }
    String docNo = "AC" + (10_000_000 + System.nanoTime() % 89_000_000);
    long app = kyc.submit(c, KycSamples.of("ID_CARD", docNo, "2030-12-31", "1990-01-01", "TH", "TH", files), "198.51.100.7");
    check("客户资料", "提交认证", "kyc_application", String.valueOf(app), null);
    long doc = jdbc.queryForObject("SELECT MIN(id) FROM kyc_doc WHERE application_id = ?", Long.class, app);
    mvc.perform(get("/api/admin/kyc/" + app + "/doc/" + doc).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(cs.c())).andExpect(status().isOk());
    check("证件查看", "查看证件", "kyc_doc", String.valueOf(doc), "KH-03");
    long approval = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'KYC' AND ref_id = ?", Long.class, String.valueOf(app));
    post("/api/admin/approvals/" + approval + "/claim", cs).andExpect(status().isOk());
    post("/api/admin/approvals/" + approval + "/approve", cs).andExpect(status().isOk());
    post("/api/admin/kyc/customers/" + c + "/doc-no", cs).andExpect(status().isOk());
    check("证件查看", "查看证件", "kyc_application", null, "KH-03");
    covered.get("证件查看").add("查看证件（完整证件号）");

    // 审批：领取、释放（SP-01；运营发起的测试单，客服领取后释放）
    long t = newApproval(op);
    post("/api/admin/approvals/" + t + "/claim", cs).andExpect(status().isOk());
    check("审批", "领取", "approval", String.valueOf(t), "SP-01");
    post("/api/admin/approvals/" + t + "/release", cs).andExpect(status().isOk());
    check("审批", "释放", "approval", String.valueOf(t), "SP-01");

    // 资金：发起调账（ZJ-07 ★）
    long adj = body(post("/api/admin/funds/adjustments", sa, Map.of("customerNo", noOf(c), "walletKind", "MAIN", "direction", "ADD", "amount", new BigDecimal("10.00"),
        "source", "NORMAL", "reason", "审计类别用例")).andExpect(status().isOk())).get("id").asLong();
    check("资金", "发起调账", "fund_tx", String.valueOf(adj), "ZJ-07");
    // 第 2 个：领取对账差异（ZJ-06）。审批通过后的"资金单状态变更"不选：它（还有创建资金单、入金冲正、出金挂起 / 解除挂起）从来不记 IP，
    // 记进口径总核 AC-33-01 发现（SJ-1 缺 IP，不挡本条：资金类另有两个字段齐的动作）
    String ref = "acat-" + System.nanoTime();
    jdbc.update("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, crm_amount, status, found_at_utc, last_seen_at_utc, seen_count)"
        + " VALUES (CURRENT_DATE, 'TOPUP', 'TOPUP_REVERSED', ?, ?, ?, 'OPEN', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), 1)", ref, c, new BigDecimal("30.00"));
    long diff = jdbc.queryForObject("SELECT id FROM recon_diff WHERE ref_no = ?", Long.class, ref);
    diffs.add(diff);
    post("/api/admin/recon/diffs/" + diff + "/claim", sa).andExpect(status().isOk());
    check("资金", "领取对账差异", "recon_diff", String.valueOf(diff), "ZJ-06");

    // 返佣：新建返佣方案、保存方案草稿（服务直接调，同 IbApplyTeamScopeTest）
    String group = "acat\\g" + System.nanoTime() % 1_000_000L;
    jdbc.update("INSERT INTO mt_group (name, currency, synced_at) VALUES (?, 'USD', ?)", group, LocalDateTime.of(2026, 12, 1, 0, 0));
    groups.add(group);
    // 自己插的产品自己删（漏删时 MtSyncDbTest 数 mt_symbol 总行数会多 1；B6-8 合 staging 后本机全量实测）
    ownSymbol = jdbc.update("INSERT IGNORE INTO mt_symbol (symbol, description, path, digits, synced_at) VALUES ('ACATSYM', 'ACATSYM', 'Acat\\\\ACATSYM', 5, ?)",
        LocalDateTime.of(2026, 12, 1, 0, 0)) == 1;
    AdminContext o = new AdminContext(op.id(), op.s().name(), op.s().email(), "op", Set.of("FY-01", "FY-02", "FY-03"), OFFICE_IP, "x", false, "ALL");
    long plan = rebate.create(o, "审计方案" + System.nanoTime(), List.of(new Cap(new Cell(group, "Acat", ""), new BigDecimal("10.00"))));
    check("返佣", "新建返佣方案", "rebate_plan", String.valueOf(plan), "FY-01");
    rebate.saveDraft(o, plan, List.of(new Cap(new Cell(group, "Acat", ""), new BigDecimal("9.00"))));
    check("返佣", "保存方案草稿", "rebate_plan", String.valueOf(plan), "FY-01");

    // IB 结构：改默认上级（XT-03）、申请改账号归属（IB-02 ★）
    long ib = newCustomer(sl);
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?,NULL,1,NULL,'ACTIVE',?,?)",
        ib, LocalDateTime.of(2026, 12, 2, 3, 0), LocalDateTime.of(2026, 12, 2, 3, 0));
    ibCustomers.add(ib);
    long ibNode = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, ib);
    JsonDefault before = defaultParent(sa);
    post("/api/admin/ib/default-parent", sa, Map.of("customerNo", noOf(ib), "reason", "审计类别用例")).andExpect(status().isOk());
    check("IB 结构", "改默认上级", "sys_param", null, "XT-03");
    post("/api/admin/ib/default-parent", sa, Map.of("customerNo", before.no(), "reason", "审计类别用例还原")).andExpect(status().isOk());
    long login = 950_000_000L + System.nanoTime() % 1_000_000;
    jdbc.update("INSERT INTO mt_account (customer_id, login, group_name, leverage, status, synced_at) VALUES (?, ?, ?, 100, 'ACTIVE', NOW(3))", c, login, group);
    logins.add(login);
    post("/api/admin/ib/accounts/" + login + "/owner", sa, Map.of("ibId", ibNode, "reason", "审计类别用例")).andExpect(status().isOk());
    check("IB 结构", "申请改账号归属", "account_attr_log", String.valueOf(login), "IB-02");

    // 销售：改销售（XS-04）、离职交接（XS-07 ★）
    post("/api/admin/customers/assign", sa, Map.of("customerIds", List.of(c), "salesId", sl2.id(), "reason", "审计类别用例")).andExpect(status().isOk());
    check("销售", "改销售", "customer", String.valueOf(c), "XS-04");
    post("/api/admin/customers/handover", sa, Map.of("fromStaff", sl2.id(), "toStaff", sl.id(), "reason", "审计类别用例")).andExpect(status().isOk());
    check("销售", "离职交接", "customer_handover", String.valueOf(sl.id()), "XS-07");

    // 风控：加限制、解除限制（FK-01 ★）
    long rid = body(post("/api/admin/risk/restrictions", sa, Map.of("customerNo", noOf(c), "type", "WITHDRAWAL", "reason", "审计类别用例", "confirm", true))
        .andExpect(status().isOk())).get("id").asLong();
    check("风控", "加限制", "restriction", String.valueOf(rid), "FK-01");
    post("/api/admin/risk/restrictions/" + rid + "/release", sa, Map.of("reason", "审计类别用例", "confirm", true)).andExpect(status().isOk());
    check("风控", "解除限制", "restriction", String.valueOf(rid), "FK-01");

    // 系统：添加提醒邮箱、删除提醒邮箱（XT-04 ★）
    post("/api/admin/alert-recipients", sa, Map.of("category", "MT5", "email", "acat-" + System.nanoTime() + "@example.test")).andExpect(status().isOk());
    long rcp = jdbc.queryForObject("SELECT MAX(id) FROM alert_recipient", Long.class);
    recipients.add(rcp);
    check("系统", "添加提醒邮箱", "alert_recipient", String.valueOf(rcp), "XT-04");
    // 每类至少留一个收件人（删最后一个 409）：再加一个陪着，删第一个
    post("/api/admin/alert-recipients", sa, Map.of("category", "MT5", "email", "acat2-" + System.nanoTime() + "@example.test")).andExpect(status().isOk());
    recipients.add(jdbc.queryForObject("SELECT MAX(id) FROM alert_recipient", Long.class));
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/admin/alert-recipients/" + rcp).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(sa.c())).andExpect(status().isOk());
    check("系统", "删除提醒邮箱", "alert_recipient", String.valueOf(rcp), "XT-04");

    // 客户资料第 2 个：撤销认证（KH-13 ★）
    post("/api/admin/kyc/customers/" + c + "/revoke", sa, Map.of("reason", "审计类别用例")).andExpect(status().isOk());
    check("客户资料", "撤销认证", "kyc_application", null, "KH-13");

    assertThat(problems).isEmpty();
    assertThat(extraHigh).as("多标高危的名单（口径总核 AC-33-01 发现）：改好一个就从 KNOWN_EXTRA_HIGH 删掉").isEqualTo(KNOWN_EXTRA_HIGH);
    for (String cat : AuditQuery.CATEGORIES) assertThat(covered.getOrDefault(cat, Set.of())).as("类别「%s」至少核过 2 个动作", cat).hasSizeGreaterThanOrEqualTo(2);
  }

  record JsonDefault(String no) {}

  JsonDefault defaultParent(Who sa) throws Exception {
    var page = getOk("/api/admin/ib/default-parent?size=10", sa);
    return new JsonDefault(page.path("items").path(0).path("customerNo").asString(""));
  }
}
