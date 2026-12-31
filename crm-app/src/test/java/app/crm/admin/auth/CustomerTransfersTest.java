package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import app.crm.customer.api.Customers;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import tools.jackson.databind.JsonNode;

/**
 * B6-11c 客户档案"划转 / 互转"块（说明书 06-划转与互转-3 的 R-06-21～30、AC-06-65～67；原型 内部后台.html 客户档案第 5 个标签）。
 * 主流程：客服打开客户档案 → 划转 / 互转：默认近 30 天、新 → 旧，选"全部"看到更早的，统计跟着变；点单号看详情，互转带两张子单。
 * 权限两个方向（沿用 CustomerBlocksTest 写法）：7 个预置角色真登录，有 KH-17 的放行、没有的 403 FORBIDDEN 并记越权访问；
 * 数据范围：只能看范围内的客户，范围外 404 并记越权访问；别的客户的单号按不存在 404。
 */
class CustomerTransfersTest extends ApprovalTestSupport {
  @org.springframework.beans.factory.annotation.Autowired
  app.crm.funds.transfer.TransferService fundTransfers;
  @org.springframework.beans.factory.annotation.Autowired
  app.crm.funds.ledger.FundLedgerService fundLedger;

  static final List<String> PRESETS = List.of("sa", "cs", "op", "fn", "rk", "sl", "slm");

  @Autowired Customers customers;
  @Autowired app.crm.funds.transfer.CustomerTransfersService customerTransfers;
  @Autowired org.springframework.transaction.PlatformTransactionManager txm;

  final List<Long> fundTx = new ArrayList<>();

  @AfterEach
  void cleanOwn() {
    // 子单先删（parent_tx_id 指向父单）
    for (int i = fundTx.size() - 1; i >= 0; i--) jdbc.update("DELETE FROM fund_tx WHERE id = ?", fundTx.get(i));
  }

  long customer(Long salesId) {
    String email = "ct-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "TH", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    jdbc.update("UPDATE customer SET status = 'ACTIVE', sales_id = ? WHERE id = ?", salesId, id);
    return id;
  }

  LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC).withNano(0); // 应用的钟（测试里可拨）
  }

  long tx(long cid, String type, String status, Long login, Long toLogin, Long parent, Integer leg, String amount, LocalDateTime at) {
    String no = "CT" + System.nanoTime();
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, to_login, parent_tx_id, leg, amount, wallet_kind, created_at, updated_at)"
        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'MAIN', ?, ?)", no, type, status, cid, login, toLogin, parent, leg, new BigDecimal(amount), Timestamp.valueOf(at),
        Timestamp.valueOf(at));
    long id = jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, no);
    fundTx.add(id);
    return id;
  }

  /** 路径原样发（已编码的 %23 不再编码一次；浏览器里前端用 encodeURIComponent 拼出来就是这样） */
  MockHttpServletResponse rawUri(String path, Who by) throws Exception {
    return mvc.perform(get(java.net.URI.create(path)).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(by.c())).andReturn().getResponse();
  }

  MockHttpServletResponse raw(String path, Who by) throws Exception {
    return mvc.perform(get(path).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(by.c())).andReturn().getResponse();
  }

  boolean has(Who w, String perm) throws Exception {
    for (JsonNode p : getOk("/api/admin/me", w).get("perms")) if (perm.equals(p.asString())) return true;
    return false;
  }

  long denials(Who w) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", Long.class, w.id());
  }

  Who inRole(String scope, List<String> perms) throws Exception {
    Who sa = who("sa", "超管SA");
    long role = body(post("/api/admin/roles", sa, Map.of("name", "划转" + System.nanoTime() % 1_000_000, "dataScope", scope, "perms", perms,
        "reason", "测试", "confirm", true)).andExpect(MockMvcResultMatchers.status().isOk())).get("id").asLong();
    Staff t = staff("cs", "划转员工");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, t.id());
    return new Who(t, login(t, OFFICE_IP));
  }

  @Test
  @DisplayName("B6-11c 主流程（AC-06-65）：客服看这位客户的划转 / 互转——默认近 30 天 10 笔新→旧，选全部 11 笔、统计跟着变；子单不单独成行；点单号看详情，互转带两张子单；别的客户的单不混进来")
  void 客服看划转互转() throws Exception {
    Who cs = who("cs", "客服C");
    long c = customer(null);
    long other = customer(null);
    LocalDateTime now = now();
    List<Long> recent = new ArrayList<>();
    for (int i = 0; i < 9; i++) {
      recent.add(tx(c, i % 2 == 0 ? "WALLET_TO_MT5" : "MT5_TO_WALLET", i == 0 ? "MANUAL" : "DONE", 5100231L, null, null, null, "100.00", now.minusDays(i + 1)));
    }
    long parent = tx(c, "TRANSFER_PARENT", "PARTIAL", 5100288L, 5100231L, null, null, "150.00", now.minusHours(1));
    long leg1 = tx(c, "TRANSFER_CHILD", "DONE", 5100288L, null, parent, 1, "150.00", now.minusHours(1));
    long leg2 = tx(c, "TRANSFER_CHILD", "FAILED", null, 5100231L, parent, 2, "150.00", now.minusHours(1));
    long old = tx(c, "WALLET_TO_MT5", "DONE", 5100231L, null, null, null, "2000.00", now.minusDays(31));
    long theirs = tx(other, "WALLET_TO_MT5", "DONE", 5100999L, null, null, null, "7.00", now.minusMinutes(5));

    JsonNode p = getOk("/api/admin/customers/" + c + "/transfers?size=20", cs);
    assertThat(p.get("total").asLong()).as("默认近 30 天：9 笔划转 + 1 张互转父单，子单、31 天前的不算").isEqualTo(10);
    assertThat(p.get("items").get(0).get("id").asLong()).as("新的在前").isEqualTo(parent);
    List<Long> ids = new ArrayList<>();
    for (JsonNode it : p.get("items")) ids.add(it.get("id").asLong());
    assertThat(ids).doesNotContain(leg1, leg2, old, theirs);
    assertThat(p.get("stats").get("count").asLong()).isEqualTo(10);
    assertThat(p.get("stats").get("amount").decimalValue()).isEqualByComparingTo("1050.00");
    assertThat(p.get("stats").get("running").asLong()).as("处理中 / 状态不明：一笔待人工").isEqualTo(1);
    assertThat(p.get("stats").get("failed").asLong()).as("失败 / 部分完成：互转部分完成").isEqualTo(1);
    assertThat(p.get("items").get(0).get("at").asString()).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}");

    JsonNode all = getOk("/api/admin/customers/" + c + "/transfers?size=10&span=all", cs);
    assertThat(all.get("total").asLong()).as("全部时间 11 笔").isEqualTo(11);
    assertThat(all.get("items")).hasSize(10);
    assertThat(all.get("stats").get("count").asLong()).isEqualTo(11);
    JsonNode page2 = getOk("/api/admin/customers/" + c + "/transfers?size=10&span=all&after=" + all.get("next").asString(), cs);
    assertThat(page2.get("items")).hasSize(1);
    assertThat(page2.get("items").get(0).get("id").asLong()).as("最早那笔在第二页").isEqualTo(old);

    JsonNode d = getOk("/api/admin/customers/" + c + "/transfers/" + parent, cs);
    assertThat(d.get("status").asString()).isEqualTo("PARTIAL");
    assertThat(d.get("children")).hasSize(2);
    assertThat(d.get("children").get(0).get("id").asLong()).isEqualTo(leg1);
    assertThat(d.get("children").get(1).get("status").asString()).isEqualTo("FAILED");
    assertThat(getOk("/api/admin/customers/" + c + "/transfers/" + recent.get(0), cs).get("status").asString()).isEqualTo("MANUAL");
    long d0 = denials(cs);
    assertThat(raw("/api/admin/customers/" + c + "/transfers/" + theirs, cs).getStatus()).as("别的客户的单号按不存在").isEqualTo(404);
    assertThat(raw("/api/admin/customers/" + c + "/transfers/" + leg1, cs).getStatus()).as("子单不单独看（在父单详情里）").isEqualTo(404);
    assertThat(denials(cs)).as("客户在范围内：单号不存在不算越权").isEqualTo(d0);

    // crm-a-batch#2（遗留资金 B6-11c ①）：类型、状态筛选，关键字按单号、子单号、MT5 登录号；统计跟着筛
    String base = "/api/admin/customers/" + c + "/transfers?size=50&span=all";
    JsonNode byType = getOk(base + "&type=TRANSFER_PARENT", cs);
    assertThat(byType.get("total").asLong()).as("只看互转").isEqualTo(1);
    assertThat(byType.get("stats").get("running").asLong()).as("处理中也按类型筛：互转里没有").isZero();
    JsonNode byStatus = getOk(base + "&status=MANUAL", cs);
    assertThat(byStatus.get("total").asLong()).isEqualTo(1);
    assertThat(byStatus.get("items").get(0).get("id").asLong()).isEqualTo(recent.get(0));
    String leg1No = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, leg1);
    String parentNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, parent);
    for (String k : List.of(parentNo, parentNo.toLowerCase(java.util.Locale.ROOT), leg1No, "5100288")) {
      JsonNode hit = getOk(base + "&q=" + k, cs);
      assertThat(hit.get("total").asLong()).as("关键字 %s 找到互转父单", k).isEqualTo(1);
      assertThat(hit.get("items").get(0).get("id").asLong()).isEqualTo(parent);
      assertThat(hit.get("stats").get("count").asLong()).isEqualTo(1);
    }
    AdminContext kh0 = new AdminContext(cs.id(), "客服C", "cs@example.test", "cs", java.util.Set.of("KH-17", "KH-15"), OFFICE_IP, "h", false, "ALL");
    assertThat(customerTransfers.list(kh0, c, 10, null, "all", null, null, null, null, " CRM#" + leg1No + " ").total()).as("MT5 备注的写法 CRM#单号 也认").isEqualTo(1);
    AdminContext noKh15 = new AdminContext(cs.id(), "客服C", "cs@example.test", "cs", java.util.Set.of("KH-17"), OFFICE_IP, "h", false, "ALL");
    assertThat(customerTransfers.list(noKh15, c, 10, null, "all", null, null, null, null, "5100288").total()).as("没有 KH-15 不按登录号搜").isZero();
    assertThat(getOk(base + "&q=5100231", cs).get("total").asLong()).as("登录号整号：9 笔划转 + 31 天前那笔 + 互转（转入）").isEqualTo(11);
    assertThat(getOk(base + "&q=510023", cs).get("total").asLong()).as("登录号不做部分匹配").isZero();
    long d1 = denials(cs);
    assertThat(raw(base + "&type=TRANSFER_CHILD", cs).getStatus()).as("子单不单独列，类型不认").isEqualTo(400);
    assertThat(raw(base + "&status=NOPE", cs).getStatus()).isEqualTo(400);
    assertThat(denials(cs)).as("参数不对不记越权").isEqualTo(d1);
    assertThat(raw("/api/admin/customers/" + c + "/transfers?size=10", cs).getStatus()).as("每页 10").isEqualTo(200);
    assertThat(raw("/api/admin/customers/" + c + "/transfers?size=50", cs).getStatus()).as("每页 50").isEqualTo(200);

    // ② 按单号看详情（网址带单号）：子单号打开父单；别的客户的单号 404
    assertThat(getOk("/api/admin/customers/" + c + "/transfers/no/" + leg1No, cs).get("id").asLong()).isEqualTo(parent);
    assertThat(getOk("/api/admin/customers/" + c + "/transfers/no/" + parentNo.toLowerCase(java.util.Locale.ROOT), cs).get("id").asLong()).isEqualTo(parent);
    String theirNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, theirs);
    long d2 = denials(cs);
    assertThat(raw("/api/admin/customers/" + c + "/transfers/no/" + theirNo, cs).getStatus()).isEqualTo(404);
    assertThat(raw("/api/admin/customers/" + c + "/transfers/no/NOPE", cs).getStatus()).isEqualTo(404);
    assertThat(denials(cs)).as("范围内别的客户的单号、不存在的单号：只 404 不记越权").isEqualTo(d2);
    // #294 审查 🟡5（crm-a-batch#2#5）：按单号看详情和列表关键字同一口径，认 CRM#单号、#单号（不分大小写、前后空白）
    for (String k : List.of("CRM%23" + leg1No, "crm%23" + parentNo, "%23" + parentNo, "%20CRM%23%20" + leg1No + "%20")) {
      MockHttpServletResponse r = rawUri("/api/admin/customers/" + c + "/transfers/no/" + k, cs);
      assertThat(r.getStatus()).as("按单号 %s 看详情", k).isEqualTo(200);
      assertThat(AdminTestSupport.JSON.readTree(r.getContentAsString()).get("id").asLong()).isEqualTo(parent);
    }
    assertThat(customerTransfers.detailByNo(kh0, c, " CRM#" + leg1No + " ").get("id")).as("服务层同样认").isEqualTo(parent);
    long d3 = denials(cs);
    assertThat(rawUri("/api/admin/customers/" + c + "/transfers/no/CRM%23" + theirNo, cs).getStatus()).as("去掉前缀后是别的客户的单：照样 404").isEqualTo(404);
    assertThat(rawUri("/api/admin/customers/" + c + "/transfers/no/CRM%23", cs).getStatus()).as("只有前缀没有单号：404").isEqualTo(404);
    assertThat(denials(cs)).isEqualTo(d3);
    // ② 人工处理人和原因：读审计里最近一次标完成 / 标失败（后一次为准），原因里的地址打码
    jdbc.update("INSERT INTO audit_log (actor_type, actor_id, actor_name, at_utc, category, object_type, object_id, action, reason, high_risk)"
        + " VALUES ('STAFF', ?, '财务甲', ?, '资金', 'fund_tx', ?, '资金单标完成', '先标完成', 1)", cs.id(), Timestamp.valueOf(now.minusMinutes(9)), String.valueOf(recent.get(0)));
    jdbc.update("INSERT INTO audit_log (actor_type, actor_id, actor_name, at_utc, category, object_type, object_id, action, reason, high_risk)"
        + " VALUES ('STAFF', ?, '财务乙', ?, '资金', 'fund_tx', ?, '资金单标失败', 'MT5 查无此单 0x52908400098527886E0F7030069857D2E4169EE7', 1)", cs.id(),
        Timestamp.valueOf(now.minusMinutes(2)), String.valueOf(recent.get(0)));
    JsonNode man = getOk("/api/admin/customers/" + c + "/transfers/" + recent.get(0), cs).get("manual");
    assertThat(man.get("actorName").asString()).isEqualTo("财务乙");
    assertThat(man.get("action").asString()).isEqualTo("FAILED");
    assertThat(man.get("reason").asString()).isEqualTo("MT5 查无此单 0x5290…9EE7");
    assertThat(getOk("/api/admin/customers/" + c + "/transfers/" + recent.get(1), cs).get("manual").isNull()).as("没人工处理过：null").isTrue();
    jdbc.update("INSERT INTO audit_log (actor_type, actor_id, actor_name, at_utc, category, object_type, object_id, action, reason, high_risk)"
        + " VALUES ('STAFF', ?, '财务丙', ?, '资金', 'fund_tx', ?, '资金单标失败', '第二段标失败', 1)", cs.id(), Timestamp.valueOf(now.minusMinutes(1)), String.valueOf(leg2));
    assertThat(getOk("/api/admin/customers/" + c + "/transfers/" + parent, cs).get("children").get(1).get("manual").get("actorName").asString())
        .as("互转的人工处理在子单上").isEqualTo("财务丙");
    // ⑦ 悬停看本地时间：给 UTC 时刻
    assertThat(p.get("items").get(0).get("atUtc").asString()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z");

    // ③ 资金管理按单号找（跳过来按单号搜好）：父单号、子单号都列出父单和两张子单；不按时间段筛；没有这个单号一条都不列
    AdminContext zj = new AdminContext(cs.id(), "客服C", "cs@example.test", "fn", java.util.Set.of("ZJ-01"), OFFICE_IP, "h", false, "ALL");
    for (String k : List.of(parentNo, "crm#" + leg1No.toLowerCase(java.util.Locale.ROOT))) {
      List<Long> got = new ArrayList<>();
      for (Map<String, Object> m : fundTransfers.list(zj, 20, null, "30d", null, null, k).items()) got.add(((Number) m.get("id")).longValue());
      assertThat(got).as("按 %s 找", k).containsExactlyInAnyOrder(parent, leg1, leg2);
    }
    String oldNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, old);
    assertThat(fundTransfers.list(zj, 20, null, "30d", null, null, oldNo).items()).as("31 天前的单也找得到").hasSize(1);
    assertThat(fundTransfers.list(zj, 20, null, null, null, null, "NOPE").total()).isZero();

    // ⑥ 互转"部分完成·已归还欠款"的欠款金额从钱包流水取（流水只增删不掉：在事务里造、看完回滚）
    new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(st -> {
      jdbc.update("UPDATE fund_tx SET status = 'PARTIAL_DEBT_REPAID' WHERE id = ?", parent);
      // 钱包没建过就在这个事务里建（一起回滚）
      jdbc.update("INSERT IGNORE INTO wallet (customer_id, kind, balance, frozen, debt, version, created_at, updated_at) VALUES (?, 'MAIN', 0, 0, 0, 0, ?, ?)",
          c, Timestamp.valueOf(now), Timestamp.valueOf(now));
      Long wallet = jdbc.queryForObject("SELECT id FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", Long.class, c);
      jdbc.update("INSERT INTO wallet_ledger (wallet_id, fund_tx_id, kind, before_balance, delta, after_balance, before_frozen, after_frozen, before_debt, after_debt, at_utc)"
          + " VALUES (?, ?, 'CREDIT', 0, 150, 150, 0, 0, 40, 40, ?), (?, ?, 'REPAY', 150, -40, 110, 0, 0, 40, 0, ?), (?, ?, 'REPAY', 0, 0, 0, 0, 0, 9, 0, ?)",
          wallet, leg1, Timestamp.valueOf(now), wallet, leg1, Timestamp.valueOf(now), wallet, leg2, Timestamp.valueOf(now));
      AdminContext kh = new AdminContext(cs.id(), "客服C", "cs@example.test", "cs", java.util.Set.of("KH-17", "KH-15"), OFFICE_IP, "h", false, "ALL");
      assertThat((BigDecimal) customerTransfers.detail(kh, c, parent).get("debtRepaid")).as("只算第 1 段子单的流水").isEqualByComparingTo("40.00");
      Map<String, Object> row = customerTransfers.list(kh, c, 10, null, "all", null, null, "TRANSFER_PARENT", null, null).items().get(0);
      assertThat((BigDecimal) row.get("debtRepaid")).isEqualByComparingTo("40.00");
      assertThat(customerTransfers.detail(kh, c, recent.get(1))).as("别的状态不放").doesNotContainKey("debtRepaid");
      // #294 审查 🟡6（crm-a-batch#2#5）：一页一次批量查，几张"部分完成·已归还欠款"的父单各算各的；没有流水的是 0
      long p2 = tx(c, "TRANSFER_PARENT", "PARTIAL_DEBT_REPAID", 5100288L, 5100231L, null, null, "80.00", now.minusMinutes(30));
      long p2leg1 = tx(c, "TRANSFER_CHILD", "DONE", 5100288L, null, p2, 1, "80.00", now.minusMinutes(30));
      long p3 = tx(c, "TRANSFER_PARENT", "PARTIAL_DEBT_REPAID", 5100288L, 5100231L, null, null, "60.00", now.minusMinutes(20));
      tx(c, "TRANSFER_CHILD", "DONE", 5100288L, null, p3, 1, "60.00", now.minusMinutes(20));
      jdbc.update("INSERT INTO wallet_ledger (wallet_id, fund_tx_id, kind, before_balance, delta, after_balance, before_frozen, after_frozen, before_debt, after_debt, at_utc)"
          + " VALUES (?, ?, 'REPAY', 80, -12.5, 67.5, 0, 0, 12.5, 0, ?), (?, ?, 'REPAY', 0, 0, 0, 0, 0, 3, 1, ?)",
          wallet, p2leg1, Timestamp.valueOf(now), wallet, p2leg1, Timestamp.valueOf(now));
      Map<Long, BigDecimal> got = new java.util.HashMap<>();
      for (Map<String, Object> m : customerTransfers.list(kh, c, 10, null, "all", null, null, "TRANSFER_PARENT", null, null).items()) {
        got.put(((Number) m.get("id")).longValue(), (BigDecimal) m.get("debtRepaid"));
      }
      assertThat(got).hasSize(3);
      assertThat(got.get(parent)).isEqualByComparingTo("40.00");
      assertThat(got.get(p2)).as("12.5 + 2").isEqualByComparingTo("14.50");
      assertThat(got.get(p3)).as("没有流水记 0").isEqualByComparingTo("0");
      assertThat((BigDecimal) customerTransfers.detail(kh, c, p2).get("debtRepaid")).as("详情和列表同一个数").isEqualByComparingTo("14.50");
      st.setRollbackOnly();
    });
  }

  @Test
  @DisplayName("B6-11c 两个方向（AC-06-66）：7 个预置角色真登录——有 KH-17 的放行，没有的（运营、销售主管）403 FORBIDDEN 并记越权访问")
  void 预置角色两个方向() throws Exception {
    long c = customer(null);
    long t = tx(c, "WALLET_TO_MT5", "DONE", 5100231L, null, null, null, "10.00", now().minusHours(2));
    List<String> bad = new ArrayList<>();
    Map<String, Who> by = new HashMap<>();
    for (String role : PRESETS) {
      Who w = who(role, "划转" + role); // 每个角色只登录一次（同一 IP 登录有频率限制）
      by.put(role, w);
      boolean allowed = has(w, "KH-17");
      boolean all = "sa".equals(role) || "ALL".equals(jdbc.queryForObject("SELECT data_scope FROM role WHERE code = ?", String.class, role));
      for (String path : List.of("/api/admin/customers/" + c + "/transfers?size=20", "/api/admin/customers/" + c + "/transfers/" + t)) {
        long before = denials(w);
        MockHttpServletResponse r = raw(path, w);
        String where = role + " " + path;
        if (allowed) {
          // 没有销售的客户：范围不是全部的按不在范围 404
          if (r.getStatus() != (all ? 200 : 404)) bad.add(where + "：该放行，实际 " + r.getStatus());
        } else if (r.getStatus() != 403) bad.add(where + "：该拒（403），实际 " + r.getStatus());
        else if (!"FORBIDDEN".equals(JSON.readTree(r.getContentAsString()).path("code").asString())) bad.add(where + "：错误码不是 FORBIDDEN");
        else if (r.getContentAsString().contains("items")) bad.add(where + "：403 还带了列表");
        else if (denials(w) != before + 1) bad.add(where + "：没记越权访问");
      }
    }
    assertThat(bad).isEmpty();
    // 钉住说明书 31 / 06-3 R-06-22：KH-17 客服、财务、风控、销售（名下）有；运营、销售主管没有
    for (String role : List.of("cs", "fn", "rk", "sl")) assertThat(has(by.get(role), "KH-17")).as(role + " 有 KH-17").isTrue();
    for (String role : List.of("op", "slm")) assertThat(has(by.get(role), "KH-17")).as(role + " 没有 KH-17").isFalse();
  }

  @Test
  @DisplayName("B6-11c 数据范围（AC-06-67）：名下范围的自建角色（KH-17）看名下客户 200，看别人的客户列表、详情都 404 并记越权访问，和不存在的客户号一样")
  void 数据范围() throws Exception {
    Who mine = inRole("OWN", List.of("KH-01", "KH-17"));
    long own = customer(mine.id());
    long theirs = customer(null);
    long t = tx(theirs, "WALLET_TO_MT5", "DONE", 5100777L, null, null, null, "33.00", now().minusHours(1));
    tx(own, "MT5_TO_WALLET", "DONE", 5100666L, null, null, null, "44.00", now().minusHours(1));
    assertThat(getOk("/api/admin/customers/" + own + "/transfers?size=20", mine).get("total").asLong()).isEqualTo(1);
    for (String path : List.of("/api/admin/customers/" + theirs + "/transfers?size=20", "/api/admin/customers/" + theirs + "/transfers/" + t)) {
      long before = denials(mine);
      MockHttpServletResponse r = raw(path, mine);
      assertThat(r.getStatus()).as(path + " 范围外 404").isEqualTo(404);
      assertThat(JSON.readTree(r.getContentAsString()).path("code").asString()).isEqualTo("CUSTOMER_NOT_FOUND");
      assertThat(r.getContentAsString()).doesNotContain("5100777");
      assertThat(denials(mine)).as(path + " 记越权访问").isEqualTo(before + 1);
    }
    long n0 = denials(mine);
    MockHttpServletResponse none = raw("/api/admin/customers/9000000000/transfers?size=20", mine);
    assertThat(none.getStatus()).as("不存在的客户号也是 404").isEqualTo(404);
    assertThat(denials(mine)).as("不存在的客户不记越权").isEqualTo(n0);
    assertThat(JSON.readTree(none.getContentAsString()).path("code").asString()).isEqualTo("CUSTOMER_NOT_FOUND");
  }

  @Test
  @DisplayName("B6-11c #148 审查 🟡2：默认近 30 天不藏更早的没结束的单——45 天前待人工、400 天前状态不明：默认 olderOpen 2、处理中统计不跟时间段走；选全部都能看到（不限 12 个月），已完成的 400 天前的仍不进")
  void 更早的处理中单() throws Exception {
    Who cs = who("cs", "客服更早");
    long c = customer(null);
    LocalDateTime now = now();
    long recent = tx(c, "WALLET_TO_MT5", "DONE", 5100231L, null, null, null, "10.00", now.minusDays(1));
    long manual = tx(c, "WALLET_TO_MT5", "MANUAL", 5100231L, null, null, null, "20.00", now.minusDays(45));
    long unknown = tx(c, "MT5_TO_WALLET", "UNKNOWN", 5100231L, null, null, null, "30.00", now.minusDays(400));
    long oldDone = tx(c, "MT5_TO_WALLET", "DONE", 5100231L, null, null, null, "40.00", now.minusDays(400));
    JsonNode p = getOk("/api/admin/customers/" + c + "/transfers?size=20&span=30d", cs);
    assertThat(p.get("total").asLong()).isEqualTo(1);
    assertThat(p.get("stats").get("olderOpen").asLong()).as("早于近 30 天、没结束的").isEqualTo(2);
    assertThat(p.get("stats").get("running").asLong()).as("处理中统计不跟时间段走").isEqualTo(2);
    JsonNode all = getOk("/api/admin/customers/" + c + "/transfers?size=20&span=all", cs);
    List<Long> ids = new ArrayList<>();
    for (JsonNode it : all.get("items")) ids.add(it.get("id").asLong());
    assertThat(ids).as("全部：没结束的不限 12 个月").containsExactly(recent, manual, unknown).doesNotContain(oldDone);
    assertThat(all.get("stats").get("olderOpen").asLong()).isZero();
  }

  @Test
  @DisplayName("B6-11c #148 审查 🟡1：没有 KH-15（看客户的交易账号）的自建角色看不到 MT5 登录号（列表、详情、子单都是 null），有 KH-15 的看得到")
  void 没有KH15不回登录号() throws Exception {
    Who no15 = inRole("ALL", List.of("KH-01", "KH-17"));
    Who with15 = inRole("ALL", List.of("KH-01", "KH-17", "KH-15"));
    long c = customer(null);
    long parent = tx(c, "TRANSFER_PARENT", "DONE", 5100288L, 5100231L, null, null, "15.00", now().minusHours(1));
    tx(c, "TRANSFER_CHILD", "DONE", 5100288L, null, parent, 1, "15.00", now().minusHours(1));
    String list = "/api/admin/customers/" + c + "/transfers?size=20";
    String det = "/api/admin/customers/" + c + "/transfers/" + parent;
    assertThat(raw(list, no15).getContentAsString()).doesNotContain("5100288").doesNotContain("5100231");
    assertThat(raw(det, no15).getContentAsString()).doesNotContain("5100288").doesNotContain("5100231");
    assertThat(getOk(det, no15).get("children").get(0).get("login").isNull()).isTrue();
    assertThat(getOk(list, with15).get("items").get(0).get("login").asLong()).isEqualTo(5100288L);
    assertThat(getOk(det, with15).get("children").get(0).get("login").asLong()).isEqualTo(5100288L);
  }

  @Test
  @DisplayName("B6-11c #148 审查 🟡3：名下员工用名下客户号 + 范围外客户的单号查详情：仍 404（和不存在一样），但记一条越权访问；范围内别的客户的单号只 404 不记")
  void 范围外单号记越权() throws Exception {
    Who mine = inRole("OWN", List.of("KH-01", "KH-17"));
    long own = customer(mine.id());
    long own2 = customer(mine.id());
    long theirs = customer(null);
    long t = tx(theirs, "WALLET_TO_MT5", "DONE", 5100777L, null, null, null, "33.00", now().minusHours(1));
    long t2 = tx(own2, "WALLET_TO_MT5", "DONE", 5100778L, null, null, null, "34.00", now().minusHours(1));
    long before = denials(mine);
    MockHttpServletResponse r = raw("/api/admin/customers/" + own + "/transfers/" + t, mine);
    assertThat(r.getStatus()).isEqualTo(404);
    assertThat(r.getContentAsString()).doesNotContain("5100777");
    assertThat(denials(mine)).as("范围外的单号记越权").isEqualTo(before + 1);
    long before2 = denials(mine);
    assertThat(raw("/api/admin/customers/" + own + "/transfers/" + t2, mine).getStatus()).isEqualTo(404);
    assertThat(denials(mine)).as("范围内别的客户的单号不算越权").isEqualTo(before2);
  }

  @Test
  @DisplayName("B6-11c #148 审查 🟡5：人工处理原因里的钱包地址按 LB-11 只留前 6 后 4（0x 和 T 开头都打码），别的字原样；资金管理划转详情、全部流水详情同样打码（crm-scope-fix#1）")
  void 原因里的地址打码() throws Exception {
    Who cs = who("cs", "客服打码");
    long c = customer(null);
    long id = tx(c, "WALLET_TO_MT5", "FAILED_VOID", 5100231L, null, null, null, "10.00", now().minusHours(1));
    jdbc.update("UPDATE fund_tx SET reason = ? WHERE id = ?", "客户说钱到了 0x52908400098527886E0F7030069857D2E4169EE7，另一个 TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu 也查过", id);
    String reason = getOk("/api/admin/customers/" + c + "/transfers/" + id, cs).get("reason").asString();
    assertThat(reason).isEqualTo("客户说钱到了 0x5290…9EE7，另一个 TPL3gG…Wcxu 也查过");
    // crm-scope-fix#1：资金管理的划转详情、全部流水详情里同一条原因也打码（ZJ-01、全部范围；直接调服务，不再建员工：本类留下的员工行数已登记在 LeftoverRowsBaseline，不能再多）
    AdminContext zj = new AdminContext(cs.id(), "客服打码", "cs@example.test", "fn", java.util.Set.of("ZJ-01"), OFFICE_IP, "h", false, "ALL");
    assertThat(fundTransfers.detail(zj, id).get("reason")).isEqualTo("客户说钱到了 0x5290…9EE7，另一个 TPL3gG…Wcxu 也查过");
    assertThat(fundLedger.detail(zj, id).get("reason")).isEqualTo("客户说钱到了 0x5290…9EE7，另一个 TPL3gG…Wcxu 也查过");
  }
}
