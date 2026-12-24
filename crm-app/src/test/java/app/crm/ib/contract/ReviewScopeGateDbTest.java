package app.crm.ib.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.ib.api.ReviewScopeOps.Kind;
import app.crm.ib.api.ReviewScopeOps.Order;
import app.crm.ib.api.ReviewScopeOps.Scope;
import app.crm.testsupport.LockWaits;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * 在审登记的闸门行（crm-review-scope-deadlock#1，V62 {@code review_scope_gate}）：review_scope 只有普通索引，可重复读下加锁读连带锁间隙。
 * 两个用例各造一种本机抓到的真死锁，用 {@link LockWaits} 等排上队再放开（不靠睡固定时间）；去掉 {@code ReviewScopeService} 里的闸门行，两个都红（PR 说明里有两次输出）。
 * <ul>
 *   <li>① 发起：两张不冲突的单（两棵树、同一个方案）同时登记，各自 FOR SHARE 查到同一段 plan_id 间隙再插，互相等插入意向锁；
 *       没闸门时一张被判死锁、回 409 STRUCTURE_BUSY（"结构正在变化"，其实什么都没变）。</li>
 *   <li>② 复核（RebateReviewLockDbTest ② 在 CI 漏出的那个）：W 锁住自己的登记行、拿着后一层的一行（代替方案行）；L 锁住自己的登记行
 *       （连带锁住它前面那段间隙，单号紧挨着 W）后去等同一行；W 释放登记行要往这段间隙插 RELEASED 索引项 → 互等，死锁漏成 500。</li>
 * </ul>
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-review-gate")
@ActiveProfiles("test")
class ReviewScopeGateDbTest extends ReviewScopeContractSupport {
  /** 本类造的客户、IB 节点、在审登记类结束全删（arch/LeftoverRowsGuard，#145：新类不进存量名单） */
  static app.crm.arch.LeftoverRowsGuard.Marks rowMarks;

  @org.junit.jupiter.api.BeforeAll
  static void markRows() {
    rowMarks = app.crm.arch.TestRows.mark();
  }

  @org.junit.jupiter.api.AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(rowMarks);
  }


  /** 另开连接（迁移账号）对这一段 plan_id 加共享的间隙锁：登记的插入排到它后面 */
  static final class PlanGap implements AutoCloseable {
    final Connection conn;
    final long threadId;

    PlanGap(org.springframework.core.env.Environment env, long planId) throws Exception {
      conn = LockWaits.connect(env);
      conn.setAutoCommit(false);
      try (PreparedStatement ps = conn.prepareStatement("SELECT r.id FROM review_scope r WHERE r.plan_id = ? AND r.status = 'ACTIVE' FOR SHARE OF r")) {
        ps.setLong(1, planId);
        ps.executeQuery().close();
      }
      threadId = LockWaits.threadId(conn);
    }

    @Override
    public void close() throws Exception {
      try {
        conn.rollback();
      } finally {
        conn.close();
      }
    }
  }

  @Test
  @DisplayName("发起 ①：两棵树各发起一张更换方案（IB 不相交、同一个方案，按冲突表不冲突），两边都查完冲突再插同一段方案间隙：两张都登记成功，不判死锁")
  void twoTreesSamePlanBothRegister() throws Exception {
    Tree one = new Tree();
    Tree two = new Tree();
    // 两棵树的 IB 索引项中间隔一张已登记的单（one 的 U 树）：两边查 IB 时锁的间隙不相交，只在方案这一段撞上
    Order sep = order("GATE-SEP");
    assertThat(register(sep, Kind.CHAIN_QUOTA, one.scope("U C", "c3", ""))).isEqualTo("OK");
    long plan = one.p1;
    Order y = order("GATE-Y");
    Order x = order("GATE-X");
    Scope ys = one.scope("T A B A2", "", "p1");
    Scope xs = new Scope(two.ids("U C"), java.util.Set.of(), java.util.Set.of(plan));
    ExecutorService ex = Executors.newFixedThreadPool(2);
    try {
      List<Future<String>> fs = new ArrayList<>();
      try (PlanGap gap = new PlanGap(env, plan)) {
        fs.add(ex.submit(() -> register(x, Kind.PLAN_CHANGE, xs)));
        LockWaits.await(env, gap.threadId, () -> LockWaits.waitingAny(env), 1, fs, "第一张登记");
        fs.add(ex.submit(() -> register(y, Kind.PLAN_CHANGE, ys)));
        LockWaits.await(env, gap.threadId, () -> LockWaits.waitingAny(env), 2, fs, "两张登记");
      }
      List<String> out = new ArrayList<>();
      for (Future<String> f : fs) out.add(f.get(60, TimeUnit.SECONDS));
      assertThat(out).as("两张都登记上（没闸门时一张被判死锁回 STRUCTURE_BUSY）").containsExactly("OK", "OK");
    } finally {
      ex.shutdownNow();
      txRun(() -> {
        ops.release(sep);
        ops.release(x);
        ops.release(y);
      });
    }
  }

  @Test
  @DisplayName("复核 ②：W、L 两张单号紧挨着；W 锁登记、拿着后一层的行，L 锁登记后等这一行，W 再释放登记：两边都做完，不死锁")
  void lockThenReleaseAdjacentOrders() throws Exception {
    Tree one = new Tree();
    Tree two = new Tree();
    String type = "GATE-" + next();
    Order w = new Order(type, "A");
    Order l = new Order(type, "B");
    assertThat(register(w, Kind.CHAIN_QUOTA, one.chain1())).isEqualTo("OK");
    assertThat(register(l, Kind.CHAIN_QUOTA, two.scope("U C", "c3", ""))).isEqualTo("OK");
    // 后一层的一行（代替复核里的方案行）：两张单的复核都要锁它
    long row = newCustomer();
    String lockRow = "SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c";
    CountDownLatch wHolds = new CountDownLatch(1);
    CountDownLatch goRelease = new CountDownLatch(1);
    ExecutorService ex = Executors.newFixedThreadPool(2);
    try {
      List<Future<?>> fs = new ArrayList<>();
      fs.add(ex.submit(() -> txRun(() -> {
        ops.lock(w);
        jdbc.queryForList(lockRow, Long.class, row);
        wHolds.countDown();
        try {
          if (!goRelease.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("没等到放行");
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException(e);
        }
        ops.release(w);
      })));
      assertThat(wHolds.await(30, TimeUnit.SECONDS)).isTrue();
      fs.add(ex.submit(() -> txRun(() -> {
        ops.lock(l);
        jdbc.queryForList(lockRow, Long.class, row);
        ops.release(l);
      })));
      LockWaits.await(env, -1, () -> LockWaits.waitingAny(env), 1, List.of(fs.get(1)), "L 的复核");
      goRelease.countDown();
      for (Future<?> f : fs) f.get(60, TimeUnit.SECONDS);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM review_scope WHERE order_type = ? AND status = 'ACTIVE'", Integer.class, type))
          .as("两张都释放了").isZero();
    } finally {
      goRelease.countDown();
      ex.shutdownNow();
      txRun(() -> {
        ops.release(w);
        ops.release(l);
      });
    }
  }
}
