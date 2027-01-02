package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.time.ServerTime;
import app.crm.rebate.api.CommissionCalcOps.Outcome;
import app.crm.rebate.internal.CommissionQuery;
import java.math.BigDecimal;
import java.sql.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * B5-2 主流程（C166）：MT5 一笔平仓 → 一轮拉到、按成交时刻的方案和链路额度给链上每人一条明细 → 同一事务里业绩"平仓"、统计、日闸 →
 * 后台佣金明细接口（{@code GET /api/admin/commission/items} 背后的 {@link CommissionQuery}）看得到这笔和各 IB 的佣金、统计卡是当前筛选合计。
 * 造数沿用契约 E 的那一套（{@link CommissionCalcContractSupport}，原样不改）。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b52-main"})
@ActiveProfiles("test")
@Import(CommissionCalcContractSupport.Config.class)
class CommissionMainPathTest extends CommissionCalcContractSupport {
  @Autowired
  CommissionQuery query;
  @Autowired
  org.springframework.core.env.Environment env;

  /**
   * 测试隔离（B201，#95 复审）：本用例的那天、前一天的日闸用迁移账号清掉（运行账号没有 DELETE）。本机复用的库里同一天可能留着以前跑出来的
   * "已结 / 结算中"（日期按 DAY 计数，每次运行从头数），那样明细会进"发现那天"、日闸也不是开放，断言就不稳。只清这两天，不碰别的。
   */
  @org.junit.jupiter.api.BeforeEach
  void openGates() throws Exception {
    java.time.LocalDate day = ServerTime.serverDay(now);
    try (var c = LockWaits.connect(env); var ps = c.prepareStatement("DELETE FROM day_gate WHERE server_day IN (?, ?)")) {
      ps.setDate(1, Date.valueOf(day));
      ps.setDate(2, Date.valueOf(day.minusDays(1)));
      ps.executeUpdate();
    }
  }

  @Test
  @DisplayName("B5-2 主流程：一笔 1.00 手平仓 → 明细 A 1.00 / B 3.00 / C 6.00 待结算、业绩平仓 1.00 手、统计、日闸开放进当天；后台明细按账号筛出 3 条、合计 10.00")
  void mainPath() {
    var d = out(w.budi, now.minusSeconds(240), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    var day = ServerTime.serverDay(d.time());

    // 同一事务写的：业绩"平仓"、统计、日闸（明细 settle_day = 成交的服务器日）
    assertThat(jdbc.queryForObject("SELECT amount FROM perf_event WHERE event_type = 'CLOSE' AND source_id = ?", BigDecimal.class, String.valueOf(d.deal())))
        .isEqualByComparingTo("1.00");
    assertThat(jdbc.queryForObject("SELECT status FROM day_gate WHERE server_day = ?", String.class, Date.valueOf(day))).isEqualTo("OPEN");
    assertThat(jdbc.queryForList("SELECT DISTINCT settle_day FROM commission_item WHERE deal = ?", java.time.LocalDate.class, d.deal())).containsExactly(day);
    assertThat(jdbc.queryForObject("SELECT amount FROM commission_agg_daily WHERE server_day = ? AND ib_id = ? AND group_name = ?", BigDecimal.class,
        Date.valueOf(day), w.c, w.group)).isEqualByComparingTo("6.00");

    // 后台看得到
    var page = query.items(new CommissionQuery.Filter(day.toString(), day.toString(), w.budi, null, null), 10, null);
    assertThat(page.total()).isEqualTo(3);
    assertThat(page.stats()).containsEntry("items", 3L).containsEntry("deals", 1L).containsEntry("amount", "10.00");
    List<String> lines = page.items().stream().map(m -> m.get("ibId") + "=" + m.get("amount") + "@" + m.get("layer")).sorted().toList();
    assertThat(lines).containsExactlyInAnyOrder(w.a + "=1.00@1", w.b + "=3.00@2", w.c + "=6.00@3");
    for (Map<String, Object> m : page.items()) {
      assertThat(m).containsEntry("deal", d.deal()).containsEntry("login", w.budi).containsEntry("status", "PENDING").containsEntry("lots", "1");
    }
    // 按成交号筛、翻页（每页 10 条最少，这里只有 3 条：没有下一页）
    var byDeal = query.items(new CommissionQuery.Filter(null, null, null, d.deal(), null), 10, null);
    assertThat(byDeal.total()).isEqualTo(3);
    assertThat(byDeal.next()).isNull();
  }

  @Test
  @DisplayName("B5-2 一批一个事务（6.5）：520 笔，第 510 笔写完后抛异常 → 正好前 500 笔（第一批）提交，第二批全部回滚、后 20 笔仍是待算；游标不动，重跑后 520 笔都算完")
  void batchIsOneTransaction() {
    List<CommissionCalcMt5Fake.Deal> ds = new java.util.ArrayList<>();
    java.time.Instant t0 = now.minus(java.time.Duration.ofMinutes(9));
    for (int i = 0; i < 520; i++) ds.add(out(w.budi, t0.plusSeconds(i / 2), w.eur, 10_000));
    var cursorBefore = jdbc.queryForObject("SELECT pulled_to_mt5_utc FROM pull_cursor WHERE stream = 'DEAL'", java.time.LocalDateTime.class);
    java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
    hook.action = deal -> {
      if (n.incrementAndGet() == 510) throw new IllegalStateException("B5-2：模拟第二批中途出错");
    };
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> ops.runRound()).hasMessageContaining("第二批中途出错");
    hook.action = deal -> {};
    long done = ds.stream().filter(d -> !ops.itemsOf(d.deal()).isEmpty()).count();
    assertThat(done).isEqualTo(500);
    assertThat(ds.subList(500, 520)).allSatisfy(d -> assertThat(ops.stateOf(d.deal())).contains(app.crm.rebate.api.CommissionCalcOps.DealState.PENDING));
    assertThat(jdbc.queryForObject("SELECT pulled_to_mt5_utc FROM pull_cursor WHERE stream = 'DEAL'", java.time.LocalDateTime.class)).isEqualTo(cursorBefore);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(ds).allSatisfy(d -> assertThat(amounts(d.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00")));
  }

  @Test
  @DisplayName("crm-ops#2 时钟挡住 40 分钟后补算：挡住期间每轮 PAUSED_CLOCK、不拉、游标不动；恢复后一轮从游标 − 10 分钟补拉，挡住期间的成交一笔不漏、每笔只一组明细；"
      + "挡住前算过的不重复；离现在不到 2 分钟的留给下一轮")
  void clockPauseBackfill() {
    java.util.function.Supplier<java.time.LocalDateTime> cursor = () -> jdbc.queryForObject("SELECT pulled_to_mt5_utc FROM pull_cursor WHERE stream = 'DEAL'",
        java.time.LocalDateTime.class);
    var before = out(w.budi, now.minusSeconds(240), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(amounts(before.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
    java.time.LocalDateTime cursorAtPause = cursor.get();
    // 挡住：最近两条样本相差 39 秒（> 30 秒）
    clockSample(1_000);
    clockSample(40_000);
    List<CommissionCalcMt5Fake.Deal> during = List.of(out(w.budi, now.plusSeconds(60), w.eur, 10_000), out(w.budi, now.plus(java.time.Duration.ofMinutes(10)), w.eur, 10_000),
        out(w.budi, now.plus(java.time.Duration.ofMinutes(25)), w.eur, 10_000), out(w.budi, now.plus(java.time.Duration.ofMinutes(37)), w.eur, 10_000));
    var tooNew = out(w.budi, now.plus(java.time.Duration.ofMinutes(39)), w.eur, 10_000);
    for (int m : new int[] {5, 15, 30}) {
      clock.set(now.plus(java.time.Duration.ofMinutes(m)));
      int calls = mt5.batchCalls();
      assertThat(ops.runRound().outcome()).as("第 %d 分钟", m).isEqualTo(Outcome.PAUSED_CLOCK);
      assertThat(mt5.batchCalls()).as("挡住时不拉").isEqualTo(calls);
      assertThat(cursor.get()).as("挡住时游标不动").isEqualTo(cursorAtPause);
    }
    assertThat(during).allSatisfy(d -> assertThat(ops.stateOf(d.deal())).as("挡住时不入库").isEmpty());
    // 恢复：再来一条和上一条一致的样本（相差 0.5 秒、偏差在 60 秒内）
    clock.set(now.plus(java.time.Duration.ofMinutes(40)));
    clockSample(40_500);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(during).allSatisfy(d -> assertThat(amounts(d.deal())).as("deal %d 补算", d.deal()).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00")));
    assertThat(ops.itemsOf(tooNew.deal())).as("MT5 现在 = crm 现在 + 40.5 秒，窗口终点 = 它 − 2 分钟，39 分的这笔还没到").isEmpty();
    assertThat(amounts(before.deal())).as("挡住前算过的不重复").containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
    clock.set(now.plus(java.time.Duration.ofMinutes(45)));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(amounts(tooNew.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
    List<Long> all = new java.util.ArrayList<>(List.of(before.deal(), tooNew.deal()));
    during.forEach(d -> all.add(d.deal()));
    for (long deal : all) {
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM commission_item WHERE deal = ?", Integer.class, deal)).as("deal %d 只一组明细（3 人）", deal).isEqualTo(3);
    }
  }
}
