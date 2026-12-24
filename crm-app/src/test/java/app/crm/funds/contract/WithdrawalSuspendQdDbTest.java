package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Reviewer;
import app.crm.funds.adjustment.AdjustmentCommitted;
import app.crm.funds.adjustment.AdjustmentReversalListener;
import app.crm.funds.api.AdjustmentOps;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.api.WithdrawalSuspendOps;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.funds.withdraw.WithdrawalRepo;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** B4-6 Q-D4 / Q-D5 的专项场景；Q-D6 的“撤原因失败”单测在同包 AdjustmentReversalFailureTest。 */
class WithdrawalSuspendQdDbTest extends WithdrawalSuspendContractSupport {
  @Autowired
  WithdrawalPayoutService svc;
  @Autowired
  AdjustmentReversalListener listener;
  @Autowired
  WithdrawalRepo wrepo;
  @Autowired
  AdjustmentOps adjustments;

  /**
   * #145 残留行：三条只看挂起 / 审批单的用例（两位客户同时挂起、加挂起对相邻间隙、同一原因挂两次）共用三位客户（入金流水只增，客户删不掉）。
   * 每条用例照旧各开自己的出金单，收尾撤掉（{@link #closeOpenWithdrawals}），钱包回到 1000.00。
   */
  static final long[] SHARED = new long[3];

  long shared(int i) {
    if (SHARED[i] == 0) SHARED[i] = customer("1000.00");
    return SHARED[i];
  }

  /** #145 残留行：用例开始时资金单的最大 id；收尾把这之后本用例开的、还没走完的出金单撤掉 */
  long fundTxMark;

  @org.junit.jupiter.api.BeforeEach
  void markFundTx() {
    fundTxMark = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM fund_tx", Long.class);
  }

  /**
   * #145 残留行检查：本用例开的出金单还在审批（待审、已领取、挂起）的，用例结束撤掉，不留进行中的单给别的类的任务捡（CI 留过 2 张、本机 4 张）。
   * 没领取的客户撤回（走业务入口，审批单一起撤）；已领取的由领取人驳回。
   */
  @org.junit.jupiter.api.AfterEach
  void closeOpenWithdrawals() {
    for (java.util.Map<String, Object> r : jdbc.queryForList(
        "SELECT f.id, f.customer_id, a.id AS approval_id, a.claimed_by, s.email_lc FROM fund_tx f"
            + " JOIN approval a ON a.type = 'WITHDRAW' AND a.ref_id = CAST(f.id AS CHAR) LEFT JOIN staff s ON s.id = a.claimed_by"
            + " WHERE f.id > ? AND f.type = 'WITHDRAW' AND f.status = 'PENDING' AND a.status IN ('PENDING', 'CLAIMED', 'SUSPENDED')", fundTxMark)) {
      long id = ((Number) r.get("id")).longValue();
      long customer = ((Number) r.get("customer_id")).longValue();
      if (r.get("claimed_by") != null) {
        Reviewer by = new Reviewer(((Number) r.get("claimed_by")).longValue(), "财务", (String) r.get("email_lc"), false, Set.of(Reviewer.VIEW_PERM, "ZJ-08"), null, IP);
        long approvalId = ((Number) r.get("approval_id")).longValue();
        tx(() -> {
          center.reject(by, approvalId, "用例收尾");
          return null;
        });
      } else {
        svc.withdrawByCustomer(customer, id, IP);
      }
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE id > ? AND type = 'WITHDRAW' AND status IN ('PENDING', 'WAIT_PAYMENT')", Integer.class, fundTxMark))
        .as("本用例开的出金单都撤掉了").isZero();
  }

  private long openReversal(long customerId, String ref) {
    jdbc.update("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, crm_amount, status,"
            + " found_at_utc, last_seen_at_utc, seen_count) VALUES (CURRENT_DATE,'TOPUP','TOPUP_REVERSED',?,?,?,'OPEN',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3),1)",
        ref, customerId, new BigDecimal("30.00"));
    return jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type='TOPUP_REVERSED' AND ref_no=?", Long.class, ref);
  }

  private void done(long diffId) {
    jdbc.update("UPDATE recon_diff SET status='DONE' WHERE id=?", diffId);
  }

  @Test
  @DisplayName("Q-D4 付款中被冲正、白名单挡回待付款：重发前查到未扣回冲正，挂 REVERSAL 不发；扣回后同一单号再发")
  void qd4ReversalBlocksResendAfterWhitelist() {
    // 只让本用例的单进入本轮；其他用例遗留的待付款单先移出队列，避免 200 条上限把本单挤掉。
    jdbc.update("UPDATE fund_tx SET status='PAYOUT_UNKNOWN' WHERE type='WITHDRAW' AND status='WAIT_PAYMENT'");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = waitPayment(c, "100.00");
    svc.resendRound();
    WithdrawalPayoutOps.View paying = ops.get(v.id());
    assertThat(paying.status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(accepted(v)).isEqualTo(1);

    long diff = openReversal(c, "QD4-" + v.txNo());
    assertThat(jdbc.queryForObject("SELECT customer_id FROM fund_tx WHERE id=?", Long.class, v.id())).isEqualTo(c);
    assertThat(jdbc.queryForObject("SELECT customer_id FROM recon_diff WHERE id=?", Long.class, diff)).isEqualTo(c);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE customer_id=? AND diff_type='TOPUP_REVERSED' AND status<>'DONE'", Long.class, c)).isEqualTo(1);
    // 模拟 TopUP 白名单把正在付款的单挡回待付款（状态机和 B4-5 的挡回路径一致）。
    jdbc.update("UPDATE fund_tx SET status='WAIT_PAYMENT' WHERE id=?", v.id());
    assertThat(ops.get(v.id()).status()).isEqualTo(WAIT_PAYMENT);
    assertThat(wrepo.waitPaymentIds(200)).contains(v.id());
    long before = accepted(v);
    svc.resendRound();
    assertThat(suspend.activeReasons(v.id())).as("未扣回冲正，重发前挂 REVERSAL").contains(WithdrawalSuspendOps.REVERSAL);
    assertThat(accepted(v)).as("未扣回冲正，不能重发").isEqualTo(before);

    done(diff);
    listener.on(new AdjustmentCommitted(c));
    svc.resendRound();
    assertThat(ops.get(v.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(accepted(v)).as("同一单号总共只发 1 笔").isEqualTo(1);
    deliver(TOPUP.moveWithdrawal(ops.get(v.id()).payoutNo(), "completed", "0xqd4", null));
    assertThat(ops.get(v.id()).status()).isEqualTo("DONE");
  }

  @Test
  @DisplayName("Q-D5 两笔冲正两张扣回：第一张后仍挂、不发；第二张后才撤 REVERSAL，同一单号只发 1 笔")
  void qd5TwoReversalsOnlyClearAfterBothDone() {
    jdbc.update("UPDATE fund_tx SET status='PAYOUT_UNKNOWN' WHERE type='WITHDRAW' AND status='WAIT_PAYMENT'");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = waitPayment(c, "100.00");
    tx(() -> suspend.add(v.id(), WithdrawalSuspendOps.REVERSAL, SYSTEM));
    long d1 = openReversal(c, "QD5-1-" + v.txNo());
    long d2 = openReversal(c, "QD5-2-" + v.txNo());

    done(d1);
    listener.on(new AdjustmentCommitted(c));
    assertThat(suspend.activeReasons(v.id())).as("还有一张冲正没扣回，保持挂起").contains(WithdrawalSuspendOps.REVERSAL);
    svc.resendRound();
    assertThat(accepted(v)).isZero();

    done(d2);
    listener.on(new AdjustmentCommitted(c));
    assertThat(suspend.activeReasons(v.id())).isEmpty();
    svc.resendRound();
    assertThat(ops.get(v.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(accepted(v)).isEqualTo(1);
    deliver(TOPUP.moveWithdrawal(ops.get(v.id()).payoutNo(), "completed", "0xqd5", null));
    assertThat(ops.get(v.id()).status()).isEqualTo("DONE");
  }

  @Test
  @DisplayName("rule15-fix #7 闸门：扣回监听器在排队时，另一个事务（模拟入金冲正）锁住客户行和钱包、插一条没扣回的冲正差异、给待审出金挂上\"冲正\"后提交；"
      + "监听器锁后读到这条新差异，不撤刚挂上的\"冲正\"（改前：锁前普通读数到 0，锁后把它撤了，钱还没扣回出金就能放行）")
  void rule15ListenerSeesReversalCommittedWhileQueued() throws Exception {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    long aid = ops.approvalId(v.id());
    String ref = "R15-7-" + v.txNo();
    WalletGate gate = WalletGate.open(env, conn -> {
      try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM customer WHERE id=? FOR UPDATE")) {
        ps.setLong(1, c);
        ps.executeQuery().close();
      }
      try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM wallet WHERE customer_id=? AND kind='MAIN' FOR UPDATE")) {
        ps.setLong(1, c);
        ps.executeQuery().close();
      }
      try (PreparedStatement ps = conn.prepareStatement("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, crm_amount, status,"
          + " found_at_utc, last_seen_at_utc, seen_count) VALUES (CURRENT_DATE,'TOPUP','TOPUP_REVERSED',?,?,30.00,'OPEN',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3),1)")) {
        ps.setString(1, ref);
        ps.setLong(2, c);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement("INSERT INTO approval_suspend (approval_id, reason, code, added_at_utc, added_by)"
          + " VALUES (?, '入金冲正', 'REVERSAL', UTC_TIMESTAMP(3), '系统')")) {
        ps.setLong(1, aid);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement("UPDATE approval SET status='SUSPENDED' WHERE id=?")) {
        ps.setLong(1, aid);
        ps.executeUpdate();
      }
    });
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (gate) {
      Future<?> f = pool.submit(() -> listener.on(new AdjustmentCommitted(c)));
      gate.await(1, List.of(f));
      gate.commit();
      f.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertThat(center.activeCodesForWithdrawal(v.id())).as("冲正还没扣回，\"冲正\"挂起不能被撤").contains(WithdrawalSuspendOps.REVERSAL);

    // 对照：扣回之后（差异已处理）再来一次，才撤
    done(jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type='TOPUP_REVERSED' AND ref_no=?", Long.class, ref));
    listener.on(new AdjustmentCommitted(c));
    assertThat(center.activeCodesForWithdrawal(v.id())).doesNotContain(WithdrawalSuspendOps.REVERSAL);
  }

  // ------------------------------------------------------------------ rule15-fix#2（#177 审查 🔴1、🔴2：死锁，审查用 SQL 实测；修前两个用例都红）

  /**
   * 等到"在等行锁的事务（不管等谁）+ 已经做完的任务"至少 n 个；20 秒没到位就失败，带 {@link app.crm.testsupport.LockWaits#diagnose}（#177 复审 🟡3：
   * 不另写一套等法）。gateThread 是闸门连接的线程号，诊断里列它名下的锁；没有闸门传 -1
   */
  void awaitAnyWaiting(long gateThread, int n, List<? extends Future<?>> tasks, String what) throws Exception {
    app.crm.testsupport.LockWaits.await(env, gateThread, () -> app.crm.testsupport.LockWaits.waitingAny(env), n, tasks, what);
  }

  Reviewer financeStaff() {
    String email = "r15f2-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, "财务", "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email);
    return new Reviewer(id, "财务", email, false, Set.of(Reviewer.VIEW_PERM, "ZJ-08"), null, IP);
  }

  @Test
  @DisplayName("rule15-fix#2 🔴1：扣回调账审批通过（改关联的冲正差异）和扣回监听器的锁顺序（客户行 → 差异 FOR SHARE → 钱包）同时进行：不死锁、两边都做完、差异已处理"
      + "（改前：通过是\"资金单 → 钱包 → 改差异\"，监听器拿着差异的共享锁等钱包 → 死锁）")
  void rule15fix2AdjustmentApproveVsReversalListenerOrder() throws Exception {
    long c = customer("100.00");
    Reviewer f1 = financeStaff();
    Reviewer f2 = financeStaff();
    jdbc.update("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, crm_amount, party_amount, status, claimed_by, claimed_at_utc,"
        + " found_at_utc, last_seen_at_utc, seen_count) VALUES (CURDATE(), 'TOPUP', 'TOPUP_REVERSED', ?, ?, 30.00, 30.00, 'PROCESSING', ?, NOW(3), NOW(3), NOW(3), 1)",
        "R15F2-" + UUID.randomUUID(), c, f1.staffId());
    long d = jdbc.queryForObject("SELECT MAX(id) FROM recon_diff WHERE customer_id=?", Long.class, c);
    AdminContext fc = new AdminContext(f1.staffId(), f1.name(), f1.emailLc(), "fin", Set.of("ZJ-07"), IP, "x", false, "ALL");
    long adj = adjustments.createForCustomer(fc, c, AdjustmentOps.SUBTRACT, m("30.00"), AdjustmentOps.CLAWBACK, d, "冲正扣回");
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type='ADJUSTMENT' AND ref_id=?", Long.class, String.valueOf(adj));
    tx(() -> center.claim(f2, aid));

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> approve;
      Future<?> listenerOrder;
      try (WalletGate gate = WalletGate.lock(env, c, MAIN)) {
        approve = pool.submit(() -> tx(() -> {
          center.approve(f2, aid);
          return null;
        }));
        gate.await(1, List.of(approve));
        // 扣回监听器（AdjustmentReversalListener#on）的锁顺序原样，用另一条连接跑：它在应用里吞掉异常，死锁看不出来
        listenerOrder = pool.submit(() -> {
          try (Connection conn = app.crm.testsupport.LockWaits.connect(env)) {
            conn.setAutoCommit(false);
            try (Statement st = conn.createStatement()) {
              st.execute("SET SESSION innodb_lock_wait_timeout = 20");
            }
            for (String sql : List.of("SELECT id FROM customer WHERE id=? FOR UPDATE",
                "SELECT COUNT(*) FROM recon_diff d WHERE d.customer_id=? AND d.diff_type='TOPUP_REVERSED' AND d.status<>'DONE' FOR SHARE OF d",
                "SELECT id FROM wallet WHERE customer_id=? AND kind='MAIN' FOR UPDATE")) {
              try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, c);
                ps.executeQuery().close();
              }
            }
            conn.commit();
          }
          return null;
        });
        awaitAnyWaiting(gate.threadId(), 2, List.of(approve, listenerOrder), "等钱包闸门的调账通过 + 排在它后面的监听器");
      }
      approve.get(30, TimeUnit.SECONDS);
      listenerOrder.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, adj)).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id=?", String.class, d)).isEqualTo("DONE");
  }

  @Test
  @DisplayName("rule15-fix#2 🔴2：两位客户的出金审批单（单号相邻、都还没有挂起原因）同时被挂起：不死锁、三张都挂上"
      + "（改前：\"先加锁读原因、再插\"，空审批单的加锁读锁的是同一个间隙，两边都往里插 → 死锁）")
  void rule15fix2TwoCustomersSuspendedTogether() throws Exception {
    long a = shared(0);
    long b = shared(1);
    long c = shared(2);
    long x1 = ops.approvalId(ops.submit(a, "TRC20", TRON_ADDRESS, m("100.00"), rid()).id());
    long y = ops.approvalId(ops.submit(b, "TRC20", TRON_ADDRESS, m("100.00"), rid()).id());
    long x2 = ops.approvalId(ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid()).id());
    assertThat(List.of(x1, y, x2)).as("审批单号递增：y 插原因的位置夹在 x1、x2 中间").isSorted();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval_suspend WHERE approval_id >= ?", Long.class, x1)).as("都还没有挂起原因").isZero();

    // 审批中心按单号锁审批单（ApprovalCenter#suspend → suspendLocked）：t1 一个事务先后挂 x1、x2，中间等 t2（挂 y）排上队
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch first = new CountDownLatch(1);
    List<Future<?>> others = new java.util.concurrent.CopyOnWriteArrayList<>();
    try {
      Future<?> t1 = pool.submit(() -> tx(() -> {
        center.suspend(x1, "风控核查", SYSTEM, IP);
        first.countDown();
        try {
          awaitAnyWaiting(-1, 1, others, "挂 y 的事务排在挂 x1 的后面");
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
        return center.suspend(x2, "风控核查", SYSTEM, IP);
      }));
      assertThat(first.await(20, TimeUnit.SECONDS)).isTrue();
      others.add(pool.submit(() -> tx(() -> center.suspend(y, "风控核查", SYSTEM, IP))));
      t1.get(30, TimeUnit.SECONDS);
      others.get(0).get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    for (long id : List.of(x1, y, x2)) assertThat(approvalStatus(id)).as("审批单 " + id).isEqualTo("SUSPENDED");
  }

  @Test
  @DisplayName("rule15-fix#2 🔴2（#177 复审 🟡1）：按出金单加挂起原因（addSuspendCoded → addSuspendLocked）时，另一位客户的相邻空审批单正在\"加锁读原因、再插\"：不死锁、两边都插上"
      + "（变异：addSuspendLocked 改回\"先加锁读、再插\" → 两边各拿同一个间隙锁再插 → 死锁，本用例红）")
  void rule15fix2AddSuspendCodedVsNeighbourGap() throws Exception {
    long a = shared(0);
    long b = shared(1);
    WithdrawalPayoutOps.View va = ops.submit(a, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    long x = ops.approvalId(va.id());
    long y = ops.approvalId(ops.submit(b, "TRC20", TRON_ADDRESS, m("100.00"), rid()).id());
    assertThat(x).as("x、y 相邻：两张都没有原因行，加锁读锁的是同一个间隙").isLessThan(y);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval_suspend WHERE approval_id >= ?", Long.class, x)).as("都还没有挂起原因").isZero();
    // 经 addSuspendCoded 的两个事务在应用里碰不到一起：按 (type, ref_id) 锁审批单走主键从头扫、把单号更小的都锁上（见项目索引待办），
    // 所以另一边用闸门连接原样跑"加锁读 y 的原因（空 → 锁间隙）→ 插 y 的原因"
    ExecutorService pool = Executors.newFixedThreadPool(1);
    try (Connection gate = app.crm.testsupport.LockWaits.connect(env)) {
      gate.setAutoCommit(false);
      try (Statement st = gate.createStatement()) {
        st.execute("SET SESSION innodb_lock_wait_timeout = 20");
      }
      long gateThread = app.crm.testsupport.LockWaits.threadId(gate);
      try (PreparedStatement ps = gate.prepareStatement("SELECT s.id FROM approval_suspend s WHERE s.approval_id=? AND s.removed_at_utc IS NULL FOR UPDATE OF s")) {
        ps.setLong(1, y);
        ps.executeQuery().close();
      }
      Future<Boolean> add = pool.submit(() -> tx(() -> center.addSuspendCoded("WITHDRAW", String.valueOf(va.id()), WithdrawalSuspendOps.RISK, "限制出金：风控", SYSTEM)));
      awaitAnyWaiting(gateThread, 1, List.of(add), "加 x 的原因等闸门的间隙锁");
      try (PreparedStatement ps = gate.prepareStatement("INSERT INTO approval_suspend (approval_id, reason, code, added_at_utc, added_by) VALUES (?,?,?,UTC_TIMESTAMP(3),?)")) {
        ps.setLong(1, y);
        ps.setString(2, "限制出金：风控");
        ps.setString(3, WithdrawalSuspendOps.RISK);
        ps.setString(4, "闸门");
        assertThat(ps.executeUpdate()).as("闸门插 y 的原因不被判死锁").isEqualTo(1);
      }
      gate.rollback();
      assertThat(add.get(30, TimeUnit.SECONDS)).as("x 的原因加上了").isTrue();
    } finally {
      pool.shutdownNow();
    }
    assertThat(approvalStatus(x)).isEqualTo("SUSPENDED");
  }

  @Test
  @DisplayName("rule15-fix#2 🔴2：先插再判重——同一张审批单再加一次同代码的挂起原因，不多插、不留多余的行")
  void rule15fix2SameCodeTwiceKeepsOneRow() {
    long a = shared(0);
    WithdrawalPayoutOps.View va = ops.submit(a, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    long aid = ops.approvalId(va.id());
    assertThat(tx(() -> center.addSuspendCoded("WITHDRAW", String.valueOf(va.id()), WithdrawalSuspendOps.RISK, "限制出金：风控", SYSTEM))).isTrue();
    assertThat(tx(() -> center.addSuspendCoded("WITHDRAW", String.valueOf(va.id()), WithdrawalSuspendOps.RISK, "限制出金：风控", SYSTEM))).isFalse();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval_suspend WHERE approval_id=?", Long.class, aid)).isEqualTo(1);
    assertThat(approvalStatus(aid)).isEqualTo("SUSPENDED");
  }

  // ------------------------------------------------------------------ crm-gap-insert-legacy#1 存量 #4 / #7（payout_suspend：加锁读锁了间隙再插）

  /** 本类共用的一位审批人（存量 #4 / #7 那条用例用；客户用本类的 {@link #shared}，#145 残留标准：不新建客户） */
  static Reviewer gapReviewer;

  private Reviewer gapReviewer() {
    if (gapReviewer == null) gapReviewer = reviewer();
    return gapReviewer;
  }

  /** 同 {@link #waitPayment}，用共用的审批人（不每次新建员工） */
  private long waitPaymentShared(long customerId) {
    TOPUP.available = BigDecimal.ZERO;
    try {
      WithdrawalPayoutOps.View v = ops.submit(customerId, "TRC20", TRON_ADDRESS, m("100.00"), rid());
      long aid = ops.approvalId(v.id());
      Reviewer r = gapReviewer();
      tx(() -> center.claim(r, aid));
      tx(() -> {
        center.approve(r, aid);
        return null;
      });
      assertThat(ops.get(v.id()).status()).isEqualTo(WAIT_PAYMENT);
      return v.id();
    } finally {
      TOPUP.available = TOPUP_NORMAL;
    }
  }

  @org.springframework.beans.factory.annotation.Autowired org.springframework.data.redis.core.StringRedisTemplate redis;

  /**
   * 出金提交限次（每位客户每分钟 3 次，键 {@code wdr:submit:客户:窗口}）的快照：本用例用的是本类共用客户，收尾把计数放回去，
   * 不让同一分钟里别的用例（也用这几位共用客户）被"操作太频繁"拦下——不靠跑的先后
   */
  private java.util.Map<String, String> submitCounters(long... customers) {
    java.util.Map<String, String> m = new java.util.HashMap<>();
    for (long c : customers) {
      for (String k : redis.keys("wdr:submit:" + c + ":*")) m.put(k, redis.opsForValue().get(k));
    }
    return m;
  }

  private void restoreSubmitCounters(java.util.Map<String, String> before, long... customers) {
    for (String k : submitCounters(customers).keySet()) {
      String v = before.get(k);
      if (v == null) redis.delete(k);
      else redis.opsForValue().set(k, v, java.time.Duration.ofSeconds(120));
    }
  }

  /** 收尾撤单（客户 → 出金单）：还没有挂起原因的补一个，客户撤回（钱解冻回主钱包，单子终态，不留待付款单给别的类的全局任务捡） */
  private void withdrawAll(long[][] customerAndId) {
    for (long[] cw : customerAndId) {
      if (cw[1] == 0 || !WAIT_PAYMENT.equals(ops.get(cw[1]).status())) continue;
      if (suspend.activeReasons(cw[1]).isEmpty()) tx(() -> suspend.add(cw[1], WithdrawalSuspendOps.RISK, SYSTEM));
      assertThat(tryWithdraw(cw[0], cw[1])).isEqualTo("WITHDRAWN");
    }
  }

  /**
   * 闸门连接照"改前"的写法对 y 走一遍：加锁读 y 还挂着的原因（空 → 锁到下一条记录之前的间隙）→ 等应用那边给 x 加原因的事务排上队 → 插 y 的原因。
   * x、y 是相邻的两张待付款单、都没有挂起原因，两边加锁读锁的是同一段间隙；应用那边也"先加锁读再插"（改前）就和闸门互等 → 1213
   */
  private void gateVersus(long x, long y, java.util.concurrent.Callable<?> work, String what) throws Exception {
    assertThat(x).as("x、y 相邻：两张都没有原因行，加锁读锁的是同一段间隙").isLessThan(y);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payout_suspend WHERE fund_tx_id >= ?", Long.class, x)).as("都还没有挂起原因").isZero();
    ExecutorService pool = Executors.newFixedThreadPool(1);
    try (Connection gate = app.crm.testsupport.LockWaits.connect(env)) {
      gate.setAutoCommit(false);
      try (Statement st = gate.createStatement()) {
        st.execute("SET SESSION innodb_lock_wait_timeout = 20");
      }
      long gateThread = app.crm.testsupport.LockWaits.threadId(gate);
      try (PreparedStatement ps = gate.prepareStatement("SELECT s.id FROM payout_suspend s WHERE s.fund_tx_id=? AND s.removed_at_utc IS NULL FOR UPDATE OF s")) {
        ps.setLong(1, y);
        ps.executeQuery().close();
      }
      Future<?> f = pool.submit(work);
      awaitAnyWaiting(gateThread, 1, List.of(f), what);
      try (PreparedStatement ps = gate.prepareStatement("INSERT INTO payout_suspend (fund_tx_id, reason, added_at_utc) VALUES (?, 'RISK', UTC_TIMESTAMP(3))")) {
        ps.setLong(1, y);
        assertThat(ps.executeUpdate()).as("闸门插 y 的原因不被判死锁").isEqualTo(1);
      }
      gate.rollback();
      f.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  @DisplayName("存量 #4、#7（crm-gap-insert-legacy#1）：① 给待付款出金 x 加挂起原因（WithdrawalSuspendOps#add → 先插、再加锁读判重）时，另一位客户的相邻待付款单 y 正在\"加锁读原因、再插\"：不死锁、x 挂上；"
      + "同一原因再加返回 false、不多插。② 入金冲正给 y 的客户补挂\"冲正\"（addReversalForCustomer → 先插、再加锁读判重）时，相邻的 z 正在\"加锁读、再插\"：不死锁、y 挂上冲正；再补一次不加。"
      + "三张单共用本类客户、②接着①的 y（#145 残留标准：少开一张出金单）。改前（先加锁读 x / y 的原因（空 → 同一段间隙）再插 → 和闸门互等 → 1213，本用例红；SQL 两会话实测 12/20）")
  void gapLegacy4And7VsNeighbour() throws Exception {
    long a = shared(0);
    long b = shared(1);
    long c = shared(2);
    long x = 0;
    long y = 0;
    long z = 0;
    java.util.Map<String, String> counters = submitCounters(a, b, c);
    try {
      x = waitPaymentShared(a);
      y = waitPaymentShared(b);
      long fx = x;
      gateVersus(x, y, () -> tx(() -> suspend.add(fx, WithdrawalSuspendOps.RISK, SYSTEM)), "① 给 x 加原因的事务排在闸门的间隙锁后面");
      assertThat(suspend.activeReasons(x)).containsExactly(WithdrawalSuspendOps.RISK);
      // 判重照旧：同一原因再加一次返回 false、不多插（先插的那行删掉了）
      assertThat(tx(() -> suspend.add(fx, WithdrawalSuspendOps.RISK, SYSTEM))).isFalse();
      assertThat(activePayoutSuspendRows(x)).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payout_suspend WHERE fund_tx_id=?", Long.class, x)).as("判重删掉了刚插的，不留撤销行").isEqualTo(1);

      // ② y 还没有原因行（①的闸门插的已回滚），z 是更新的单：y、z 相邻、都没有原因行
      z = waitPaymentShared(c);
      gateVersus(y, z, () -> txLocked(b, () -> svc.addReversalForCustomer(b)), "② 补挂冲正的事务排在闸门的间隙锁后面");
      assertThat(suspend.activeReasons(y)).containsExactly(WithdrawalSuspendOps.REVERSAL);
      assertThat(txLocked(b, () -> svc.addReversalForCustomer(b))).as("已经挂着冲正：不再加").isZero();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payout_suspend WHERE fund_tx_id=?", Long.class, y)).isEqualTo(1);
    } finally {
      withdrawAll(new long[][] {{a, x}, {b, y}, {c, z}});
      restoreSubmitCounters(counters, a, b, c);
    }
  }
}
