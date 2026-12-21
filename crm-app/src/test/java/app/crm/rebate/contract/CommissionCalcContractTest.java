package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.rebate.api.CommissionCalcOps.DealState;
import app.crm.rebate.api.CommissionCalcOps.Outcome;
import app.crm.rebate.api.CommissionCalcOps.Round;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * 契约 E 算佣（第 5 批 B5-2；接口 {@code app.crm.rebate.api.CommissionCalcOps} 的类注释逐条）。我方写，外包原样放进仓库、不许改；
 * 外包实现接口 + 写一个 {@link CommissionCalcFixture} 的 bean。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-contract-e"})
@ActiveProfiles("test")
@Import(CommissionCalcContractSupport.Config.class)
class CommissionCalcContractTest extends CommissionCalcContractSupport {

  @Test
  @DisplayName("F1 普通平仓：IN 不计佣、不写明细；OUT 1.00 手按链底 C 的链 C 6.00、B 3.00、A 1.00，三条待结算，记链路额度版本、服务器日")
  void f1() {
    var in = deal(w.budi, now.minusSeconds(300), 0, 0, w.eur, 10_000, 0);
    var out = out(w.budi, now.minusSeconds(240), w.eur, 10_000);
    Round r = ops.runRound();
    assertThat(r.outcome()).isEqualTo(Outcome.DONE);
    assertThat(r.pulled()).isEqualTo(2);
    assertThat(ops.stateOf(in.deal())).contains(DealState.NOT_COUNTED);
    assertThat(ops.itemsOf(in.deal())).isEmpty();
    assertThat(ops.stateOf(out.deal())).contains(DealState.CALCULATED);
    assertThat(amounts(out.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
    checkItems(out, w.chainC);
  }

  @Test
  @DisplayName("F2 部分平仓、四舍五入到分：0.37 → C 2.22 / B 1.11 / A 0.37，0.63 → 3.78 / 1.89 / 0.63；单个产品格 6.25 × 0.33 = 2.0625 → 2.06、2.75 × 0.33 → 0.91；"
      + "INOUT 只算平仓量（F5）、OUT_BY 照算（F4）")
  void f2() {
    var p1 = out(w.budi, now.minusSeconds(300), w.eur, 3_700);
    var p2 = out(w.budi, now.minusSeconds(290), w.eur, 6_300);
    var g = out(w.budi, now.minusSeconds(280), w.gbp, 3_300);
    var inout = deal(w.budi, now.minusSeconds(270), 1, 2, w.eur, 15_000, 10_000);
    var outBy = deal(w.budi, now.minusSeconds(260), 0, 3, w.eur, 6_000, 6_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(amounts(p1.deal())).containsExactly(is(w.a, "0.37"), is(w.b, "1.11"), is(w.c, "2.22"));
    assertThat(amounts(p2.deal())).containsExactly(is(w.a, "0.63"), is(w.b, "1.89"), is(w.c, "3.78"));
    assertThat(amounts(g.deal())).containsExactly(is(w.a, "0.33"), is(w.b, "0.91"), is(w.c, "2.06"));
    assertThat(amounts(inout.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
    assertThat(amounts(outBy.deal())).containsExactly(is(w.a, "0.60"), is(w.b, "1.80"), is(w.c, "3.60"));
    for (var d : List.of(p1, p2, g, inout, outBy)) checkItems(d, w.chainC);
  }

  @Test
  @DisplayName("F9 IB 本人的账号：C 自己的账号（段里上级 B）按链底 B 的链 B 9.00、A 1.00，C 本人没有明细；顶级 A 自己的账号、自然流量客户（F8）算过但不写明细；余额类不计佣（F14）")
  void f9() {
    var cOwn = out(w.cOwn, now.minusSeconds(300), w.eur, 10_000);
    var aOwn = out(w.aOwn, now.minusSeconds(290), w.eur, 10_000);
    var sari = out(w.sari, now.minusSeconds(280), w.eur, 10_000);
    var balance = deal(w.budi, now.minusSeconds(270), 2, 0, "", 0, 0);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(amounts(cOwn.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "9.00"));
    checkItems(cOwn, w.chainB);
    assertThat(ops.stateOf(aOwn.deal())).contains(DealState.CALCULATED);
    assertThat(ops.itemsOf(aOwn.deal())).isEmpty();
    assertThat(ops.stateOf(sari.deal())).contains(DealState.CALCULATED);
    assertThat(ops.itemsOf(sari.deal())).isEmpty();
    assertThat(ops.stateOf(balance.deal())).contains(DealState.NOT_COUNTED);
    assertThat(ops.itemsOf(balance.deal())).isEmpty();
  }

  @Test
  @DisplayName("F15 同一笔拉到两次：同一次回包里出现两次、下一轮窗口（游标 − 10 分钟）又拉到，都只有一组明细，第二轮不算新入库")
  void f15() {
    var d = out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    mt5.add(d);
    Round r1 = ops.runRound();
    assertThat(r1.pulled()).isEqualTo(1);
    assertThat(amounts(d.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
    clock.set(now.plus(Duration.ofMinutes(5)));
    int calls = mt5.batchCalls();
    Round r2 = ops.runRound();
    assertThat(r2.outcome()).isEqualTo(Outcome.DONE);
    assertThat(mt5.batchCalls()).as("第二轮要真去拉").isGreaterThan(calls);
    assertThat(r2.pulled()).isZero();
    assertThat(amounts(d.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
  }

  @Test
  @DisplayName("F16 2 分钟余量：离 MT5 现在 1 分 30 秒的成交这一轮不算，5 分钟后下一轮再算；正好 2 分钟的这一轮算")
  void f16() {
    var late = out(w.budi, now.minusSeconds(90), w.eur, 10_000);
    var edge = out(w.budi, now.minusSeconds(120), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(ops.itemsOf(late.deal())).isEmpty();
    assertThat(ops.stateOf(late.deal())).isNotEqualTo(java.util.Optional.of(DealState.CALCULATED));
    assertThat(amounts(edge.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
    clock.set(now.plus(Duration.ofMinutes(5)));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(amounts(late.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
  }

  @Test
  @DisplayName("只能一个：同一笔成交 8 个线程同时 calcDeal（5 轮）→ 只一组明细、只一个返回 true，没有异常；补拉只入库不算")
  void sameDealConcurrent() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      for (int round = 0; round < 5; round++) {
        var d = out(w.budi, now.minusSeconds(300 - round), w.eur, 10_000);
        Round p = ops.pull(now.minus(Duration.ofMinutes(10)), now);
        assertThat(p.outcome()).isEqualTo(Outcome.DONE);
        assertThat(ops.stateOf(d.deal())).contains(DealState.PENDING);
        assertThat(ops.itemsOf(d.deal())).isEmpty();
        CyclicBarrier start = new CyclicBarrier(8);
        List<Future<Boolean>> fs = new ArrayList<>();
        for (int i = 0; i < 8; i++) fs.add(pool.submit(() -> {
          start.await(10, TimeUnit.SECONDS);
          return ops.calcDeal(d.deal());
        }));
        int wrote = 0;
        for (Future<Boolean> f : fs) if (f.get(60, TimeUnit.SECONDS)) wrote++;
        assertThat(wrote).as("第 %d 轮返回 true 的线程数", round).isEqualTo(1);
        assertThat(amounts(d.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
        assertThat(ops.stateOf(d.deal())).contains(DealState.CALCULATED);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  @DisplayName("只能一个：一轮正在算（租约拿着）时，另一轮、手动补拉都回 BUSY、什么都不做；那一轮做完后能再跑")
  void leaseOnlyOne() throws Exception {
    var d1 = out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    CountDownLatch inside = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    hook.action = deal -> {
      inside.countDown();
      try {
        release.await(30, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    };
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<Round> first = pool.submit(() -> ops.runRound());
      assertThat(inside.await(30, TimeUnit.SECONDS)).as("第一轮要走到算 d1").isTrue();
      hook.action = deal -> {};
      var d2 = out(w.budi, now.minusSeconds(200), w.eur, 10_000);
      Round second;
      Round manual;
      try {
        second = ops.runRound();
        manual = ops.pull(now.minus(Duration.ofMinutes(10)), now);
      } finally {
        release.countDown();
      }
      assertThat(second.outcome()).isEqualTo(Outcome.BUSY);
      assertThat(manual.outcome()).isEqualTo(Outcome.BUSY);
      assertThat(first.get(60, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.DONE);
      assertThat(amounts(d1.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
      clock.set(now.plus(Duration.ofMinutes(5)));
      assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
      assertThat(amounts(d2.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  @DisplayName("算到一半中断：520 笔，第 510 笔写完后抛异常 → 异常往外抛，每笔要么一组完整明细要么没有（不会只写一半的人），每批最多 500 笔所以至少前 500 笔已提交；"
      + "重跑一轮后 520 笔都和不中断一样")
  void interruptedRerun() {
    List<CommissionCalcMt5Fake.Deal> ds = new ArrayList<>();
    Instant t0 = now.minus(Duration.ofMinutes(9));
    for (int i = 0; i < 520; i++) ds.add(out(w.budi, t0.plusSeconds(i / 2), w.eur, 10_000));
    AtomicInteger n = new AtomicInteger();
    hook.action = deal -> {
      if (n.incrementAndGet() == 510) throw new IllegalStateException("契约 E：模拟算到一半进程被杀");
    };
    assertThatThrownBy(() -> ops.runRound()).hasMessageContaining("模拟算到一半");
    hook.action = deal -> {};
    int done = 0;
    for (var d : ds) {
      List<String> a = amounts(d.deal());
      if (a.isEmpty()) continue;
      assertThat(a).as("deal %d 只写了一部分人", d.deal()).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
      done++;
    }
    assertThat(done).as("每批最多 500 笔一个事务：中断前至少提交了一批").isBetween(500, 519);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    for (var d : ds) {
      assertThat(amounts(d.deal())).as("deal %d", d.deal()).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
      assertThat(ops.stateOf(d.deal())).contains(DealState.CALCULATED);
    }
  }

  @Test
  @DisplayName("B147 时钟暂停：偏差 > 60 秒、相邻两次变化 > 30 秒 → 这一轮 PAUSED_CLOCK，不拉不算、游标不动；恢复后从游标接着算")
  void clockPaused() {
    var d = out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    clockSample(61_000);
    int calls = mt5.batchCalls();
    Round r = ops.runRound();
    assertThat(r.outcome()).isEqualTo(Outcome.PAUSED_CLOCK);
    assertThat(mt5.batchCalls()).isEqualTo(calls);
    assertThat(ops.stateOf(d.deal())).isEmpty();
    jdbcClean();
    clockSample(1_000);
    clockSample(31_500);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.PAUSED_CLOCK);
    assertThat(ops.stateOf(d.deal())).isEmpty();
    clockSample(31_000);
    clock.set(now.plus(Duration.ofMinutes(20)));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(amounts(d.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
  }

  void jdbcClean() {
    jdbc.update("DELETE FROM clock_sample");
  }
}
