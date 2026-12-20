package app.crm.ib.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.ib.api.ReviewScopeOps;
import app.crm.ib.api.ReviewScopeOps.Held;
import app.crm.ib.api.ReviewScopeOps.Kind;
import app.crm.ib.api.ReviewScopeOps.Order;
import app.crm.ib.api.ReviewScopeOps.Scope;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;

/**
 * 契约 H：在审互斥（技术方案 06-返佣引擎-1.md 6.6 第 31～32 行、6.6a 第 36～60 行）。我方写，外包原样放进仓库、不许改。
 * 冲突表逐格（5 行 × 3 列，每格一条冲突、一条不冲突的对照），外加已在审是"方案调低上限"（按链路额度列）、"已被领取的 IB 申请"（按换上级列）两组；
 * 事务、回滚、释放、批准时兜底、锁顶级、锁住后发现已不是顶级、8 线程 × 5 轮同时发起只成功一个。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-review-h")
@ActiveProfiles("test")
class ReviewScopeContractTest extends ReviewScopeContractSupport {
  static final int THREADS = 8;
  static final int ROUNDS = 5;

  /** 冲突表的一格：新发起 newKind（范围用名字写）对已在审 oldKind，期望冲突与否 */
  record Cell(String name, Kind newKind, String newIbs, String newChains, String newPlans, Kind oldKind, String oldIbs, String oldChains, String oldPlans,
      boolean conflict) {}

  static Cell c(String name, Kind nk, String ni, String nc, String np, Kind ok, String oi, String oc, String op, boolean conflict) {
    return new Cell(name, nk, ni, nc, np, ok, oi, oc, op, conflict);
  }

  static final Kind CQ = Kind.CHAIN_QUOTA;
  static final Kind PC = Kind.PLAN_CHANGE;
  static final Kind LC = Kind.PLAN_LOWER_CAP;
  static final Kind MV = Kind.IB_MOVE;
  static final Kind AC = Kind.IB_APPLY_CLAIMED;
  static final Kind AP = Kind.IB_APPLY_APPROVE;

  /**
   * 6.6a 第 46～52 行逐格。对照用例尽量"别的维度有交集、本格的维度没有"，证明按对的维度判：
   * 例如链路额度对链路额度，两条链共用顶级 T（IB 有交集）但链不同 → 不冲突。
   */
  static List<Cell> table() {
    return List.of(
        // 行：链路额度
        c("链路额度 × 链路额度：同一条链 → 冲突", CQ, "T A B", "c1", "", CQ, "T A B", "c1", "", true),
        c("链路额度 × 链路额度（对照）：同一棵树另一条链（共用 T）→ 不冲突", CQ, "T A2", "c2", "", CQ, "T A B", "c1", "", false),
        c("链路额度 × 更换方案：链成员在子树内 → 冲突", CQ, "T A2", "c2", "", PC, "T A B A2", "", "p1", true),
        c("链路额度 × 更换方案（对照）：别的树 → 不冲突", CQ, "U C", "c3", "", PC, "T A B A2", "", "p1", false),
        c("链路额度 × 换上级：受影响的链 → 冲突", CQ, "T A B", "c1", "", MV, "B A T", "c1", "", true),
        c("链路额度 × 换上级（对照）：IB 有交集但不是受影响的链 → 不冲突", CQ, "T A2", "c2", "", MV, "B A T", "c1", "", false),
        // 行：更换方案
        c("更换方案 × 链路额度：子树含链成员 → 冲突", PC, "T A B A2", "", "p1", CQ, "T A B", "c1", "", true),
        c("更换方案 × 链路额度（对照）：别的树 → 不冲突", PC, "U C", "", "p1", CQ, "T A B", "c1", "", false),
        c("更换方案 × 更换方案：同一子树 → 冲突", PC, "T A B A2", "", "p1", PC, "T A B A2", "", "p2", true),
        c("更换方案 × 更换方案（对照）：别的树、同一方案 → 不冲突", PC, "U C", "", "p1", PC, "T A B A2", "", "p1", false),
        c("更换方案 × 换上级：子树内 → 冲突", PC, "T A B A2", "", "p1", MV, "B A T", "c1", "", true),
        c("更换方案 × 换上级（对照）：别的树 → 不冲突", PC, "U C", "", "p1", MV, "B A T", "c1", "", false),
        // 行：换上级 / 改上级
        c("换上级 × 链路额度：受影响的链 → 冲突", MV, "B A T", "c1", "", CQ, "T A B", "c1", "", true),
        c("换上级 × 链路额度（对照）：IB 有交集但链不同 → 不冲突", MV, "A2 T", "c2", "", CQ, "T A B", "c1", "", false),
        c("换上级 × 更换方案：子树内 → 冲突", MV, "B A T", "c1", "", PC, "T A B A2", "", "p1", true),
        c("换上级 × 更换方案（对照）：别的树 → 不冲突", MV, "C U", "c3", "", PC, "T A B A2", "", "p1", false),
        c("换上级 × 换上级：链有交集就冲突", MV, "A2", "c1", "", MV, "B", "c1", "", true),
        c("换上级 × 换上级：IB 有交集就冲突", MV, "A", "c2", "", MV, "A B", "c1", "", true),
        c("换上级 × 换上级（对照）：都没交集 → 不冲突", MV, "C U", "c3", "", MV, "B A T", "c1", "", false),
        // 行：IB 申请"通过"（probe）
        c("IB 申请通过 × 链路额度：所选上级那条链 → 冲突", AP, "T A B", "c1", "", CQ, "T A B", "c1", "", true),
        c("IB 申请通过 × 链路额度（对照）：同一棵树另一条链 → 不冲突", AP, "T A2", "c2", "", CQ, "T A B", "c1", "", false),
        c("IB 申请通过 × 更换方案：所选上级在顶级子树内 → 冲突", AP, "T A2", "c2", "", PC, "T A B A2", "", "p1", true),
        c("IB 申请通过 × 更换方案（对照）：别的树 → 不冲突", AP, "U C", "c3", "", PC, "T A B A2", "", "p1", false),
        c("IB 申请通过 × 换上级：所选上级那条链 → 冲突", AP, "T A B", "c1", "", MV, "B A T", "c1", "", true),
        c("IB 申请通过 × 换上级（对照）：IB 有交集但链不同 → 不冲突", AP, "T A2", "c2", "", MV, "B A T", "c1", "", false),
        // 行：方案调低上限
        c("方案调低上限 × 链路额度：要一起改的超额链 → 冲突", LC, "T A B", "c1", "p1", CQ, "T A B", "c1", "", true),
        c("方案调低上限 × 链路额度（对照）：别的链 → 不冲突", LC, "T A2", "c2", "p1", CQ, "T A B", "c1", "", false),
        c("方案调低上限 × 更换方案：同一方案（别的树）→ 冲突", LC, "U C", "c3", "p1", PC, "T A B A2", "", "p1 p2", true),
        c("方案调低上限 × 更换方案（对照）：IB 有交集但方案不同 → 不冲突", LC, "T A B", "c1", "p9", PC, "T A B A2", "", "p1 p2", false),
        c("方案调低上限 × 换上级：受影响的链 → 冲突", LC, "T A B", "c1", "p1", MV, "B A T", "c1", "", true),
        c("方案调低上限 × 换上级（对照）：IB 有交集但链不同 → 不冲突", LC, "T A2", "c2", "p1", MV, "B A T", "c1", "", false));
  }

  /** 6.6a 第 54 行：已在审的是方案调低上限 → 按"链路额度"列；已被领取的 IB 申请 → 按"换上级 / 改上级"列 */
  static List<Cell> groups() {
    return List.of(
        c("链路额度 × 已在审方案调低上限：同一条链 → 冲突", CQ, "T A B", "c1", "", LC, "T A B", "c1", "p1", true),
        c("链路额度 × 已在审方案调低上限（对照）：另一条链 → 不冲突", CQ, "T A2", "c2", "", LC, "T A B", "c1", "p1", false),
        c("更换方案 × 已在审方案调低上限：子树含超额链成员 → 冲突", PC, "T A B A2", "", "p9", LC, "T A B", "c1", "p1", true),
        c("更换方案 × 已在审方案调低上限（对照）：别的树、同一方案 → 不冲突（按链路额度列，不看方案）", PC, "U C", "", "p1", LC, "T A B", "c1", "p1", false),
        c("换上级 × 已在审方案调低上限：受影响的链 → 冲突", MV, "B A T", "c1", "", LC, "T A B", "c1", "p1", true),
        c("换上级 × 已在审方案调低上限（对照）：另一条链 → 不冲突", MV, "A2 T", "c2", "", LC, "T A B", "c1", "p1", false),
        c("IB 申请通过 × 已在审方案调低上限：同一条链 → 冲突", AP, "T A B", "c1", "", LC, "T A B", "c1", "p1", true),
        c("IB 申请通过 × 已在审方案调低上限（对照）：另一条链 → 不冲突", AP, "T A2", "c2", "", LC, "T A B", "c1", "p1", false),
        c("方案调低上限 × 已在审方案调低上限：同一条链 → 冲突", LC, "T A B", "c1", "p2", LC, "T A B", "c1", "p1", true),
        c("方案调低上限 × 已在审方案调低上限（对照）：另一条链、同一方案 → 不冲突（按链路额度列）", LC, "T A2", "c2", "p1", LC, "T A B", "c1", "p1", false),
        c("链路额度 × 已领取 IB 申请：所选上级那条链 → 冲突", CQ, "T A B", "c1", "", AC, "T A B", "c1", "", true),
        c("链路额度 × 已领取 IB 申请（对照）：另一条链 → 不冲突", CQ, "T A2", "c2", "", AC, "T A B", "c1", "", false),
        c("更换方案 × 已领取 IB 申请：子树内 → 冲突", PC, "T A B A2", "", "p1", AC, "T A B", "c1", "", true),
        c("更换方案 × 已领取 IB 申请（对照）：别的树 → 不冲突", PC, "U C", "", "p1", AC, "T A B", "c1", "", false),
        c("换上级 × 已领取 IB 申请：有交集 → 冲突", MV, "A", "c2", "", AC, "T A B", "c1", "", true),
        c("换上级 × 已领取 IB 申请（对照）：都没交集 → 不冲突", MV, "C U", "c3", "", AC, "T A B", "c1", "", false),
        c("IB 申请通过 × 已领取 IB 申请：同一条链 → 冲突", AP, "T A B", "c1", "", AC, "T A B", "c1", "", true),
        c("IB 申请通过 × 已领取 IB 申请（对照）：另一条链 → 不冲突", AP, "T A2", "c2", "", AC, "T A B", "c1", "", false),
        c("方案调低上限 × 已领取 IB 申请：同一条链 → 冲突", LC, "T A B", "c1", "p1", AC, "T A B", "c1", "", true),
        c("方案调低上限 × 已领取 IB 申请（对照）：另一条链 → 不冲突", LC, "T A2", "c2", "p1", AC, "T A B", "c1", "", false));
  }

  /** 跑一格：新树 → 登记已在审的 → 新发起（IB 申请"通过"用 probe）→ 核对；最后把两边都释放 */
  void runCell(Cell cell) {
    Tree t = new Tree();
    Order old = order("OLD-" + cell.oldKind());
    Scope oldScope = t.scope(cell.oldIbs(), cell.oldChains(), cell.oldPlans());
    assertThat(register(old, cell.oldKind(), oldScope)).as("先登记已在审的单").isEqualTo("OK");
    Scope newScope = t.scope(cell.newIbs(), cell.newChains(), cell.newPlans());
    if (cell.newKind() == AP) {
      List<String> before = activeNos(newScope.ibIds());
      Optional<ReviewScopeOps.Conflict> p = tx(() -> ops.probe(AP, newScope));
      if (cell.conflict()) {
        assertThat(p).as("probe 返回冲突的那张单").isPresent();
        assertThat(p.get().order()).isEqualTo(old);
        assertThat(p.get().kind()).isEqualTo(cell.oldKind());
      } else {
        assertThat(p).as("probe 不冲突").isEmpty();
      }
      assertThat(activeNos(newScope.ibIds())).as("probe 不登记").isEqualTo(before);
    } else {
      Order neu = order("NEW-" + cell.newKind());
      if (cell.conflict()) {
        BizException e = (BizException) org.assertj.core.api.Assertions.catchThrowable(() -> txRun(() -> ops.register(neu, cell.newKind(), newScope)));
        assertThat(e).as("冲突 → 409 REVIEW_CONFLICT").isNotNull();
        assertConflictWith(e, old);
        assertThat(activeNos(newScope.ibIds())).as("冲突时什么都不写").doesNotContain(neu.no());
      } else {
        assertThat(register(neu, cell.newKind(), newScope)).as("不冲突 → 登记成功").isEqualTo("OK");
        assertThat(activeNos(newScope.ibIds())).contains(neu.no());
        assertThat(tx(() -> ops.release(neu))).isPositive();
      }
    }
    assertThat(tx(() -> ops.release(old))).isPositive();
  }

  @TestFactory
  @DisplayName("6.6a 冲突表逐格（5 行 × 3 列，每格冲突一条、不冲突对照一条）")
  Stream<DynamicTest> 冲突表逐格() {
    return table().stream().map(cell -> DynamicTest.dynamicTest(cell.name(), () -> runCell(cell)));
  }

  @TestFactory
  @DisplayName("6.6a 第 54 行：已在审是方案调低上限按链路额度列、已领取的 IB 申请按换上级列（各 5 行，冲突 + 对照）")
  Stream<DynamicTest> 两组归列() {
    return groups().stream().map(cell -> DynamicTest.dynamicTest(cell.name(), () -> runCell(cell)));
  }

  @Test
  @DisplayName("事务（规矩第 1 条）：register / probe / lock / release 不在事务里 → IllegalTransactionStateException，什么都不写；activeOn 事务外能调")
  void 要在事务里() {
    Tree t = new Tree();
    Order o = order("TX");
    assertThatThrownBy(() -> ops.register(o, CQ, t.chain1())).isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(() -> ops.probe(AP, t.chain1())).isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(() -> ops.lock(o)).isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(() -> ops.release(o)).isInstanceOf(IllegalTransactionStateException.class);
    assertThat(ops.activeOn(t.chain1().ibIds())).isEmpty();
  }

  @Test
  @DisplayName("参数（规矩第 2 条）：IB 申请\"通过\"只能 probe、不能登记；ibIds 为空 → IllegalArgumentException，都什么都不写")
  void 参数() {
    Tree t = new Tree();
    assertThatThrownBy(() -> txRun(() -> ops.register(order("AP"), AP, t.chain1()))).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> txRun(() -> ops.register(order("EMPTY"), CQ, new Scope(Set.of(), Set.of(t.c1), Set.of()))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(ops.activeOn(t.chain1().ibIds())).isEmpty();
  }

  @Test
  @DisplayName("回滚（规矩第 1、6 条）：登记后调用方回滚 → 没登记；释放后回滚 → 还在审")
  void 回滚() {
    Tree t = new Tree();
    Order o = order("RB");
    assertThatThrownBy(() -> txRun(() -> {
      ops.register(o, CQ, t.chain1());
      throw new IllegalStateException("调用方后面失败");
    })).isInstanceOf(IllegalStateException.class);
    assertThat(activeNos(t.chain1().ibIds())).doesNotContain(o.no());
    assertThat(register(o, CQ, t.chain1())).isEqualTo("OK");
    assertThatThrownBy(() -> txRun(() -> {
      assertThat(ops.release(o)).isPositive();
      throw new IllegalStateException("调用方后面失败");
    })).isInstanceOf(IllegalStateException.class);
    assertThat(activeNos(t.chain1().ibIds())).containsExactly(o.no());
    assertThat(tx(() -> ops.release(o))).isPositive();
  }

  @Test
  @DisplayName("释放（规矩第 6 条）：终态释放后同一范围可以再发起；再释放一次返回 0；activeOn 按单号去重")
  void 释放后可以再发起() {
    Tree t = new Tree();
    Order o = order("REL");
    assertThat(register(o, PC, t.subtreeT())).isEqualTo("OK");
    assertThat(ops.activeOn(Set.of(t.t, t.a, t.b))).as("去重").hasSize(1).first().satisfies(c -> {
      assertThat(c.order()).isEqualTo(o);
      assertThat(c.kind()).isEqualTo(PC);
    });
    Order o2 = order("REL2");
    assertThat(register(o2, CQ, t.chain1())).isEqualTo(ReviewScopeOps.CONFLICT);
    assertThat(tx(() -> ops.release(o))).isPositive();
    assertThat(tx(() -> ops.release(o))).as("已释放的再释放").isZero();
    assertThat(ops.activeOn(t.subtreeT().ibIds())).isEmpty();
    assertThat(register(o2, CQ, t.chain1())).as("释放后可以再发起").isEqualTo("OK");
    assertThat(tx(() -> ops.release(o2))).isPositive();
  }

  @Test
  @DisplayName("activeOn：几张在审单按单号从小到大、去重；只列在审的")
  void 在审列表() {
    Tree t = new Tree();
    Order o1 = order("L");
    Order o2 = order("L");
    assertThat(register(o1, CQ, t.chain1())).isEqualTo("OK");
    assertThat(register(o2, CQ, t.chain2())).isEqualTo("OK");
    List<String> nos = activeNos(Set.of(t.t));
    assertThat(nos).containsExactly(o1.no(), o2.no());
    tx(() -> ops.release(o1));
    assertThat(activeNos(Set.of(t.t))).containsExactly(o2.no());
    tx(() -> ops.release(o2));
  }

  @Test
  @DisplayName("批准时兜底（规矩第 5 条、6.6a 第 58 行）：lock 返回发起时登记的范围；当前结构重算一样 → 过；IB、链、方案任何一组变了 → 409 STRUCTURE_CHANGED；没有在审登记（漏登记、已释放）→ 同样 409")
  void 批准时兜底() {
    Tree t = new Tree();
    Order o = order("CHK");
    Scope s = t.scope("T A B", "c1", "p1");
    assertThat(register(o, LC, s)).isEqualTo("OK");
    txRun(() -> {
      Held h = ops.lock(o);
      assertThat(h.order()).isEqualTo(o);
      assertThat(h.kind()).isEqualTo(LC);
      assertThat(h.scope().ibIds()).containsExactlyInAnyOrderElementsOf(s.ibIds());
      assertThat(h.scope().chainIds()).containsExactlyInAnyOrderElementsOf(s.chainIds());
      assertThat(h.scope().planIds()).containsExactlyInAnyOrderElementsOf(s.planIds());
      ops.recheck(h, t.scope("B A T", "c1", "p1"));
      for (Scope changed : List.of(t.scope("T A B A2", "c1", "p1"), t.scope("T A", "c1", "p1"), t.scope("T A B", "c1 c2", "p1"), t.scope("T A B", "c1", "p2"))) {
        assertThatThrownBy(() -> ops.recheck(h, changed)).isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo(ReviewScopeOps.STRUCTURE_CHANGED);
        });
      }
    });
    Order never = order("NEVER");
    txRun(() -> {
      Held h = ops.lock(never);
      assertThat(h.scope()).as("没有在审登记").isNull();
      assertThatThrownBy(() -> ops.recheck(h, s)).isInstanceOfSatisfying(BizException.class,
          e -> assertThat(e.code()).isEqualTo(ReviewScopeOps.STRUCTURE_CHANGED));
    });
    tx(() -> ops.release(o));
    txRun(() -> assertThat(ops.lock(o).scope()).as("已释放").isNull());
  }

  @Test
  @DisplayName("锁（规矩第 5、7 条）：lock 在事务里锁住这张单登记的 IB 所在树的顶级 IB 行，别的事务锁不到；提交后放开")
  void lock锁住顶级() throws Exception {
    Tree t = new Tree();
    Order o = order("LOCK");
    assertThat(register(o, CQ, t.scope("A B", "c1", ""))).isEqualTo("OK");
    ExecutorService ex = Executors.newSingleThreadExecutor();
    try {
      java.util.concurrent.CountDownLatch locked = new java.util.concurrent.CountDownLatch(1);
      java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
      Future<?> f = ex.submit(() -> txRun(() -> {
        ops.lock(o);
        locked.countDown();
        try {
          done.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }));
      assertThat(locked.await(20, TimeUnit.SECONDS)).isTrue();
      assertThat(ibRowFree(t.t)).as("顶级 T 被 lock 锁着").isFalse();
      assertThat(ibRowFree(t.u)).as("别的树的顶级不锁").isTrue();
      done.countDown();
      f.get(20, TimeUnit.SECONDS);
      assertThat(ibRowFree(t.t)).as("提交后放开").isTrue();
    } finally {
      ex.shutdownNow();
      tx(() -> ops.release(o));
    }
  }

  @Test
  @DisplayName("锁住后发现已不是顶级（6.6 第 32 行、规矩第 7 条）：发起时 T 被别的事务锁着，那个事务把 T 挂到 U 下面并提交 → 这次 409 STRUCTURE_BUSY、什么都不写；重来一次成功（锁的是 U）")
  void 锁住后发现已不是顶级() throws Exception {
    Tree t = new Tree();
    Order o = order("MOVED");
    Scope s = t.scope("A B", "c1", "");
    ExecutorService ex = Executors.newSingleThreadExecutor();
    try {
      Future<String> f;
      try (Gate gate = Gate.lockIb(env, t.t)) {
        f = ex.submit(() -> register(o, CQ, s));
        gate.await(1, List.of(f));
        gate.update("UPDATE ib_node SET parent_ib_id = ?, level = 2 WHERE id = ?", t.u, t.t);
        gate.commitOnClose = true;
      }
      assertThat(f.get(30, TimeUnit.SECONDS)).isEqualTo(ReviewScopeOps.STRUCTURE_BUSY);
      assertThat(ops.activeOn(s.ibIds())).isEmpty();
      assertThat(register(o, CQ, s)).as("重来").isEqualTo("OK");
      Order other = order("MOVED-U");
      assertThat(register(other, PC, t.scope("U C T A B A2", "", "p1"))).as("现在和 U 的整棵子树互斥").isEqualTo(ReviewScopeOps.CONFLICT);
    } finally {
      ex.shutdownNow();
      tx(() -> ops.release(o));
    }
  }

  /** 每轮新树；闸门锁住顶级 T，放 8 个任务，排上队再放开；返回每个任务的结果 */
  List<String> race(long top, List<Runnable> tasks) throws Exception {
    int pool = env.getProperty("spring.datasource.hikari.maximum-pool-size", Integer.class, 10);
    ExecutorService ex = Executors.newFixedThreadPool(tasks.size());
    try {
      List<Future<String>> fs = new ArrayList<>();
      try (Gate gate = Gate.lockIb(env, top)) {
        for (Runnable r : tasks) fs.add(ex.submit(() -> call(r)));
        gate.await(Math.min(tasks.size(), pool - 1), fs);
      }
      List<String> out = new ArrayList<>();
      for (Future<String> f : fs) out.add(f.get(60, TimeUnit.SECONDS));
      return out;
    } finally {
      ex.shutdownNow();
    }
  }

  @Test
  @DisplayName("只能一个（规矩第 8 条、6.6a 第 60 行）：8 线程同时对同一子树发起（4 个更换方案 + 4 个同一条链的链路额度）× 5 轮 → 每轮正好 1 个登记成功，其余 409，不出 500")
  void 同时发起只成功一个() throws Exception {
    for (int round = 0; round < ROUNDS; round++) {
      Tree t = new Tree();
      List<Order> orders = new ArrayList<>();
      List<Runnable> tasks = new ArrayList<>();
      for (int i = 0; i < THREADS; i++) {
        Order o = order("RACE");
        orders.add(o);
        boolean plan = i % 2 == 0;
        tasks.add(() -> ops.register(o, plan ? PC : CQ, plan ? t.subtreeT() : t.chain1()));
      }
      List<String> results = race(t.t, tasks);
      assertThat(results).as("第 " + (round + 1) + " 轮：" + results).filteredOn("OK"::equals).hasSize(1);
      assertThat(results).as("第 " + (round + 1) + " 轮其余都是 409").allMatch(r -> r.equals("OK") || r.equals(ReviewScopeOps.CONFLICT) || r.equals(ReviewScopeOps.STRUCTURE_BUSY));
      assertThat(ops.activeOn(t.subtreeT().ibIds())).as("只登记了一张").hasSize(1);
      for (Order o : orders) tx(() -> ops.release(o));
    }
  }

  @Test
  @DisplayName("不误挡（对照）：8 线程同时对同一棵树 8 条不同的链发起链路额度 × 5 轮 → 全部登记成功")
  void 不同的链同时发起都成功() throws Exception {
    for (int round = 0; round < ROUNDS; round++) {
      Tree t = new Tree();
      List<Order> orders = new ArrayList<>();
      List<Runnable> tasks = new ArrayList<>();
      for (int i = 0; i < THREADS; i++) {
        Order o = order("PAR");
        orders.add(o);
        long chain = next();
        tasks.add(() -> ops.register(o, CQ, new Scope(Set.of(t.t, t.a), Set.of(chain), Set.of())));
      }
      List<String> results = race(t.t, tasks);
      assertThat(results).as("第 " + (round + 1) + " 轮：" + results).containsOnly("OK");
      assertThat(ops.activeOn(Set.of(t.t))).hasSize(THREADS);
      for (Order o : orders) tx(() -> ops.release(o));
    }
  }
}
