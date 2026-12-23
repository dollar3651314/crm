package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.common.web.Paging;
import app.crm.recon.internal.ReconDiffService;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 第 6 批 B6-9 列表默认近 30 天（说明书 35 LB-2、AC-35-06）L3 起各列表的后端时间段：带 span / from / to 才筛（"前端显式发"约定），不带不筛；
 * 规则同 {@code FundsListRangeDbTest}（第 30 天服务器日 0 点含、前一毫秒不含；全部 = 最近 12 个月；自定义按服务器日；超 12 个月 400；stats 回起止）。
 * 继承 {@link AdminTestSupport}，和它共用一套 Spring 上下文（不另起上下文、不另写令牌文件，见问题索引"每个测试类一套上下文把连接用光"）；
 * 时钟固定在 {@link AdminTestSupport#T0}。每个用例新建一个"只看名下"的员工和名下客户，只数自己的行；
 * 数据范围用"只看名下"，这样数据范围的参数和时间段的参数一起进 SQL（参数顺序错了就查不到或报错）。
 */
class ListRangeDbTest extends AdminTestSupport {
  @Autowired ReconDiffService recon;
  @Autowired ApprovalAdminService approvals;
  @Autowired app.crm.rebate.internal.CommissionQuery commissions;
  @Autowired app.crm.rebate.internal.SettlementQuery settlements;
  @Autowired app.crm.ib.internal.IbListService ibList;
  @Autowired app.crm.rebate.internal.CommissionWithdrawalService commissionWithdrawals;
  @Autowired app.crm.ib.internal.IbApplyService ibApply;
  @Autowired app.crm.mtsync.web.AdminMtController mt;
  @Autowired StaffService staffService;
  @Autowired app.crm.risk.internal.RiskRestrictionService restrictions;

  AdminContext ctx;
  long staffId;
  long customerId;
  LocalDate today;
  LocalDateTime start30;
  LocalDateTime now;
  String tag;

  @BeforeEach
  void setUpOwn() {
    tag = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    jdbc.update("INSERT INTO role (name, data_scope, builtin, status, version, created_at) VALUES (?, 'OWN', 0, 'ACTIVE', 0, ?)", "b69r-" + tag, LocalDateTime.now());
    long role = jdbc.queryForObject("SELECT id FROM role WHERE name=?", Long.class, "b69r-" + tag);
    String email = "b69r-" + tag + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) VALUES (?,?,?,?,'ACTIVE','x',?)",
        email, email, "b69r", role, LocalDateTime.now());
    staffId = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc=?", Long.class, email);
    customerId = customer(staffId, LocalDateTime.now());
    ctx = new AdminContext(staffId, "b69r", email, null, Set.of("ZJ-09", "ZJ-06"), "127.0.0.1", "hash", false, "OWN");
    now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    today = ServerTime.serverDay(clock.instant());
    start30 = LocalDateTime.ofInstant(ServerTime.dayStartUtc(today.minusDays(29)), ZoneOffset.UTC);
  }

  long customer(Long sales, LocalDateTime createdAt) {
    String no = "R69" + UUID.randomUUID().toString().replace("-", "").substring(0, 9).toUpperCase();
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', ?, '自然流量', ?, ?)", no, no + "@example.test", no.toLowerCase() + "@example.test", no, sales, createdAt, createdAt);
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no=?", Long.class, no);
  }

  /** 第 30 天服务器日 0 点（含）、前一毫秒（不含）、5 天前、100 天前、400 天前（12 个月外） */
  List<LocalDateTime> times() {
    return List.of(now.minusDays(5), start30, start30.minusNanos(1_000_000), now.minusDays(100), now.minusDays(400));
  }

  interface Lister {
    Paging.Page<Map<String, Object>> list(String span, String from, String to);
  }

  /** 同一套断言（times() 造的 5 行）：30d 2 行、不带参数 5 行、全部 4 行、自定义 100 天前那一天 1 行、超 12 个月 400、stats 回起止 */
  void check(String what, Lister l) {
    check(what, l, 4);
  }

  /** all：选"全部"时几行（一般 = 最近 12 个月的 4 行；"我的待办"的"全部"真不限时间，5 行） */
  void check(String what, Lister l, int all) {
    var d30 = l.list("30d", null, null);
    assertThat(d30.total()).as(what + "：近 30 天").isEqualTo(2);
    assertThat(d30.items()).hasSize(2);
    assertThat(d30.stats()).as(what).containsEntry("from", today.minusDays(29).toString()).containsEntry("to", today.toString());
    var none = l.list(null, null, null);
    assertThat(none.total()).as(what + "：不带时间参数不筛").isEqualTo(5);
    assertThat(none.stats()).as(what).doesNotContainKeys("from", "to");
    assertThat(l.list("all", null, null).total()).as(what + "：全部" + (all == 5 ? "（真不限时间）" : " = 最近 12 个月")).isEqualTo(all);
    String day100 = ServerTime.serverDay(now.minusDays(100).toInstant(ZoneOffset.UTC)).toString();
    assertThat(l.list(null, day100, day100).total()).as(what + "：自定义一天").isEqualTo(1);
    assertThatThrownBy(() -> l.list(null, today.minusMonths(12).minusDays(1).toString(), today.toString()))
        .as(what).isInstanceOf(BizException.class).extracting("code").isEqualTo("RANGE_TOO_LONG");
    assertThatThrownBy(() -> l.list("90d", null, null)).as(what).isInstanceOf(BizException.class).extracting("code").isEqualTo("BAD_RANGE");
  }

  // ---------------------------------------------------------------- L3 对账差异

  void diff(LocalDateTime foundAt, String status) {
    jdbc.update("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, crm_amount, status, found_at_utc, last_seen_at_utc)"
        + " VALUES (?, 'MT5', 'MT5_MISSING', ?, ?, 1.00, ?, ?, ?)", ServerTime.serverDay(foundAt.toInstant(ZoneOffset.UTC)), "b69-" + UUID.randomUUID(),
        customerId, status, foundAt, foundAt);
  }

  @Test
  @DisplayName("B6-9 LB-2（AC-35-06 L3）对账差异按发现时间筛：span=30d 含第 30 天服务器日 0 点、不含前一毫秒；不带时间参数不筛；全部 = 12 个月；自定义；超 12 个月 400；"
      + "统计卡跟着时间段；和状态、关键字（客户号）筛选一起用；对账日 day 和时间段一起给 400")
  void reconDiffs() {
    times().forEach(t -> diff(t, "OPEN"));
    check("对账差异", (s, f, t) -> recon.list(ctx, 20, null, null, null, null, s, f, t, null, null));
    var d30 = recon.list(ctx, 20, null, null, null, null, "30d", null, null, null, null);
    assertThat(d30.stats()).as("统计卡跟着时间段").containsEntry("diffs", 2L).containsEntry("open", 2L);
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id=?", String.class, customerId);
    // 数据范围（名下）+ 时间段 + 状态 + 关键字：四组参数一起进 SQL
    assertThat(recon.list(ctx, 20, null, "OPEN", "MT5", "MT5_MISSING", "30d", null, null, no, null).total()).isEqualTo(2);
    assertThat(recon.list(ctx, 20, null, "DONE", null, null, "30d", null, null, no, null).total()).isZero();
    assertThat(recon.list(ctx, 20, null, null, null, null, "all", null, null, no, null).total()).isEqualTo(4);
    String day5 = ServerTime.serverDay(now.minusDays(5).toInstant(ZoneOffset.UTC)).toString();
    assertThat(recon.list(ctx, 20, null, null, null, null, null, null, null, null, day5).total()).as("按对账日不按时间段").isEqualTo(1);
    assertThatThrownBy(() -> recon.list(ctx, 20, null, null, null, null, "30d", null, null, null, day5))
        .isInstanceOf(BizException.class).extracting("code").isEqualTo("BAD_FILTER");
  }

  // ---------------------------------------------------------------- L4 审批中心

  /** 一张测试类型的待领取单：截止时刻放在 2000 年，排在"待处理按截止先后"的最前面（列表最多 500 张，库里别的单挤不掉它） */
  void approval(LocalDateTime createdAt) {
    approval(createdAt, "PENDING", null, "b69-" + tag);
  }

  void approval(LocalDateTime createdAt, String status, Long claimedBy, String summary) {
    String no = "B69" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
    jdbc.update("INSERT INTO approval (approval_no, type, ref_id, summary, initiator_type, initiator_id, initiator_name, status, claimed_by, deadline_at_utc, created_at)"
        + " VALUES (?, 'TEST', ?, ?, 'SYSTEM', NULL, '系统', ?, ?, ?, ?)", no, no, summary, status, claimedBy, LocalDateTime.of(2000, 1, 1, 0, 0), createdAt);
  }

  @Test
  @DisplayName("B6-9 LB-2（AC-35-06 L4）审批中心按提交时间筛（我的待办、全部两个标签都是）：span=30d 含第 30 天服务器日 0 点、不含前一毫秒；不带时间参数不筛；"
      + "全部 = 12 个月；自定义；超 12 个月 400；回起止")
  void approvals() {
    AdminContext reviewer = new AdminContext(staffId, "b69r", "b69r@example.test", null, Set.of("SP-01"), "127.0.0.1", "hash", false, "OWN");
    // "我的待办"被时间段挡掉的单数（主会话 2026-12-22 定的提示）：库里别的用例也有单，按造数前后的差核对
    long older30 = ((Number) approvals.list(reviewer, true, "30d", null, null).get("olderMine")).longValue();
    times().forEach(this::approval);
    // 不算"我的待办"的旧单：已结束的、别人领取着的；我领取着的旧单要算
    // 另一个员工自己造（#127 审查 🟡2：单独跑这个类、空库也要过，不靠库里已有的员工）
    String otherEmail = "b69o-" + tag + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) SELECT ?, ?, 'b69o', role_id, 'ACTIVE', 'x', ? FROM staff WHERE id = ?",
        otherEmail, otherEmail, LocalDateTime.now(), staffId);
    long other = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc=?", Long.class, otherEmail);
    approval(now.minusDays(60), "APPROVED", null, "b69x-" + tag);
    approval(now.minusDays(60), "CLAIMED", other, "b69x-" + tag);
    approval(now.minusDays(60), "CLAIMED", staffId, "b69x-" + tag);
    assertThat(((Number) approvals.list(reviewer, true, "30d", null, null).get("olderMine")).longValue()).as("近 30 天挡掉 3 张待领取 + 1 张我领取着的").isEqualTo(older30 + 4);
    // #125 审查 🟡1："我的待办"选"全部"真不限时间：400 天前的待办也列出来，没有被挡掉的（原来是 12 个月，400 天前的永远看不到）
    Map<String, Object> mineAll = approvals.list(reviewer, true, "all", null, null);
    assertThat(((Number) mineAll.get("olderMine")).longValue()).as("全部不挡").isZero();
    assertThat(mineAll.get("from")).as("不限时间时 from 是 null").isNull();
    assertThat(mineAll).containsEntry("to", today.toString());
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> mineAllRows = (List<Map<String, Object>>) mineAll.get("rows");
    assertThat(mineAllRows.stream().filter(r -> ("b69x-" + tag).equals(r.get("summary")))).as("60 天前我领取着的、待领取的都在，已结束、别人领取的不在").hasSize(1);
    assertThatThrownBy(() -> approvals.list(reviewer, true, "all", today.toString(), null)).as("全部和自定义日期不能一起给").isInstanceOf(BizException.class);
    jdbc.update("DELETE FROM approval WHERE summary = ?", "b69x-" + tag);
    assertThat(approvals.list(reviewer, false, "30d", null, null)).as("全部标签不给这个数").doesNotContainKey("olderMine");
    assertThat(approvals.list(reviewer, true, null, null, null)).as("不按时间筛就没有挡掉的").doesNotContainKey("olderMine");
    for (boolean mine : new boolean[] {true, false}) {
      Lister l = (s, f, t) -> {
        Map<String, Object> out = approvals.list(reviewer, mine, s, f, t);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = ((List<Map<String, Object>>) out.get("rows")).stream().filter(r -> ("b69-" + tag).equals(r.get("summary"))).toList();
        Map<String, Object> stats = new java.util.LinkedHashMap<>();
        if (out.containsKey("to")) {
          stats.put("from", out.get("from"));
          stats.put("to", out.get("to"));
        }
        return new Paging.Page<>(rows, rows.size(), 500, null, stats);
      };
      check(mine ? "审批中心·我的待办" : "审批中心·全部", l, mine ? 5 : 4);
    }
  }

  // ---------------------------------------------------------------- L5 佣金明细（后台）

  @Test
  @DisplayName("B6-9c LB-2（AC-35-06 L5）佣金明细按成交时间筛：同一套断言；和 IB 客户号、账号一起筛；统计卡按时间段合计")
  void commissionItems() {
    // 只数自己的行：账号用每个用例不同的号（造的客户号不是正式格式，按 IB 客户号筛会被当成查不到）
    long login = 960_000_000L + Math.abs(tag.hashCode() % 1_000_000);
    jdbc.update("INSERT INTO ib_node (customer_id, level, status, became_ib_at_utc, created_at) VALUES (?, 1, 'ACTIVE', ?, ?)", customerId, now, now);
    long ib = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id=?", Long.class, customerId);
    long deal = 9_690_000_000L + Math.abs(tag.hashCode() % 1_000_000) * 10L;
    int k = 0;
    for (LocalDateTime t : times()) {
      LocalDate day = ServerTime.serverDay(t.toInstant(ZoneOffset.UTC));
      jdbc.update("INSERT INTO commission_item (deal, ib_id, layer, login, volume_raw, rate_per_lot, amount, status, server_day, settle_day, time_utc)"
          + " VALUES (?, ?, 1, ?, 10000, 1.00, ?, 'PENDING', ?, ?, ?)", deal + k, ib, login, 1 + k, day, day, t);
      k++;
    }
    check("佣金明细", (sp, f, t) -> commissions.items(new app.crm.rebate.internal.CommissionQuery.Filter(sp, f, t, login, null, null), 20, null));
    var p = commissions.items(new app.crm.rebate.internal.CommissionQuery.Filter("30d", null, null, login, deal, null), 20, null);
    assertThat(p.total()).as("和账号、成交号一起筛").isEqualTo(1);
    p = commissions.items(new app.crm.rebate.internal.CommissionQuery.Filter("30d", null, null, login, null, null), 20, null);
    assertThat(p.stats()).as("统计卡按时间段合计：5 天前 1 + 第 30 天 0 点 2").containsEntry("amount", "3.00").containsEntry("deals", 2L);
    assertThat(commissions.items(new app.crm.rebate.internal.CommissionQuery.Filter("30d", null, null, login, deal + 3, null), 20, null).total()).as("100 天前那笔不在近 30 天里").isZero();
  }

  /** 一个正式格式客户号的 IB（按 IB 客户号筛才能只数自己的行；随机号用正式生成器，不手拼） */
  String formalIb() {
    String no = app.crm.customer.api.CustomerNo.generate(new java.security.SecureRandom());
    jdbc.update("UPDATE customer SET customer_no=? WHERE id=?", no, customerId);
    jdbc.update("INSERT INTO ib_node (customer_id, level, status, became_ib_at_utc, created_at) VALUES (?, 1, 'ACTIVE', ?, ?)", customerId, now, now);
    return no;
  }

  // ---------------------------------------------------------------- L6 日结单（按服务器日）

  @Test
  void settlements() {
    String no = formalIb();
    long ib = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id=?", Long.class, customerId);
    int k = 0;
    for (LocalDateTime t : times()) {
      // 每张日结单的服务器日 = 这个时刻所在的服务器日；日结时刻故意放在第二天 00:20（筛的是服务器日，不是日结时刻）
      LocalDate day = ServerTime.serverDay(t.toInstant(ZoneOffset.UTC));
      jdbc.update("INSERT INTO settlement (ib_id, customer_id, server_day, status, item_count, deal_count, volume_raw, amount, settled_at_utc)"
          + " VALUES (?, ?, ?, 'CREDITED', 1, 1, 10000, ?, ?)", ib, customerId, day, 1 + k, t.plusDays(1));
      k++;
    }
    check("日结单", (sp, f, t) -> settlements.settlements(new app.crm.rebate.internal.SettlementQuery.Filter(sp, f, t, no, null), 20, null));
    var p = settlements.settlements(new app.crm.rebate.internal.SettlementQuery.Filter("30d", null, null, no, null), 20, null);
    assertThat(p.stats()).as("统计卡按时间段合计：5 天前 1 + 第 30 天 2").containsEntry("amount", "3.00").containsEntry("settlements", 2L);
    assertThat(settlements.settlements(new app.crm.rebate.internal.SettlementQuery.Filter("30d", null, null, no, "FROZEN"), 20, null).total()).as("和状态一起筛").isZero();
  }

  // ---------------------------------------------------------------- L7 提佣单（按申请时间）

  @Test
  void commissionWithdrawals() {
    String no = formalIb();
    int k = 0;
    for (LocalDateTime t : times()) {
      jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, created_at, updated_at) VALUES (?, 'COMMISSION_WITHDRAW', ?, ?, ?, 'COMMISSION', ?, ?)",
          "CW" + tag + k, k == 0 ? "PENDING" : "DONE", customerId, 1 + k, t, t);
      k++;
    }
    check("提佣单", (sp, f, t) -> commissionWithdrawals.adminList(null, no, sp, f, t, 20, null));
    assertThat(commissionWithdrawals.adminList("PENDING", no, "30d", null, null, 20, null).total()).as("和状态一起筛").isEqualTo(1);
    assertThat(commissionWithdrawals.adminList(null, no, null, null, null, 20, null).total()).as("旧的四参数入口不筛时间").isEqualTo(5);
    assertThat(commissionWithdrawals.adminList(null, no, 20, null).total()).as("旧的四参数入口不筛时间").isEqualTo(5);
  }

  /**
   * 接口没有能只筛出自己这几行的条件（IB 申请列表只按状态、来源筛）时用：先记下各种时间段的行数，造完 times() 的 5 行后，
   * 断言每种时间段多出来的行数和 {@link #check} 一样（30d +2、不带参数 +5、全部 +4、自定义一天 +1），报错码也一样
   */
  void checkDelta(String what, Lister l, Runnable insert) {
    String day100 = ServerTime.serverDay(now.minusDays(100).toInstant(ZoneOffset.UTC)).toString();
    java.util.function.Supplier<long[]> counts = () -> new long[] {
        l.list("30d", null, null).total(), l.list(null, null, null).total(), l.list("all", null, null).total(), l.list(null, day100, day100).total()};
    long[] before = counts.get();
    insert.run();
    long[] after = counts.get();
    assertThat(after[0] - before[0]).as(what + "：近 30 天").isEqualTo(2);
    assertThat(after[1] - before[1]).as(what + "：不带时间参数不筛").isEqualTo(5);
    assertThat(after[2] - before[2]).as(what + "：全部 = 最近 12 个月").isEqualTo(4);
    assertThat(after[3] - before[3]).as(what + "：自定义一天").isEqualTo(1);
    assertThat(l.list("30d", null, null).stats()).as(what).containsEntry("from", today.minusDays(29).toString()).containsEntry("to", today.toString());
    assertThat(l.list(null, null, null).stats()).as(what).doesNotContainKeys("from", "to");
    assertThatThrownBy(() -> l.list(null, today.minusMonths(12).minusDays(1).toString(), today.toString()))
        .as(what).isInstanceOf(BizException.class).extracting("code").isEqualTo("RANGE_TOO_LONG");
    assertThatThrownBy(() -> l.list("90d", null, null)).as(what).isInstanceOf(BizException.class).extracting("code").isEqualTo("BAD_RANGE");
  }

  // ---------------------------------------------------------------- L8 IB 申请（按发起时间）

  @Test
  void ibApplications() {
    checkDelta("IB 申请", (sp, f, t) -> ibApply.list(null, "ADMIN", sp, f, t, 20, null), () -> {
      int k = 0;
      for (LocalDateTime t : times()) {
        // 每张一个新客户（同一客户同时只能一张在审）；单号用 tag 防撞；updated_at 都是现在（筛的是发起时间，不是最后更新时间）
        long c = customer(staffId, t);
        jdbc.update("INSERT INTO ib_application (order_no, status, customer_id, source, initiator_staff_id, plan_id, draft_json, created_at, updated_at)"
            + " VALUES (?, 'PENDING', ?, 'ADMIN', ?, 1, '{}', ?, ?)", "IA" + tag + k, c, staffId, t, now);
        k++;
      }
    });
    // 和状态一起筛：5 天前那一天（别的用例的行少，一页 50 张装得下）里有自己那张，100 天前那张不在
    String day5 = ServerTime.serverDay(now.minusDays(5).toInstant(ZoneOffset.UTC)).toString();
    var p = ibApply.list("PENDING", "ADMIN", null, day5, day5, 50, null);
    assertThat(p.items()).as("和状态一起筛").extracting(m -> m.get("no")).contains("IA" + tag + "0").doesNotContain("IA" + tag + "3");
    assertThat(ibApply.list("REJECTED", "ADMIN", null, day5, day5, 50, null).items()).extracting(m -> m.get("no")).doesNotContain("IA" + tag + "0");
    assertThat(ibApply.list(null, null, null, null, null, 50, null).total()).as("旧的四参数入口不筛时间").isEqualTo(ibApply.list(null, null, 50, null).total());
  }

  // ---------------------------------------------------------------- L9 MT5 提醒、L10 MT5 变更记录（按发现时间）

  @Test
  @DisplayName("B6-9f LB-2（AC-35-06 L9）MT5 提醒按发现时间筛：同一套时间段断言（待处理的全部真不限时间）；和状态一起筛；高级统计卡同一个时间段")
  void mtAlerts() {
    int k = 0;
    for (LocalDateTime t : times()) {
      jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at) VALUES ('MEDIUM', 'GROUP', ?, ?, 'x', 'x', 'OPEN', ?)",
          "b69提醒" + tag + k, "b69alert" + tag + k, t);
      k++;
    }
    // 待处理的"全部"真不限时间（#135 审查 🔴1：首页待办、角标算所有待处理提醒），所以"全部"是 5 行
    check("MT5 提醒", (sp, f, t) -> mt.alerts("OPEN", null, "b69提醒" + tag, sp, f, t, 50, null), 5);
    assertThat(mt.alerts("ACK", null, "b69提醒" + tag, "30d", null, null, 50, null).total()).as("和状态一起筛").isZero();
    assertThat(mt.alerts("OPEN", null, "b69提醒" + tag, "30d", null, null, 50, null).stats()).as("统计卡同一个时间段").containsEntry("high", 0L);
  }

  @Test
  @DisplayName("#135 审查 🔴1 L9：40 天前、400 天前的待处理提醒——近 30 天看不到、上方回 olderOpen=2；\"全部\"两条都在（真不限时间，首页待办也算它们）；"
      + "\"超 24 小时\"不跟时间段走；已处理的\"全部\"仍是最近 12 个月；选了全部、已处理不回 olderOpen")
  void mtAlertsOlderOpen() {
    String q = "b69旧提醒" + tag;
    for (LocalDateTime t : List.of(now.minusDays(40), now.minusDays(400))) {
      jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at) VALUES ('MEDIUM', 'GROUP', ?, ?, 'x', 'x', 'OPEN', ?)",
          q + t.getDayOfYear(), "b69old" + tag, t);
      jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at, ack_at) VALUES ('MEDIUM', 'GROUP', ?, ?, 'x', 'x', 'ACK', ?, ?)",
          q + "已" + t.getDayOfYear(), "b69old" + tag, t, t);
    }
    var d30 = mt.alerts("OPEN", null, q, "30d", null, null, 50, null);
    assertThat(d30.total()).as("近 30 天看不到").isZero();
    assertThat(d30.stats()).as("另有 2 条早于所选时间段").containsEntry("olderOpen", 2L);
    assertThat(d30.stats()).as("超 24 小时不跟时间段走").containsEntry("overdue", 2L);
    var all = mt.alerts("OPEN", null, q, "all", null, null, 50, null);
    assertThat(all.total()).as("待处理的全部真不限时间：400 天前的也在").isEqualTo(2);
    assertThat(all.stats()).as("全部不再有被挡掉的").containsEntry("olderOpen", 0L).containsEntry("from", null);
    var ack = mt.alerts("ACK", null, q, "all", null, null, 50, null);
    assertThat(ack.total()).as("已处理的全部仍是最近 12 个月").isEqualTo(1);
    assertThat(ack.stats()).as("已处理不回 olderOpen").doesNotContainKey("olderOpen");
    assertThat(mt.alerts("OPEN", null, q, null, null, null, 50, null).stats()).as("不带时间参数不回 olderOpen").doesNotContainKey("olderOpen");
  }

  @Test
  @DisplayName("B6-9f LB-2（AC-35-06 L10）MT5 变更记录按发现时间筛：同一套时间段断言；和来源一起筛")
  void mtChanges() {
    long login = 970_000_000L + Math.abs(tag.hashCode() % 1_000_000);
    for (LocalDateTime t : times()) {
      jdbc.update("INSERT INTO mt_change (kind, login, field, before_value, after_value, source, severity, status, detected_at) VALUES ('LEVERAGE', ?, 'leverage', '100', '500', 'MT5', 'MEDIUM', 'NEW', ?)",
          login, t);
    }
    check("MT5 变更记录", (sp, f, t) -> mt.changes(null, null, login, sp, f, t, 50, null));
    assertThat(mt.changes("CRM", null, login, "30d", null, null, 50, null).total()).as("和来源一起筛").isZero();
  }

  // ---------------------------------------------------------------- L11 员工（按创建时间；默认"全部"，LB-2 例外，Amos 12-22 确认）

  @Test
  @DisplayName("B6-9f LB-2（AC-35-06 L11）员工按创建时间筛：近 30 天含第 30 天服务器日 0 点、不含前一毫秒；不带时间参数不筛；全部真不限时间（含 12 个月外）；"
      + "自定义一天；超 12 个月 400、坏 span 400；和数据范围筛选一起用；旧的两参数入口不筛时间")
  void staff() {
    long role = jdbc.queryForObject("SELECT role_id FROM staff WHERE id=?", Long.class, staffId);
    int k = 0;
    for (LocalDateTime t : times()) {
      String email = "b69s-" + tag + k++ + "@example.test";
      jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) VALUES (?,?,?,?,'ACTIVE','x',?)", email, email, "b69s", role, t);
    }
    // 只数自己插的 5 个（返回体里 email 是原文，见 StaffService.view）
    java.util.function.Function<List<Map<String, Object>>, Long> mine = rows -> rows.stream().filter(m -> String.valueOf(m.get("email")).startsWith("b69s-" + tag)).count();
    assertThat(mine.apply(staffService.list(ctx, null, "30d", null, null))).as("近 30 天").isEqualTo(2);
    assertThat(mine.apply(staffService.list(ctx, null, null, null, null))).as("不带时间参数不筛（默认全部）").isEqualTo(5);
    assertThat(mine.apply(staffService.list(ctx, null, "all", null, null))).as("全部真不限时间（400 天前的也在）").isEqualTo(5);
    String day100 = ServerTime.serverDay(now.minusDays(100).toInstant(ZoneOffset.UTC)).toString();
    assertThat(mine.apply(staffService.list(ctx, null, null, day100, day100))).as("自定义一天").isEqualTo(1);
    assertThatThrownBy(() -> staffService.list(ctx, null, null, today.minusMonths(12).minusDays(1).toString(), today.toString()))
        .isInstanceOf(BizException.class).extracting("code").isEqualTo("RANGE_TOO_LONG");
    assertThatThrownBy(() -> staffService.list(ctx, null, "90d", null, null)).isInstanceOf(BizException.class).extracting("code").isEqualTo("BAD_RANGE");
    assertThat(mine.apply(staffService.list(ctx, "OWN", "30d", null, null))).as("和数据范围一起筛（角色是只看名下）").isEqualTo(2);
    assertThat(mine.apply(staffService.list(ctx, "ALL", "30d", null, null))).as("数据范围不对就没有").isZero();
    assertThat(mine.apply(staffService.list(ctx, null))).as("旧的两参数入口不筛时间").isEqualTo(5);
  }

  // ---------------------------------------------------------------- L14 风控限制（按加的时间）

  void restriction(long customer, String status, LocalDateTime addedAt) {
    jdbc.update("INSERT INTO restriction (customer_id, type, status, reason, added_by_type, added_by_name, added_at_utc, created_at, updated_at)"
        + " VALUES (?, 'WITHDRAWAL', ?, 'b69', 'STAFF', 'b69', ?, ?, ?)", customer, status, addedAt, addedAt, addedAt);
  }

  AdminContext riskCtx() {
    return new AdminContext(staffId, "b69r", "b69r@example.test", null, Set.of("FK-02"), "127.0.0.1", "hash", false, "OWN");
  }

  @Test
  @DisplayName("B6-9g LB-2（AC-35-06 L14）风控限制按加的时间筛（已解除）：同一套时间段断言；和数据范围（名下）、状态一起进 SQL；旧的四参数入口不筛时间")
  void restrictionsReleased() {
    times().forEach(t -> restriction(customerId, "RELEASED", t));
    AdminContext rc = riskCtx();
    check("风控限制（已解除）", (sp, f, t) -> restrictions.list(rc, 50, null, "RELEASED", sp, f, t));
    assertThat(restrictions.list(rc, 50, null, "ACTIVE", "30d", null, null).total()).as("和状态一起筛").isZero();
    assertThat(restrictions.list(rc, 50, null, "RELEASED").total()).as("旧的四参数入口不筛时间").isEqualTo(5);
  }

  @Test
  @DisplayName("B6-9g L14 生效中的限制（同 #135 🔴1 方案 A）：近 30 天 2 条、olderActive=3；\"全部\"真不限时间（400 天前的也在）、olderActive=0；不按状态时不回 olderActive")
  void restrictionsActive() {
    // 同一客户同一种限制只能有一条生效中：每条一个名下客户
    for (LocalDateTime t : times()) restriction(customer(staffId, t), "ACTIVE", t);
    AdminContext rc = riskCtx();
    var d30 = restrictions.list(rc, 50, null, "ACTIVE", "30d", null, null);
    assertThat(d30.total()).isEqualTo(2);
    assertThat(d30.stats()).containsEntry("olderActive", 3L).containsEntry("from", today.minusDays(29).toString());
    var all = restrictions.list(rc, 50, null, "ACTIVE", "all", null, null);
    assertThat(all.total()).as("生效中的全部真不限时间").isEqualTo(5);
    assertThat(all.stats()).containsEntry("olderActive", 0L).containsEntry("from", null);
    assertThat(restrictions.list(rc, 50, null, null, "all", null, null).total()).as("不按状态时全部 = 最近 12 个月").isEqualTo(4);
    assertThat(restrictions.list(rc, 50, null, null, "30d", null, null).stats()).doesNotContainKey("olderActive");
  }

  // ---------------------------------------------------------------- L18 IB 门户佣金明细（按成交时间）

  @Test
  @DisplayName("B6-9g LB-2（AC-35-06 L18）IB 门户本人佣金明细按成交时间筛：同一套时间段断言；只数本人那层；旧的三参数入口不筛时间")
  void portalCommissionItems() {
    long ibCustomer = customer(null, now);
    jdbc.update("INSERT INTO ib_node (customer_id, level, status, became_ib_at_utc, created_at) VALUES (?, 1, 'ACTIVE', ?, ?)", ibCustomer, now, now);
    long ib = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id=?", Long.class, ibCustomer);
    long deal = 9_790_000_000L + Math.abs(tag.hashCode() % 1_000_000) * 10L;
    int k = 0;
    for (LocalDateTime t : times()) {
      LocalDate day = ServerTime.serverDay(t.toInstant(ZoneOffset.UTC));
      jdbc.update("INSERT INTO commission_item (deal, ib_id, layer, login, volume_raw, rate_per_lot, amount, status, server_day, settle_day, time_utc)"
          + " VALUES (?, ?, 1, 960000001, 10000, 1.00, 1.00, 'PENDING', ?, ?, ?)", deal + k, ib, day, day, t);
      k++;
    }
    check("门户佣金明细", (sp, f, t) -> settlements.myItems(ibCustomer, 20, null, sp, f, t));
    assertThat(settlements.myItems(ibCustomer, 20, null).total()).as("旧的三参数入口不筛时间").isEqualTo(5);
  }

  // ---------------------------------------------------------------- L19 IB 列表（按成为 IB 的时间；默认全部，LB-2 例外）

  @Test
  @DisplayName("B6-9g（AC-35-06 L19）IB 列表按成为 IB 的时间筛：同一套时间段断言，\"全部\"真不限时间（5 行）；和搜索一起筛；旧的六参数入口不筛、不回起止")
  void ibList() {
    String key = "L19" + tag;
    int k = 0;
    for (LocalDateTime t : times()) {
      long c = customer(null, now);
      jdbc.update("UPDATE customer SET name=? WHERE id=?", key + "-" + k++, c);
      jdbc.update("INSERT INTO ib_node (customer_id, level, status, became_ib_at_utc, created_at) VALUES (?, 1, 'ACTIVE', ?, ?)", c, t, now);
    }
    check("IB 列表", (sp, f, t) -> ibList.list(key, null, null, null, 50, null, sp, f, t), 5);
    var old = ibList.list(key, null, null, null, 50, null);
    assertThat(old.total()).as("旧的六参数入口不筛时间").isEqualTo(5);
    assertThat(old.stats()).as("不带时间参数不回起止，方案下拉还在").containsKey("plans").doesNotContainKey("to");
    assertThat(ibList.list(key, null, null, null, 50, null, "all", null, null).stats()).containsKey("plans").containsEntry("from", null);
  }
}
