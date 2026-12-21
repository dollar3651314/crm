package app.crm.rebate;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.rebate.internal.Cells.Rate;
import app.crm.rebate.internal.RebateService.ChainInput;
import app.crm.testsupport.TestClockConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * 复核一侧的锁（PR #90 审查 🔴 和补的去锁变异）：8 线程 × 5 轮真并发。每组的去锁变异做法、两次输出写在 PR 说明里。
 * <ul>
 *   <li>① 更换方案复核通过 vs 同一方案存草稿：复核先锁方案行（和发起路径"方案行 → 版本表"同序），不会死锁；去掉复核里新加的锁方案行 → 死锁、本用例红。</li>
 *   <li>② 方案调低上限（超额链在 Y 树）复核通过 vs 这个方案在 A 树一条链的额度复核通过（AC-09-58 真并发版）：两张单不在同一棵树，顶级锁不串行，
 *       只靠版本层的锁（方案行、方案版本、绑定段、链版本）串行；只能通过一张。</li>
 *   <li>③ 把方案应用到 A 树的复核通过 vs 这个方案调低上限（没有超额链、不登记在审）复核通过：同样只靠版本层的锁串行，只能通过一张。</li>
 *   <li>④ 方案 P 调低上限（超额链在 Y 树）vs A 树从 P 换走（发起时）：两边没有共用的唯一键，只靠在审登记的加锁读判冲突。
 *       契约 H 的冲突表这一对不对称：换方案已在审 → 调低上限按"方案"列冲突；调低上限已在审 → 换方案按"链路额度"列只看子树，别的树不冲突（契约测试第 105 行）。
 *       所以两张都发起成功只能是调低上限先登记；登记行 id 反过来（换方案先登记、调低上限后登记还成功）就是加锁读没起作用。</li>
 * </ul>
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b5-1-lock", "crm.approval.claim-minutes=1440"})
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class RebateReviewLockDbTest extends RebateTestSupport {
  static final int THREADS = 8;
  static final int ROUNDS = 5;

  /** 同时开跑；返回每个任务的结果（成功 = null，失败 = BizException）。不是 BizException 的（死锁、锁超时漏出来的）直接判红 */
  List<BizException> race(List<Callable<Object>> jobs) throws Exception {
    ExecutorService ex = Executors.newFixedThreadPool(jobs.size());
    try {
      CountDownLatch go = new CountDownLatch(1);
      List<Future<Object>> fs = new ArrayList<>();
      for (Callable<Object> j : jobs) fs.add(ex.submit(() -> {
        go.await();
        return j.call();
      }));
      go.countDown();
      List<BizException> out = new ArrayList<>();
      for (Future<Object> f : fs) {
        try {
          f.get(90, TimeUnit.SECONDS);
          out.add(null);
        } catch (java.util.concurrent.ExecutionException e) {
          assertThat(e.getCause()).as("只许业务错误，不许死锁 / 锁超时漏出来").isInstanceOf(BizException.class);
          out.add((BizException) e.getCause());
        }
      }
      return out;
    } finally {
      ex.shutdownNow();
    }
  }

  void claimOnly(Reviewer by, String no) {
    long id = approvalId(no);
    tx(() -> center.claim(by, id));
  }

  Callable<Object> approving(Reviewer by, String no) {
    long id = approvalId(no);
    return () -> tx(() -> {
      center.approve(by, id);
      return null;
    });
  }

  String status(String no) {
    return jdbc.queryForObject("SELECT status FROM approval WHERE approval_no = ?", String.class, no);
  }

  /** 方案 plan 应用到一棵新树 Y（Y → Y1，一条链 Y 1.00 / Y1 9.00 = 10.00），通过；返回 Y1 */
  long treeY(World w, long plan) {
    long y = newIb(null, "Y");
    long y1 = newIb(y, "Y1");
    String no = (String) rebate.apply(ctx(w.o1), plan, y, "上线", List.of(new ChainInput(y1, w.rates(w.cell, new long[] {y, y1}, "1.00", "9.00")))).get("approvalNo");
    approve(w.o2, no);
    return y1;
  }

  /** "标准 A"应用到 A，三条链都 ≤ 9.00（C 1/3/5、B 1/8、D 1/7），通过 */
  World low() {
    World w = new World();
    w.planA = rebate.create(ctx(w.o1), w.name("标准 A"), w.caps("10.00"));
    approve(w.o2, (String) rebate.submit(ctx(w.o1), w.planA, null, "上线", List.of()).get("approvalNo"));
    String no = (String) rebate.apply(ctx(w.o1), w.planA, w.a, "上线", List.of(w.chainC("1.00", "3.00", "5.00"), w.chainB("1.00", "8.00"), w.chainD("1.00", "7.00")))
        .get("approvalNo");
    approve(w.o2, no);
    return w;
  }

  @Test
  @DisplayName("锁顺序 ①：更换方案复核通过（4 线程）vs 同一方案存草稿（4 线程）× 5 轮：不死锁，复核通过、草稿存上")
  void applyApproveVsSaveDraft() throws Exception {
    for (int round = 0; round < ROUNDS; round++) {
      World w = new World().standard();
      long planB = rebate.create(ctx(w.o1), w.name("标准 B"), w.caps("12.00"));
      approve(w.o2, (String) rebate.submit(ctx(w.o1), planB, null, "上线", List.of()).get("approvalNo"));
      String no = (String) rebate.apply(ctx(w.o1), planB, w.a, "换方案", List.of(w.chainC("1.00", "3.00", "6.00"), w.chainB("3.00", "7.00"), w.chainD("1.00", "7.00")))
          .get("approvalNo");
      claimOnly(w.o2, no);
      List<Callable<Object>> jobs = new ArrayList<>();
      for (int i = 0; i < THREADS; i++) {
        if (i % 2 == 0) {
          jobs.add(approving(w.o2, no));
        } else {
          AdminContext c = ctx(staff("运营 " + i));
          String cap = "1" + (3 + i) + ".00";
          jobs.add(() -> {
            rebate.saveDraft(c, planB, w.caps(cap));
            return null;
          });
        }
      }
      List<BizException> r = race(jobs);
      for (int i = 1; i < THREADS; i += 2) assertThat(r.get(i)).as("第 %d 轮存草稿", round + 1).isNull();
      assertThat(status(no)).as("第 %d 轮", round + 1).isEqualTo("APPROVED");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM plan_version WHERE plan_id = ? AND status = 'DRAFT'", Integer.class, planB)).isEqualTo(1);
    }
  }

  @Test
  @DisplayName("锁顺序 ②（AC-09-58 真并发版）：方案调低上限到 9.00（超额链在 Y 树）复核通过 vs A 树以 D 为链底 A 1.00 / D 8.50 复核通过，各 4 线程 × 5 轮：只能通过一张")
  void lowerCapVsQuotaOtherTree() throws Exception {
    for (int round = 0; round < ROUNDS; round++) {
      World w = low();
      long y1 = treeY(w, w.planA);
      long y = jdbc.queryForObject("SELECT parent_ib_id FROM ib_node WHERE id = ?", Long.class, y1);
      String quota = (String) rebate.submitQuota(ctx(w.o1), w.d, "调整", w.rates(w.cell, new long[] {w.a, w.d}, "1.00", "8.50")).get("approvalNo");
      String lower = (String) rebate.submit(ctx(w.o1), w.planA, w.caps("9.00"), "调低",
          List.of(new ChainInput(y1, w.rates(w.cell, new long[] {y, y1}, "1.00", "8.00")))).get("approvalNo");
      claimOnly(w.o2, quota);
      claimOnly(w.o2, lower);
      List<Callable<Object>> jobs = new ArrayList<>();
      for (int i = 0; i < THREADS; i++) jobs.add(approving(w.o2, i % 2 == 0 ? quota : lower));
      race(jobs);
      List<String> st = List.of(status(quota), status(lower));
      assertThat(st).as("第 %d 轮：链路额度 / 调低上限", round + 1).containsOnlyOnce("APPROVED");
    }
  }

  @Test
  @DisplayName("锁顺序 ③：方案应用到 A 树（每条链 10.00）复核通过 vs 同一方案调低上限到 9.00（当时没有超额链）复核通过，各 4 线程 × 5 轮：只能通过一张")
  void applyVsPlanApprove() throws Exception {
    for (int round = 0; round < ROUNDS; round++) {
      World w = new World();
      long plan = rebate.create(ctx(w.o1), w.name("标准 P"), w.caps("10.00"));
      approve(w.o2, (String) rebate.submit(ctx(w.o1), plan, null, "上线", List.of()).get("approvalNo"));
      String apply = (String) rebate.apply(ctx(w.o1), plan, w.a, "上线", List.of(w.chainC("1.00", "3.00", "6.00"), w.chainB("1.00", "9.00"), w.chainD("1.00", "7.00")))
          .get("approvalNo");
      String lower = (String) rebate.submit(ctx(w.o1), plan, w.caps("9.00"), "调低", List.of()).get("approvalNo");
      claimOnly(w.o2, apply);
      claimOnly(w.o2, lower);
      List<Callable<Object>> jobs = new ArrayList<>();
      for (int i = 0; i < THREADS; i++) jobs.add(approving(w.o2, i % 2 == 0 ? apply : lower));
      race(jobs);
      assertThat(List.of(status(apply), status(lower))).as("第 %d 轮：应用到 IB / 调低上限", round + 1).containsOnlyOnce("APPROVED");
    }
  }

  @Test
  @DisplayName("在审互斥 ④：方案 P 调低上限（超额链在 Y 树，4 线程）vs A 树从 P 换到 P2（4 线程）同时发起 × 5 轮：各自最多一张；换方案已在审时调低上限登记不上（冲突表\"方案\"列）")
  void lowerCapVsChangeAway() throws Exception {
    for (int round = 0; round < ROUNDS; round++) {
      World w = low();
      long y1 = treeY(w, w.planA);
      long y = jdbc.queryForObject("SELECT parent_ib_id FROM ib_node WHERE id = ?", Long.class, y1);
      long p2 = rebate.create(ctx(w.o1), w.name("标准 P2"), w.caps("12.00"));
      approve(w.o2, (String) rebate.submit(ctx(w.o1), p2, null, "上线", List.of()).get("approvalNo"));
      List<Callable<Object>> jobs = new ArrayList<>();
      for (int i = 0; i < THREADS; i++) {
        AdminContext c = ctx(staff("运营 " + i));
        if (i % 2 == 0) {
          List<Rate> r = w.rates(w.cell, new long[] {y, y1}, "1.00", "8.0" + i);
          jobs.add(() -> rebate.submit(c, w.planA, w.caps("9.00"), "调低", List.of(new ChainInput(y1, r))));
        } else {
          jobs.add(() -> rebate.apply(c, p2, w.a, "换走", List.of(w.chainC("1.00", "3.00", "5.00"), w.chainB("1.00", "8.00"), w.chainD("1.00", "7.00"))));
        }
      }
      List<BizException> r = race(jobs);
      long lowOk = 0;
      long changeOk = 0;
      for (int i = 0; i < THREADS; i++) {
        if (r.get(i) != null) continue;
        if (i % 2 == 0) lowOk++;
        else changeOk++;
      }
      assertThat(lowOk).as("第 %d 轮调低上限成功几张", round + 1).isLessThanOrEqualTo(1);
      assertThat(changeOk).as("第 %d 轮换方案成功几张", round + 1).isLessThanOrEqualTo(1);
      assertThat(lowOk + changeOk).as("第 %d 轮", round + 1).isGreaterThanOrEqualTo(1);
      if (lowOk == 1 && changeOk == 1) {
        // 契约 H 冲突表：先有在审的调低上限、后发起换方案 → 不冲突（按"链路额度"列看子树，别的树不冲突，契约测试第 105 行）；
        // 反过来先有在审的换方案、后发起调低上限 → 按"方案"列冲突。所以两张都在，只能是调低上限先登记成功（登记行的 id 更小）
        Long lowFirst = jdbc.queryForObject("SELECT MIN(id) FROM review_scope WHERE status = 'ACTIVE' AND kind = 'PLAN_LOWER_CAP' AND plan_id = ?", Long.class, w.planA);
        Long changeFirst = jdbc.queryForObject("SELECT MIN(id) FROM review_scope WHERE status = 'ACTIVE' AND kind = 'PLAN_CHANGE' AND plan_id = ?", Long.class, w.planA);
        assertThat(lowFirst).as("第 %d 轮：换方案已在审时调低上限不许登记成功", round + 1).isLessThan(changeFirst);
      }
    }
  }

  @Test
  @DisplayName("锁顺序 ⑤：提交链路额度在登记在审范围之后先锁方案行（和存草稿 / 提交方案 / 应用方案、复核同序）。复核的顺序是方案行 → 链路额度版本："
      + "别的事务压着方案行时提交在等、还没碰链路额度版本，那个事务接着锁这条链的版本不被挡（不死锁），放开后提交成功")
  void submitQuotaLocksPlanFirst() throws Exception {
    World w = new World().standard();
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch goChain = new CountDownLatch(1);
    ExecutorService ex = Executors.newFixedThreadPool(2);
    try {
      // 照复核的版本层顺序：先方案行，再这条链的链路额度版本（FOR UPDATE）
      Future<Object> review = ex.submit(() -> tx(() -> {
        jdbc.queryForList("SELECT p.id FROM rebate_plan p WHERE p.id = ? FOR UPDATE OF p", w.planA);
        held.countDown();
        try {
          goChain.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return jdbc.queryForList("SELECT v.id FROM chain_quota_version v WHERE v.bottom_ib_id = ? ORDER BY v.id FOR UPDATE OF v", w.d);
      }));
      assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
      AdminContext c = ctx(w.o1);
      Future<Object> quota = ex.submit(() -> rebate.submitQuota(c, w.d, "调整", w.rates(w.cell, new long[] {w.a, w.d}, "1.00", "8.00")).get("approvalNo"));
      Thread.sleep(1500);
      assertThat(quota.isDone()).as("方案行被锁着时，提交链路额度应该在等").isFalse();
      goChain.countDown();
      assertThat(review.get(30, TimeUnit.SECONDS)).as("先锁方案行的事务接着锁链路额度版本：不许被提交挡住、不许死锁").isNotNull();
      String no = (String) quota.get(30, TimeUnit.SECONDS);
      assertThat(status(no)).isEqualTo("PENDING");
    } finally {
      goChain.countDown();
      ex.shutdownNow();
    }
  }
}
