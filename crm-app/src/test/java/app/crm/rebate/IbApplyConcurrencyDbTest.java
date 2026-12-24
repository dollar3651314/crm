package app.crm.rebate;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.ib.api.ReviewScopeOps;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * B5-6 "只能一个"（任务书 -5 B5-6）：真并发，闸门另开一条数据库连接先拿住锁，等应用里的事务都排到这把锁上
 * （performance_schema.data_lock_waits），再一起放开——不靠睡、不碰运气。
 * <ol>
 *   <li>同一客户 8 人同时发起（5 轮）→ 每轮只成功一张，其余 409"已有在审申请"（R-07-03；闸门 = 一张没提交的在审申请占着唯一键）；</li>
 *   <li>IB 申请"通过"和同子树发起更换方案同时（两种先后各 3 轮）→ 只一个成功（契约 H 冲突表"IB 申请'通过'"一行；闸门 = 顶级 IB 行）。</li>
 * </ol>
 * 每个用例自己造一套新的树、客户（库是共用的，不清别人的数据）。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b56-conc", "crm.approval.claim-minutes=1440"})
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class IbApplyConcurrencyDbTest extends RebateTestSupport {
  @Autowired IbApplyService apply;
  @Autowired Environment env;

  /** 闸门：另一条连接（迁移账号，只有它能查 data_lock_waits）开着事务拿住锁 */
  final class Gate implements AutoCloseable {
    final Connection conn;
    final long threadId;
    /** true：数所有在等锁的事务（排在闸门后面、又被前一个排队的挡住的也算） */
    boolean anyBlocker;

    Gate(String sql, Object... args) throws SQLException {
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

    /**
     * 在等闸门的事务数：按阻塞事务认（没提交的 INSERT 占着唯一键是隐式锁，别人撞上时才转成显式锁、记在闸门事务名下；
     * 页重组也会把行锁挂到等待者的线程号下，所以不按线程号，见 {@link app.crm.testsupport.LockWaits}）；anyBlocker 时数所有在等锁的
     */
    long waiting() throws SQLException {
      return anyBlocker ? app.crm.testsupport.LockWaits.waitingAny(env) : app.crm.testsupport.LockWaits.waitingFor(env, threadId);
    }

    /** 等到"在等闸门的事务 + 已经做完的任务"至少 n 个（20 秒没到位就失败：没排上队就测不出） */
    void await(int n, List<? extends Future<?>> tasks) throws Exception {
      app.crm.testsupport.LockWaits.await(env, threadId, this::waiting, n, tasks, "等闸门的事务");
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

  /** 闸门拿着锁时开跑，都排上队后放开；返回成功几个，失败的必须是 409 且在 losers 里 */
  int race(Gate gate, List<Callable<Object>> jobs, Set<String> losers, boolean oneByOne) throws Exception {
    ExecutorService ex = Executors.newFixedThreadPool(jobs.size());
    try {
      List<Future<Object>> fs = new ArrayList<>();
      try (gate) {
        if (oneByOne) {
          // 一个一个放进去、排上闸门再放下一个（先后可控），全部排上后放开
          for (Callable<Object> j : jobs) {
            fs.add(ex.submit(j));
            gate.await(fs.size(), fs);
          }
        } else {
          // 一起放进去（少了锁的写法不在闸门排队、各自直接做，判重同时看到 0）
          CountDownLatch go = new CountDownLatch(1);
          for (Callable<Object> j : jobs) fs.add(ex.submit(() -> {
            go.await();
            return j.call();
          }));
          go.countDown();
          gate.await(fs.size(), fs);
        }
      }
      int ok = 0;
      for (Future<Object> f : fs) {
        try {
          f.get(60, TimeUnit.SECONDS);
          ok++;
        } catch (ExecutionException e) {
          assertThat(e.getCause()).isInstanceOfSatisfying(BizException.class, b -> {
            assertThat(b.status()).isEqualTo(409);
            // 审批中心把处理器的拒绝包成 409 HANDLER_REJECTED，原因码在 why
            String code = "HANDLER_REJECTED".equals(b.code()) ? String.valueOf(b.extra().get("why")) : b.code();
            assertThat(code).isIn(losers);
          });
        }
      }
      return ok;
    } finally {
      ex.shutdownNow();
    }
  }

  /** Rina：已认证、默认上级 C、销售 sales；返回客户 id */
  /**
   * #145 残留行：approveChecksPayloadParent、p2ApproveSetsParentWithoutDeadlock 共用一棵 IB 树和两位员工（树上有只增的链路额度，删不掉）。
   * 两条用例都不改树，只各自新建申请人（Rina）、改申请人的上级。
   */
  static World sharedWorld;
  static Reviewer sharedZs;
  static Reviewer sharedO1;

  World sharedWorld() {
    if (sharedWorld == null) sharedWorld = new World().standard();
    return sharedWorld;
  }

  Reviewer sharedZs() {
    if (sharedZs == null) sharedZs = staff("销售张三");
    return sharedZs;
  }

  Reviewer sharedO1() {
    if (sharedO1 == null) sharedO1 = staff("运营 O1", "SP-08");
    return sharedO1;
  }

  long rina(World w, long sales) {
    String email = "ib6c" + next() + "@example.test";
    long id = customers.create(new app.crm.customer.api.Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Rina", null, null, "自然流量",
        null, "127.0.0.1", LocalDateTime.of(2026, 12, 1, 2, 0)));
    jdbc.update("UPDATE customer SET parent_ib_id = ?, sales_id = ?, kyc_verified_at = ? WHERE id = ?", customerOf(w.c), sales, LocalDateTime.of(2026, 12, 1, 0, 0),
        id);
    return id;
  }

  String customerNo(long customerId) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, customerId);
  }

  AdminContext sales(Reviewer r) {
    return new AdminContext(r.staffId(), r.name(), r.emailLc(), "sales", Set.of("KH-14"), "127.0.0.1", "x", false, "ALL");
  }

  SubmitReq req(World w, long customer, String rinaRate) {
    return new SubmitReq(customer, customerNo(customerOf(w.c)), null,
        List.of(new RowReq(w.group, w.symbolGroup, "", List.of("1.00", "3.00", "4.00", rinaRate))), "并发", UUID.randomUUID().toString());
  }

  @Test
  @DisplayName("只能一个 ③（R-07-03）：同一客户 8 人同时发起（5 轮），闸门占着唯一键、8 个都排上锁后放开，每轮只成功一张，其余 409 已有在审申请；库里只有一张在审、一张审批单")
  void sameCustomerConcurrentSubmit() throws Exception {
    for (int round = 0; round < 5; round++) {
      World w = new World().standard();
      Reviewer zs = staff("销售张三");
      long rina = rina(w, zs.staffId());
      List<Callable<Object>> jobs = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        Reviewer s = staff("销售 " + i);
        String rate = "1.9" + i;
        jobs.add(() -> apply.submit(sales(s), req(w, rina, rate)));
      }
      // 闸门：一张没提交的在审申请占着这位客户的唯一键。排队的写法：第一个锁住客户行、插的时候等闸门，其余等客户行；
      // 不排队的写法：8 个都插、都等闸门，放开后互相死锁（不是 409）
      Gate gate = new Gate("INSERT INTO ib_application (order_no, status, customer_id, source, plan_id, draft_json, created_at, updated_at)"
          + " VALUES (?, 'PENDING', ?, 'ADMIN', ?, JSON_OBJECT(), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", "GATE" + next(), rina, w.planA);
      gate.anyBlocker = true;
      assertThat(race(gate, jobs, Set.of("APPLY_PENDING"), false)).as("第 %d 轮成功几张", round + 1).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ib_application WHERE customer_id = ? AND status = 'PENDING'", Integer.class, rina)).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval a JOIN ib_application x ON x.order_no = a.approval_no WHERE x.customer_id = ?",
          Integer.class, rina)).isEqualTo(1);
    }
  }

  /**
   * #177 方向 B 复审 ①（P2，两位客户）：IB 申请通过要把客户的默认上级改成所选上级（customer 自引用外键 fk_customer_parent_ib 给上级的客户行加共享锁）。
   * 所选上级 C 的客户号比 Rina 小；另一个事务按升序"先锁 C、再锁 Rina"（闸门模拟）。以前通过的事务"先锁 Rina、改上级时才碰 C" → 和闸门互等，1213；
   * 现在审批中心锁审批单之前就按升序把 Rina 和 C 一起锁上（payload 里的 parentCustomer），只是排在闸门后面等，闸门接着锁 Rina 能拿到。
   */
  @Test
  @DisplayName("#183 审查 🟡5：审核人把所选上级从 C 改成 B（存草稿同一事务改审批单 payload），通过时按新上级锁、改默认上级成 B；"
      + "申请单上级和审批单 payload 对不上（payload 没跟着改）时通过回 409、什么都没做")
  void approveChecksPayloadParent() throws Exception {
    World w = sharedWorld();
    Reviewer zs = sharedZs();
    Reviewer o1 = sharedO1();
    AdminContext op = new AdminContext(o1.staffId(), o1.name(), o1.emailLc(), "op", Set.of("SP-08"), "127.0.0.1", "x", false, "ALL");
    // ① 存草稿改上级 → payload 跟着改 → 通过时锁的是 B 的客户、改默认上级成 B
    long rina = rina(w, zs.staffId());
    jdbc.update("UPDATE customer SET parent_ib_id = NULL WHERE id = ?", rina);
    String no = (String) apply.submit(sales(zs), req(w, rina, "2.00")).get("no");
    claim(o1, no);
    int rev = ((Number) apply.detail(op, no).get("rev")).intValue();
    apply.saveDraft(op, no, new IbApplyService.DraftReq(customerNo(customerOf(w.b)), null,
        List.of(new RowReq(w.group, w.symbolGroup, "", List.of("1.00", "8.00", "1.00"))), rev));
    assertThat(jdbc.queryForObject("SELECT JSON_EXTRACT(payload_json, '$.parentIb') FROM approval WHERE approval_no = ?", Long.class, no)).isEqualTo(w.b);
    assertThat(jdbc.queryForObject("SELECT JSON_EXTRACT(payload_json, '$.parentCustomer') FROM approval WHERE approval_no = ?", Long.class, no))
        .isEqualTo(customerOf(w.b));
    long id = approvalId(no);
    tx(() -> {
      center.approve(o1, id);
      return null;
    });
    assertThat(jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE id = ?", Long.class, rina)).isEqualTo(customerOf(w.b));

    // ② 申请单上级被改、payload 没跟着改（模拟漏改）→ 409，申请还在审、默认上级没动
    long rina2 = rina(w, zs.staffId());
    jdbc.update("UPDATE customer SET parent_ib_id = NULL WHERE id = ?", rina2);
    String no2 = (String) apply.submit(sales(zs), req(w, rina2, "2.00")).get("no");
    claim(o1, no2);
    jdbc.update("UPDATE ib_application SET parent_ib_id = ? WHERE order_no = ?", w.b, no2);
    long id2 = approvalId(no2);
    try {
      tx(() -> {
        center.approve(o1, id2);
        return null;
      });
      throw new AssertionError("应当 409");
    } catch (BizException b) {
      assertThat(b.status()).isEqualTo(409);
      String code = "HANDLER_REJECTED".equals(b.code()) ? String.valueOf(b.extra().get("why")) : b.code();
      assertThat(code).isEqualTo("STATE_CHANGED");
    }
    assertThat(jdbc.queryForObject("SELECT status FROM ib_application WHERE order_no = ?", String.class, no2)).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE id = ?", Long.class, rina2)).isNull();
  }

  @Test
  @DisplayName("#177 方向 B P2：IB 申请通过（改默认上级）和\"先锁上级再锁客户\"的事务只排队、不死锁")
  void p2ApproveSetsParentWithoutDeadlock() throws Exception {
    World w = sharedWorld();
    Reviewer zs = sharedZs();
    Reviewer o1 = sharedO1();
    long rina = rina(w, zs.staffId());
    // Rina 原来没有默认上级：通过时要改成所选上级 C（setParentIb）
    jdbc.update("UPDATE customer SET parent_ib_id = NULL WHERE id = ?", rina);
    long c = customerOf(w.c);
    assertThat(c).as("所选上级的客户号比 Rina 小（升序才是先锁上级）").isLessThan(rina);
    String no = (String) apply.submit(sales(zs), req(w, rina, "2.00")).get("no");
    claim(o1, no);
    long id = approvalId(no);
    ExecutorService ex = Executors.newSingleThreadExecutor();
    try (Gate gate = new Gate("SELECT id FROM customer WHERE id = ? FOR UPDATE", c)) {
      Future<Object> f = ex.submit(() -> tx(() -> {
        center.approve(o1, id);
        return "approved";
      }));
      gate.await(1, List.of(f));
      try (PreparedStatement ps = gate.conn.prepareStatement("SELECT id FROM customer WHERE id = ? FOR UPDATE")) {
        ps.setLong(1, rina);
        ps.executeQuery().close();
      }
      gate.conn.commit();
      assertThat(f.get(30, TimeUnit.SECONDS)).isEqualTo("approved");
    } finally {
      ex.shutdownNow();
    }
    assertThat(jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE id = ?", Long.class, rina)).isEqualTo(c);
  }

  @Test
  @DisplayName("只能一个 ④：IB 申请（上级 C）\"通过\"和同子树（A）发起更换方案同时，闸门锁住顶级 A 行放开后只一个成功（6 轮）；"
      + "两种先后都跑（通过先 → 更换方案 409 结构正在变化；更换方案先 → 通过 409 有在审的单）")
  void approveVsPlanChange() throws Exception {
    int approved = 0;
    int changed = 0;
    for (int round = 0; round < 6; round++) {
      World w = new World().standard();
      long planB = w.planB("12.00");
      Reviewer zs = staff("销售张三");
      Reviewer o1 = staff("运营 O1", "SP-08");
      long rina = rina(w, zs.staffId());
      String no = (String) apply.submit(sales(zs), req(w, rina, "2.00")).get("no");
      claim(o1, no);
      long id = approvalId(no);
      List<Callable<Object>> jobs = new ArrayList<>();
      jobs.add(() -> tx(() -> {
        center.approve(o1, id);
        return "approved";
      }));
      jobs.add(() -> rebate.apply(ctx(w.o1), planB, w.a, "换方案",
          List.of(w.chainC("1.00", "3.00", "6.00"), w.chainB("1.00", "9.00"), w.chainD("1.00", "7.00"))));
      if (round % 2 == 1) java.util.Collections.reverse(jobs);
      Gate gate = new Gate("SELECT id FROM ib_node WHERE id = ? FOR UPDATE", w.a);
      int ok = race(gate, jobs, Set.of(ReviewScopeOps.CONFLICT, ReviewScopeOps.STRUCTURE_BUSY, ReviewScopeOps.STRUCTURE_CHANGED), true);
      assertThat(ok).as("第 %d 轮成功几个", round + 1).isEqualTo(1);
      boolean isIb = jdbc.queryForObject("SELECT COUNT(*) FROM ib_node WHERE customer_id = ?", Integer.class, rina) == 1;
      boolean pendingChange = jdbc.queryForObject("SELECT COUNT(*) FROM approval WHERE initiator_id = ? AND initiator_type = 'STAFF' AND status = 'PENDING'",
          Integer.class, w.o1.staffId()) > 0;
      assertThat(isIb ^ pendingChange).as("第 %d 轮：通过和更换方案只能有一个落库（是 IB：%s，更换方案在审：%s）", round + 1, isIb, pendingChange).isTrue();
      if (isIb) approved++;
      else changed++;
    }
    // 先放进去的先排上闸门（奇数轮通过先、偶数轮更换方案先）；InnoDB 放锁的先后不保证，这里只记下两边各赢了几轮，不断言
    System.out.println("B5-6 只能一个 ④：通过先 " + approved + " 轮，更换方案先 " + changed + " 轮");
  }

  @Test
  @DisplayName("只能一个 ⑤（B5-6 补，\"RR 快照早于加锁\"第 4 次同类排查）：IB 申请（Rina 挂在 C 下，链 1+3+4+2 = 10）\"通过\"和方案\"标准 A\"调低上限到 9 同时提交，"
      + "闸门锁住顶级 A 行放开后只一个成功（6 轮，两种先后）：通过先 → 提交方案看到 Rina 那条新的超额链，409 结构正在变化；提交先 → 通过 409 有在审的单。"
      + "去掉 submit 第一句的 lockTop（只靠 register 里带 CTE 的锁顶级）→ 通过先的那几轮两个都成功（Rina 的链超上限却没在这张单里）")
  void approveVsLowerCap() throws Exception {
    int approved = 0;
    int lowered = 0;
    for (int round = 0; round < 6; round++) {
      World w = new World().standard();
      Reviewer zs = staff("销售张三");
      Reviewer o1 = staff("运营 O1", "SP-08");
      long rina = rina(w, zs.staffId());
      String no = (String) apply.submit(sales(zs), req(w, rina, "2.00")).get("no");
      claim(o1, no);
      long id = approvalId(no);
      List<Callable<Object>> jobs = new ArrayList<>();
      jobs.add(() -> tx(() -> {
        center.approve(o1, id);
        return "approved";
      }));
      jobs.add(() -> rebate.submit(ctx(w.o1), w.planA, w.caps("9.00"), "降上限", List.of(w.chainC("1.00", "3.00", "5.00"), w.chainB("1.00", "8.00"))));
      if (round % 2 == 1) java.util.Collections.reverse(jobs);
      Gate gate = new Gate("SELECT id FROM ib_node WHERE id = ? FOR UPDATE", w.a);
      int ok = race(gate, jobs, Set.of(ReviewScopeOps.CONFLICT, ReviewScopeOps.STRUCTURE_BUSY, ReviewScopeOps.STRUCTURE_CHANGED), true);
      assertThat(ok).as("第 %d 轮成功几个", round + 1).isEqualTo(1);
      boolean isIb = jdbc.queryForObject("SELECT COUNT(*) FROM ib_node WHERE customer_id = ?", Integer.class, rina) == 1;
      boolean pendingPlan = jdbc.queryForObject("SELECT COUNT(*) FROM approval WHERE initiator_id = ? AND initiator_type = 'STAFF' AND status = 'PENDING'",
          Integer.class, w.o1.staffId()) > 0;
      assertThat(isIb ^ pendingPlan).as("第 %d 轮：通过和调低上限只能有一个落库（是 IB：%s，调低上限在审：%s）", round + 1, isIb, pendingPlan).isTrue();
      if (isIb) approved++;
      else lowered++;
    }
    System.out.println("B5-6 只能一个 ⑤：通过先 " + approved + " 轮，调低上限先 " + lowered + " 轮");
    assertThat(approved).as("通过先的轮次要有（不然测不到改前的问题）").isPositive();
  }

  @Test
  @DisplayName("只能一个 ⑥（同上）：A 子树更换方案（标准 A → 标准 B）已在审、O2 已领取；O2 \"通过\"和以 C 为链底改链路额度同时，闸门锁住顶级 A 行放开后"
      + "只一个成功——总是\"通过\"成功（6 轮，两种先后）：改额度先 → 409 有在审的单；通过先 → 改额度看到 C 的方案已换成标准 B，409 结构正在变化。"
      + "去掉 submitQuota 第一句的 lockTop → 通过先的那几轮改额度读的是等锁前的快照：方案还是标准 A、更换方案带的链额度还在审，"
      + "回 409 PENDING_EXISTS\"这条链已有待复核的额度\"（其实已经通过了；B5-6 实跑的变异结果）")
  void planChangeApproveVsQuota() throws Exception {
    int quotaFirst = 0;
    for (int round = 0; round < 6; round++) {
      World w = new World().standard();
      long planB = w.planB("12.00");
      String no = (String) rebate.apply(ctx(w.o1), planB, w.a, "换方案",
          List.of(w.chainC("1.00", "3.00", "6.00"), w.chainB("1.00", "9.00"), w.chainD("1.00", "7.00"))).get("approvalNo");
      claim(w.o2, no);
      long id = approvalId(no);
      List<Callable<Object>> jobs = new ArrayList<>();
      jobs.add(() -> tx(() -> {
        center.approve(w.o2, id);
        return "approved";
      }));
      jobs.add(() -> w.quotaC("1.00", "3.00", "5.00"));
      if (round % 2 == 1) java.util.Collections.reverse(jobs);
      Gate gate = new Gate("SELECT id FROM ib_node WHERE id = ? FOR UPDATE", w.a);
      int ok = race(gate, jobs, Set.of(ReviewScopeOps.CONFLICT, ReviewScopeOps.STRUCTURE_BUSY), true);
      assertThat(ok).as("第 %d 轮成功几个", round + 1).isEqualTo(1);
      assertThat(status(no)).as("第 %d 轮：更换方案通过", round + 1).isEqualTo("APPROVED");
      assertThat(jdbc.queryForObject("SELECT plan_id FROM ib_node WHERE id = ?", Long.class, w.c)).isEqualTo(planB);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval WHERE type = 'RB_QUOTA' AND initiator_id = ? AND initiator_type = 'STAFF'", Integer.class,
          w.o1.staffId())).as("第 %d 轮：改额度没落库", round + 1).isZero();
      if (round % 2 == 1) quotaFirst++;
    }
    System.out.println("B5-6 只能一个 ⑥：改额度先放进去 " + quotaFirst + " 轮");
  }

  @Autowired app.crm.customer.internal.IbPromoService promo;
  @Autowired app.crm.mtsync.api.MtSync mtSync;

  @Test
  @DisplayName("只能一个 ⑦（#99 审查 🔴，\"RR 快照早于加锁\"第 5 次）：Rina 的账号 L 跟着默认上级 C；IB 申请（上级改成 B）\"通过\"和\"L 单独挂到 D\"的归属变更通过同时，"
      + "闸门锁住 Rina 的客户行放开（6 轮，两种先后）：两张都通过，L 最后归 D（单独挂靠的不跟着搬，AC-07-53）。"
      + "改前通过时用普通读选\"跟着客户的账号\"，读的是审批中心先普通读审批单时定的快照：归属变更先提交的那几轮 L 被搬回 B")
  void ownerChangeVsApprove() throws Exception {
    for (int round = 0; round < 6; round++) {
      World w = new World().standard();
      Reviewer zs = staff("销售张三");
      Reviewer o1 = staff("运营 O1", "SP-08");
      Reviewer o3 = staff("运营 O3", "IB-03");
      long rina = rina(w, zs.staffId());
      long login = 7_000_000_000L + next() % 1_000_000_000L;
      mtSync.upsertLocalAccount(login, rina, null, w.group, 100, null);
      jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, NULL, NULL, 'TEST', ?)",
          login, w.c, LocalDateTime.of(2026, 1, 1, 0, 0));
      SubmitReq toB = new SubmitReq(rina, customerNo(customerOf(w.b)), null,
          List.of(new RowReq(w.group, w.symbolGroup, "", List.of("1.00", "8.00", "1.00"))), "并发", UUID.randomUUID().toString());
      String no = (String) apply.submit(sales(zs), toB).get("no");
      claim(o1, no);
      long applyId = approvalId(no);
      promo.assignOwner(ctx(w.o1), login, w.d, "单独挂靠");
      long ownId = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'MT_OWN' AND ref_id = (SELECT CAST(MAX(id) AS CHAR) FROM ib_owner_request WHERE login = ?)",
          Long.class, login);
      tx(() -> center.claim(o3, ownId));
      List<Callable<Object>> jobs = new ArrayList<>();
      jobs.add(() -> tx(() -> {
        center.approve(o3, ownId);
        return "owner";
      }));
      jobs.add(() -> tx(() -> {
        center.approve(o1, applyId);
        return "approved";
      }));
      if (round % 2 == 1) java.util.Collections.reverse(jobs);
      Gate gate = new Gate("SELECT id FROM customer WHERE id = ? FOR UPDATE", rina);
      int ok = race(gate, jobs, Set.of(), true);
      assertThat(ok).as("第 %d 轮两张都通过", round + 1).isEqualTo(2);
      assertThat(jdbc.queryForList("SELECT ib_id FROM account_attr_log WHERE login = ? AND effective_to_mt5_utc IS NULL", Long.class, login))
          .as("第 %d 轮：L 单独挂到了 D，不跟着搬到 B", round + 1).containsExactly(w.d);
      assertThat(jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE id = ?", Long.class, rina)).isEqualTo(customerOf(w.b));
    }
  }
}
