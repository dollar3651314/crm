package app.crm.rebate;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.ib.api.ReviewScopeOps;
import app.crm.rebate.internal.Cells.Rate;
import app.crm.rebate.internal.RebateService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.context.annotation.Import;
import app.crm.testsupport.TestClockConfig;

/**
 * "只能一个"（任务书 -3 B5-1）：8 个线程同时发起、5 轮，每轮只能成功一个，其余回 409（已有待复核版本 / 有在审的单 / 结构正在变化），
 * 库里只留一份待复核。去锁变异的做法和结果写在 PR 说明里（本机跑：去掉锁 + 临时去掉库里的唯一键兜底 → 本用例红；只去唯一键、留着锁 → 绿）。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b5-1-conc", "crm.approval.claim-minutes=1440"})
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class RebateConcurrencyDbTest extends RebateTestSupport {
  static final int THREADS = 8;
  static final int ROUNDS = 5;
  static final Set<String> LOSER_CODES = Set.of(RebateService.PENDING_EXISTS, ReviewScopeOps.CONFLICT, ReviewScopeOps.STRUCTURE_BUSY);

  /** 8 个线程在同一时刻开跑，返回成功几个；失败的必须是 409 且是上面三种之一 */
  int race(List<Callable<Object>> jobs) throws Exception {
    ExecutorService ex = Executors.newFixedThreadPool(jobs.size());
    try {
      CountDownLatch go = new CountDownLatch(1);
      List<Future<Object>> fs = new ArrayList<>();
      for (Callable<Object> j : jobs) fs.add(ex.submit(() -> {
        go.await();
        return j.call();
      }));
      go.countDown();
      int ok = 0;
      for (Future<Object> f : fs) {
        try {
          f.get(60, TimeUnit.SECONDS);
          ok++;
        } catch (java.util.concurrent.ExecutionException e) {
          assertThat(e.getCause()).isInstanceOfSatisfying(BizException.class, b -> {
            assertThat(b.status()).isEqualTo(409);
            assertThat(b.code()).isIn(LOSER_CODES);
          });
        }
      }
      return ok;
    } finally {
      ex.shutdownNow();
    }
  }

  @Test
  @DisplayName("只能一个 ①：同一方案 8 人同时提交新版本（8 线程 × 5 轮）→ 每轮只成功一个，其余\"已有待复核版本\"，库里只有一个待复核版本")
  void samePlanConcurrentSubmit() throws Exception {
    for (int round = 0; round < ROUNDS; round++) {
      World w = new World().standard();
      List<Callable<Object>> jobs = new ArrayList<>();
      for (int i = 0; i < THREADS; i++) {
        AdminContext c = ctx(staff("运营 " + i));
        String cap = "1" + i + ".00";
        jobs.add(() -> rebate.submit(c, w.planA, w.caps(cap), "并发 " + cap, List.of()));
      }
      assertThat(race(jobs)).as("第 %d 轮成功几个", round + 1).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM plan_version WHERE plan_id = ? AND status = 'PENDING'", Integer.class, w.planA)).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval WHERE type = 'RB_PLAN' AND JSON_EXTRACT(payload_json, '$.planId') = ?", Integer.class,
          w.planA)).isEqualTo(1);
    }
  }

  @Test
  @DisplayName("只能一个 ②：同一子树同时发起更换方案（4 线程）和链路额度（4 线程）（× 5 轮）→ 每轮只成功一个，其余\"有在审的单\"或\"已有待复核版本\"，在审登记只有一张单")
  void sameSubtreeApplyVsQuota() throws Exception {
    for (int round = 0; round < ROUNDS; round++) {
      World w = new World().standard();
      long planB = rebate.create(ctx(w.o1), w.name("标准 B"), w.caps("12.00"));
      approve(w.o2, (String) rebate.submit(ctx(w.o1), planB, null, "上线", List.of()).get("approvalNo"));
      List<Callable<Object>> jobs = new ArrayList<>();
      for (int i = 0; i < THREADS; i++) {
        AdminContext c = ctx(staff("运营 " + i));
        if (i % 2 == 0) {
          jobs.add(() -> rebate.apply(c, planB, w.a, "换方案", List.of(w.chainC("1.00", "3.00", "6.00"), w.chainB("3.00", "7.00"), w.chainD("1.00", "7.00"))));
        } else {
          String r = "5.0" + i;
          List<Rate> rates = w.rates(w.cell, new long[] {w.a, w.b, w.c}, "1.00", "3.00", r);
          jobs.add(() -> rebate.submitQuota(c, w.c, "调整", rates));
        }
      }
      assertThat(race(jobs)).as("第 %d 轮成功几个", round + 1).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT order_no) FROM review_scope WHERE status = 'ACTIVE' AND role = 'IB' AND ib_id IN (?, ?, ?, ?)",
          Integer.class, w.a, w.b, w.c, w.d)).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chain_quota_version WHERE bottom_ib_id = ? AND status = 'PENDING'", Integer.class, w.c))
          .isEqualTo(1);
      Map<String, Object> pending = jdbc.queryForMap("SELECT COUNT(*) AS n FROM approval WHERE type IN ('RB_APPLY', 'RB_QUOTA') AND status = 'PENDING'"
          + " AND JSON_CONTAINS(payload_json, CAST(? AS JSON), '$.customers')", String.valueOf(customerOf(w.c)));
      assertThat(((Number) pending.get("n")).intValue()).isEqualTo(1);
    }
  }
}
