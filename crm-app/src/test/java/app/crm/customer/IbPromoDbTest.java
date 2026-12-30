package app.crm.customer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.customer.internal.IbPromoService;
import app.crm.ib.api.PromoCodes;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** B2-6：推广码沿用 ib 模块、账号归属走审批、默认上级。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-ib")
@ActiveProfiles("test")
// #145 收尾（主会话 12-24 授权改别人用例，只改收尾不改断言）：类结束把本类造的、能删的客户 / 员工 / 资金单删掉，只增表挡住的留下进名单
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class IbPromoDbTest {
  @Autowired
  IbPromoService service;
  @Autowired
  PromoCodes promoCodes;
  @Autowired
  app.crm.ib.api.IbTrees trees;
  @Autowired
  JdbcTemplate jdbc;

  long ibNodeId;
  long ibCustomer;

  @BeforeEach
  void setUp() {
    clean();
    ibCustomer = customer("KH-IB-0001", "ib@example.test");
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?,NULL,1,NULL,'ACTIVE',?,?)",
        ibCustomer, LocalDateTime.now(), LocalDateTime.now());
    ibNodeId = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id=?", Long.class, ibCustomer);
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?,?,?,?,0,0,'ACTIVE',?)",
        8_300_001L, ibCustomer, "real\\standard", 100, LocalDateTime.now());
  }

  @AfterEach
  void tearDown() {
    clean();
  }

  private void clean() {
    // resolveIbByCustomerNoOrPromo 把第二个 IB 换成了新格式客户号：先改回 KH-IB- 开头，下面按前缀才删得到
    jdbc.update("UPDATE customer SET customer_no = CONCAT('KH-IB-X', id) WHERE email = 'ib2@example.test' AND customer_no NOT LIKE 'KH-IB-%'");
    jdbc.update("DELETE FROM ib_owner_request");
    jdbc.update("DELETE FROM account_attr_log");
    jdbc.update("DELETE FROM mt_account WHERE login = 8300001");
    jdbc.update("UPDATE customer SET parent_ib_id = NULL WHERE customer_no LIKE 'KH-IB-%'");
    jdbc.update("UPDATE ib_node SET parent_ib_id = NULL WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-IB-%')");
    jdbc.update("DELETE FROM ib_node WHERE customer_id IN (SELECT id FROM customer WHERE customer_no LIKE 'KH-IB-%')");
    jdbc.update("DELETE FROM customer WHERE customer_no LIKE 'KH-IB-%'");
  }

  private long customer(String no, String email) {
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', '自然流量', ?, ?)", no, email, email, no, LocalDateTime.now(), LocalDateTime.now());
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, no);
  }

  private AdminContext ctx() {
    return new AdminContext(1, "tester", "t@example.test", "sa", Set.of(), "127.0.0.1", "hash", false);
  }

  @Test
  @DisplayName("crm-sysparam-fix#1 第 3 项：IB 的客户没有姓名（空、全是空格）时，IB 树的名字用客户号，不是 null（返佣审批摘要\"应用到 null\"、链路名、页面搜索都拿它拼）")
  void 没有姓名的IB名字用客户号() {
    for (String blank : new String[] {null, "   "}) {
      jdbc.update("UPDATE customer SET name = ? WHERE id = ?", blank, ibCustomer);
      assertThat(trees.node(ibNodeId).name()).as(String.valueOf(blank)).isEqualTo("KH-IB-0001");
      assertThat(trees.nodes(java.util.List.of(ibNodeId)).get(ibNodeId).name()).isEqualTo("KH-IB-0001");
      assertThat(trees.tops()).filteredOn(n -> n.id() == ibNodeId).singleElement().extracting(app.crm.ib.api.IbTrees.Node::name).isEqualTo("KH-IB-0001");
    }
    jdbc.update("UPDATE customer SET name = '张三' WHERE id = ?", ibCustomer);
    assertThat(trees.node(ibNodeId).name()).isEqualTo("张三");
  }

  @Test
  @DisplayName("推广码沿用 ib_node.promo_code：IB+8 位十六进制，停用 IB 即无效")
  void promoCodeComesFromIbNode() {
    String code = promoCodes.codeFor(ibNodeId);
    assertThat(code).matches("IB[0-9A-F]{8}");
    assertThat(promoCodes.resolve(code)).isPresent();
    jdbc.update("UPDATE ib_node SET status='DISABLED' WHERE id=?", ibNodeId);
    assertThat(promoCodes.resolve(code)).isEmpty();
  }

  @Autowired
  app.crm.approval.api.ApprovalCenter center;
  @Autowired
  org.springframework.transaction.PlatformTransactionManager txm;

  private <T> T tx(java.util.function.Supplier<T> body) {
    return new org.springframework.transaction.support.TransactionTemplate(txm).execute(st -> body.get());
  }

  /** 一位员工；admin = 预置角色 sa 超管（AdminContext#superAdmin、Reviewer#superAdmin 都为真） */
  private app.crm.approval.api.Reviewer staff(String name, boolean admin) {
    String email = "ibp-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, name, "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email);
    return new app.crm.approval.api.Reviewer(id, name, email, admin, Set.of(app.crm.approval.api.Reviewer.VIEW_PERM, "IB-03"), null, "127.0.0.1");
  }

  private AdminContext ctxOf(app.crm.approval.api.Reviewer r) {
    return new AdminContext(r.staffId(), r.name(), r.emailLc(), r.superAdmin() ? "sa" : "ops", Set.of(), "127.0.0.1", "hash", false);
  }

  private long ownerApproval() {
    long req = jdbc.queryForObject("SELECT MAX(id) FROM ib_owner_request", Long.class);
    return jdbc.queryForObject("SELECT id FROM approval WHERE type = 'MT_OWN' AND ref_id = ?", Long.class, String.valueOf(req));
  }

  @Test
  @DisplayName("管理员单人完成（Amos 12-23）：超管发起 MT5 账号归属变更（MT_OWN），自己领取、自己通过 → 照常生效（归属是这个 IB），审计标管理员单人完成，发高级提醒")
  void adminAloneOwner() {
    var sa = staff("超管 SA", true);
    service.assignOwner(ctxOf(sa), 8_300_001L, ibNodeId, "首挂");
    long aid = ownerApproval();
    tx(() -> center.claim(sa, aid));
    tx(() -> {
      center.approve(sa, aid);
      return null;
    });
    assertThat(service.owner(8_300_001L).get("ibId")).isEqualTo(ibNodeId);
    assertThat(jdbc.queryForObject("SELECT CAST(after_json AS CHAR) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = '通过'",
        String.class, String.valueOf(aid))).contains("管理员单人完成");
    String no = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, aid);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ? AND level = 'HIGH'", Integer.class, "ADMIN_ALONE:" + no)).isEqualTo(1);
  }

  @Test
  @DisplayName("#194 审查 🟡1：申请之后账号换了主人 → 通过 409 STATE_CHANGED、单子留在审核中（已领取）、归属不变；驳回照常结束（申请单 REJECTED），不卡死")
  void ownerChangedApproveRefusedRejectWorks() {
    var sa = staff("超管 SA", true);
    service.assignOwner(ctxOf(sa), 8_300_001L, ibNodeId, "首挂");
    long aid = ownerApproval();
    long req = jdbc.queryForObject("SELECT MAX(id) FROM ib_owner_request", Long.class);
    tx(() -> center.claim(sa, aid));
    long other = customer("KH-IB-0003", "ib3@example.test");
    jdbc.update("UPDATE mt_account SET customer_id = ? WHERE login = 8300001", other);
    assertThatThrownBy(() -> tx(() -> {
      center.approve(sa, aid);
      return null;
    })).isInstanceOfSatisfying(BizException.class, e -> assertThat(e.getMessage()).contains("主人在申请之后变了"));
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, aid)).as("通过被拒、整个回滚：还是领取后的审核中").isEqualTo("CLAIMED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_attr_log WHERE login = 8300001", Integer.class)).isZero();
    tx(() -> {
      center.reject(sa, aid, "账号换了主人，重新发起");
      return null;
    });
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, aid)).isEqualTo("REJECTED");
    assertThat(jdbc.queryForObject("SELECT status FROM ib_owner_request WHERE id = ?", String.class, req)).isEqualTo("REJECTED");
  }

  @Test
  @DisplayName("#194 审查 🟡1：申请之后账号换了主人 → 发起人撤回照常结束（申请单 WITHDRAWN），不卡死")
  void ownerChangedWithdrawWorks() {
    var sa = staff("超管 SA", true);
    service.assignOwner(ctxOf(sa), 8_300_001L, ibNodeId, "首挂");
    long aid = ownerApproval();
    long req = jdbc.queryForObject("SELECT MAX(id) FROM ib_owner_request", Long.class);
    long other = customer("KH-IB-0003", "ib3@example.test");
    jdbc.update("UPDATE mt_account SET customer_id = ? WHERE login = 8300001", other);
    tx(() -> {
      center.withdraw(sa, aid);
      return null;
    });
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, aid)).isEqualTo("WITHDRAWN");
    assertThat(jdbc.queryForObject("SELECT status FROM ib_owner_request WHERE id = ?", String.class, req)).isEqualTo("WITHDRAWN");
  }

  @Test
  @DisplayName("管理员单人完成的反面：非管理员发起的归属变更自己领取仍 403 SELF_INITIATED，审批单、归属、审计、提醒都不变")
  void nonAdminSelfOwnerRefused() {
    var o1 = staff("运营 O1", false);
    service.assignOwner(ctxOf(o1), 8_300_001L, ibNodeId, "首挂");
    long aid = ownerApproval();
    int audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
    int alerts = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Integer.class);
    assertThatThrownBy(() -> tx(() -> center.claim(o1, aid))).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.status()).isEqualTo(403);
      assertThat(e.code()).isEqualTo("SELF_INITIATED");
    });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class)).isEqualTo(audits);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Integer.class)).isEqualTo(alerts);
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, aid)).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_attr_log WHERE login = 8300001", Integer.class)).isZero();
  }

  @Test
  @DisplayName("换归属只建 PENDING 审批，不改现有段")
  void ownerNeedsApproval() {
    service.assignOwner(ctx(), 8_300_001L, ibNodeId, "首挂");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ib_owner_request WHERE status='PENDING'", Integer.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_attr_log WHERE login=8300001", Integer.class)).isZero();
  }

  @Test
  @DisplayName("归属审批通过：关旧段开新段，历史保留")
  void ownerSegments() {
    long second = customer("KH-IB-0002", "ib2@example.test");
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, status, became_ib_at_utc, created_at) VALUES (?,?,2,'ACTIVE',?,?)",
        second, ibNodeId, LocalDateTime.now(), LocalDateTime.now());
    long secondNode = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id=?", Long.class, second);
    long first = request(8_300_001L, ibNodeId);
    // #203：applyOwner 只在审批事务里调（改归属段要在调用方事务里，AccountAttrs#reassign 不再自己开事务）
    tx(() -> {
      service.applyOwner(first, 8_300_001L, ibNodeId);
      return null;
    });
    long next = request(8_300_001L, secondNode);
    tx(() -> {
      service.applyOwner(next, 8_300_001L, secondNode);
      return null;
    });
    assertThat(service.owner(8_300_001L).get("ibId")).isEqualTo(secondNode);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_attr_log WHERE login=8300001", Integer.class)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_attr_log WHERE login=8300001 AND effective_to_mt5_utc IS NULL", Integer.class)).isEqualTo(1);
  }

  private long request(long login, long ib) {
    jdbc.update("INSERT INTO ib_owner_request (login, ib_id, status, reason, created_at) VALUES (?,?,'PENDING','测试',?)", login, ib, LocalDateTime.now());
    return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
  }

  @Test
  @DisplayName("默认上级：只能设成已有 IB 的客户；清空允许")
  void defaultParent() {
    assertThatThrownBy(() -> service.setDefaultParent(ctx(), "KH-NOT-EXIST", null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("CUSTOMER_NOT_FOUND"));
    service.setDefaultParent(ctx(), "KH-IB-0001", "默认上级");
    assertThat(service.defaultParent()).isEqualTo(String.valueOf(ibCustomer));
    // 后台第 2 批页面：查询接口回的是客户号（不是库里存的 id 冒充客户号）
    assertThat(service.defaultParentItem()).containsEntry("customerId", String.valueOf(ibCustomer)).containsEntry("customerNo", "KH-IB-0001");
    service.setDefaultParent(ctx(), null, "清空");
    assertThat(service.defaultParent()).isEmpty();
    assertThat(service.defaultParentItem()).containsEntry("customerId", "").containsEntry("customerNo", "");
  }

  @Test
  @DisplayName("🔴F：归属审批涉及的客户是账号主人的 customer_id，不是登录号")
  void ownerApprovalInvolvesAccountOwner() {
    long reqId = request(8_300_001L, ibNodeId);
    app.crm.customer.internal.MtOwnerApprovalHandler h = new app.crm.customer.internal.MtOwnerApprovalHandler(jdbc, service, () -> {});
    // crm-rule15-legacy#1 PR②（规则 15 #29）：涉及的客户改成发起时写进审批单 payload 的账号主人（建单同 IbPromoService：login、ibId、customerId），
    // 不再普通读申请单和账号；审批时 lockSubject 加锁核对主人没变。夹具按建单的真实 payload 造
    long owner = jdbc.queryForObject("SELECT customer_id FROM mt_account WHERE login = 8300001", Long.class);
    app.crm.approval.api.Approval a = new app.crm.approval.api.Approval(1L, "APR-T", IbPromoService.OWNER_TYPE, String.valueOf(reqId), "归属",
        "{\"login\":8300001,\"ibId\":" + ibNodeId + ",\"customerId\":" + owner + "}",
        "STAFF", 1L, "tester", "PENDING", null, null, null, null, null, null, null, null);
    assertThat(h.involvedCustomers(a)).containsExactly(ibCustomer);
    assertThat(h.involvedCustomers(a)).doesNotContain(8_300_001L);
    // 账号还没有主人（没落快照）：发起时 payload 的 customerId 是 null，不涉及任何客户
    app.crm.approval.api.Approval none = new app.crm.approval.api.Approval(1L, "APR-T", IbPromoService.OWNER_TYPE, String.valueOf(reqId), "归属",
        "{\"login\":8300001,\"ibId\":" + ibNodeId + ",\"customerId\":null}",
        "STAFF", 1L, "tester", "PENDING", null, null, null, null, null, null, null, null);
    assertThat(h.involvedCustomers(none)).isEmpty();
  }
  @Test
  @DisplayName("PR #43 审查 🟡：换上级的输入填 IB 的客户号（分段、小写都认）或推广码（小写、带空格都认），换成内部 id；都对不上 400 IB_NOT_FOUND；归属回显带客户号和推广码")
  void resolveIbByCustomerNoOrPromo() {
    String no = app.crm.customer.api.CustomerNo.generate(new java.util.Random(4301));
    long second = customer("KH-IB-0002", "ib2@example.test");
    jdbc.update("UPDATE customer SET customer_no = ? WHERE id = ?", no, second);
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, status, became_ib_at_utc, created_at) VALUES (?,?,2,'ACTIVE',?,?)",
        second, ibNodeId, LocalDateTime.now(), LocalDateTime.now());
    long secondNode = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id=?", Long.class, second);
    assertThat(service.resolveIb(app.crm.customer.api.CustomerNo.display(no).toLowerCase())).isEqualTo(secondNode);
    String code = promoCodes.codeFor(ibNodeId);
    assertThat(service.resolveIb(" " + code.substring(0, 4).toLowerCase() + " " + code.substring(4) + " ")).isEqualTo(ibNodeId);
    assertThatThrownBy(() -> service.resolveIb("IB00000000"))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("IB_NOT_FOUND"));
    assertThatThrownBy(() -> service.resolveIb(String.valueOf(secondNode)))
        .as("内部 id 不当客户号、推广码认").isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("IB_NOT_FOUND"));
    long req = request(8_300_001L, secondNode);
    tx(() -> {
      service.applyOwner(req, 8_300_001L, secondNode);
      return null;
    });
    assertThat(service.owner(8_300_001L)).containsEntry("ibNo", no);
  }
}
