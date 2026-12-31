package app.crm.tradeacct;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.arch.TestRows;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.tradeacct.internal.MtLeverageService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * crm-regression-fix-a#1 X24 / N1.7：一个账号同时只能有一张没结束的改杠杆单。MtLeverageDbTest 的并发用例只测了档位外（审批路径）；
 * 这里补档位内（不审批、提交后直接发 MT5）：MT5 正在改（单子 SENDING）时再交 409，两个窗口同时交只成一张，改完以后可以再交。
 * 回归里看到的"两张都收了"：两张都被 MT5 拒（模拟器丢账号），第一张已经结束才交第二张，按规则可以收（推断，见 PR）。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-lev-one", "mt.gateway.token=test-token"})
@ActiveProfiles("test")
@ExtendWith(TestRows.CleanupAfterClass.class)
class LeverageSingleOrderDbTest {
  static final FakeGateway GW = FakeGateway.start("test-token");
  static final long LOGIN = 8_210_001L;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("CRM_GATEWAY_URL", GW::url);
  }

  @Autowired MtLeverageService service;
  @Autowired app.crm.common.dispatch.AfterCommitDispatcher dispatcher;
  @Autowired Customers customers;
  @Autowired JdbcTemplate jdbc;
  @Autowired Environment env;
  @Autowired javax.sql.DataSource ds;

  /** crm-async-dispatch#1：档位内发 MT5 交给了发送线程，等它做完再看结果（只等、不改断言） */
  private void idle() {
    app.crm.testsupport.DispatchIdle.await(dispatcher);
  }

  long customerId;

  @BeforeEach
  void setUp() {
    GW.reset();
    String email = "levone-" + System.nanoTime() + "@example.test";
    customerId = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "改杠杆一张",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 30, 1, 0)));
    customers.setStatus(customerId, Customers.ACTIVE, "STAFF", 1L, LocalDateTime.now());
    // STANDARD 档位 100,200,500,1000（V19 种子）：改到 200 / 500 都在档位内，不走审批
    jdbc.update("INSERT INTO mt_account (login, customer_id, account_type_code, group_name, leverage, balance, credit, status, synced_at)"
        + " VALUES (?,?,'STANDARD','real\\\\standard',100,0,0,'ACTIVE',?)", LOGIN, customerId, LocalDateTime.now());
  }

  @AfterEach
  void tearDown() {
    CountDownLatch h = GW.updateHold.getAndSet(null);
    if (h != null) h.countDown();
    assertThat(GW.badParams).isEmpty();
    idle();
    jdbc.update("DELETE FROM mt_change WHERE login BETWEEN ? AND ?", LOGIN, LOGIN + 10);
    jdbc.update("DELETE FROM mt_leverage_order WHERE login BETWEEN ? AND ?", LOGIN, LOGIN + 10);
    jdbc.update("DELETE FROM mt_account WHERE login BETWEEN ? AND ?", LOGIN, LOGIN + 10);
  }

  private long orders() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE login=?", Long.class, LOGIN);
  }

  private String code(Runnable r) {
    try {
      r.run();
      return "OK";
    } catch (BizException e) {
      return e.code();
    }
  }

  @Test
  @DisplayName("X24 档位内：MT5 正在改（单子 SENDING）时再交一张 → 409 LEVERAGE_PENDING、不建单；改完（DONE）以后再交可以")
  void secondWhileSendingRejected() throws Exception {
    CountDownLatch hold = new CountDownLatch(1);
    GW.updateHold.set(hold);
    ExecutorService ex = Executors.newSingleThreadExecutor();
    try {
      Future<Map<String, Object>> first = ex.submit(() -> service.apply(customerId, LOGIN, 200, null, null));
      assertThat(GW.updateEntered.tryAcquire(20, TimeUnit.SECONDS)).as("第一张已经发到 MT5、正在等回应").isTrue();
      // crm-regression-fix-a#2（#269 审查 🟡1）：认领和"本方修改"登记另开事务、发 MT5 之前已经落库——别的连接（同步、后台）这时就看得到
      // SENDING 和这条本方修改，同步不会把 MT5 上的新杠杆当成外部改动（以前提交后回调加入原事务，要等回调做完才落库，这里看到的是 APPROVED、没有本方修改）
      assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE login=?", String.class, LOGIN)).isEqualTo("SENDING");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change WHERE login=?", Integer.class, LOGIN)).as("本方修改已登记、别的连接看得到").isEqualTo(1);
      assertThat(code(() -> service.apply(customerId, LOGIN, 500, null, null))).isEqualTo("LEVERAGE_PENDING");
      assertThat(orders()).isEqualTo(1);
      hold.countDown();
      assertThat(first.get(30, TimeUnit.SECONDS).get("direct")).isEqualTo(true);
      idle();
    } finally {
      ex.shutdownNow();
    }
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE login=?", String.class, LOGIN)).isEqualTo("DONE");
    GW.updateHold.set(null);
    assertThat(code(() -> service.apply(customerId, LOGIN, 500, null, null))).as("上一张结束了，可以再交").isEqualTo("OK");
    assertThat(orders()).isEqualTo(2);
  }

  @Test
  @DisplayName("crm-async-dispatch#1（#273 审查 🟡1）：10 位客户同时档位内改杠杆、MT5 卡着不回：10 个请求都在 MT5 回应前返回（池 10 条），"
      + "发 MT5 时不占连接；放开后 10 张都改好、MT5 各收到 1 次")
  void tenConcurrentInTierDoNotStarve() throws Exception {
    int n = 10;
    long[] cust = new long[n];
    for (int i = 0; i < n; i++) {
      String email = "levpool-" + i + "-" + System.nanoTime() + "@example.test";
      cust[i] = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "改杠杆并发",
          null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 30, 1, 0)));
      customers.setStatus(cust[i], Customers.ACTIVE, "STAFF", 1L, LocalDateTime.now());
      jdbc.update("INSERT INTO mt_account (login, customer_id, account_type_code, group_name, leverage, balance, credit, status, synced_at)"
          + " VALUES (?,?,'STANDARD','real\\\\standard',100,0,0,'ACTIVE',?)", LOGIN + 1 + i, cust[i], LocalDateTime.now());
    }
    com.zaxxer.hikari.HikariDataSource hikari = (com.zaxxer.hikari.HikariDataSource) java.util.Objects.requireNonNullElse(
        org.springframework.aop.framework.AopProxyUtils.getSingletonTarget(ds), ds);
    CountDownLatch hold = new CountDownLatch(1);
    GW.updateHold.set(hold);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService ex = Executors.newFixedThreadPool(n);
    try {
      List<Future<String>> fs = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        int k = i;
        fs.add(ex.submit(() -> {
          start.await(10, TimeUnit.SECONDS);
          return code(() -> service.apply(cust[k], LOGIN + 1 + k, 200, "并发", null));
        }));
      }
      start.countDown();
      List<String> out = new ArrayList<>();
      for (Future<String> f : fs) out.add(f.get(20, TimeUnit.SECONDS));
      assertThat(out).as("10 个请求都在 MT5 回应前返回").containsOnly("OK").hasSize(n);
      assertThat(GW.updateEntered.tryAcquire(3, 20, TimeUnit.SECONDS)).as("3 个发送线程正卡在 MT5 上").isTrue();
      assertThat(hikari.getHikariPoolMXBean().getActiveConnections()).as("发 MT5 时不占连接").isZero();
    } finally {
      ex.shutdownNow();
    }
    hold.countDown();
    idle();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE login BETWEEN ? AND ? AND status='DONE'", Long.class, LOGIN + 1, LOGIN + n))
        .isEqualTo(n);
    assertThat(GW.params("user/update")).hasSize(n);
  }

  @Test
  @DisplayName("N1.7 档位内真并发：6 个请求同时给同一账号交（闸门挡在客户行上，MT5 回应先压住），只成 1 张、其余 409，MT5 只收到 1 次")
  void concurrentInTierOneOrder() throws Exception {
    int threads = 6;
    int pool = env.getProperty("spring.datasource.hikari.maximum-pool-size", Integer.class, 10);
    CountDownLatch hold = new CountDownLatch(1);
    GW.updateHold.set(hold);
    ExecutorService ex = Executors.newFixedThreadPool(threads);
    try {
      List<Future<String>> fs = new ArrayList<>();
      try (RowGate gate = RowGate.customer(env, customerId)) {
        for (int i = 0; i < threads; i++) {
          int to = i % 2 == 0 ? 200 : 500;
          fs.add(ex.submit(() -> code(() -> service.apply(customerId, LOGIN, to, "并发", null))));
        }
        gate.await(Math.min(threads, pool), fs);
      }
      // 成的那一张卡在 MT5 回应上；别的都已经回了 409
      List<String> out = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        Future<String> f = fs.get(i);
        if (f.isDone()) out.add(f.get());
      }
      assertThat(GW.updateEntered.tryAcquire(20, TimeUnit.SECONDS)).isTrue();
      hold.countDown();
      out.clear();
      for (Future<String> f : fs) out.add(f.get(30, TimeUnit.SECONDS));
      assertThat(out).as(out.toString()).containsOnlyOnce("OK");
      assertThat(out.stream().filter("LEVERAGE_PENDING"::equals).count()).isEqualTo(threads - 1L);
      assertThat(orders()).isEqualTo(1);
      idle();
      assertThat(GW.params("user/update")).hasSize(1);
    } finally {
      ex.shutdownNow();
    }
  }
}
