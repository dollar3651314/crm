package app.crm.rebate;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Reviewer;
import app.crm.arch.LeftoverRowsGuard;
import app.crm.arch.TestRows;
import app.crm.ib.internal.IbApplyService;
import app.crm.ib.internal.IbApplyService.RowReq;
import app.crm.ib.internal.IbApplyService.SubmitReq;
import app.crm.testsupport.TestClockConfig;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * crm-gap-insert-legacy#3：碰在审登记 / 方案绑定段 / 链路额度版本 / 账号归属段的间隙之前先拿闸门行 {@code review_scope_gate}（LockOrder 规则 19）。
 * 真并发：另开一条数据库连接（迁移账号）当"拦路的"，拿住锁，等应用里的事务都排到锁上（performance_schema.data_lock_waits）再放开——不靠睡。
 * <ol>
 *   <li>两张顶级 IB 申请（没选上级、方案不同）的客户账号登录号交错（甲 L1、L3，乙 L2），同时通过：拦路的锁住 ib_node 末尾的间隙，
 *       两张都锁完账号归属段、停在插 IB 节点之前，放开后各自往对方锁住的间隙插新归属段。改前（没选上级不拿闸门）1213 死锁；现在第二张排在闸门后，两张都通过。</li>
 *   <li>顶级 IB 申请的驳回、撤回（释放在审登记）排在闸门后面：拦路的锁住闸门行时它们等着，放开后才做完。改前不等、直接做完。</li>
 *   <li>账号改归属（MT_OWN，账号 L2）和顶级 IB 申请通过（客户账号 L1、L3）同时：改前归属变更不拿闸门，1213 死锁；现在排在闸门后，两张都通过。</li>
 * </ol>
 * 造数按残留检查（arch/LeftoverRowsGuard）：每个用例自己造一套 IB、客户、账号，方案不挂链（不写只增的 chain_quota）；
 * 并发的通过 / 驳回 / 撤回在事务里做完、核对完就回滚（不成为 IB、不写只增的链路额度），类结束删掉本类造的客户、员工（连同子表行，{@link TestRows#deleteSince}），一行不留。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-gate-first", "crm.approval.claim-minutes=1440"})
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class GateFirstDbTest extends RebateTestSupport {
  @Autowired IbApplyService apply;
  @Autowired Environment env;
  @Autowired app.crm.customer.internal.IbPromoService promo;
  @Autowired app.crm.mtsync.api.MtSync mtSync;
  @Autowired app.crm.ib.api.AccountAttrs attrs;

  static LeftoverRowsGuard.Marks marks;

  @BeforeAll
  static void markRows() {
    marks = TestRows.mark();
  }

  @AfterAll
  static void deleteRows() {
    LeftoverRowsGuard.Leftover left = TestRows.deleteSince(marks);
    if (left != null) assertThat(left.counts().values()).as("清理后本类造的客户、员工、资金单一行不留").allMatch(n -> n == 0);
  }

  /** 拦路的：另一条连接（迁移账号，只有它能查 data_lock_waits）开着事务拿住锁 */
  final class Blocker implements AutoCloseable {
    final Connection conn;
    final long threadId;

    Blocker(String sql, Object... args) throws SQLException {
      conn = DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
          env.getProperty("spring.flyway.password", ""));
      conn.setAutoCommit(false);
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
        ps.execute();
      }
      try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT PS_CURRENT_THREAD_ID()")) {
        rs.next();
        threadId = rs.getLong(1);
      }
    }

    /** 等到"在等锁的事务（不管等谁）+ 已经做完的任务"至少 n 个 */
    void awaitAny(int n, List<? extends Future<?>> tasks) throws Exception {
      app.crm.testsupport.LockWaits.await(env, threadId, () -> app.crm.testsupport.LockWaits.waitingAny(env), n, tasks, "在等锁的事务");
    }

    /** 等到"在等拦路的事务 + 已经做完的任务"至少 n 个 */
    void awaitMine(int n, List<? extends Future<?>> tasks) throws Exception {
      app.crm.testsupport.LockWaits.await(env, threadId, () -> app.crm.testsupport.LockWaits.waitingFor(env, threadId), n, tasks, "等拦路的事务");
    }

    @Override
    public void close() throws SQLException {
      try {
        conn.rollback();
      } finally {
        conn.close();
      }
    }
  }

  /** 拦路的锁住 ib_node 末尾的间隙（下一个自增 id 插不进去）：IB 申请通过停在插 IB 节点之前，账号归属段已经锁好 */
  Blocker ibNodeTail() throws SQLException {
    long max = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM ib_node", Long.class);
    return new Blocker("SELECT id FROM ib_node WHERE id > ? FOR UPDATE", max);
  }

  /** 在事务里做完、核对完就回滚（并发的那几步：只看会不会死锁、做完时库里对不对，不留下只增表的行） */
  <T> T rolledBack(java.util.function.Supplier<T> body) {
    return new org.springframework.transaction.support.TransactionTemplate(txm).execute(st -> {
      T r = body.get();
      st.setRollbackOnly();
      return r;
    });
  }

  /** 方案（不挂链）：草稿提交复核并通过，返回方案 id */
  long plan(World w, String cap) {
    return w.planB(cap);
  }

  /** 已认证、默认上级 C 的客户；返回客户 id */
  long customer(World w, long sales) {
    String email = "gate" + next() + "@example.test";
    long id = customers.create(new app.crm.customer.api.Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Gate", null, null, "自然流量",
        null, "127.0.0.1", LocalDateTime.of(2026, 12, 1, 2, 0)));
    jdbc.update("UPDATE customer SET parent_ib_id = ?, sales_id = ?, kyc_verified_at = ? WHERE id = ?", customerOf(w.c), sales, LocalDateTime.of(2026, 12, 1, 0, 0),
        id);
    return id;
  }

  /** 给客户开一个账号（跟着默认上级 C 的归属段） */
  void account(World w, long customer, long login) {
    mtSync.upsertLocalAccount(login, customer, null, w.group, 100, null);
    jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, NULL, NULL, 'TEST', ?)",
        login, w.c, LocalDateTime.of(2026, 1, 1, 0, 0));
  }

  /** 三个相邻的登录号（中间没有别人的归属段） */
  long logins() {
    long base = 7_300_000_000L + java.util.concurrent.ThreadLocalRandom.current().nextLong(100_000_000L) * 10;
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_attr_log WHERE login BETWEEN ? AND ?", Integer.class, base - 1, base + 3)).isZero();
    return base;
  }

  AdminContext sales(Reviewer r) {
    return new AdminContext(r.staffId(), r.name(), r.emailLc(), "sales", Set.of("KH-14"), "127.0.0.1", "x", false, "ALL");
  }

  /** 顶级 IB 申请（上级"无"），方案 plan，自己的返佣 rate */
  String submitTop(World w, Reviewer by, long customer, long plan, String rate) {
    return (String) apply.submit(sales(by), new SubmitReq(customer, "", plan, List.of(new RowReq(w.group, w.symbolGroup, "", List.of(rate))), "并发",
        UUID.randomUUID().toString())).get("no");
  }

  /** 当前归属段（没收尾的那段）的 IB；null = 没有上级 */
  List<Long> currentOwner(long login) {
    return jdbc.query("SELECT ib_id FROM account_attr_log WHERE login = ? AND effective_to_mt5_utc IS NULL", (rs, i) -> rs.getObject(1, Long.class), login);
  }

  /** 每个任务的结果：成功的是返回值，失败的是异常（不吞，断言时整个打出来） */
  static List<Object> outcomes(List<Future<Object>> fs) throws InterruptedException {
    List<Object> out = new ArrayList<>();
    for (Future<Object> f : fs) {
      try {
        out.add(f.get(60, TimeUnit.SECONDS));
      } catch (ExecutionException e) {
        out.add(e.getCause());
      } catch (java.util.concurrent.TimeoutException e) {
        out.add(e);
      }
    }
    return out;
  }

  /** 先后放进去：每个都排上锁（在等锁的事务至少 i 个）再放下一个；全部排上后放开拦路的 */
  List<Object> runQueued(Blocker blocker, List<Callable<Object>> jobs) throws Exception {
    ExecutorService ex = Executors.newFixedThreadPool(jobs.size());
    try {
      List<Future<Object>> fs = new ArrayList<>();
      try (blocker) {
        for (Callable<Object> j : jobs) {
          fs.add(ex.submit(j));
          blocker.awaitAny(fs.size(), fs);
        }
      }
      return outcomes(fs);
    } finally {
      ex.shutdownNow();
    }
  }

  @Test
  @DisplayName("① 两张顶级 IB 申请（没选上级、方案不同），客户账号登录号交错（甲 L1、L3，乙 L2），同时通过：都通过、不死锁，三个账号的当前归属段都改成没有上级"
      + "（改前没选上级不拿闸门：两张都锁完归属段再各自插新段，1213）")
  void topLevelApprovesInterleaved() throws Exception {
    World w = new World();
    long planA = plan(w, "10.00");
    long planB = plan(w, "12.00");
    Reviewer zs = staff("销售张三");
    Reviewer o1 = staff("运营 O1", "SP-08");
    Reviewer o2 = staff("运营 O2", "SP-08");
    long jia = customer(w, zs.staffId());
    long yi = customer(w, zs.staffId());
    long l = logins();
    account(w, jia, l);
    account(w, yi, l + 1);
    account(w, jia, l + 2);
    String noJia = submitTop(w, zs, jia, planA, "5.00");
    String noYi = submitTop(w, zs, yi, planB, "6.00");
    claim(o1, noJia);
    claim(o2, noYi);
    long idJia = approvalId(noJia);
    long idYi = approvalId(noYi);
    // 各自在自己的事务里核对：通过了、成了顶级 IB、自己的账号当前段没有上级；然后回滚
    List<Callable<Object>> jobs = List.of(() -> rolledBack(() -> {
      center.approve(o1, idJia);
      return approvedTop(noJia, jia, List.of(l, l + 2)) ? "甲通过" : "甲没落库";
    }), () -> rolledBack(() -> {
      center.approve(o2, idYi);
      return approvedTop(noYi, yi, List.of(l + 1)) ? "乙通过" : "乙没落库";
    }));
    assertThat(runQueued(ibNodeTail(), jobs)).as("两张都通过（不许 1213 / 409）").containsExactly("甲通过", "乙通过");
  }

  /** 本事务里看：单子通过、客户成了顶级 IB、这些账号当前段没有上级 */
  boolean approvedTop(String no, long customer, List<Long> logins) {
    if (!"APPROVED".equals(status(no))) return false;
    if (jdbc.queryForObject("SELECT COUNT(*) FROM ib_node WHERE customer_id = ? AND parent_ib_id IS NULL AND level = 1", Integer.class, customer) != 1) return false;
    for (long login : logins) {
      if (!currentOwner(login).equals(java.util.Arrays.asList((Long) null))) return false;
    }
    return true;
  }

  /** 顶级 IB 申请在锁住闸门行时做 action：要排在闸门后（拦路的放开前没做完），放开后做完 */
  void queuedBehindGate(Callable<Object> action) throws Exception {
    ExecutorService ex = Executors.newSingleThreadExecutor();
    try {
      Future<Object> f;
      try (Blocker gate = new Blocker("SELECT g.id FROM review_scope_gate g WHERE g.id = 1 FOR UPDATE OF g")) {
        f = ex.submit(action);
        gate.awaitMine(1, List.of(f));
        assertThat(f.isDone()).as("拦路的拿着闸门行时还没做完（排在闸门后）；改前不拿闸门、直接做完了：%s", f.isDone() ? outcomes(List.of(f)) : "")
            .isFalse();
      }
      assertThat(outcomes(List.of(f))).containsExactly("done");
    } finally {
      ex.shutdownNow();
    }
  }

  @Test
  @DisplayName("② 顶级 IB 申请（没选上级）的驳回、撤回排在闸门后：拦路的锁住闸门行时等着，放开后做完（单子驳回 / 撤回、申请单结束）；改前不拿闸门、直接做完")
  void rejectAndWithdrawQueueBehindGate() throws Exception {
    World w = new World();
    long planA = plan(w, "10.00");
    Reviewer zs = staff("销售张三");
    Reviewer o1 = staff("运营 O1", "SP-08");
    long c1 = customer(w, zs.staffId());
    long c2 = customer(w, zs.staffId());
    String rejected = submitTop(w, zs, c1, planA, "5.00");
    String withdrawn = submitTop(w, zs, c2, planA, "5.00");
    claim(o1, rejected);
    long rid = approvalId(rejected);
    long wid = approvalId(withdrawn);
    String app = "SELECT status FROM ib_application WHERE order_no = ?";
    queuedBehindGate(() -> rolledBack(() -> {
      center.reject(o1, rid, "资料不全");
      return "REJECTED".equals(jdbc.queryForObject(app, String.class, rejected)) ? "done" : "申请单没驳回";
    }));
    queuedBehindGate(() -> rolledBack(() -> {
      center.withdraw(zs, wid);
      return "WITHDRAWN".equals(jdbc.queryForObject(app, String.class, withdrawn)) ? "done" : "申请单没撤回";
    }));
  }

  @Test
  @DisplayName("③ 账号改归属（客户乙的账号 L2 单独挂到 D）和顶级 IB 申请（客户甲，账号 L1、L3）通过同时：两张都通过、不死锁，L2 归 D、L1 和 L3 没有上级"
      + "（改前归属变更不拿闸门：改 L2 的段锁住 (L1, L2] 再插新段等甲，甲插 L1 的新段等它，1213）")
  void ownerChangeVsTopLevelApprove() throws Exception {
    World w = new World();
    long planA = plan(w, "10.00");
    Reviewer zs = staff("销售张三");
    Reviewer o1 = staff("运营 O1", "SP-08");
    Reviewer o3 = staff("运营 O3", "IB-03");
    long jia = customer(w, zs.staffId());
    long yi = customer(w, zs.staffId());
    long l = logins();
    account(w, jia, l);
    account(w, yi, l + 1);
    account(w, jia, l + 2);
    String noJia = submitTop(w, zs, jia, planA, "5.00");
    claim(o1, noJia);
    long idJia = approvalId(noJia);
    promo.assignOwner(ctx(w.o1), l + 1, w.d, "单独挂靠");
    long ownId = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'MT_OWN' AND ref_id = (SELECT CAST(MAX(id) AS CHAR) FROM ib_owner_request WHERE login = ?)",
        Long.class, l + 1);
    tx(() -> center.claim(o3, ownId));
    List<Callable<Object>> jobs = List.of(() -> rolledBack(() -> {
      center.approve(o1, idJia);
      return approvedTop(noJia, jia, List.of(l, l + 2)) ? "甲通过" : "甲没落库";
    }), () -> rolledBack(() -> {
      center.approve(o3, ownId);
      return currentOwner(l + 1).equals(List.of(w.d)) ? "改归属通过" : "L2 没挂到 D";
    }));
    assertThat(runQueued(ibNodeTail(), jobs)).as("两张都通过（不许 1213 / 409）").containsExactly("甲通过", "改归属通过");
  }

  @Test
  @DisplayName("④ 改账号归属（AccountAttrs#reassign）不在事务里调：拒绝（IllegalTransactionStateException），归属段一行没动、审计没多（#203 审查 🟡2："
      + "它不再自己开事务，单独调就绕过了闸门行，每句自动提交）")
  void reassignOutsideTxRejected() {
    World w = new World();
    Reviewer zs = staff("销售张三");
    long jia = customer(w, zs.staffId());
    long l = logins();
    account(w, jia, l);
    String segs = "SELECT CONCAT(id, ':', COALESCE(ib_id, 0), ':', COALESCE(effective_to_mt5_utc, '-')) FROM account_attr_log WHERE login = ? ORDER BY id";
    List<String> before = jdbc.queryForList(segs, String.class, l);
    int audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
    assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).as("用例本身不在事务里").isFalse();
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> attrs.reassign(l, w.d, "TEST"))
        .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class).hasMessageContaining("调用方事务");
    assertThat(jdbc.queryForList(segs, String.class, l)).as("归属段没动（没收尾旧段、没插新段）").isEqualTo(before).hasSize(1);
    assertThat(currentOwner(l)).containsExactly(w.c);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class)).as("审计条数不变").isEqualTo(audits);
  }
}
