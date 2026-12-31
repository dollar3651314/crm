package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.common.web.Paging;
import app.crm.customer.api.CustomerNo;
import app.crm.customer.api.MaskedName;
import app.crm.identity.api.PortalAuth;
import app.crm.identity.internal.EmailCodes;
import app.crm.ib.api.PromoCodes;
import app.crm.ib.internal.IbApplyService.DraftReq;
import app.crm.ib.internal.IbInviteService;
import app.crm.ib.internal.IbApplyService;
import app.crm.ib.internal.IbApplyService.RowReq;
import app.crm.ib.internal.IbApplyService.SubmitReq;
import app.crm.rebate.api.CommissionCalcOps.Outcome;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * B5-6 主流程（C166；W⑦-1 / AC-07-01 后端部分 + AC-07-18）：销售张三给自己名下的 Rina 发起"升级为 IB"（上级 C、方案只读、额度 A 1 / B 3 / C 4 / Rina 2）→
 * 运营 O1 领取、通过 → 同一事务、同一生效时刻：IB 节点（上级 C、第 4 级、推广码、方案）、IB 上级段、方案绑定段、以 Rina 为链底的链路额度 v1 →
 * Rina 收到"你已成为 IB"、C 收到"新下级"、张三收到站内信；之后 Rina 自己的账号平仓：明细照旧按以 C 为链底那条链（C 6 / B 3 / A 1），Rina 没有明细。
 * 造数沿用契约 E 那一套（{@link CommissionCalcContractSupport}，原样不改；每个用例一套新的树、客户、账号，库里别的数据不碰）。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b56-main", "crm.approval.claim-minutes=1440"})
@ActiveProfiles("test")
@Import(CommissionCalcContractSupport.Config.class)
class IbApplyMainPathTest extends CommissionCalcContractSupport {
  @Autowired
  IbApplyService apply;
  @Autowired
  ApprovalCenter center;
  @Autowired
  PlatformTransactionManager txm;
  @Autowired
  IbInviteService invites;
  @Autowired
  PromoCodes promos;
  @Autowired
  PortalAuth auth;
  @Autowired
  EmailCodes codes;
  @Autowired
  app.crm.ib.internal.IbPortalCustomersService portalCustomers;
  @Autowired
  app.crm.rebate.internal.IbPortalRatesService portalRates;
  @Autowired
  app.crm.risk.internal.RiskRestrictionService risk;

  <T> T tx(Supplier<T> body) {
    return new TransactionTemplate(txm).execute(s -> body.get());
  }

  Reviewer staff(String name, String... perms) {
    String email = "ib6-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, name, "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email);
    Set<String> p = new HashSet<>(Set.of(perms));
    p.add(Reviewer.VIEW_PERM);
    return new Reviewer(id, name, email, false, p, null, "127.0.0.1");
  }

  static AdminContext ctx(Reviewer r, String scope) {
    return new AdminContext(r.staffId(), r.name(), r.emailLc(), "sales", r.perms(), "127.0.0.1", "x", false, scope);
  }

  long approvalId(String no) {
    return jdbc.queryForObject("SELECT id FROM approval WHERE approval_no = ?", Long.class, no);
  }

  /** 共同前置：Rina（已认证、默认上级 C、销售张三）、她的账号 rina（上级 C）；张三（KH-14、只看自己名下）、O1（SP-08） */
  final class Front {
    final Reviewer zs = staff("销售张三", "KH-14");
    final Reviewer o1 = staff("运营 O1", "SP-08");
    final long rina = newCustomer();
    final long rinaLogin = next();

    Front() {
      // 契约 E 的世界只插了算佣读的 plan_rule / chain_quota，content_json 是空对象；方案编辑、IB 申请按 B5-1 的口径读 content_json，这里按同样的数补上
      jdbc.update("UPDATE plan_version SET content_json = JSON_OBJECT('cells', JSON_ARRAY("
          + "JSON_OBJECT('group', ?, 'symbolGroup', 'Forex\\\\Major', 'symbol', '', 'cap', '10.00'),"
          + "JSON_OBJECT('group', ?, 'symbolGroup', '', 'symbol', ?, 'cap', '10.00'))) WHERE plan_id = ?", w.group, w.group, w.gbp, w.plan);
      quotaJson(w.chainC, List.of(w.a, w.b, w.c), List.of("1.00", "3.00", "6.00"), List.of("1.00", "2.75", "6.25"));
      quotaJson(w.chainB, List.of(w.a, w.b), List.of("1.00", "9.00"), List.of("1.00", "9.00"));
      quotaJson(w.chainD, List.of(w.a, w.d), List.of("1.00", "7.00"), List.of("1.00", "7.00"));
      jdbc.update("UPDATE customer SET parent_ib_id = ?, sales_id = ?, kyc_verified_at = ? WHERE id = ?", w.cCust, zs.staffId(),
          LocalDateTime.ofInstant(now.minus(Duration.ofDays(1)), ZoneOffset.UTC), rina);
      fixture.account(rinaLogin, rina, w.c, w.group);
    }

    void quotaJson(long version, List<Long> members, List<String> forex, List<String> gbp) {
      StringBuilder rates = new StringBuilder();
      for (int i = 0; i < members.size(); i++) {
        rates.append(i == 0 ? "" : ",").append("{\"group\":\"").append(w.group.replace("\\", "\\\\")).append("\",\"symbolGroup\":\"Forex\\\\Major\",\"symbol\":\"\",\"ib\":")
            .append(members.get(i)).append(",\"rate\":\"").append(forex.get(i)).append("\"}");
        rates.append(",{\"group\":\"").append(w.group.replace("\\", "\\\\")).append("\",\"symbolGroup\":\"\",\"symbol\":\"").append(w.gbp).append("\",\"ib\":")
            .append(members.get(i)).append(",\"rate\":\"").append(gbp.get(i)).append("\"}");
      }
      String ids = String.join(",", members.stream().map(String::valueOf).toList());
      jdbc.update("UPDATE chain_quota_version SET content_json = ? WHERE id = ?", "{\"members\":[" + ids + "],\"rates\":[" + rates + "]}", version);
    }

    /** 两格：A、B、C、Rina 四层 */
    List<RowReq> rows(String a, String b, String c, String r) {
      return List.of(new RowReq(w.group, "Forex\\Major", "", List.of(a, b, c, r)), new RowReq(w.group, "", w.gbp, List.of("1.00", "2.75", "4.25", "2.00")));
    }

    String cNo() {
      return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, w.cCust);
    }

    String submit(List<RowReq> rows) {
      Map<String, Object> r = apply.submit(ctx(zs, "OWN"), new SubmitReq(rina, cNo(), null, rows, "做得好", UUID.randomUUID().toString()));
      return (String) r.get("no");
    }

    void claimAndApprove(String no) {
      long id = approvalId(no);
      tx(() -> center.claim(o1, id));
      tx(() -> {
        center.approve(o1, id);
        return null;
      });
    }
  }

  @Test
  @DisplayName("管理员单人完成（Amos 12-23）：超管替 Rina 发起 IB 申请（IB_APPLY），自己领取、通过 → Rina 成为 IB（上级 C、第 4 级），审计标管理员单人完成，发高级提醒")
  void adminAloneIbApply() {
    Front f = new Front();
    Reviewer sa0 = staff("超管 SA", "KH-14", "SP-08");
    Reviewer sa = new Reviewer(sa0.staffId(), sa0.name(), sa0.emailLc(), true, sa0.perms(), null, "127.0.0.1");
    String no = (String) apply.submit(ctx(sa, "ALL"), new SubmitReq(f.rina, f.cNo(), null, f.rows("1.00", "3.00", "4.00", "2.00"), "做得好",
        UUID.randomUUID().toString())).get("no");
    now = now.plusSeconds(60);
    clock.set(now);
    long id = approvalId(no);
    tx(() -> center.claim(sa, id));
    tx(() -> {
      center.approve(sa, id);
      return null;
    });
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, id)).isEqualTo("APPROVED");
    assertThat(jdbc.queryForObject("SELECT parent_ib_id FROM ib_node WHERE customer_id = ?", Long.class, f.rina)).isEqualTo(w.c);
    assertThat(jdbc.queryForObject("SELECT CAST(after_json AS CHAR) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = '通过'",
        String.class, String.valueOf(id))).contains("管理员单人完成");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ? AND level = 'HIGH'", Integer.class, "ADMIN_ALONE:" + no)).isEqualTo(1);
  }

  @Test
  @DisplayName("管理员单人完成的反面：非管理员（有 SP-08 审核权限）自己发起的 IB 申请自己领取仍 403 SELF_INITIATED，审批单、IB、审计、提醒都不变")
  void nonAdminSelfIbApplyRefused() {
    Front f = new Front();
    Reviewer li = staff("销售运营李四", "KH-14", "SP-08");
    String no = (String) apply.submit(ctx(li, "ALL"), new SubmitReq(f.rina, f.cNo(), null, f.rows("1.00", "3.00", "4.00", "2.00"),
        "客户钱包 0x52908400098527886E0F7030069857D2E4169EE7", UUID.randomUUID().toString())).get("no");
    long id = approvalId(no);
    int audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
    int alerts = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Integer.class);
    assertThatThrownBy(() -> tx(() -> center.claim(li, id))).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.status()).isEqualTo(403);
      assertThat(e.code()).isEqualTo("SELF_INITIATED");
    });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class)).isEqualTo(audits);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Integer.class)).isEqualTo(alerts);
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, id)).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ib_node WHERE customer_id = ?", Integer.class, f.rina)).isZero();
    // 收尾：别人退回，放开在审登记（不挡后面的用例）
    tx(() -> center.claim(f.o1, id));
    tx(() -> {
      center.reject(f.o1, id, "用例收尾，入金地址 Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv 对不上");
      return null;
    });
    // 原因里带钱包地址（LB-11，crm-scope-fix#3 遗留 ④）：申请详情的发起原因、驳回原因，再次申请时的历次驳回记录都只留前 6 后 4
    AdminContext o1 = ctx(f.o1, "ALL");
    Map<String, Object> d = apply.detail(o1, no);
    assertThat(d.get("reason")).isEqualTo("客户钱包 0x5290…9EE7");
    assertThat(d.get("rejectReason")).isEqualTo("用例收尾，入金地址 Tvd9ER…eSZv 对不上");
    String again = f.submit(f.rows("1.00", "3.00", "4.00", "2.00"));
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> before = (List<Map<String, Object>>) apply.detail(o1, again).get("rejectedBefore");
    assertThat(before).extracting(m -> m.get("reason")).containsExactly("用例收尾，入金地址 Tvd9ER…eSZv 对不上");
    long id2 = approvalId(again);
    tx(() -> center.claim(f.o1, id2));
    tx(() -> {
      center.reject(f.o1, id2, "用例收尾");
      return null;
    });
  }

  @Test
  @DisplayName("AC-07-01 主路径 + AC-07-18：张三发起（上级 C、方案只读、A 1 / B 3 / C 4 / Rina 2）→ O1 领取通过 → 节点、上级段、方案绑定段、链路额度 v1 同一生效时刻；"
      + "Rina 账号平仓仍按以 C 为链底的链 C 6 / B 3 / A 1，Rina 没有明细")
  void mainPath() {
    Front f = new Front();
    // 向导预填：默认上级 C、第 4 级、方案只读（C 的方案）、成员 A、B、C；没在审的单
    Map<String, Object> pre = apply.preview(ctx(f.zs, "OWN"), f.rina, null, null);
    assertThat(pre).containsEntry("verified", true).containsEntry("isIb", false).containsEntry("tooDeep", false).containsEntry("level", 4)
        .containsEntry("parentChanged", false);
    assertThat(pre.get("pending")).isNull();
    assertThat(((Map<?, ?>) pre.get("plan")).get("id")).isEqualTo(w.plan);
    assertThat((List<?>) pre.get("plans")).isEmpty();
    assertThat((List<?>) pre.get("rows")).hasSize(2);

    String no = f.submit(f.rows("1.00", "3.00", "4.00", "2.00"));
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE approval_no = ?", String.class, no)).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT type FROM approval WHERE approval_no = ?", String.class, no)).isEqualTo(IbApplyService.TYPE);
    // 按钮变"申请审核中"
    assertThat(((Map<?, ?>) apply.preview(ctx(f.zs, "OWN"), f.rina, null, null).get("pending")).get("no")).isEqualTo(no);

    now = now.plusSeconds(60);
    clock.set(now);
    f.claimAndApprove(no);

    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE approval_no = ?", String.class, no)).isEqualTo("APPROVED");
    Map<String, Object> node = jdbc.queryForMap("SELECT id, parent_ib_id, level, promo_code, status, plan_id FROM ib_node WHERE customer_id = ?", f.rina);
    long rinaIb = ((Number) node.get("id")).longValue();
    assertThat(((Number) node.get("level")).intValue()).isEqualTo(4);
    assertThat(node).containsEntry("status", "ACTIVE");
    // B5-9：对接销售默认取 IB 本人客户档案上的销售
    assertThat(jdbc.queryForObject("SELECT liaison_sales_id <=> (SELECT sales_id FROM customer WHERE id = ?) FROM ib_node WHERE customer_id = ?", Integer.class, f.rina, f.rina)).isEqualTo(1);
    assertThat(((Number) node.get("parent_ib_id")).longValue()).isEqualTo(w.c);
    assertThat(((Number) node.get("plan_id")).longValue()).isEqualTo(w.plan);
    assertThat((String) node.get("promo_code")).matches("IB[0-9A-F]{8}");
    LocalDateTime e = LocalDateTime.ofInstant(now, ZoneOffset.UTC).withNano(0);
    assertThat(jdbc.queryForObject("SELECT effective_from_mt5_utc FROM ib_parent_log WHERE ib_id = ?", LocalDateTime.class, rinaIb)).isEqualTo(e);
    assertThat(jdbc.queryForObject("SELECT effective_from_mt5_utc FROM ib_plan_binding WHERE ib_id = ? AND effective_to_mt5_utc IS NULL", LocalDateTime.class,
        rinaIb)).isEqualTo(e);
    Map<String, Object> cv = jdbc.queryForMap("SELECT id, version_no, status, plan_id, effective_from_mt5_utc FROM chain_quota_version WHERE bottom_ib_id = ?", rinaIb);
    assertThat(((Number) cv.get("version_no")).intValue()).isEqualTo(1);
    assertThat(cv).containsEntry("status", "ACTIVE").containsEntry("effective_from_mt5_utc", e);
    long v = ((Number) cv.get("id")).longValue();
    assertThat(jdbc.queryForList("SELECT ib_id FROM chain_quota_member WHERE chain_version_id = ? ORDER BY layer", Long.class, v))
        .containsExactly(w.a, w.b, w.c, rinaIb);
    assertThat(jdbc.queryForList("SELECT rate_per_lot FROM chain_quota WHERE chain_version_id = ? AND symbol = '' ORDER BY FIELD(ib_id, ?, ?, ?, ?)",
        BigDecimal.class, v, w.a, w.b, w.c, rinaIb)).usingElementComparator(BigDecimal::compareTo)
        .containsExactly(new BigDecimal("1.00"), new BigDecimal("3.00"), new BigDecimal("4.00"), new BigDecimal("2.00"));
    assertThat(jdbc.queryForMap("SELECT status, ib_id FROM ib_application WHERE order_no = ?", no)).containsEntry("status", "APPROVED");
    assertThat(jdbc.queryForList("SELECT status FROM review_scope WHERE order_no = ?", String.class, no)).allMatch("RELEASED"::equals);
    // 上级没变：Rina 的账号仍归 C、默认上级仍是 C
    assertThat(jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE id = ?", Long.class, f.rina)).isEqualTo(w.cCust);
    assertThat(jdbc.queryForList("SELECT ib_id FROM account_attr_log WHERE login = ? AND effective_to_mt5_utc IS NULL", Long.class, f.rinaLogin))
        .containsExactly(w.c);
    // E-22：Rina "你已成为 IB"、C "新下级"、张三站内信
    assertThat(jdbc.queryForList("SELECT title_zh FROM customer_notice WHERE customer_id = ? AND event = 'E-22'", String.class, f.rina))
        .containsExactly("你已成为 IB");
    assertThat(jdbc.queryForList("SELECT title_zh FROM customer_notice WHERE customer_id = ? AND event = 'E-22'", String.class, w.cCust))
        .containsExactly("新下级");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id = ? AND event_code = 'E-22' AND object_id = ?", Integer.class,
        f.zs.staffId(), no)).isEqualTo(1);
    // E-22 给上级 C 的信只给 Rina 的打码名，不带 Rina 的客户号（含后 6 位）（说明书 36 MG-6、C162；#141 审查）
    Map<String, Object> rina = jdbc.queryForMap("SELECT customer_no, name, email FROM customer WHERE id = ?", f.rina);
    String rinaNo = (String) rina.get("customer_no");
    String masked = MaskedName.of((String) rina.get("name"), (String) rina.get("email"));
    Map<String, Object> toC = jdbc.queryForMap("SELECT title_zh, title_en, body_zh, body_en FROM customer_notice WHERE customer_id = ? AND event = 'E-22'",
        w.cCust);
    assertThat((String) toC.get("body_zh")).isEqualTo("你有了新的下级 IB（" + masked + "）。");
    assertThat((String) toC.get("body_en")).isEqualTo("You have a new sub-IB (" + masked + ").");
    for (Object cell : toC.values()) {
      // 去掉空白、连字符再比：显示格式（CustomerNo.display，四位一组）和原样都算
      assertThat(((String) cell).replaceAll("[\\s\\-]", "")).as("E-22 给上级 IB 的信不带下级的客户号").doesNotContain(rinaNo)
          .doesNotContain(rinaNo.substring(rinaNo.length() - 6));
    }
    // 员工站内信照旧给完整客户号（MG-8）
    assertThat(jdbc.queryForObject("SELECT params_json FROM staff_notice WHERE recipient_staff_id = ? AND event_code = 'E-22' AND object_id = ?", String.class,
        f.zs.staffId(), no)).contains(CustomerNo.display(rinaNo));
    // 同一客户不能再发起
    assertThatThrownBy(() -> f.submit(f.rows("1.00", "3.00", "4.00", "2.00"))).isInstanceOf(BizException.class).extracting("code").isEqualTo("ALREADY_IB");

    // AC-07-18：Rina 自己的账号平仓 1.00 手 → 明细仍按以 C 为链底那条链
    var d = out(f.rinaLogin, now.plusSeconds(30), w.eur, 10_000);
    now = now.plusSeconds(600);
    clock.set(now);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(amounts(d.deal())).containsExactlyInAnyOrder(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
  }

  // ------------------------------------------------------------------ B5-10 IB 门户：名下客户、我每手拿多少

  @Test
  @DisplayName("B5-10 主路径（AC-36-03、AC-02-57、AC-07-57、AC-17-53）：Rina 成为 C 的下级 IB、Rina 名下客户 Gita 开 5100600 → C 的门户"
      + "\"名下客户\"看到 Rina（R**、r***@…、只写已认证，没有手机证件金额、没有组名）和经 R** 的 Gita；\"我每手拿多少\"这一格直属 6.00、经 R** 4.00，"
      + "看不到 A、B、Rina 各拿多少；Rina 佣金被冻结也不显示")
  void portalMainPath() {
    Front f = new Front();
    jdbc.update("UPDATE customer SET name = 'Rina Tan', email = ?, email_lc = ? WHERE id = ?",
        "rina" + f.rina + "@example.test", "rina" + f.rina + "@example.test", f.rina);
    String typeCode = "B510" + (next() % 100_000);
    jdbc.update("INSERT INTO mt_account_type (code, name_zh, name_en, mt_group, leverage_tiers, visible, sort, created_at) VALUES (?, '标准账户', 'Standard', ?, '100', 1, 0, ?)",
        typeCode, w.group, LocalDateTime.now());
    try {
      portalMainPathWith(f);
    } finally {
      // 账号类型表的种子要和模拟器对得上（AccountTypeDbTest），用完删掉
      jdbc.update("DELETE FROM mt_account_type WHERE code = ?", typeCode);
    }
  }

  void portalMainPathWith(Front f) {
    String no = f.submit(f.rows("1.00", "3.00", "4.00", "2.00"));
    now = now.plusSeconds(60);
    clock.set(now);
    f.claimAndApprove(no);
    long rinaIb = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, f.rina);
    long gita = newCustomer();
    jdbc.update("UPDATE customer SET parent_ib_id = ?, name = 'Gita' WHERE id = ?", f.rina, gita);
    fixture.account(next(), gita, rinaIb, w.group);
    long gitaLogin = jdbc.queryForObject("SELECT login FROM mt_account WHERE customer_id = ?", Long.class, gita);

    // 名下客户（C）
    Map<String, Object> list = portalCustomers.customers(w.cCust);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> items = (List<Map<String, Object>>) list.get("items");
    Map<String, Object> rina = items.stream().filter(r -> Long.valueOf(f.rinaLogin).equals(r.get("account"))).findFirst().orElseThrow();
    assertThat(rina).containsEntry("client", "R**").containsEntry("email", "r***@example.test").containsEntry("kyc", "VERIFIED")
        .containsEntry("source", "DIRECT").containsEntry("typeZh", "标准账户");
    assertThat(rina.get("via")).isNull();
    assertThat(rina.keySet()).doesNotContain("phone", "idNumber", "balance", "customerNo", "id", "frozen");
    Map<String, Object> g = items.stream().filter(r -> Long.valueOf(gitaLogin).equals(r.get("account"))).findFirst().orElseThrow();
    assertThat(g).containsEntry("client", "G**").containsEntry("kyc", "NOT_VERIFIED").containsEntry("source", "SUB").containsEntry("via", "R**");
    String body = list.toString();
    assertThat(body).doesNotContain("Rina Tan").doesNotContain("rina" + f.rina).doesNotContain(w.group)
        .doesNotContain(jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, f.rina));
    // A、B 的客户不在 C 这里
    assertThat(items).noneMatch(r -> r.get("account") != null && jdbc.queryForObject("SELECT COUNT(*) FROM account_attr_log WHERE login = ?"
        + " AND effective_to_mt5_utc IS NULL AND ib_id IN (?, ?)", Long.class, r.get("account"), w.a, w.b) > 0);

    // 我每手拿多少（C）：直属 = 以 C 为链底的链里 C 那格（外汇主要 6.00、GBP 6.25）；经 R** = 以 Rina 为链底的链里 C 那格（4.00、4.25）
    Map<String, Object> rates = portalRates.rates(w.cCust);
    assertThat((List<?>) rates.get("columns")).extracting(c -> ((Map<?, ?>) c).get("kind") + ":" + ((Map<?, ?>) c).get("via"))
        .containsExactly("DIRECT:null", "VIA:R**");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> rows = (List<Map<String, Object>>) rates.get("rows");
    Map<String, Object> forex = rows.stream().filter(r -> "Forex\\Major".equals(r.get("product"))).findFirst().orElseThrow();
    assertThat(forex.get("rates")).isEqualTo(List.of("6.00", "4.00"));
    assertThat(forex).containsEntry("typeZh", "标准账户");
    Map<String, Object> gbp = rows.stream().filter(r -> w.gbp.equals(r.get("product"))).findFirst().orElseThrow();
    assertThat(gbp.get("rates")).isEqualTo(List.of("6.25", "4.25"));
    // 只有 C 自己那一格：A 1.00、B 3.00、Rina 2.00 都不出现
    String rb = rates.toString();
    assertThat(rb).doesNotContain("1.00").doesNotContain("3.00").doesNotContain("2.00").doesNotContain("2.75").doesNotContain(w.group);

    // AC-17-53 / AC-07-57：Rina 的佣金被冻结（风控客户限制），C 这两页一个字都不变
    risk.add(new AdminContext(f.o1.staffId(), "R1", "r1@example.test", null, Set.of("FY-06"), "127.0.0.1", "hash", false, "ALL"),
        jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, f.rina), "COMMISSION_FREEZE", "疑似刷单，核查中", true);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM restriction WHERE customer_id = ? AND status = 'ACTIVE'", Long.class, f.rina)).as("Rina 的佣金确实冻结了").isPositive();
    assertThat(portalCustomers.customers(w.cCust).toString()).isEqualTo(body);
    assertThat(portalRates.rates(w.cCust).toString()).isEqualTo(rb);
  }

  // ------------------------------------------------------------------ 分支：邀请下级 IB

  /** 访客注册（门户注册流程原样走一遍；验证码直接取发出的那个，不经邮件） */
  long register(String tag, String promoCode, String token) {
    String email = "ib6i-" + tag.toLowerCase() + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + "@example.test";
    String code = tx(() -> codes.issue(email, EmailCodes.REGISTER, "127.0.0.1"));
    auth.register(new PortalAuth.Registration(email, code, "Abcd1234!xyz", "TH", tag + " Test", promoCode, token, null, null), "127.0.0.1");
    return jdbc.queryForObject("SELECT id FROM customer WHERE email_lc = ?", Long.class, email);
  }

  String inviteToken() {
    promos.codeFor(w.c);
    String token = promos.rememberInvite(invites.link(w.cCust).get("inviteCode").toString().toLowerCase(), "127.0.0.1").orElseThrow();
    return token;
  }

  @SuppressWarnings("unchecked")
  List<Map<String, Object>> inviteRows() {
    Paging.Page<Map<String, Object>> p = invites.invites(w.cCust, 50, null);
    return p.items();
  }

  Map<String, Object> appOf(long customerId) {
    return jdbc.queryForMap("SELECT order_no, source, status, inviter_ib_id, parent_ib_id, initiator_staff_id, plan_id FROM ib_application WHERE customer_id = ?",
        customerId);
  }

  @Test
  @SuppressWarnings("unchecked")
  @DisplayName("AC-07-03 AC-01-03 AC-07-12 AC-07-05：Dewi 用 C 的邀请链接注册 → C 的直属客户、来源 IB 邀请、自动生成申请单（系统发起、上级预填 C、待领取）、"
      + "C 的邀请记录多一行待审核（打码）；没认证不能通过；认证后 O1 填 A 1 / B 3 / C 5 / Dewi 1 通过 → 第 4 级、邀请记录变已成为下级 IB、C 收到新下级")
  void invite() {
    Front f = new Front();
    String token = inviteToken();
    long dewi = register("Dewi", null, token);
    assertThat(jdbc.queryForMap("SELECT parent_ib_id, ref_source FROM customer WHERE id = ?", dewi)).containsEntry("ref_source", "IB_INVITE");
    assertThat(jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE id = ?", Long.class, dewi)).isEqualTo(w.cCust);
    Map<String, Object> app = appOf(dewi);
    String no = (String) app.get("order_no");
    assertThat(app).containsEntry("source", "INVITE").containsEntry("status", "PENDING");
    assertThat(app.get("initiator_staff_id")).isNull();
    assertThat(((Number) app.get("inviter_ib_id")).longValue()).isEqualTo(w.c);
    assertThat(((Number) app.get("parent_ib_id")).longValue()).isEqualTo(w.c);
    assertThat(((Number) app.get("plan_id")).longValue()).isEqualTo(w.plan);
    assertThat(jdbc.queryForMap("SELECT status, initiator_type, initiator_id FROM approval WHERE approval_no = ?", no)).containsEntry("status", "PENDING")
        .containsEntry("initiator_type", "SYSTEM");
    assertThat(jdbc.queryForObject("SELECT actor_type FROM audit_log WHERE object_type = 'ib_application' AND object_id = ? AND action = '发起升级为 IB'",
        String.class, no)).isEqualTo("SYSTEM");
    // 运营（有 SP-08 的）收到 E-21
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id = ? AND event_code = 'E-21' AND object_id = ?", Integer.class,
        f.o1.staffId(), no)).isEqualTo(1);
    List<Map<String, Object>> rows = inviteRows();
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0)).containsEntry("status", "PENDING").containsOnlyKeys("invitee", "registeredAt", "status");
    assertThat((String) rows.get(0).get("invitee")).contains("*").doesNotContain("Dewi Test");
    // 注册时间到秒，不带毫秒（crm-regression-fix-b 🟡16）
    assertThat((String) rows.get(0).get("registeredAt")).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}");

    // AC-07-12：没认证 → 审批页"客户还没认证"、通过不了
    AdminContext o1 = ctx(f.o1, "ALL");
    assertThat((List<Object>) apply.detail(o1, no).get("blockers")).contains(Map.of("code", "NOT_VERIFIED"));
    long id = approvalId(no);
    tx(() -> center.claim(f.o1, id));
    assertThatThrownBy(() -> tx(() -> {
      center.approve(f.o1, id);
      return null;
    })).isInstanceOf(BizException.class);
    assertThat(appOf(dewi)).containsEntry("status", "PENDING");

    // 认证后：O1 填额度、通过
    jdbc.update("UPDATE customer SET kyc_verified_at = ? WHERE id = ?", LocalDateTime.ofInstant(now, ZoneOffset.UTC), dewi);
    assertThat((List<Object>) apply.detail(o1, no).get("blockers")).doesNotContain(Map.of("code", "NOT_VERIFIED"));
    int rev = ((Number) apply.detail(o1, no).get("rev")).intValue();
    apply.saveDraft(o1, no, new DraftReq(f.cNo(), null, f.rows("1.00", "3.00", "5.00", "1.00"), rev));
    now = now.plusSeconds(60);
    clock.set(now);
    tx(() -> {
      center.approve(f.o1, id);
      return null;
    });
    Map<String, Object> node = jdbc.queryForMap("SELECT parent_ib_id, level FROM ib_node WHERE customer_id = ?", dewi);
    assertThat(((Number) node.get("level")).intValue()).isEqualTo(4);
    assertThat(((Number) node.get("parent_ib_id")).longValue()).isEqualTo(w.c);
    assertThat(inviteRows().get(0)).containsEntry("status", "APPROVED");
    assertThat(jdbc.queryForList("SELECT title_zh FROM customer_notice WHERE customer_id = ? AND event = 'E-22'", String.class, w.cCust))
        .containsExactly("新下级");
  }

  @Test
  @DisplayName("AC-07-63：被邀请人的申请被驳回（原因\"不符合条件\"）→ C 的邀请记录变未通过、看不到原因；被邀请人不收到通知")
  void inviteRejected() {
    Front f = new Front();
    long eve = register("Eve", null, inviteToken());
    jdbc.update("UPDATE customer SET kyc_verified_at = ? WHERE id = ?", LocalDateTime.ofInstant(now, ZoneOffset.UTC), eve);
    String no = (String) appOf(eve).get("order_no");
    long id = approvalId(no);
    tx(() -> center.claim(f.o1, id));
    tx(() -> {
      center.reject(f.o1, id, "不符合条件");
      return null;
    });
    assertThat(appOf(eve)).containsEntry("status", "REJECTED");
    Map<String, Object> row = inviteRows().get(0);
    assertThat(row).containsEntry("status", "REJECTED").doesNotContainKey("reason").doesNotContainKey("rejectReason");
    assertThat(row.values()).noneMatch(v -> String.valueOf(v).contains("不符合条件"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event LIKE 'E-2%'", Integer.class, eve)).isZero();
  }

  @Test
  @DisplayName("AC-01-09：用 C 的邀请链接打开、推广码一栏改填 B 的码 → 默认上级 B、来源手填推广码；申请单照样生成、拟定上级仍是 C")
  void inviteWithTypedCode() {
    new Front();
    String token = inviteToken();
    String bCode = promos.codeFor(w.b);
    long bCust = jdbc.queryForObject("SELECT customer_id FROM ib_node WHERE id = ?", Long.class, w.b);
    long fay = register("Fay", bCode, token);
    assertThat(jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE id = ?", Long.class, fay)).isEqualTo(bCust);
    assertThat(jdbc.queryForObject("SELECT ref_source FROM customer WHERE id = ?", String.class, fay)).isEqualTo("PROMO_CODE");
    Map<String, Object> app = appOf(fay);
    assertThat(app).containsEntry("source", "INVITE");
    assertThat(((Number) app.get("parent_ib_id")).longValue()).isEqualTo(w.c);
  }

  @Test
  @DisplayName("邀请链接只能用邀请码：推广码当邀请码用无效（不落库），普通推广链接注册不生成申请单")
  void inviteCodeOnly() {
    new Front();
    String promo = promos.codeFor(w.c);
    assertThat(promos.rememberInvite(promo, "127.0.0.1")).isEmpty();
    String plain = promos.remember(promo, "127.0.0.1").orElseThrow();
    long gus = register("Gus", null, plain);
    assertThat(jdbc.queryForObject("SELECT ref_source FROM customer WHERE id = ?", String.class, gus)).isEqualTo("PROMO_LINK");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ib_application WHERE customer_id = ?", Integer.class, gus)).isZero();
  }

  @Test
  @DisplayName("AC-07-62 AC-33-05：O1 领取 IB 申请后到时限没处理 → 定时释放回待领取、经办人\"系统\"的审计，O2 能领")
  void claimReleased() {
    Front f = new Front();
    String no = f.submit(f.rows("1.00", "3.00", "4.00", "2.00"));
    long id = approvalId(no);
    tx(() -> center.claim(f.o1, id));
    // 时限 = crm.approval.claim-minutes（生产默认 30；这个用例类配成 1440，免得别的用例跑的时候被定时任务放掉），走到时限
    now = now.plus(Duration.ofMinutes(center.claimMinutes()));
    clock.set(now);
    center.releaseExpired();
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, id)).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND actor_type = 'SYSTEM' AND action = '释放'",
        Integer.class, String.valueOf(id))).isEqualTo(1);
    var o2 = staff("运营 O2", "SP-08");
    assertThat(tx(() -> center.claim(o2, id))).isTrue();
    assertThat(appOf(f.rina)).containsEntry("status", "PENDING");
  }
}
