package app.crm.rebate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.common.time.EffectiveTime;
import app.crm.ib.api.ReviewScopeOps;
import app.crm.rebate.internal.Cells.Cap;
import app.crm.rebate.internal.Cells.Cell;
import app.crm.testsupport.TestClockConfig;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * B5-1 其余 AC（说明书 09-2 的 9.8）：改上限、改链、更换方案、调低上限一起改链、在审互斥、复核人、退回、夏令时、上限变了再复核、只能选顶级、新加格子。
 * 共同前置见 {@link RebateTestSupport}（"标准 A" 10.00；以 C 为链底 A 1 / B 3 / C 6，以 B 为链底 A 1 / B 9，以 D 为链底 A 1 / D 7）。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b5-1-rules", "crm.approval.claim-minutes=1440"})
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class RebateRulesDbTest extends RebateTestSupport {

  static BizException biz(Throwable t) {
    return (BizException) t;
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> cellOf(Map<String, Object> chain, String key) {
    return ((List<Map<String, Object>>) chain.get("cells")).stream().filter(c -> key.equals(c.get("key"))).findFirst().orElseThrow();
  }

  @SuppressWarnings("unchecked")
  static List<Map<String, Object>> chainsOf(Map<String, Object> m) {
    return (List<Map<String, Object>>) m.get("chains");
  }

  @SuppressWarnings("unchecked")
  static Map<String, String> rates(Map<String, Object> cell) {
    return (Map<String, String>) cell.get("rates");
  }

  List<String> e25(long ib) {
    return jdbc.queryForList("SELECT body_zh FROM customer_notice WHERE customer_id = ? AND event = 'E-25'", String.class, customerOf(ib));
  }

  void clearE25(World w) {
    for (long ib : new long[] {w.a, w.b, w.c, w.d}) jdbc.update("DELETE FROM customer_notice WHERE event = 'E-25' AND customer_id = ?", customerOf(ib));
  }

  @Test
  @DisplayName("AC-09-02 使用这个方案的 IB 链：3 行，合计 10.00 / 10.00 / 8.00、上限 10.00、生效中；按 IB 搜 D 只剩以 D 为链底那条")
  void ac0902链列表() {
    World w = new World().standard();
    var all = rebate.chains(w.planA, 20, null, null);
    assertThat(all.total()).isEqualTo(3);
    Map<Long, String> sums = new java.util.TreeMap<>();
    for (Map<String, Object> c : all.items()) {
      assertThat(c.get("status")).isEqualTo("ACTIVE");
      Map<String, Object> cell = cellOf(c, w.cell.key());
      assertThat(cell.get("cap")).isEqualTo("10.00");
      sums.put((Long) c.get("bottomIbId"), (String) cell.get("sum"));
    }
    assertThat(sums).containsEntry(w.c, "10.00").containsEntry(w.b, "10.00").containsEntry(w.d, "8.00");
    var d = rebate.chains(w.planA, 20, null, "D");
    assertThat(d.items()).singleElement().satisfies(c -> assertThat(c.get("bottomIbId")).isEqualTo(w.d));
  }

  @Test
  @DisplayName("AC-09-03 把\"标准 B\"应用到 A、编辑器不改：3 张表，上限都预填 12.00、额度是现值；提交后 3 份链路额度 + 更换方案单待复核，A 子树的方案绑定段还没变")
  void ac0903应用标准B() {
    World w = new World().standard();
    long planB = w.planB("12.00");
    Map<String, Object> pre = rebate.applyPreview(planB, w.a);
    assertThat(chainsOf(pre)).hasSize(3);
    for (Map<String, Object> c : chainsOf(pre)) assertThat(cellOf(c, w.cell.key()).get("cap")).isEqualTo("12.00");
    Map<String, Object> pc = chainsOf(pre).stream().filter(c -> c.get("bottomIbId").equals(w.c)).findFirst().orElseThrow();
    assertThat(rates(cellOf(pc, w.cell.key()))).containsEntry(String.valueOf(w.a), "1.00").containsEntry(String.valueOf(w.b), "3.00")
        .containsEntry(String.valueOf(w.c), "6.00");
    String no = (String) rebate.apply(ctx(w.o1), planB, w.a, "换方案", List.of(w.chainC("1.00", "3.00", "6.00"), w.chainB("1.00", "9.00"), w.chainD("1.00", "7.00")))
        .get("approvalNo");
    assertThat(jdbc.queryForObject("SELECT type FROM approval WHERE approval_no = ?", String.class, no)).isEqualTo("RB_APPLY");
    assertThat(status(no)).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chain_quota_version WHERE approval_no = ? AND status = 'PENDING'", Integer.class, no)).isEqualTo(3);
    assertThat(jdbc.queryForList("SELECT plan_id FROM ib_plan_binding WHERE ib_id IN (?, ?, ?, ?) AND effective_to_mt5_utc IS NULL", Long.class, w.a, w.b, w.c, w.d))
        .hasSize(4).containsOnly(w.planA);
    assertThat(jdbc.queryForList("SELECT plan_id FROM ib_node WHERE id IN (?, ?, ?, ?)", Long.class, w.a, w.b, w.c, w.d)).containsOnly(w.planA);
  }

  @Test
  @DisplayName("AC-09-04 改以 C 为链底的链 C 5.00、B 4.00，O2 在 12-09 00:00:00 通过：新版本生效中、生效时刻 00:00:00，人员快照 A 第 1 层、B 第 2 层、C 第 3 层；A、B、C 收到站内信，D 没有")
  void ac0904改一条链() {
    World w = new World().standard();
    clearE25(w);
    String no = w.quotaC("1.00", "4.00", "5.00");
    clock.set(Instant.parse("2026-12-08T22:00:00Z")); // 服务器（GMT+2）12-09 00:00:00
    approve(w.o2, no);
    Map<String, Object> v = jdbc.queryForMap("SELECT id, status, effective_from_server FROM chain_quota_version WHERE approval_no = ?", no);
    assertThat(v).containsEntry("status", "ACTIVE").containsEntry("effective_from_server", LocalDateTime.parse("2026-12-09T00:00:00"));
    assertThat(jdbc.queryForList("SELECT CONCAT(ib_id, ':', layer) FROM chain_quota_member WHERE chain_version_id = ? ORDER BY layer", String.class, v.get("id")))
        .containsExactly(w.a + ":1", w.b + ":2", w.c + ":3");
    assertThat(jdbc.queryForList("SELECT status FROM chain_quota_version WHERE bottom_ib_id = ? ORDER BY version_no", String.class, w.c))
        .containsExactly("SUPERSEDED", "ACTIVE");
    for (long ib : new long[] {w.a, w.b, w.c}) assertThat(e25(ib)).containsExactly("额度已更新，自 00:00:00（服务器时间）起按新额度");
    assertThat(e25(w.d)).isEmpty();
  }

  @Test
  @DisplayName("AC-09-05 上限调高到 12.00：不用动任何链，复核通过直接生效；3 条链仍是\"生效中\"、没有新版本")
  void ac0905调高上限() {
    World w = new World().standard();
    String no = (String) rebate.submit(ctx(w.o1), w.planA, w.caps("12.00"), "调高", List.of()).get("approvalNo");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chain_quota_version WHERE approval_no = ?", Integer.class, no)).isZero();
    approve(w.o2, no);
    assertThat(jdbc.queryForObject("SELECT status FROM plan_version WHERE plan_id = ? AND version_no = 2", String.class, w.planA)).isEqualTo("ACTIVE");
    var chains = rebate.chains(w.planA, 20, null, null);
    assertThat(chains.items()).hasSize(3).allSatisfy(c -> {
      assertThat(c.get("status")).isEqualTo("ACTIVE");
      assertThat(cellOf(c, w.cell.key()).get("cap")).isEqualTo("12.00");
    });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chain_quota_version WHERE bottom_ib_id IN (?, ?, ?)", Integer.class, w.b, w.c, w.d)).isEqualTo(3);
  }

  @Test
  @DisplayName("AC-09-06 上限改成 8.00：列出 2 条超额链（以 C、以 B 为链底，各超 2.00），以 D 为链底不列；改成 C 4.00、B 7.00 后能提交，O2 通过后方案 v2 和 2 条链新版本生效时刻相同")
  void ac0906调低上限() {
    World w = new World().standard();
    assertThatThrownBy(() -> rebate.submit(ctx(w.o1), w.planA, w.caps("8.00"), "调低", List.of())).satisfies(t -> {
      BizException e = biz(t);
      assertThat(e.code()).isEqualTo("OVER_CHAINS");
      assertThat(e.getMessage()).isEqualTo("还有 2 条链超上限");
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> l = (List<Map<String, Object>>) e.extra().get("chains");
      assertThat(l).extracting(m -> m.get("bottomIbId")).containsExactlyInAnyOrder(w.c, w.b);
    });
    // 只改了以 C 为链底那条：还差 1 条
    assertThatThrownBy(() -> rebate.submit(ctx(w.o1), w.planA, w.caps("8.00"), "调低", List.of(w.chainC("1.00", "3.00", "4.00"))))
        .satisfies(t -> assertThat(t.getMessage()).isEqualTo("还有 1 条链超上限"));
    String no = (String) rebate.submit(ctx(w.o1), w.planA, w.caps("8.00"), "调低", List.of(w.chainC("1.00", "3.00", "4.00"), w.chainB("1.00", "7.00")))
        .get("approvalNo");
    clock.set(Instant.parse("2026-12-09T09:00:00Z"));
    approve(w.o2, no);
    LocalDateTime planAt = jdbc.queryForObject("SELECT effective_from_mt5_utc FROM plan_version WHERE plan_id = ? AND version_no = 2", LocalDateTime.class, w.planA);
    assertThat(planAt).isEqualTo(LocalDateTime.parse("2026-12-09T09:00:00"));
    assertThat(jdbc.queryForList("SELECT effective_from_mt5_utc FROM chain_quota_version WHERE approval_no = ? AND status = 'ACTIVE'", LocalDateTime.class, no))
        .hasSize(2).containsOnly(planAt);
    assertThat(jdbc.queryForList("SELECT bottom_ib_id FROM chain_quota_version WHERE approval_no = ?", Long.class, no)).containsExactlyInAnyOrder(w.c, w.b);
  }

  @Test
  @DisplayName("AC-09-57 复核页：每条链改前、改后、合计、上限——以 C 为链底 6.00 → 4.00、合计 8.00、上限 8.00")
  void ac0957复核页() {
    World w = new World().standard();
    String no = (String) rebate.submit(ctx(w.o1), w.planA, w.caps("8.00"), "调低", List.of(w.chainC("1.00", "3.00", "4.00"), w.chainB("1.00", "7.00")))
        .get("approvalNo");
    Map<String, Object> r = rebate.review(no);
    Map<String, Object> c = chainsOf(r).stream().filter(x -> ((Map<?, ?>) x.get("after")).get("bottomIbId").equals(w.c)).findFirst().orElseThrow();
    @SuppressWarnings("unchecked")
    Map<String, Object> before = cellOf((Map<String, Object>) c.get("before"), w.cell.key());
    @SuppressWarnings("unchecked")
    Map<String, Object> after = cellOf((Map<String, Object>) c.get("after"), w.cell.key());
    assertThat(rates(before)).containsEntry(String.valueOf(w.c), "6.00");
    assertThat(rates(after)).containsEntry(String.valueOf(w.c), "4.00");
    assertThat(after.get("sum")).isEqualTo("8.00");
    assertThat(after.get("cap")).isEqualTo("8.00");
    assertThat(((Map<?, ?>) r.get("planAfter")).get("status")).isEqualTo("PENDING");
  }

  @Test
  @DisplayName("AC-09-09 以 C 为链底有待复核的额度，再把\"标准 B\"应用到 A：不能发起；编辑页红条和提交被拒是同一句\"有在审的单（单号），先等它处理完\"（Amos 2026-12-20 统一）")
  void ac0909子树有待复核额度() {
    World w = new World().standard();
    long planB = w.planB("12.00");
    String pending = w.quotaC("1.00", "4.00", "5.00");
    String expected = "有在审的单（" + pending + "），先等它处理完";
    Map<String, Object> pre = rebate.applyPreview(planB, w.a);
    assertThat(pre.get("blocked")).isEqualTo(expected);
    assertThat(pre.get("blockedOrderNo")).isEqualTo(pending);
    assertThatThrownBy(() -> rebate.apply(ctx(w.o1), planB, w.a, "换方案", List.of(w.chainC("1.00", "3.00", "6.00"), w.chainB("1.00", "9.00"), w.chainD("1.00", "7.00"))))
        .satisfies(t -> {
          assertThat(biz(t).code()).isEqualTo(ReviewScopeOps.CONFLICT);
          assertThat(t.getMessage()).isEqualTo(expected);
          assertThat(biz(t).extra()).containsEntry("orderNo", pending);
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval a WHERE a.type = 'RB_APPLY' AND a.ref_id = ?", Integer.class, "IB-" + w.a)).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-09-59 以 C 为链底有待复核的额度：把\"标准 B\"应用到 A、把\"标准 A\"上限调成 9.00（以 C 为链底那条一起改）都不能提交，提示\"有在审的单（单号），先等它处理完\"")
  void ac0959在审互斥() {
    World w = new World().standard();
    long planB = w.planB("12.00");
    String pending = w.quotaC("1.00", "4.00", "5.00");
    String expected = "有在审的单（" + pending + "），先等它处理完";
    assertThatThrownBy(() -> rebate.apply(ctx(w.o1), planB, w.a, "换方案", List.of(w.chainC("1.00", "3.00", "6.00"), w.chainB("1.00", "9.00"), w.chainD("1.00", "7.00"))))
        .satisfies(t -> {
          assertThat(biz(t).code()).isEqualTo(ReviewScopeOps.CONFLICT);
          assertThat(t.getMessage()).isEqualTo(expected);
          assertThat(biz(t).extra()).containsEntry("orderNo", pending);
        });
    assertThatThrownBy(() -> rebate.submit(ctx(w.o1), w.planA, w.caps("9.00"), "调低", List.of(w.chainC("1.00", "3.00", "5.00"), w.chainB("1.00", "8.00"))))
        .satisfies(t -> {
          assertThat(biz(t).code()).isEqualTo(ReviewScopeOps.CONFLICT);
          assertThat(t.getMessage()).isEqualTo(expected);
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM plan_version WHERE plan_id = ? AND status = 'PENDING'", Integer.class, w.planA)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM review_scope WHERE status = 'ACTIVE' AND order_no <> ? AND ib_id IN (?, ?, ?, ?)", Integer.class, pending,
        w.a, w.b, w.c, w.d)).isZero();
  }

  @Test
  @DisplayName("AC-09-51 \"标准 A\"已有待复核版本，再改一次上限提交：提示\"已有待复核版本\"，不生成第二个")
  void ac0951只能一个待复核() {
    World w = new World().standard();
    rebate.submit(ctx(w.o1), w.planA, w.caps("11.00"), "调高", List.of());
    assertThatThrownBy(() -> rebate.submit(ctx(w.o1), w.planA, w.caps("12.00"), "再调高", List.of())).satisfies(t -> {
      assertThat(biz(t).code()).isEqualTo("PENDING_EXISTS");
      assertThat(t.getMessage()).contains("已有待复核版本");
    });
    assertThatThrownBy(() -> rebate.saveDraft(ctx(w.o1), w.planA, w.caps("12.00"))).satisfies(t -> assertThat(biz(t).code()).isEqualTo("PENDING_EXISTS"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM plan_version WHERE plan_id = ? AND status = 'PENDING'", Integer.class, w.planA)).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-09-52（Amos 12-23 改）O1 自己复核自己提交的方案修改不让（不能审自己发起的单），O2 能复核；超管 SA 自己提交、自己复核链路额度 / 方案修改 / 更换方案都可以（管理员单人完成：审计标记 + 高级提醒）")
  void ac0952不能复核自己() {
    World w = new World().standard();
    Reviewer sa = superAdmin("超管 SA");
    String mine = (String) rebate.submit(ctx(w.o1), w.planA,
        List.of(new Cap(w.cell, new BigDecimal("11.00")), new Cap(new Cell(w.group, "", "XAUUSD"), new BigDecimal("12.00"))), "调高", List.of()).get("approvalNo");
    String saNo = (String) rebate.submitQuota(ctx(sa), w.d, "调整", w.rates(w.cell, new long[] {w.a, w.d}, "1.00", "8.00")).get("approvalNo");
    assertSelfRefused(w.o1, mine);
    assertThatThrownBy(() -> claim(w.o1, mine)).satisfies(t -> assertThat(t.getMessage()).isEqualTo("不能审自己发起的单"));
    assertThat(status(mine)).isEqualTo("PENDING");
    approve(sa, saNo);
    assertAdminAlone(saNo);
    assertSelfRefused(w.o1, w.quotaC("1.00", "4.00", "5.00")); // 链路额度（RB_QUOTA）非管理员自审照旧拦
    approve(w.o2, mine);
    assertThat(status(mine)).isEqualTo("APPROVED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ?", Integer.class, "ADMIN_ALONE:" + mine)).as("别人审的不发").isZero();
  }

  @Test
  @DisplayName("管理员单人完成（Amos 12-23）：超管自己提交方案修改（RB_PLAN）、自己复核通过 → 新版本生效、审计标记 + 高级提醒；O1 自己的仍 403")
  void adminAlonePlan() {
    World w = new World().standard();
    Reviewer sa = superAdmin("超管 SA");
    String no = (String) rebate.submit(ctx(sa), w.planA,
        List.of(new Cap(w.cell, new BigDecimal("11.00")), new Cap(new Cell(w.group, "", "XAUUSD"), new BigDecimal("12.00"))), "调高", List.of()).get("approvalNo");
    assertThat(jdbc.queryForObject("SELECT type FROM approval WHERE approval_no = ?", String.class, no)).isEqualTo("RB_PLAN");
    approve(sa, no);
    assertAdminAlone(no);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM plan_version WHERE plan_id = ? AND status = 'PENDING'", Integer.class, w.planA)).isZero();
    String o1No = (String) rebate.submit(ctx(w.o1), w.planA,
        List.of(new Cap(w.cell, new BigDecimal("11.50")), new Cap(new Cell(w.group, "", "XAUUSD"), new BigDecimal("12.00"))), "再调", List.of()).get("approvalNo");
    assertSelfRefused(w.o1, o1No);
  }

  @Test
  @DisplayName("管理员单人完成（Amos 12-23）：超管把\"标准 B\"应用到 A（RB_APPLY），自己领取、通过 → A 子树换绑标准 B、审计标记 + 高级提醒；O1 自己发起的仍 403")
  void adminAloneApply() {
    World w = new World().standard();
    Reviewer sa = superAdmin("超管 SA");
    long planB = w.planB("12.00");
    String o1No = (String) rebate.apply(ctx(w.o1), planB, w.a, "换方案", List.of(w.chainC("1.00", "3.00", "6.00"), w.chainB("1.00", "9.00"), w.chainD("1.00", "7.00")))
        .get("approvalNo");
    assertSelfRefused(w.o1, o1No);
    reject(w.o2, o1No, "先不换");
    String no = (String) rebate.apply(ctx(sa), planB, w.a, "换方案", List.of(w.chainC("1.00", "3.00", "6.00"), w.chainB("1.00", "9.00"), w.chainD("1.00", "7.00")))
        .get("approvalNo");
    approve(sa, no);
    assertAdminAlone(no);
    assertThat(jdbc.queryForList("SELECT plan_id FROM ib_node WHERE id IN (?, ?, ?, ?)", Long.class, w.a, w.b, w.c, w.d)).containsOnly(planB);
  }


  @Test
  @DisplayName("AC-09-55 链路额度退回：原因留空不让退；写\"B 太高\"退回后版本回到草稿，O1 收到带原因的站内信")
  void ac0955退回() {
    World w = new World().standard();
    String no = w.quotaC("1.00", "4.00", "5.00");
    claim(w.o2, no);
    long id = approvalId(no);
    assertThatThrownBy(() -> tx(() -> {
      center.reject(w.o2, id, "  ");
      return null;
    })).satisfies(t -> assertThat(biz(t).code()).isEqualTo("REASON_REQUIRED"));
    assertThat(status(no)).isEqualTo("CLAIMED");
    tx(() -> {
      center.reject(w.o2, id, "B 太高");
      return null;
    });
    assertThat(status(no)).isEqualTo("REJECTED");
    assertThat(jdbc.queryForObject("SELECT status FROM chain_quota_version WHERE bottom_ib_id = ? AND version_no = 2", String.class, w.c)).isEqualTo("DRAFT");
    assertThat(jdbc.queryForList("SELECT status FROM review_scope WHERE order_no = ?", String.class, no)).containsOnly("RELEASED");
    assertThat(jdbc.queryForList("SELECT params_json FROM staff_notice WHERE recipient_staff_id = ? AND event_code = 'E-39'", String.class, w.o1.staffId()).stream()
        .filter(x -> x.contains(no)).toList()).singleElement().asString().contains(no).contains("B 太高").contains("REJECTED");
    // 退回后可以再提交（用草稿那一版）
    String again = w.quotaC("1.00", "3.50", "5.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chain_quota_version WHERE bottom_ib_id = ?", Integer.class, w.c)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT approval_no FROM chain_quota_version WHERE bottom_ib_id = ? AND version_no = 2", String.class, w.c)).isEqualTo(again);
  }

  @Test
  @DisplayName("AC-09-58 以 D 为链底待复核 A 1.00 / D 8.50；之后\"标准 A\"上限调成 9.00 并生效：复核 D 那份不让通过（上限已变，请退回重填）；退回改成 D 8.00 再提交能通过")
  void ac0958上限变了() {
    World w = new World().standard();
    String dNo = (String) rebate.submitQuota(ctx(w.o1), w.d, "调整", w.rates(w.cell, new long[] {w.a, w.d}, "1.00", "8.50")).get("approvalNo");
    String capNo = (String) rebate.submit(ctx(w.o1), w.planA, w.caps("9.00"), "调低", List.of(w.chainC("1.00", "3.00", "5.00"), w.chainB("1.00", "8.00")))
        .get("approvalNo");
    approve(w.o2, capNo);
    assertThat(jdbc.queryForObject("SELECT status FROM plan_version WHERE plan_id = ? AND version_no = 2", String.class, w.planA)).isEqualTo("ACTIVE");
    assertThatThrownBy(() -> approve(w.o2, dNo)).satisfies(t -> {
      assertThat(biz(t).code()).isEqualTo("HANDLER_REJECTED");
      assertThat(biz(t).extra()).containsEntry("why", "CAP_CHANGED");
      assertThat(t.getMessage()).contains("上限已变，请退回重填");
    });
    assertThat(status(dNo)).isEqualTo("CLAIMED");
    assertThat(jdbc.queryForObject("SELECT status FROM chain_quota_version WHERE approval_no = ?", String.class, dNo)).isEqualTo("PENDING");
    reject(w.o2, dNo, "超上限");
    String again = (String) rebate.submitQuota(ctx(w.o1), w.d, "改到 9.00", w.rates(w.cell, new long[] {w.a, w.d}, "1.00", "8.00")).get("approvalNo");
    approve(w.o2, again);
    assertThat(jdbc.queryForObject("SELECT status FROM chain_quota_version WHERE approval_no = ?", String.class, again)).isEqualTo("ACTIVE");
  }

  @Test
  @DisplayName("AC-09-60 \"应用到 IB\"只能选顶级：可选列表里没有 B；直接调接口选 B 返回\"只能选顶级 IB\"")
  void ac0960只能选顶级() {
    World w = new World().standard();
    long planB = w.planB("12.00");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> tops = (List<Map<String, Object>>) rebate.options().get("tops");
    assertThat(tops).extracting(t -> t.get("id")).contains(w.a).doesNotContain(w.b, w.c, w.d);
    assertThatThrownBy(() -> rebate.apply(ctx(w.o1), planB, w.b, "换方案", List.of(w.chainC("1.00", "3.00", "6.00")))).satisfies(t -> {
      assertThat(biz(t).code()).isEqualTo("TOP_ONLY");
      assertThat(t.getMessage()).isEqualTo("只能选顶级 IB");
    });
    assertThatThrownBy(() -> rebate.applyPreview(planB, w.b)).satisfies(t -> assertThat(biz(t).code()).isEqualTo("TOP_ONLY"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval WHERE type = 'RB_APPLY' AND ref_id = ?", Integer.class, "IB-" + w.b)).isZero();
  }

  @Test
  @DisplayName("AC-09-63 \"标准 A\"新加格子 real\\std × Metals 上限 8.00 并通过：3 条链这一格都\"没填\"；提交的运营收到 1 条汇总提醒（方案、格子、3 条链没填）")
  void ac0963新加格子() {
    World w = new World().standard();
    Cell metals = new Cell(w.group, "Metals", "");
    String no = (String) rebate.submit(ctx(w.o1), w.planA, List.of(new Cap(w.cell, new BigDecimal("10.00")), new Cap(metals, new BigDecimal("8.00"))), "加格子",
        List.of()).get("approvalNo");
    approve(w.o2, no);
    var chains = rebate.chains(w.planA, 20, null, null);
    assertThat(chains.items()).hasSize(3).allSatisfy(c -> {
      assertThat(cellOf(c, metals.key()).get("filled")).isEqualTo(false);
      assertThat(cellOf(c, w.cell.key()).get("filled")).isEqualTo(true);
    });
    List<String> notes = jdbc.queryForList("SELECT params_json FROM staff_notice WHERE recipient_staff_id = ? AND event_code = 'RB-CELL'", String.class, w.o1.staffId());
    String plan = jdbc.queryForObject("SELECT name FROM rebate_plan WHERE id = ?", String.class, w.planA);
    assertThat(notes).singleElement().satisfies(p -> {
      var n = new tools.jackson.databind.ObjectMapper().readTree(p);
      assertThat(n.path("plan").asString()).isEqualTo(plan);
      assertThat(n.path("cells").asString()).isEqualTo(metals.label());
      assertThat(n.path("chains").asString()).isEqualTo("3");
    });
  }

  @Test
  @DisplayName("AC-09-53 夏令时结束那天（2026-11-01）服务器 08:30（两遍各一次）：另一棵树的链路额度、\"标准 B\"应用到 A 的单都不让通过（夏令时切换中，请 09:00 后再批），退回能点；07:59:59、09:00:00 都能通过")
  void ac0953夏令时() {
    clock.set(Instant.parse("2026-11-01T03:00:00Z"));
    // 三组数据：每组 = 另一棵树（X）的链路额度 + "标准 B" 应用到 A
    String[][] orders = new String[3][];
    World[] worlds = new World[3];
    for (int i = 0; i < 3; i++) {
      World a = new World().standard();
      World x = new World().standard();
      long planB = a.planB("12.00");
      String quota = x.quotaC("1.00", "4.00", "5.00");
      String apply = (String) rebate.apply(ctx(a.o1), planB, a.a, "换方案",
          List.of(a.chainC("1.00", "3.00", "6.00"), a.chainB("1.00", "9.00"), a.chainD("1.00", "7.00"))).get("approvalNo");
      orders[i] = new String[] {quota, apply};
      worlds[i] = a;
      claim(a.o2, quota);
      claim(a.o2, apply);
    }
    // 07:59:59（服务器，夏令时 GMT+3）= 04:59:59Z：能通过
    clock.set(Instant.parse("2026-11-01T04:59:59Z"));
    for (String no : orders[0]) approveClaimedBy(worlds[0].o2, no);
    // 08:30 第一遍（GMT+3，05:30Z）、第二遍（GMT+2，06:30Z）：都灰，单子留在审核中
    for (String t : List.of("2026-11-01T05:30:00Z", "2026-11-01T06:30:00Z")) {
      clock.set(Instant.parse(t));
      for (String no : orders[1]) {
        assertThatThrownBy(() -> approveClaimedBy(worlds[1].o2, no)).as(t + " " + no).satisfies(e -> {
          assertThat(biz(e).code()).isEqualTo(EffectiveTime.DST_END_HOUR);
          assertThat(e.getMessage()).isEqualTo("夏令时切换中，请 09:00 后再批");
        });
        assertThat(status(no)).isEqualTo("CLAIMED");
      }
    }
    // 退回照常
    long rid = approvalId(orders[1][0]);
    tx(() -> {
      center.reject(worlds[1].o2, rid, "夏令时这一小时先退回");
      return null;
    });
    assertThat(status(orders[1][0])).isEqualTo("REJECTED");
    // 09:00:00（GMT+2）= 07:00:00Z：能通过
    clock.set(Instant.parse("2026-11-01T07:00:00Z"));
    for (String no : orders[2]) approveClaimedBy(worlds[2].o2, no);
    approveClaimedBy(worlds[1].o2, orders[1][1]);
    for (String no : List.of(orders[0][0], orders[0][1], orders[2][0], orders[2][1], orders[1][1])) assertThat(status(no)).as(no).isEqualTo("APPROVED");
    assertThat(jdbc.queryForObject("SELECT effective_from_server FROM chain_quota_version WHERE approval_no = ? LIMIT 1", LocalDateTime.class, orders[0][0]))
        .isEqualTo(LocalDateTime.parse("2026-11-01T07:59:59"));
    assertThat(jdbc.queryForObject("SELECT effective_from_server FROM chain_quota_version WHERE approval_no = ? LIMIT 1", LocalDateTime.class, orders[2][1]))
        .isEqualTo(LocalDateTime.parse("2026-11-01T09:00:00"));
  }

  void approveClaimedBy(Reviewer by, String no) {
    approveClaimed(by, no);
  }
}
