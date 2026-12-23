package app.crm.rebate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.customer.api.CustomerNo;
import app.crm.customer.api.MaskedName;
import app.crm.ib.api.ReviewScopeOps;
import app.crm.ib.internal.IbApplyRepo;
import app.crm.ib.internal.IbApplyService.RowReq;
import app.crm.ib.internal.IbMoveService;
import app.crm.ib.internal.IbMoveService.ChainReq;
import app.crm.ib.internal.IbMoveService.SubmitReq;
import app.crm.rebate.internal.RebateService;
import app.crm.testsupport.TestClockConfig;
import app.crm.tradeacct.internal.MtOpenService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * B5-7 IB 换上级（任务书 -6 B5-7，技术方案 6.6 / 6.6a）：主流程（连同下线、跨树换方案；不连同下线、直属下级挂回原上级），
 * "只能一个"（同子树换上级和更换方案同时发起；锁住后顶级已不是顶级 → 409 重来能成），#99 复审两点（账号被同步锁住时 10 秒内明确提示；
 * 换上级"通过"和开户同时，新账号不挂到旧上级下）。
 * 并发用闸门：另一条连接（迁移账号）先拿住锁，等应用里的事务都排到锁上（performance_schema.data_lock_waits）再放开，不靠睡。
 * 每个用例自己造一套新的树、客户；自己建的账号、开户单、号池行用完删掉 / 还原。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b57-move", "crm.approval.claim-minutes=1440"})
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class IbMoveDbTest extends RebateTestSupport {
  @Autowired IbMoveService move;
  @Autowired app.crm.mtsync.api.MtSync mtSync;
  @Autowired MtOpenService open;
  @Autowired Environment env;

  final List<Long> myLogins = new ArrayList<>();
  final List<Long> myOpenOrders = new ArrayList<>();
  final List<Long> myPoolLogins = new ArrayList<>();

  @AfterEach
  void dropMine() {
    for (Long id : myOpenOrders) jdbc.update("DELETE FROM mt_open_order WHERE id = ?", id);
    for (Long l : myLogins) {
      jdbc.update("DELETE FROM account_attr_log WHERE login = ?", l);
      jdbc.update("DELETE FROM mt_account WHERE login = ?", l);
    }
    for (Long l : myPoolLogins) {
      jdbc.update("UPDATE mt_login_pool SET status = 'FREE', reserved_at = NULL, sent_at = NULL, used_at = NULL, void_reason = NULL, opened_order_id = NULL"
          + " WHERE login = ?", l);
    }
  }

  // ------------------------------------------------------------------ 造数

  /** 共同前置的树（A 顶级，B、D 在 A 下，C 在 B 下）补上客户的默认上级（customer.parent_ib_id 存上级 IB 的客户 id） */
  World tree() {
    World w = new World().standard();
    for (long[] p : new long[][] {{w.b, w.a}, {w.c, w.b}, {w.d, w.a}}) {
      jdbc.update("UPDATE customer SET parent_ib_id = ? WHERE id = ?", customerOf(p[1]), customerOf(p[0]));
    }
    return w;
  }

  /** 另一棵树：顶级 E 下面 F，方案"标准 B"（上限 12.00），链 F：E 5.00 / F 5.00（顶级自己不成链） */
  long[] treeE(World w) {
    long planB = w.planB("12.00");
    long e = newIb(null, "E");
    long f = newIb(e, "F");
    approve(w.o2, (String) rebate.apply(ctx(w.o1), planB, e, "上线",
        List.of(new RebateService.ChainInput(f, w.rates(w.cell, new long[] {e, f}, "5.00", "5.00")))).get("approvalNo"));
    return new long[] {e, planB};
  }

  /** 客户的一个账号，当前归属 ib */
  long account(World w, long customer, long ib) {
    long login = 7_000_000_000L + next() % 1_000_000_000L;
    mtSync.upsertLocalAccount(login, customer, null, w.group, 100, null);
    jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, NULL, NULL, 'TEST', ?)",
        login, ib, LocalDateTime.of(2026, 1, 1, 0, 0));
    myLogins.add(login);
    return login;
  }

  Long ownerOf(long login) {
    List<Long> l = jdbc.queryForList("SELECT ib_id FROM account_attr_log WHERE login = ? AND effective_to_mt5_utc IS NULL", Long.class, login);
    assertThat(l).as("账号 %d 只有一个当前归属段", login).hasSize(1);
    return l.get(0);
  }

  String no(long ib) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, customerOf(ib));
  }

  ChainReq chain(World w, long bottom, String... values) {
    return new ChainReq(no(bottom), List.of(new RowReq(w.group, w.symbolGroup, "", List.of(values))));
  }

  SubmitReq req(long ib, long parent, boolean withSubtree, ChainReq... chains) {
    return new SubmitReq(no(ib), no(parent), withSubtree, List.of(chains), "换上级", UUID.randomUUID().toString());
  }

  Long parentOf(long ib) {
    return jdbc.queryForObject("SELECT parent_ib_id FROM ib_node WHERE id = ?", Long.class, ib);
  }

  int levelOf(long ib) {
    return jdbc.queryForObject("SELECT level FROM ib_node WHERE id = ?", Integer.class, ib);
  }

  Long planOf(long ib) {
    return jdbc.queryForObject("SELECT plan_id FROM ib_node WHERE id = ?", Long.class, ib);
  }

  Long customerParent(long ib) {
    return jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE id = ?", Long.class, customerOf(ib));
  }

  /** 链底 bottom 生效中的版本：成员（顶级 → 链底）和来源 */
  List<Long> activeMembers(long bottom) {
    return jdbc.queryForList("SELECT m.ib_id FROM chain_quota_version v JOIN chain_quota_member m ON m.chain_version_id = v.id"
        + " WHERE v.bottom_ib_id = ? AND v.status = 'ACTIVE' ORDER BY m.layer", Long.class, bottom);
  }

  String activeOrigin(long bottom) {
    return jdbc.queryForObject("SELECT origin FROM chain_quota_version WHERE bottom_ib_id = ? AND status = 'ACTIVE'", String.class, bottom);
  }

  /** 审批中心把处理器的拒绝包成 409 HANDLER_REJECTED，原因码在 why */
  static String codeOf(Throwable t) {
    BizException b = (BizException) t;
    return "HANDLER_REJECTED".equals(b.code()) ? String.valueOf(b.extra().get("why")) : b.code();
  }

  // ------------------------------------------------------------------ 闸门

  /** 闸门：另一条连接（迁移账号，只有它能查 data_lock_waits）开着事务拿住锁 */
  final class Gate implements AutoCloseable {
    final Connection conn;
    final long threadId;
    boolean committed;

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

    /** 在等锁的事务数：any = true 时数所有在等锁的（排在闸门后面、又被前一个排队的挡住的也算） */
    long waiting(boolean any) throws SQLException {
      try (Connection c = DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
          env.getProperty("spring.flyway.password", ""));
          PreparedStatement ps = c.prepareStatement("SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits"
              + (any ? "" : " WHERE BLOCKING_THREAD_ID = ?"))) {
        if (!any) ps.setLong(1, threadId);
        try (ResultSet rs = ps.executeQuery()) {
          rs.next();
          return rs.getLong(1);
        }
      }
    }

    /** 等到"在等锁的事务 + 已经做完的任务"至少 n 个（20 秒没到位就失败） */
    void await(int n, boolean any, List<? extends Future<?>> tasks) throws Exception {
      long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (true) {
        long w = waiting(any);
        long done = tasks.stream().filter(Future::isDone).count();
        if (w + done >= n) return;
        if (System.nanoTime() > end) throw new AssertionError("20 秒内没排上队：等锁的事务 " + w + " 个，做完的 " + done + " 个，要 " + n + " 个");
        Thread.sleep(20);
      }
    }

    void commit() throws SQLException {
      conn.commit();
      committed = true;
    }

    @Override
    public void close() throws SQLException {
      try {
        if (!committed) conn.rollback();
      } finally {
        conn.close();
      }
    }
  }

  /** 一个一个放进去、排上闸门再放下一个，全部排上后放开；返回每个任务的结果（成功 = 返回值，失败 = 异常的原因码） */
  List<Object> race(Gate gate, List<Callable<Object>> jobs) throws Exception {
    ExecutorService ex = Executors.newFixedThreadPool(jobs.size());
    try {
      List<Future<Object>> fs = new ArrayList<>();
      try (gate) {
        for (Callable<Object> j : jobs) {
          fs.add(ex.submit(j));
          gate.await(fs.size(), true, fs);
        }
      }
      List<Object> out = new ArrayList<>();
      for (Future<Object> f : fs) {
        try {
          out.add(f.get(60, TimeUnit.SECONDS));
        } catch (ExecutionException e) {
          assertThat(e.getCause()).isInstanceOf(BizException.class);
          assertThat(((BizException) e.getCause()).status()).isEqualTo(409);
          out.add(new Lost(codeOf(e.getCause())));
        }
      }
      return out;
    } finally {
      ex.shutdownNow();
    }
  }

  record Lost(String code) {}

  // ------------------------------------------------------------------ 主流程

  @Test
  @DisplayName("主流程（AC-10-51～55）：B（下面有 C）连同下线换到另一棵树的 E 下；预览写影响 2 个 IB、层级 2→2 / 3→3、跨树、方案是 E 的标准 B；"
      + "O2 批准后同一生效时刻：B 上级 E、上级段关旧开新、B / C 两条链新版本（成员 E→B、E→B→C）、B / C 换绑标准 B、B 本人跟着客户的账号 A→E、"
      + "单独挂到 D 的不动、C 的账号还在 C 名下、B 的默认上级改成 E 的客户；被搬的 IB 和新旧上级收到站内信")
  void moveWithSubtreeAcrossTrees() {
    World w = tree();
    long[] t = treeE(w);
    long e = t[0];
    long planB = t[1];
    Reviewer o2 = staff("运营 O2", "IB-03");
    long follow = account(w, customerOf(w.b), w.a);
    long alone = account(w, customerOf(w.b), w.d);
    long cAcc = account(w, customerOf(w.c), w.c);

    Map<String, Object> p = move.preview(no(w.b), no(e), true);
    assertThat(((Map<?, ?>) p.get("plan")).get("id")).isEqualTo(planB);
    assertThat(p.get("crossTree")).isEqualTo(true);
    assertThat((List<?>) p.get("affected")).hasSize(2);
    assertThat((List<?>) p.get("chains")).hasSize(2);

    String moveNo = (String) move.submit(ctx(w.o1), req(w.b, e, true, chain(w, w.b, "2.00", "9.00"), chain(w, w.c, "2.00", "3.00", "6.00"))).get("no");
    assertThat(status(moveNo)).isEqualTo("PENDING");
    assertThat(parentOf(w.b)).as("批准前结构不变").isEqualTo(w.a);
    approve(o2, moveNo);

    assertThat(status(moveNo)).isEqualTo("APPROVED");
    assertThat(jdbc.queryForObject("SELECT status FROM ib_move_order WHERE order_no = ?", String.class, moveNo)).isEqualTo("APPROVED");
    assertThat(parentOf(w.b)).isEqualTo(e);
    assertThat(parentOf(w.c)).isEqualTo(w.b);
    assertThat(levelOf(w.b)).isEqualTo(2);
    assertThat(levelOf(w.c)).isEqualTo(3);
    assertThat(jdbc.queryForList("SELECT parent_ib_id FROM ib_parent_log WHERE ib_id = ? AND effective_to_mt5_utc IS NULL", Long.class, w.b)).containsExactly(e);
    assertThat(activeMembers(w.b)).containsExactly(e, w.b);
    assertThat(activeMembers(w.c)).containsExactly(e, w.b, w.c);
    assertThat(activeOrigin(w.c)).isEqualTo("IB_MOVE");
    assertThat(activeMembers(w.d)).as("D 那条链不受影响").containsExactly(w.a, w.d);
    assertThat(planOf(w.b)).isEqualTo(planB);
    assertThat(planOf(w.c)).isEqualTo(planB);
    assertThat(planOf(w.d)).isEqualTo(w.planA);
    assertThat(ownerOf(follow)).as("跟着客户的账号搬到新上级").isEqualTo(e);
    assertThat(ownerOf(alone)).as("单独挂靠的不动").isEqualTo(w.d);
    assertThat(ownerOf(cAcc)).as("C 的账号还在 C 名下").isEqualTo(w.c);
    assertThat(customerParent(w.b)).isEqualTo(customerOf(e));
    assertThat(customerParent(w.c)).isEqualTo(customerOf(w.b));
    // 生效时刻：上级段、链版本、账号段同一时刻
    LocalDateTime at = jdbc.queryForObject("SELECT effective_mt5_utc FROM ib_move_order WHERE order_no = ?", LocalDateTime.class, moveNo);
    assertThat(jdbc.queryForObject("SELECT effective_from_mt5_utc FROM ib_parent_log WHERE ib_id = ? AND effective_to_mt5_utc IS NULL", LocalDateTime.class, w.b))
        .isEqualTo(at);
    assertThat(jdbc.queryForObject("SELECT effective_from_mt5_utc FROM account_attr_log WHERE login = ? AND effective_to_mt5_utc IS NULL", LocalDateTime.class,
        follow)).isEqualTo(at);
    for (long ib : new long[] {w.b, e, w.a}) {
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ?", Integer.class, customerOf(ib)))
          .as("站内信：被搬的 IB、新旧上级").isPositive();
    }
    // E-27 给新上级 E、原上级 A 的信只给 B 的打码名，不带 B 的客户号（含后 6 位）（说明书 36 MG-6、C162；#141 审查）
    String bNo = no(w.b);
    Map<String, Object> bRow = jdbc.queryForMap("SELECT name, email FROM customer WHERE id = ?", customerOf(w.b));
    String masked = MaskedName.of((String) bRow.get("name"), (String) bRow.get("email"));
    for (long ib : new long[] {e, w.a}) {
      Map<String, Object> n = jdbc.queryForMap("SELECT title_zh, title_en, body_zh, body_en FROM customer_notice WHERE customer_id = ? AND event = 'E-27'",
          customerOf(ib));
      assertThat((String) n.get("body_zh")).contains("IB " + masked + " 的上级已变更");
      assertThat((String) n.get("body_en")).contains("The upline of IB " + masked + " has changed");
      for (Object v : n.values()) {
        // 去掉空白、连字符再比：显示格式（CustomerNo.display，四位一组）和原样都算
        assertThat(((String) v).replaceAll("[\\s\\-]", "")).as("E-27 给上级 IB 的信不带被搬 IB 的客户号").doesNotContain(bNo)
            .doesNotContain(bNo.substring(bNo.length() - 6));
      }
    }
    // 员工站内信照旧给完整客户号（MG-8）
    assertThat(jdbc.queryForList("SELECT params_json FROM staff_notice WHERE event_code = 'E-27' AND object_id = ?", String.class, moveNo))
        .isNotEmpty().allMatch(j -> j.contains(CustomerNo.display(bNo)));
  }

  @Test
  @DisplayName("主流程（不连同下线，R-10-10a）：B 不连同下线换到 D 下；直属下级 C 挂回 B 的原上级 A（层级 3→2），C 的方案不变、默认上级改成 A 的客户、"
      + "跟着 C 的账号（归属 B）改到 A；B 层级 2→3，两条链新版本（A→D→B、A→C）")
  void moveWithoutSubtree() {
    World w = tree();
    Reviewer o2 = staff("运营 O2", "IB-03");
    long cAcc = account(w, customerOf(w.c), w.b);
    String moveNo = (String) move.submit(ctx(w.o1), req(w.b, w.d, false, chain(w, w.b, "1.00", "2.00", "7.00"), chain(w, w.c, "1.00", "6.00"))).get("no");
    approve(o2, moveNo);
    assertThat(parentOf(w.b)).isEqualTo(w.d);
    assertThat(parentOf(w.c)).isEqualTo(w.a);
    assertThat(levelOf(w.b)).isEqualTo(3);
    assertThat(levelOf(w.c)).isEqualTo(2);
    assertThat(activeMembers(w.b)).containsExactly(w.a, w.d, w.b);
    assertThat(activeMembers(w.c)).containsExactly(w.a, w.c);
    assertThat(planOf(w.c)).isEqualTo(w.planA);
    assertThat(customerParent(w.b)).isEqualTo(customerOf(w.d));
    assertThat(customerParent(w.c)).isEqualTo(customerOf(w.a));
    assertThat(ownerOf(cAcc)).isEqualTo(w.a);
  }

  @Test
  @DisplayName("发起前就挡（AC-10-56～58）：换到自己下级 → 400 成环；换到原上级 → 400；少填一条受影响的链 → 400 CHAIN_MISSING；没写原因 → 400；超上限 → 400")
  void refusals() {
    World w = tree();
    assertThatThrownBy(() -> move.preview(no(w.b), no(w.c), true)).isInstanceOfSatisfying(BizException.class, b -> assertThat(b.code()).isEqualTo("MOVE_CYCLE"));
    assertThatThrownBy(() -> move.preview(no(w.b), no(w.a), true)).isInstanceOfSatisfying(BizException.class, b -> assertThat(b.code()).isEqualTo("SAME_PARENT"));
    assertThatThrownBy(() -> move.submit(ctx(w.o1), req(w.b, w.d, true, chain(w, w.b, "1.00", "2.00", "7.00"))))
        .isInstanceOfSatisfying(BizException.class, b -> assertThat(b.code()).isEqualTo("CHAIN_MISSING"));
    assertThatThrownBy(() -> move.submit(ctx(w.o1), new SubmitReq(no(w.d), no(w.b), true, List.of(chain(w, w.d, "1.00", "2.00", "7.00")), " ", null)))
        .isInstanceOfSatisfying(BizException.class, b -> assertThat(b.code()).isEqualTo("REASON_REQUIRED"));
    assertThatThrownBy(() -> move.submit(ctx(w.o1), req(w.d, w.b, true, chain(w, w.d, "1.00", "3.00", "7.00"))))
        .isInstanceOfSatisfying(BizException.class, b -> assertThat(b.status()).isEqualTo(400));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ib_move_order WHERE ib_id IN (?, ?)", Integer.class, w.b, w.d)).isZero();
  }

  // ------------------------------------------------------------------ 只能一个

  @Test
  @DisplayName("只能一个（AC-10-59）：同一子树（A）D 换到 B 下和 A 更换方案同时发起，闸门锁住顶级 A 行放开后只一个成功（4 轮，两种先后）；输的 409")
  void moveVsPlanChange() throws Exception {
    for (int round = 0; round < 4; round++) {
      World w = tree();
      long planB = w.planB("12.00");
      List<Callable<Object>> jobs = new ArrayList<>();
      jobs.add(() -> move.submit(ctx(w.o1), req(w.d, w.b, true, chain(w, w.d, "1.00", "2.00", "7.00"))));
      jobs.add(() -> rebate.apply(ctx(w.o1), planB, w.a, "换方案",
          List.of(w.chainC("1.00", "3.00", "6.00"), w.chainB("1.00", "9.00"), w.chainD("1.00", "7.00"))));
      if (round % 2 == 1) Collections.reverse(jobs);
      List<Object> r = race(new Gate("SELECT id FROM ib_node WHERE id = ? FOR UPDATE", w.a), jobs);
      long won = r.stream().filter(x -> !(x instanceof Lost)).count();
      assertThat(won).as("第 %d 轮成功几个：%s", round + 1, r).isEqualTo(1);
      for (Object x : r) {
        if (x instanceof Lost l) assertThat(l.code()).isIn(ReviewScopeOps.CONFLICT, ReviewScopeOps.STRUCTURE_BUSY, ReviewScopeOps.STRUCTURE_CHANGED);
      }
    }
  }

  @Test
  @DisplayName("只能一个（锁住后已不是顶级）：D 换到 B 下发起时排在顶级 A 的锁上，闸门把 A 挂到另一个顶级 E 下并提交 → 409 结构正在变化；"
      + "刷新后（新顶级 E）重新发起成功")
  void topNoLongerTop() throws Exception {
    World w = tree();
    long e = newIb(null, "E");
    ExecutorService ex = Executors.newSingleThreadExecutor();
    try {
      Future<Object> f;
      try (Gate gate = new Gate("UPDATE ib_node SET parent_ib_id = ?, level = 2 WHERE id = ?", e, w.a)) {
        f = ex.submit(() -> move.submit(ctx(w.o1), req(w.d, w.b, true, chain(w, w.d, "1.00", "2.00", "7.00"))));
        gate.await(1, false, List.of(f));
        gate.commit();
      }
      assertThatThrownBy(() -> f.get(60, TimeUnit.SECONDS)).hasCauseInstanceOf(BizException.class)
          .satisfies(t -> assertThat(codeOf(t.getCause())).isEqualTo(ReviewScopeOps.STRUCTURE_BUSY));
    } finally {
      ex.shutdownNow();
    }
    String moveNo = (String) move.submit(ctx(w.o1), req(w.d, w.b, true, chain(w, w.d, "1.00", "1.00", "2.00", "6.00"))).get("no");
    assertThat(status(moveNo)).isEqualTo("PENDING");
  }

  @Test
  @DisplayName("管理员单人完成（Amos 12-23）：超管发起 B 换到 D 下（IB_MOVE），自己领取、通过 → B 上级是 D、审计标记 + 高级提醒；有审核权限的非管理员自己发起的仍 403")
  void adminAloneMove() {
    World w = tree();
    Reviewer sa = superAdmin("超管 SA");
    Reviewer o3 = staff("运营 O3（有 IB-03）", "IB-03"); // 有审核权限点，才走到"不能审自己发起的单"这一步
    String o1No = (String) move.submit(ctx(o3), req(w.b, w.d, true, chain(w, w.b, "1.00", "2.00", "7.00"), chain(w, w.c, "1.00", "1.00", "3.00", "5.00")))
        .get("no");
    assertSelfRefused(o3, o1No);
    reject(staff("运营 O2", "IB-03"), o1No, "先不换");
    String no = (String) move.submit(ctx(sa), req(w.b, w.d, true, chain(w, w.b, "1.00", "2.00", "7.00"), chain(w, w.c, "1.00", "1.00", "3.00", "5.00")))
        .get("no");
    approve(sa, no);
    assertAdminAlone(no);
    assertThat(parentOf(w.b)).isEqualTo(w.d);
  }

  // ------------------------------------------------------------------ #99 复审两点

  /** B（下面有 C）换到 D 下（连同下线），O2 已领取；返回单号 */
  String pendingMoveBtoD(World w, Reviewer o2) {
    String moveNo = (String) move.submit(ctx(w.o1), req(w.b, w.d, true, chain(w, w.b, "1.00", "2.00", "7.00"), chain(w, w.c, "1.00", "1.00", "3.00", "5.00")))
        .get("no");
    claim(o2, moveNo);
    return moveNo;
  }

  @Test
  @DisplayName("#99 复审第 1 点（实测）：MT5 同步的大事务按登录号改账号快照（同步的写法：UPDATE mt_account … WHERE login = ?，不改 customer_id），"
      + "拿着 B 的账号行不放时换上级\"通过\"不等它：通过读账号用的是 (customer_id, login) 覆盖索引上的共享锁，和只锁主键记录的同步不冲突；5 秒内做完、账号搬到 D")
  void syncDoesNotBlockApprove() throws Exception {
    World w = tree();
    Reviewer o2 = staff("运营 O2", "IB-03");
    long follow = account(w, customerOf(w.b), w.a);
    String moveNo = pendingMoveBtoD(w, o2);
    long id = approvalId(moveNo);
    try (Gate gate = new Gate("UPDATE mt_account SET balance = balance + 1, synced_at = UTC_TIMESTAMP(3) WHERE login = ?", follow)) {
      long t0 = System.nanoTime();
      tx(() -> {
        center.approve(o2, id);
        return null;
      });
      assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0)).as("等了几秒").isLessThan(5);
    }
    assertThat(status(moveNo)).isEqualTo("APPROVED");
    assertThat(ownerOf(follow)).isEqualTo(w.d);
  }

  @Test
  @DisplayName("#99 复审第 1 点（兜底）：B 的账号当前归属段被别的事务锁住（例如同一账号的归属变更在批），换上级\"通过\"最多等 10 秒，"
      + "回 409 ACCOUNTS_BUSY\"交易账号正被别的操作锁住，请稍后再批\"，什么都没改、会话的等锁时间还原；对方做完再批成功")
  void accountsBusy() throws Exception {
    World w = tree();
    Reviewer o2 = staff("运营 O2", "IB-03");
    long follow = account(w, customerOf(w.b), w.a);
    String moveNo = pendingMoveBtoD(w, o2);
    long id = approvalId(moveNo);
    try (Gate gate = new Gate("SELECT id FROM account_attr_log WHERE login = ? AND effective_to_mt5_utc IS NULL FOR UPDATE", follow)) {
      long t0 = System.nanoTime();
      assertThatThrownBy(() -> tx(() -> {
        center.approve(o2, id);
        return null;
      })).isInstanceOfSatisfying(BizException.class, b -> {
        assertThat(b.status()).isEqualTo(409);
        assertThat(codeOf(b)).isEqualTo(IbApplyRepo.ACCOUNTS_BUSY);
      });
      long secs = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0);
      assertThat(secs).as("等了几秒").isBetween((long) IbApplyRepo.ACCOUNT_WAIT_SECONDS - 1, (long) IbApplyRepo.ACCOUNT_WAIT_SECONDS + 8);
    }
    assertThat(status(moveNo)).as("还在 O2 手里").isEqualTo("CLAIMED");
    assertThat(jdbc.queryForObject("SELECT status FROM ib_move_order WHERE order_no = ?", String.class, moveNo)).isEqualTo("PENDING");
    assertThat(parentOf(w.b)).isEqualTo(w.a);
    assertThat(ownerOf(follow)).isEqualTo(w.a);
    assertThat(tx(() -> jdbc.queryForObject("SELECT @@SESSION.innodb_lock_wait_timeout", Integer.class))).as("连接池里的会话等锁时间还原").isEqualTo(50);
    approveClaimed(o2, moveNo);
    assertThat(parentOf(w.b)).isEqualTo(w.d);
    assertThat(ownerOf(follow)).isEqualTo(w.d);
  }

  @Test
  @DisplayName("#99 复审第 2 点：B 的客户在开户（人工标已开户，开户单已在等号池行），同时 B 换到 D 下\"通过\"（6 轮，两种先后）——新账号最后都在 D 名下。"
      + "开户事务第一句先锁客户行：先开的那几轮通过时把它当跟着客户的账号一起搬；后开的读到锁住后的新上级 D。"
      + "变异：第一句换成普通读客户（快照定在等号池行之前）→ 通过先做完的轮次新账号挂到旧上级 A")
  void openVsMove() throws Exception {
    for (int round = 0; round < 6; round++) {
      World w = tree();
      Reviewer o2 = staff("运营 O2", "IB-03");
      String moveNo = (String) move.submit(ctx(w.o1), req(w.b, w.d, true, chain(w, w.b, "1.00", "2.00", "7.00"), chain(w, w.c, "1.00", "1.00", "3.00", "5.00")))
          .get("no");
      claim(o2, moveNo);
      long id = approvalId(moveNo);
      // 一张状态不明的开户单（号池里的号已发出），人工标已开户走 finishDone：锁客户行 → 号标已用 → 落账号 → 写归属段
      long login = 8_990_000L + (next() % 9_000L);
      jdbc.update("UPDATE mt_login_pool SET status = 'UNKNOWN', sent_at = UTC_TIMESTAMP(3), updated_at = UTC_TIMESTAMP(3) WHERE login = ? AND status = 'FREE'", login);
      myPoolLogins.add(login);
      myLogins.add(login);
      jdbc.update("INSERT INTO mt_open_order (order_no, customer_id, group_name, leverage, status, login, created_at, sent_at)"
          + " VALUES (?, ?, ?, 100, 'UNKNOWN', ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", "OPN-T" + next(), customerOf(w.b), w.group, login);
      long orderId = jdbc.queryForObject("SELECT id FROM mt_open_order WHERE login = ? AND status = 'UNKNOWN'", Long.class, login);
      myOpenOrders.add(orderId);
      List<Callable<Object>> jobs = new ArrayList<>();
      jobs.add(() -> {
        open.manual(orderId, "DONE");
        return "opened";
      });
      jobs.add(() -> tx(() -> {
        center.approve(o2, id);
        return "approved";
      }));
      if (round % 2 == 1) Collections.reverse(jobs);
      // 闸门：号池行。开户事务锁客户行后在这里等；换上级"通过"排在客户行上（改前：开户不锁客户行，通过直接做完）
      List<Object> r = race(new Gate("SELECT login FROM mt_login_pool WHERE login = ? FOR UPDATE", login), jobs);
      assertThat(r).as("第 %d 轮两个都成功", round + 1).noneMatch(x -> x instanceof Lost);
      assertThat(parentOf(w.b)).isEqualTo(w.d);
      assertThat(ownerOf(login)).as("第 %d 轮：新账号在新上级 D 名下", round + 1).isEqualTo(w.d);
    }
  }
}
