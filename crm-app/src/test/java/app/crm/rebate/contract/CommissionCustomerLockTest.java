package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.customer.internal.CustomerProfileService;
import app.crm.rebate.api.CommissionCalcOps.Outcome;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * B5-2 锁顺序闸门（#94 审查第 3 条；死锁案例第 7 次、问题索引"外键隐式锁"第 2 次）：算佣一批里写 {@code perf_event}，外键对客户行加共享锁；
 * 批量改销售按 id 升序对客户行加排他锁。真并发、用测试钩子卡住时序：
 * <ol>
 *   <li>一批两笔：第 1 笔是 id 大的客户（sari），第 2 笔是 id 小的客户（budi）；</li>
 *   <li>算完第 1 笔（已对 sari 加共享锁）时，另一个线程批量改销售 [budi, sari]：先锁 budi，再等 sari；</li>
 *   <li>算佣接着算第 2 笔，要对 budi 加共享锁。</li>
 * </ol>
 * 不先锁客户行就是交叉等待 → 死锁，一边被回滚。现在每批开头按 id 升序先 {@code FOR SHARE} 这批的客户行：改销售在 budi 上等，算佣做完它再做。
 * 闸门不靠睡：轮询 performance_schema.data_lock_waits，确认改销售真的在等算佣事务拿着的锁，再让算佣往下走。
 * 断言：两边都成功、这一批只走了一遍（钩子正好 2 次，没有回滚后逐笔重来）。去掉 {@code lockCustomers} 的 FOR SHARE → 红。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b52-lock"})
@ActiveProfiles("test")
@Import(CommissionCalcContractSupport.Config.class)
class CommissionCustomerLockTest extends CommissionCalcContractSupport {
  @Autowired
  CustomerProfileService profiles;

  long customerOf(long login) {
    return jdbc.queryForObject("SELECT customer_id FROM mt_account WHERE login = ?", Long.class, login);
  }

  long newSales() {
    String email = "calcLock" + next() + "@example.test";
    long role = jdbc.queryForObject("SELECT id FROM role ORDER BY id LIMIT 1", Long.class);
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) VALUES (?,?,?,?,'ACTIVE','x',?)", email, email, "算佣锁", role,
        LocalDateTime.of(2026, 12, 20, 2, 0));
    return jdbc.queryForObject("SELECT id FROM staff WHERE email = ?", Long.class, email);
  }

  @Autowired
  org.springframework.core.env.Environment env;

  /**
   * 等到有事务在等 {@code blockingThread}（算佣事务的连接）拿着的锁（performance_schema.data_lock_waits；迁移账号连，测试库专门给了 SELECT，
   * scripts/ci-db-accounts.sh）；20 秒等不到直接失败。改销售先做完了（没排队）也算失败：那就没测到并发。
   */
  void awaitBlockedBy(long blockingThread, CompletableFuture<?> other) throws Exception {
    long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
    try (java.sql.Connection c = java.sql.DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
        java.sql.PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM performance_schema.data_lock_waits WHERE BLOCKING_THREAD_ID = ?")) {
      ps.setLong(1, blockingThread);
      while (true) {
        try (java.sql.ResultSet rs = ps.executeQuery()) {
          rs.next();
          if (rs.getLong(1) > 0) return;
        }
        if (other.isDone()) throw new AssertionError("改销售没排队就做完了：没测到并发");
        if (System.nanoTime() > end) throw new AssertionError("20 秒内改销售没排到算佣事务的锁上");
        Thread.sleep(20);
      }
    }
  }

  @Test
  @DisplayName("B5-2 锁顺序：批量改销售（按 id 升序排他锁客户行）和算佣一批（perf_event 外键共享锁客户行）真并发，不死锁、一批只走一遍、改销售也成功")
  void assignVsCalcBatch() throws Exception {
    long budiCust = customerOf(w.budi);
    long sariCust = customerOf(w.sari);
    assertThat(sariCust).as("造数：sari 的客户 id 比 budi 大").isGreaterThan(budiCust);
    long sales = newSales();
    AdminContext ctx = new AdminContext(1, "lock-test", "t@example.test", null, Set.of("XS-04"), "127.0.0.1", "hash", false, "ALL");

    var first = out(w.sari, now.minusSeconds(300), w.eur, 10_000);
    var second = out(w.budi, now.minusSeconds(299), w.eur, 10_000);

    AtomicInteger calls = new AtomicInteger();
    AtomicReference<CompletableFuture<Object>> assign = new AtomicReference<>();
    AtomicReference<Throwable> gateFailed = new AtomicReference<>();
    hook.action = deal -> {
      if (calls.incrementAndGet() != 1) return;
      // 第 1 笔（sari）写完、共享锁还拿着：另一个线程批量改销售，等它真的排到本事务拿着的锁上（data_lock_waits，问题索引"并发闸门不靠睡"），再往下算
      long me = jdbc.queryForObject("SELECT PS_CURRENT_THREAD_ID()", Long.class);
      assign.set(CompletableFuture.supplyAsync(() -> profiles.assign(ctx, List.of(sariCust, budiCust), sales, "锁顺序闸门")));
      try {
        awaitBlockedBy(me, assign.get());
      } catch (Throwable e) {
        gateFailed.set(e);
      }
    };

    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    hook.action = d -> {};
    assertThat(gateFailed.get()).as("闸门：改销售排到了算佣事务的锁上").isNull();
    assertThat(assign.get()).as("钩子里起了改销售").isNotNull();
    assertThat(assign.get().get(30, TimeUnit.SECONDS)).isEqualTo(java.util.Map.of("changed", 2));

    assertThat(calls.get()).as("这一批只走了一遍：没有死锁回滚后逐笔重算").isEqualTo(2);
    assertThat(amounts(second.deal())).containsExactly(is(w.a, "1.00"), is(w.b, "3.00"), is(w.c, "6.00"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM perf_event WHERE event_type = 'CLOSE' AND source_id IN (?, ?)", Integer.class,
        String.valueOf(first.deal()), String.valueOf(second.deal()))).isEqualTo(2);
    assertThat(jdbc.queryForList("SELECT sales_id FROM customer WHERE id IN (?, ?)", Long.class, budiCust, sariCust)).containsOnly(sales);
  }
}
