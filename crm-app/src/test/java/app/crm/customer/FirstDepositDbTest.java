package app.crm.customer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 3 批 B3-3 我方登记：customer 的 api 记首次入金（技术方案 5.7：同一事务先锁客户行，ftd_deposit_id 为空才写）；
 * B3-4 我方登记：冲正掉 FTD 时清空（只清"就是这一笔"的，之后下一笔成为新的 FTD，R-04-13）。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-first-deposit")
@ActiveProfiles("test")
class FirstDepositDbTest {
  @Autowired
  Customers customers;
  @Autowired
  FundTxService funds;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;

  static final Audit.Actor ACTOR = new Audit.Actor(Audit.ActorType.CUSTOMER, 1L, "客户");

  private long customer() {
    String email = "ftd-" + System.nanoTime() + "@example.test";
    return customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "首次入金客户",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 17, 2, 0)));
  }

  private long deposit(long customerId) {
    FundTx tx = funds.create(NewFundTx.of(FundTxType.DEPOSIT).customer(customerId).amount(new BigDecimal("100.00"))
        .request("CUSTOMER", customerId, "req-" + UUID.randomUUID()).actor(ACTOR));
    return tx.id();
  }

  private Map<String, Object> ftd(long customerId) {
    return jdbc.queryForMap("SELECT DATE_FORMAT(ftd_at_utc, '%Y-%m-%d %H:%i:%s') AS ftd_at_utc, ftd_deposit_id FROM customer WHERE id = ?", customerId);
  }

  @Test
  @DisplayName("第一笔写 ftd_deposit_id、ftd_at_utc 并返回 true；第二笔返回 false、两列不变")
  void firstThenNot() {
    long c = customer();
    long d1 = deposit(c);
    long d2 = deposit(c);
    TransactionTemplate tx = new TransactionTemplate(txm);
    LocalDateTime at1 = LocalDateTime.of(2026, 12, 17, 3, 4, 5);
    assertThat(Boolean.TRUE.equals(tx.execute(s -> customers.markFirstDeposit(c, d1, at1)))).isTrue();
    assertThat(Boolean.TRUE.equals(tx.execute(s -> customers.markFirstDeposit(c, d2, at1.plusHours(1))))).isFalse();
    Map<String, Object> row = ftd(c);
    assertThat(((Number) row.get("ftd_deposit_id")).longValue()).isEqualTo(d1);
    assertThat(row.get("ftd_at_utc")).isEqualTo("2026-12-17 03:04:05");
  }

  @Test
  @DisplayName("不在事务里调：锁客户行、记首次入金都抛错，不写任何东西")
  void requiresTransaction() {
    long c = customer();
    long d = deposit(c);
    assertThatThrownBy(() -> customers.lockForUpdate(c)).isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(() -> customers.markFirstDeposit(c, d, LocalDateTime.of(2026, 12, 17, 3, 0)))
        .isInstanceOf(IllegalTransactionStateException.class);
    assertThat(ftd(c).get("ftd_deposit_id")).isNull();
  }

  @Test
  @DisplayName("没有这个客户：锁客户行、记首次入金都回 404")
  void unknownCustomer() {
    TransactionTemplate tx = new TransactionTemplate(txm);
    assertThatThrownBy(() -> tx.executeWithoutResult(s -> customers.lockForUpdate(-1L)))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(404));
    assertThatThrownBy(() -> tx.executeWithoutResult(s -> customers.markFirstDeposit(-1L, 1L, LocalDateTime.of(2026, 12, 17, 3, 0))))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(404));
  }

  @Test
  @DisplayName("冲正清 FTD：别的入金返回 false、不改；就是 FTD 那一笔返回 true、两列清空，再清一次 false；之后下一笔记首次入金返回 true")
  void clearThenNextBecomesFirst() {
    long c = customer();
    long d1 = deposit(c);
    long d2 = deposit(c);
    long d3 = deposit(c);
    TransactionTemplate tx = new TransactionTemplate(txm);
    LocalDateTime at = LocalDateTime.of(2026, 12, 17, 3, 4, 5);
    tx.execute(s -> customers.markFirstDeposit(c, d1, at));
    assertThat(Boolean.TRUE.equals(tx.execute(s -> customers.clearFirstDeposit(c, d2)))).isFalse();
    assertThat(((Number) ftd(c).get("ftd_deposit_id")).longValue()).isEqualTo(d1);
    assertThat(Boolean.TRUE.equals(tx.execute(s -> customers.clearFirstDeposit(c, d1)))).isTrue();
    assertThat(ftd(c).get("ftd_deposit_id")).isNull();
    assertThat(ftd(c).get("ftd_at_utc")).isNull();
    assertThat(Boolean.TRUE.equals(tx.execute(s -> customers.clearFirstDeposit(c, d1)))).isFalse();
    assertThat(Boolean.TRUE.equals(tx.execute(s -> customers.markFirstDeposit(c, d3, at.plusHours(2))))).isTrue();
    assertThat(((Number) ftd(c).get("ftd_deposit_id")).longValue()).isEqualTo(d3);
    assertThat(ftd(c).get("ftd_at_utc")).isEqualTo("2026-12-17 05:04:05");
  }

  @Test
  @DisplayName("清 FTD 不在事务里调抛错、不改；没有这个客户 404")
  void clearRequiresTransaction() {
    long c = customer();
    long d = deposit(c);
    TransactionTemplate tx = new TransactionTemplate(txm);
    tx.execute(s -> customers.markFirstDeposit(c, d, LocalDateTime.of(2026, 12, 17, 3, 0)));
    assertThatThrownBy(() -> customers.clearFirstDeposit(c, d)).isInstanceOf(IllegalTransactionStateException.class);
    assertThat(((Number) ftd(c).get("ftd_deposit_id")).longValue()).isEqualTo(d);
    assertThatThrownBy(() -> tx.executeWithoutResult(s -> customers.clearFirstDeposit(-1L, d)))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(404));
  }

  @Test
  @DisplayName("同一客户 8 笔入金并发记首次入金（真多线程，5 轮）：只有 1 笔返回 true，ftd_deposit_id 就是那一笔")
  void concurrentOnlyOneFirst() throws Exception {
    for (int round = 0; round < 5; round++) {
      long c = customer();
      List<Long> deps = new ArrayList<>();
      for (int i = 0; i < 8; i++) deps.add(deposit(c));
      ExecutorService pool = Executors.newFixedThreadPool(8);
      CountDownLatch go = new CountDownLatch(1);
      List<Future<Boolean>> fs = new ArrayList<>();
      for (long d : deps) {
        fs.add(pool.submit(() -> {
          go.await();
          return Boolean.TRUE.equals(new TransactionTemplate(txm).execute(s -> customers.markFirstDeposit(c, d, LocalDateTime.of(2026, 12, 17, 3, 0))));
        }));
      }
      go.countDown();
      List<Long> winners = new ArrayList<>();
      for (int i = 0; i < 8; i++) if (fs.get(i).get(30, TimeUnit.SECONDS)) winners.add(deps.get(i));
      pool.shutdown();
      assertThat(winners).as("第 %d 轮", round).hasSize(1);
      assertThat(((Number) ftd(c).get("ftd_deposit_id")).longValue()).isEqualTo(winners.get(0));
    }
  }
}
