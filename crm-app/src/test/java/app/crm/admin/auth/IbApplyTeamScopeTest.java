package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.customer.api.Customers;
import app.crm.rebate.internal.Cells.Cap;
import app.crm.rebate.internal.Cells.Cell;
import app.crm.rebate.internal.Cells.Rate;
import app.crm.rebate.internal.RebateService;
import app.crm.rebate.internal.RebateService.ChainInput;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import app.crm.arch.LeftoverRowsGuard;
import app.crm.arch.TestRows;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/**
 * AC-07-54（B5-6 没做，团队 #100 合并后补）：销售主管王五带张三（同一团队），李四在别的团队。王五对张三名下的 Rina 发起"升级为 IB"能成功；
 * 对李四名下的客户发起（预填、提交）→ 404（和不存在一样）+ 记"越权访问"，不建申请单、不建审批单。走真登录（数据范围、团队成员由认证时从库里读）。
 * 造数：上级 IB C（顶级）下面 D，方案一格上限 10.00、已生效；自己插的用户组、产品用完删 / 还原。
 */
class IbApplyTeamScopeTest extends AdminTestSupport {

  /**
   * 本类写的返佣在审登记（review_scope）类结束删掉（arch/LeftoverRowsGuard，#130 ②，crm-leftover-rows#2）：并发用例每次留的行数不一样
   * （CI 两次 70 / 72），留着名单对不上；在审的行还会挡住后面用例按 IB 的互斥检查。客户、员工不删（有的连着只增的钱包流水），照旧按存量名单。
   */
  static LeftoverRowsGuard.Marks reviewScopeMarks;

  @BeforeAll
  static void markReviewScope() {
    reviewScopeMarks = TestRows.mark();
  }

  @AfterAll
  static void deleteReviewScope() {
    assertThat(TestRows.deleteReviewScopeSince(reviewScopeMarks)).as("清理后本类在 review_scope 一行不留").isZero();
  }
  private static int seq;

  @Autowired RebateService rebate;
  @Autowired ApprovalCenter center;
  @Autowired PlatformTransactionManager txm;
  @Autowired Customers customers;

  final List<String> myGroups = new ArrayList<>();
  final List<String> mySymbols = new ArrayList<>();
  final List<Map<String, Object>> restore = new ArrayList<>();
  final List<Long> myLogins = new ArrayList<>();

  @AfterEach
  void dropMtRows() {
    for (Long l : myLogins) jdbc.update("DELETE FROM mt_account WHERE login = ?", l);
    for (String g : myGroups) jdbc.update("DELETE FROM mt_group WHERE name = ?", g);
    for (String s : mySymbols) jdbc.update("DELETE FROM mt_symbol WHERE symbol = ?", s);
    for (int i = restore.size() - 1; i >= 0; i--) {
      Map<String, Object> o = restore.get(i);
      jdbc.update("UPDATE mt_symbol SET path = ?, deleted_at = ? WHERE symbol = ?", o.get("path"), o.get("deleted_at"), o.get("symbol"));
    }
  }

  /** 产品没有就插（用完删）；已有就临时改成这个路径（用完还原）——同 RebateTestSupport */
  void ensureSymbol(String symbol, String path) {
    int n = jdbc.update("INSERT IGNORE INTO mt_symbol (symbol, description, path, digits, synced_at) VALUES (?, ?, ?, 5, ?)", symbol, symbol, path,
        LocalDateTime.of(2026, 12, 1, 0, 0));
    if (n == 1) {
      mySymbols.add(symbol);
      return;
    }
    Map<String, Object> old = jdbc.queryForMap("SELECT symbol, path, deleted_at FROM mt_symbol WHERE symbol = ?", symbol);
    if (!path.equals(old.get("path")) || old.get("deleted_at") != null) {
      restore.add(old);
      jdbc.update("UPDATE mt_symbol SET path = ?, deleted_at = NULL WHERE symbol = ?", path, symbol);
    }
  }

  long team(Cookie sa, String name) throws Exception {
    return body(postJson("/api/admin/teams", OFFICE_IP, Map.of("name", name, "reason", "建团队", "confirm", true), sa).andExpect(status().isOk()))
        .get("id").asLong();
  }

  void setTeam(Cookie sa, long staffId, long teamId) throws Exception {
    postJson("/api/admin/staff/" + staffId + "/team", OFFICE_IP, Map.of("teamId", teamId, "reason", "调团队", "confirm", true), sa).andExpect(status().isOk());
  }

  /** 已认证的客户，销售 salesId */
  long customer(Long salesId) {
    String no = "T" + System.nanoTime() % 1_000_000_000L + (++seq);
    String email = no.toLowerCase() + "@example.test";
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source, kyc_verified_at,"
        + " created_at, updated_at) VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', ?, '自然流量', ?, ?, ?)", no, email, email, no, salesId, LocalDateTime.of(2026, 12, 1, 0, 0),
        LocalDateTime.now(), LocalDateTime.now());
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, no);
  }

  /** IB 本人用正式的客户号（上级按客户号认，测试里随手拼的号认不出） */
  long ib(Long parent) {
    String email = "tib" + System.nanoTime() + (++seq) + "@example.test";
    long c = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "IB", null, null, "自然流量", null, "127.0.0.1",
        LocalDateTime.of(2026, 12, 1, 2, 0)));
    int level = parent == null ? 1 : jdbc.queryForObject("SELECT level FROM ib_node WHERE id = ?", Integer.class, parent) + 1;
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, ?, ?, NULL, 'ACTIVE', ?, ?)",
        c, parent, level, LocalDateTime.of(2026, 12, 1, 2, 0), LocalDateTime.of(2026, 12, 1, 2, 0));
    return jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, c);
  }

  String customerNoOfIb(long ib) {
    return jdbc.queryForObject("SELECT c.customer_no FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE n.id = ?", String.class, ib);
  }

  int denied(long staffId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '越权访问' AND actor_type = 'STAFF' AND actor_id = ?", Integer.class, staffId);
  }

  int applications(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM ib_application WHERE customer_id = ?", Integer.class, customerId);
  }

  Map<String, Object> applyBody(long customerId, String parentNo, String group) {
    return Map.of("customerId", customerId, "parent", parentNo, "reason", "做得好", "requestId", UUID.randomUUID().toString(),
        "rows", List.of(Map.of("group", group, "symbolGroup", "Forex", "symbol", "", "values", List.of("1.00", "2.00"))));
  }

  @Test
  @DisplayName("AC-07-54：主管王五带张三，李四在别的团队；王五对张三名下的 Rina 发起升级为 IB 成功（预填 200、提交建单）；"
      + "越权反例：王五对李四名下的客户预填、提交都 404（和不存在一样）各记一条越权访问，不建申请单；张三（只看名下）对 Rina 以外的同队客户也 404")
  void 主管只看本团队() throws Exception {
    // 上级 IB C（顶级）下面 D，方案一格上限 10.00，C 子树应用方案并通过
    String group = "real\\team" + System.nanoTime() % 1_000_000L;
    jdbc.update("INSERT INTO mt_group (name, currency, synced_at) VALUES (?, 'USD', ?)", group, LocalDateTime.of(2026, 12, 1, 0, 0));
    myGroups.add(group);
    ensureSymbol("EURUSD", "Forex\\EURUSD");
    Staff op1 = staff("op", "运营甲");
    Staff op2 = staff("op", "运营乙");
    AdminContext o1 = new AdminContext(op1.id(), op1.name(), op1.email(), "op", Set.of("FY-01", "FY-02", "FY-03"), OFFICE_IP, "x", false, "ALL");
    Reviewer o2 = new Reviewer(op2.id(), op2.name(), op2.email(), false, Set.of(Reviewer.VIEW_PERM, "FY-04"), null, OFFICE_IP);
    long c = ib(null);
    long d = ib(c);
    Cell cell = new Cell(group, "Forex", "");
    long plan = rebate.create(o1, "团队方案" + System.nanoTime(), List.of(new Cap(cell, new BigDecimal("10.00"))));
    String no = (String) rebate.apply(o1, plan, c, "上线",
        List.of(new ChainInput(d, List.of(new Rate(cell, c, new BigDecimal("1.00")), new Rate(cell, d, new BigDecimal("2.00")))))).get("approvalNo");
    long approvalId = jdbc.queryForObject("SELECT id FROM approval WHERE approval_no = ?", Long.class, no);
    TransactionTemplate tx = new TransactionTemplate(txm);
    tx.execute(s -> center.claim(o2, approvalId));
    tx.execute(s -> {
      center.approve(o2, approvalId);
      return null;
    });
    assertThat(jdbc.queryForObject("SELECT plan_id FROM ib_node WHERE id = ?", Long.class, c)).isEqualTo(plan);

    // 团队：王五（销售主管）、张三在一组，李四在二组
    Cookie sa = login(staff("sa", "团队超管三"), OFFICE_IP);
    long t1 = team(sa, "IB一组" + System.nanoTime());
    long t2 = team(sa, "IB二组" + System.nanoTime());
    Staff wang = staff("slm", "王五三");
    Staff zhang = staff("sl", "张三三");
    Staff li = staff("sl", "李四三");
    setTeam(sa, wang.id(), t1);
    setTeam(sa, zhang.id(), t1);
    setTeam(sa, li.id(), t2);
    long rina = customer(zhang.id());
    long liCustomer = customer(li.id());
    long wangCustomer = customer(wang.id());
    String parentNo = customerNoOfIb(c);

    long rinaLogin = 960_000_000L + System.nanoTime() % 1_000_000;
    jdbc.update("INSERT INTO mt_account (customer_id, login, group_name, leverage, status, synced_at) VALUES (?, ?, ?, 100, 'ACTIVE', NOW(3))", rina, rinaLogin, group);
    myLogins.add(rinaLogin);

    Cookie wangC = login(wang, OFFICE_IP);
    // 本团队：张三名下的 Rina 能发起
    // 返回体按权限点分块（#122 审查 🔴1）：销售主管有 KH-14、没有 KH-15，预填和申请详情都不回交易账号（登录号、用户组）
    String preview = getAs("/api/admin/ib/apply/preview?customerId=" + rina, OFFICE_IP, wangC).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString();
    assertThat(JSON.readTree(preview).has("accounts")).as("没有 KH-15：预填不回 accounts").isFalse();
    assertThat(preview).as("预填整份返回里没有登录号").doesNotContain(String.valueOf(rinaLogin));
    String withParent = getAs("/api/admin/ib/apply/preview?customerId=" + rina + "&parent=" + parentNo, OFFICE_IP, wangC).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString();
    assertThat(JSON.readTree(withParent).get("rows").size()).as("选了上级：走预填方案那条路").isPositive();
    assertThat(JSON.readTree(withParent).has("accounts")).as("选了上级的预填也不回 accounts").isFalse();
    assertThat(withParent).doesNotContain(String.valueOf(rinaLogin));
    postJson("/api/admin/ib/apply", OFFICE_IP, applyBody(rina, parentNo, group), wangC).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));
    assertThat(applications(rina)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT initiator_staff_id FROM ib_application WHERE customer_id = ?", Long.class, rina)).isEqualTo(wang.id());
    String appNo = jdbc.queryForObject("SELECT order_no FROM ib_application WHERE customer_id = ?", String.class, rina);
    String detail = getAs("/api/admin/ib/applications/" + appNo, OFFICE_IP, wangC).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(JSON.readTree(detail).has("accounts")).as("没有 KH-15：发起人看申请详情也不回 accounts").isFalse();
    assertThat(detail).as("详情整份返回里没有登录号").doesNotContain(String.valueOf(rinaLogin));
    // 有 KH-15 的预置角色（运营：KH-14、KH-15、SP-08）照常看到
    Cookie opC = login(staff("op", "运营看账号"), OFFICE_IP);
    assertThat(body(getAs("/api/admin/ib/apply/preview?customerId=" + rina, OFFICE_IP, opC).andExpect(status().isOk())).get("accounts").get(0)
        .get("login").asLong()).isEqualTo(rinaLogin);
    assertThat(body(getAs("/api/admin/ib/apply/preview?customerId=" + rina + "&parent=" + parentNo, OFFICE_IP, opC).andExpect(status().isOk()))
        .get("accounts").get(0).get("login").asLong()).isEqualTo(rinaLogin);
    assertThat(body(getAs("/api/admin/ib/applications/" + appNo, OFFICE_IP, opC).andExpect(status().isOk())).get("accounts").get(0)
        .get("login").asLong()).isEqualTo(rinaLogin);

    // 越权反例：李四名下的客户，预填和提交都 404 + 各一条越权访问；不建申请单、不建审批单
    int d0 = denied(wang.id());
    long approvals0 = jdbc.queryForObject("SELECT COUNT(*) FROM approval WHERE type = 'IB_APPLY'", Long.class);
    getAs("/api/admin/ib/apply/preview?customerId=" + liCustomer, OFFICE_IP, wangC).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("CUSTOMER_NOT_FOUND"));
    postJson("/api/admin/ib/apply", OFFICE_IP, applyBody(liCustomer, parentNo, group), wangC).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("CUSTOMER_NOT_FOUND"));
    assertThat(denied(wang.id())).as("预填、提交各记一条越权访问").isEqualTo(d0 + 2);
    assertThat(applications(liCustomer)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval WHERE type = 'IB_APPLY'", Long.class)).isEqualTo(approvals0);

    // 张三（数据范围只看名下）：同队主管王五名下的客户也不行
    Cookie zhangC = login(zhang, OFFICE_IP);
    int z0 = denied(zhang.id());
    postJson("/api/admin/ib/apply", OFFICE_IP, applyBody(wangCustomer, parentNo, group), zhangC).andExpect(status().isNotFound());
    assertThat(denied(zhang.id())).isEqualTo(z0 + 1);
    assertThat(applications(wangCustomer)).isZero();
  }
}
