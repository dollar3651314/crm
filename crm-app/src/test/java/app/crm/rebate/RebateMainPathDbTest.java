package app.crm.rebate;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.rebate.internal.Cells.Cap;
import app.crm.rebate.internal.Cells.Cell;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.context.annotation.Import;
import app.crm.testsupport.TestClockConfig;

/**
 * B5-1 主路径（任务书 -3）：新建方案 → 应用到顶级 IB（每条链一张表）→ 提交 → O2 领取复核 → 通过那一刻方案版本、每条链的新版本、
 * 整棵子树的方案绑定段同时生效，用这个方案的 IB 收到"额度已更新"。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b5-1-main", "crm.approval.claim-minutes=1440"})
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class RebateMainPathDbTest extends RebateTestSupport {

  @Test
  @DisplayName("AC-09-56 主路径：草稿方案应用到顶级 A，方案 v1 和 3 条链的新版本在同一张复核单里；O2 通过后方案版本、3 条链、A 子树 4 个 IB 的方案绑定段生效时刻相同，4 人收到 E-25")
  void ac0956主路径() {
    World w = new World();
    long plan = rebate.create(ctx(w.o1), w.name("标准 D"), w.caps("10.00"));
    // 编辑器：3 张表（以 B、C、D 为链底），上限预填 10.00
    Map<String, Object> pre = rebate.applyPreview(plan, w.a);
    assertThat((List<?>) pre.get("chains")).hasSize(3);
    assertThat(((Map<?, ?>) ((List<?>) pre.get("cells")).get(0)).get("cap")).isEqualTo("10.00");
    assertThat(pre.get("blocked")).isNull();

    Map<String, Object> r = rebate.apply(ctx(w.o1), plan, w.a, "上线",
        List.of(w.chainC("1.00", "3.00", "6.00"), w.chainB("3.00", "7.00"), w.chainD("1.00", "7.00")));
    String no = (String) r.get("approvalNo");
    assertThat(jdbc.queryForList("SELECT status FROM plan_version WHERE plan_id = ?", String.class, plan)).containsExactly("PENDING");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chain_quota_version WHERE approval_no = ? AND status = 'PENDING'", Integer.class, no)).isEqualTo(3);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ib_plan_binding WHERE ib_id IN (?, ?, ?, ?)", Integer.class, w.a, w.b, w.c, w.d)).isZero();

    clock.set(Instant.parse("2026-12-09T08:15:30.400Z")); // 服务器（GMT+2）10:15:30
    approve(w.o2, no);

    assertThat(jdbc.queryForMap("SELECT status, effective_from_server FROM plan_version WHERE plan_id = ?", plan))
        .containsEntry("status", "ACTIVE").containsEntry("effective_from_server", LocalDateTime.parse("2026-12-09T10:15:30"));
    assertThat(jdbc.queryForObject("SELECT status FROM rebate_plan WHERE id = ?", String.class, plan)).isEqualTo("ACTIVE");
    assertThat(jdbc.queryForList("SELECT DISTINCT effective_from_mt5_utc FROM chain_quota_version WHERE approval_no = ?", LocalDateTime.class, no))
        .containsExactly(LocalDateTime.parse("2026-12-09T08:15:30"));
    assertThat(jdbc.queryForList("SELECT status FROM chain_quota_version WHERE approval_no = ?", String.class, no)).containsOnly("ACTIVE");
    assertThat(jdbc.queryForList("SELECT ib_id FROM ib_plan_binding WHERE plan_id = ? AND effective_to_mt5_utc IS NULL"
        + " AND effective_from_mt5_utc = '2026-12-09 08:15:30' ORDER BY ib_id", Long.class, plan)).containsExactly(w.a, w.b, w.c, w.d);
    assertThat(jdbc.queryForList("SELECT plan_id FROM ib_node WHERE id IN (?, ?, ?, ?)", Long.class, w.a, w.b, w.c, w.d)).containsOnly(plan);
    // 人员快照：以 C 为链底 A 第 1 层、B 第 2 层、C 第 3 层；额度写进只增表
    long cv = jdbc.queryForObject("SELECT id FROM chain_quota_version WHERE approval_no = ? AND bottom_ib_id = ?", Long.class, no, w.c);
    assertThat(jdbc.queryForList("SELECT ib_id FROM chain_quota_member WHERE chain_version_id = ? ORDER BY layer", Long.class, cv)).containsExactly(w.a, w.b, w.c);
    assertThat(jdbc.queryForList("SELECT rate_per_lot FROM chain_quota WHERE chain_version_id = ? ORDER BY ib_id", BigDecimal.class, cv))
        .usingElementComparator(BigDecimal::compareTo).containsExactly(new BigDecimal("1.00"), new BigDecimal("3.00"), new BigDecimal("6.00"));
    assertThat(jdbc.queryForList("SELECT status FROM review_scope WHERE order_no = ?", String.class, no)).containsOnly("RELEASED");
    for (long ib : new long[] {w.a, w.b, w.c, w.d}) {
      assertThat(jdbc.queryForList("SELECT body_zh FROM customer_notice WHERE customer_id = ? AND event = 'E-25'", String.class, customerOf(ib)))
          .containsExactly("额度已更新，自 10:15:30（服务器时间）起按新额度");
    }
    // 方案列表、使用这个方案的 IB 链
    Map<String, Object> d = rebate.detail(plan);
    assertThat(d.get("chainCount")).isEqualTo(3L);
    var chains = rebate.chains(plan, 10, null, null);
    assertThat(chains.total()).isEqualTo(3);
    assertThat(chains.stats()).containsEntry("active", 3L);
  }

  @Test
  @DisplayName("AC-09-01 主路径：O1 把这一格上限改成 11.00、加单个产品 XAUUSD 上限 12.00 提交；O2 在 10:15:30 通过 → v2 生效中、v1 已取代，A、B、C、D 收到\"额度已更新，自 10:15:30（服务器时间）起按新额度\"")
  void ac0901改上限() {
    World w = new World().standard();
    jdbc.update("DELETE FROM customer_notice WHERE event = 'E-25' AND customer_id IN (?, ?, ?, ?)", customerOf(w.a), customerOf(w.b), customerOf(w.c),
        customerOf(w.d));
    Map<String, Object> r = rebate.submit(ctx(w.o1), w.planA,
        List.of(new Cap(w.cell, new BigDecimal("11.00")), new Cap(new Cell(w.group, "", "XAUUSD"), new BigDecimal("12.00"))), "调高", List.of());
    String no = (String) r.get("approvalNo");
    assertThat(jdbc.queryForList("SELECT status FROM plan_version WHERE plan_id = ? ORDER BY version_no", String.class, w.planA))
        .containsExactly("ACTIVE", "PENDING");
    clock.set(Instant.parse("2026-12-09T08:15:30Z"));
    approve(w.o2, no);
    assertThat(jdbc.queryForList("SELECT status FROM plan_version WHERE plan_id = ? ORDER BY version_no", String.class, w.planA))
        .containsExactly("SUPERSEDED", "ACTIVE");
    assertThat(jdbc.queryForObject("SELECT effective_from_server FROM plan_version WHERE plan_id = ? AND version_no = 2", LocalDateTime.class, w.planA))
        .isEqualTo(LocalDateTime.parse("2026-12-09T10:15:30"));
    assertThat(jdbc.queryForObject("SELECT effective_to_mt5_utc FROM plan_version WHERE plan_id = ? AND version_no = 1", LocalDateTime.class, w.planA))
        .isEqualTo(LocalDateTime.parse("2026-12-09T08:15:30"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM plan_rule r JOIN plan_version v ON v.id = r.plan_version_id WHERE v.plan_id = ? AND v.version_no = 2",
        Integer.class, w.planA)).isEqualTo(2);
    for (long ib : new long[] {w.a, w.b, w.c, w.d}) {
      assertThat(jdbc.queryForList("SELECT body_zh FROM customer_notice WHERE customer_id = ? AND event = 'E-25'", String.class, customerOf(ib)))
          .containsExactly("额度已更新，自 10:15:30（服务器时间）起按新额度");
    }
  }
}
