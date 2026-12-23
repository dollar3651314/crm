package app.crm.rebate;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.customer.api.Customers;
import app.crm.rebate.internal.Cells.Cap;
import app.crm.rebate.internal.Cells.Cell;
import app.crm.rebate.internal.Cells.Rate;
import app.crm.rebate.internal.RebateService;
import app.crm.rebate.internal.RebateService.ChainInput;
import app.crm.testsupport.MutableClock;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import app.crm.arch.LeftoverRowsGuard;
import app.crm.arch.TestRows;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/**
 * 返佣方案用例的共用造数（第 5 批 B5-1）。共同前置照说明书 09-2：顶级 A，下面 B、D，B 下面 C（3 条链：以 B、C、D 为链底）；
 * 方案"标准 A"一格（用户组 × 产品组）上限 10.00；以 C 为链底 C 6 / B 3 / A 1（10.00），以 B 为链底 B 9 / A 1（10.00），以 D 为链底 D 7 / A 1（8.00）。
 * 用户组、方案名每个用例各用一套（库是共用的）。子类要 @Import(TestClockConfig.class)（可设定时钟）并写自己的 crm.ops.token-file。
 */
abstract class RebateTestSupport {

  /**
   * 本类写的返佣在审登记（review_scope）类结束删掉（arch/LeftoverRowsGuard，#130 ②，crm-leftover-rows#2）：并发用例每次留的行数不一样
   * （CI 两次 70 / 72），留着名单对不上；在审的行还会挡住后面用例按 IB 的互斥检查。客户、员工不删（有的连着只增的钱包流水），照旧按存量名单。
   */
  static LeftoverRowsGuard.Marks reviewScopeMarks;

  @BeforeAll
  static void markReviewScope() {
    reviewScopeMarks = TestRows.mark();
  }

  @AfterAll
  static void deleteReviewScope() {
    assertThat(TestRows.deleteReviewScopeSince(reviewScopeMarks)).as("清理后本类在 review_scope 一行不留").isZero();
  }
  static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);

  @Autowired RebateService rebate;
  @Autowired ApprovalCenter center;
  @Autowired Customers customers;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager txm;
  @Autowired MutableClock clock;

  @BeforeEach
  void resetClock() {
    // 生效时刻按最近一条时钟取样算偏差：清掉别的用例留下的，偏差 = 0
    jdbc.update("DELETE FROM clock_sample");
    clock.set(Instant.parse("2026-12-09T08:00:00Z"));
  }

  /** 本用例插进 mt_group、mt_symbol 的行：用完删掉（MtSyncDbTest 数这两张表的总行数，留下会让它红；PR #90 第一次 CI） */
  final List<String> myGroups = new ArrayList<>();
  final List<String> mySymbols = new ArrayList<>();

  @AfterEach
  void dropMtRows() {
    for (String g : myGroups) jdbc.update("DELETE FROM mt_group WHERE name = ?", g);
    for (String s : mySymbols) jdbc.update("DELETE FROM mt_symbol WHERE symbol = ?", s);
    for (int i = restore.size() - 1; i >= 0; i--) {
      Map<String, Object> o = restore.get(i);
      jdbc.update("UPDATE mt_symbol SET path = ?, deleted_at = ? WHERE symbol = ?", o.get("path"), o.get("deleted_at"), o.get("symbol"));
    }
    restore.clear();
    myGroups.clear();
    mySymbols.clear();
  }

  /** 别处已有的产品（MtSyncDbTest 等同步会改它的路径、标已删）：用例里临时改成要的样子，用完还原 */
  final List<Map<String, Object>> restore = new ArrayList<>();

  /** 产品没有就插（记下，用完删）；已有就临时改成这个路径、没删（记下原样，用完还原） */
  void ensureSymbol(String symbol, String path, int digits) {
    int n = jdbc.update("INSERT IGNORE INTO mt_symbol (symbol, description, path, digits, synced_at) VALUES (?, ?, ?, ?, ?)", symbol, symbol, path, digits,
        LocalDateTime.of(2026, 12, 1, 0, 0));
    if (n == 1) {
      mySymbols.add(symbol);
      return;
    }
    Map<String, Object> old = jdbc.queryForMap("SELECT symbol, path, deleted_at FROM mt_symbol WHERE symbol = ?", symbol);
    if (!path.equals(old.get("path")) || old.get("deleted_at") != null) {
      restore.add(old);
      jdbc.update("UPDATE mt_symbol SET path = ?, deleted_at = NULL WHERE symbol = ?", path, symbol);
    }
  }

  <T> T tx(Supplier<T> body) {
    return new TransactionTemplate(txm).execute(s -> body.get());
  }

  static long next() {
    return SEQ.incrementAndGet();
  }

  long newIb(Long parent, String name) {
    String email = "rb" + next() + "@example.test";
    long c = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", name, null, null, "自然流量", null, "127.0.0.1",
        LocalDateTime.of(2026, 12, 1, 2, 0)));
    int level = parent == null ? 1 : jdbc.queryForObject("SELECT level FROM ib_node WHERE id = ?", Integer.class, parent) + 1;
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, ?, ?, NULL, 'ACTIVE', ?, ?)",
        c, parent, level, LocalDateTime.of(2026, 12, 1, 2, 0), LocalDateTime.of(2026, 12, 1, 2, 0));
    return jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, c);
  }

  long customerOf(long ib) {
    return jdbc.queryForObject("SELECT customer_id FROM ib_node WHERE id = ?", Long.class, ib);
  }

  Reviewer staff(String name, String... perms) {
    String email = "rb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, name, "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email);
    Set<String> p = new java.util.HashSet<>(Set.of(perms));
    p.add(Reviewer.VIEW_PERM);
    return new Reviewer(id, name, email, false, p, null, "127.0.0.1");
  }

  AdminContext ctx(Reviewer r) {
    return new AdminContext(r.staffId(), r.name(), r.emailLc(), "ops", Set.of("FY-01", "FY-02", "FY-03"), "127.0.0.1", "x", false, "ALL");
  }

  /** 超管（AC-09-52 原来是"超管也不能复核自己提交的"；Amos 12-23 改成管理员可以一人完成） */
  Reviewer superAdmin(String name) {
    Reviewer r = staff(name, "FY-04");
    return new Reviewer(r.staffId(), r.name(), r.emailLc(), true, r.perms(), null, r.ip());
  }

  /**
   * 管理员单人完成（已定：Amos 12-23，crm-admin-alone）：这张单"领取""通过"的审计 after 标了"管理员单人完成"，
   * 发了一条高级提醒（mt_alert，open_key = ADMIN_ALONE:单号）
   */
  void assertAdminAlone(String no) {
    long id = approvalId(no);
    assertThat(status(no)).isEqualTo("APPROVED");
    for (String action : List.of("领取", "通过")) {
      assertThat(jdbc.queryForObject("SELECT CAST(after_json AS CHAR) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = ?"
          + " ORDER BY id DESC LIMIT 1", String.class, String.valueOf(id), action)).as(action).contains("管理员单人完成");
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ? AND level = 'HIGH' AND status = 'OPEN'", Integer.class,
        "ADMIN_ALONE:" + no)).isEqualTo(1);
  }

  /** 非管理员审自己发起的单：照旧 403 SELF_INITIATED，单子、审计、提醒都不变 */
  void assertSelfRefused(Reviewer self, String no) {
    long id = approvalId(no);
    int audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
    int alerts = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Integer.class);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx(() -> center.claim(self, id))).satisfies(t -> {
      app.crm.common.error.BizException e = (app.crm.common.error.BizException) t;
      assertThat(e.status()).isEqualTo(403);
      assertThat(e.code()).isEqualTo("SELF_INITIATED");
    });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class)).isEqualTo(audits);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Integer.class)).isEqualTo(alerts);
    assertThat(status(no)).isEqualTo("PENDING");
  }

  void claim(Reviewer by, String no) {
    long id = approvalId(no);
    tx(() -> center.claim(by, id));
  }

  /** 已领取的单直接通过 */
  void approveClaimed(Reviewer by, String no) {
    long id = approvalId(no);
    tx(() -> {
      center.approve(by, id);
      return null;
    });
  }

  /** 领取并退回 */
  void reject(Reviewer by, String no, String why) {
    long id = approvalId(no);
    tx(() -> {
      center.claim(by, id);
      return null;
    });
    tx(() -> {
      center.reject(by, id, why);
      return null;
    });
  }

  String status(String no) {
    return jdbc.queryForObject("SELECT status FROM approval WHERE approval_no = ?", String.class, no);
  }

  long approvalId(String no) {
    return jdbc.queryForObject("SELECT id FROM approval WHERE approval_no = ?", Long.class, no);
  }

  /** O2 领取并通过 */
  void approve(Reviewer by, String no) {
    long id = approvalId(no);
    tx(() -> {
      center.claim(by, id);
      return null;
    });
    tx(() -> {
      center.approve(by, id);
      return null;
    });
  }

  /** 一套共同前置：树、用户组、产品组、方案"标准 A"已生效、3 条链已生效 */
  final class World {
    final String group = "real\\std" + next();
    final String symbolGroup = "Forex";
    final Cell cell = new Cell(group, symbolGroup, "");
    final long a = newIb(null, "A");
    final long b = newIb(a, "B");
    final long c = newIb(b, "C");
    final long d = newIb(a, "D");
    final Reviewer o1 = staff("运营 O1", "FY-04");
    final Reviewer o2 = staff("运营 O2", "FY-04");
    long planA;

    World() {
      jdbc.update("INSERT INTO mt_group (name, currency, synced_at) VALUES (?, 'USD', ?)", group, LocalDateTime.of(2026, 12, 1, 0, 0));
      myGroups.add(group);
      ensureSymbol("EURUSD", "Forex\\EURUSD", 5);
      ensureSymbol("XAUUSD", "Metals\\XAUUSD", 2);
    }

    String name(String base) {
      return base + "-" + next();
    }

    List<Cap> caps(String cap) {
      return List.of(new Cap(cell, new BigDecimal(cap)));
    }

    /** 一条链的额度：按成员顺序（顶级 → 链底）给每人的额度 */
    List<Rate> rates(Cell cl, long[] members, String... v) {
      List<Rate> out = new ArrayList<>();
      for (int i = 0; i < members.length; i++) out.add(new Rate(cl, members[i], v[i] == null ? null : new BigDecimal(v[i])));
      return out;
    }

    ChainInput chainC(String a1, String b1, String c1) {
      return new ChainInput(c, rates(cell, new long[] {a, b, c}, a1, b1, c1));
    }

    ChainInput chainB(String a1, String b1) {
      return new ChainInput(b, rates(cell, new long[] {a, b}, a1, b1));
    }

    ChainInput chainD(String a1, String d1) {
      return new ChainInput(d, rates(cell, new long[] {a, d}, a1, d1));
    }

    /** 共同前置的"标准 B"：同一格上限 cap（默认 12.00），只提交方案复核并通过（没人用） */
    long planB(String cap) {
      long id = rebate.create(ctx(o1), name("标准 B"), caps(cap));
      approve(o2, (String) rebate.submit(ctx(o1), id, null, "上线", List.of()).get("approvalNo"));
      return id;
    }

    /** 以 C 为链底改额度（顺序 A、B、C） */
    String quotaC(String a1, String b1, String c1) {
      return (String) rebate.submitQuota(ctx(o1), c, "调整", rates(cell, new long[] {a, b, c}, a1, b1, c1)).get("approvalNo");
    }

    /** 共同前置：草稿"标准 A"应用到 A（3 条链）并通过 */
    World standard() {
      planA = rebate.create(ctx(o1), name("标准 A"), caps("10.00"));
      Map<String, Object> r = rebate.apply(ctx(o1), planA, a, "上线", List.of(chainC("1.00", "3.00", "6.00"), chainB("1.00", "9.00"), chainD("1.00", "7.00")));
      approve(o2, (String) r.get("approvalNo"));
      return this;
    }
  }
}
