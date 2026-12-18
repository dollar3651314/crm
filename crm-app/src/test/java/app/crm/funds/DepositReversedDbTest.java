package app.crm.funds;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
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

/** 第 3 批 B3-4 我方登记：funds 的 api 给入金单标"已冲正"（说明书 R-04-13：加标记、不改状态、不动钱；条件更新 + 同事务审计）。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-deposit-reversed")
@ActiveProfiles("test")
class DepositReversedDbTest {
  @Autowired
  FundTxService funds;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;

  static final Audit.Actor ACTOR = new Audit.Actor(Audit.ActorType.CUSTOMER, 1L, "客户");

  private long customer() {
    String email = "rev-" + System.nanoTime() + "@example.test";
    return customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "冲正客户",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 17, 2, 0)));
  }

  private FundTx deposit(long c) {
    return funds.create(NewFundTx.of(FundTxType.DEPOSIT).customer(c).amount(new BigDecimal("100.00"))
        .request("CUSTOMER", c, "req-" + UUID.randomUUID()).actor(ACTOR));
  }

  private boolean mark(long id) {
    return Boolean.TRUE.equals(new TransactionTemplate(txm).execute(s -> funds.markReversed(id, Audit.Actor.system(), "TopUP 冲正 事件号 ev-1")));
  }

  private List<Map<String, Object>> audits(long id) {
    return jdbc.queryForList("SELECT action, before_json, after_json, reason FROM audit_log WHERE object_type='fund_tx' AND object_id=? ORDER BY id",
        String.valueOf(id));
  }

  @Test
  @DisplayName("第一次标：返回 true，reversed = 1、状态仍是已到账、金额不变，同一事务写审计\"入金冲正\"（改前 reversed=false、改后 true、带原因）；第二次返回 false、不多写审计")
  void markOnceThenDuplicate() {
    long c = customer();
    FundTx d = deposit(c);
    assertThat(mark(d.id())).isTrue();
    FundTx after = funds.byId(d.id());
    assertThat(after.reversed()).isTrue();
    assertThat(after.status()).isEqualTo(FundTxStatus.RECEIVED);
    assertThat(after.amount()).isEqualByComparingTo("100.00");
    List<Map<String, Object>> a = audits(d.id());
    assertThat(a).extracting(m -> m.get("action")).containsExactly("创建资金单", "入金冲正");
    assertThat(String.valueOf(a.get(1).get("before_json"))).containsPattern("\"reversed\":\\s?false");
    assertThat(String.valueOf(a.get(1).get("after_json"))).containsPattern("\"reversed\":\\s?true").contains(d.txNo());
    assertThat(a.get(1).get("reason")).isEqualTo("TopUP 冲正 事件号 ev-1");

    assertThat(mark(d.id())).isFalse();
    assertThat(audits(d.id())).hasSize(2);
  }

  @Test
  @DisplayName("不在事务里调抛错、不改；没有这张单 404；不是入金单 409 TRANSITION_INVALID、不改")
  void badCalls() {
    long c = customer();
    FundTx d = deposit(c);
    assertThatThrownBy(() -> funds.markReversed(d.id(), Audit.Actor.system(), "x")).isInstanceOf(IllegalTransactionStateException.class);
    assertThat(funds.byId(d.id()).reversed()).isFalse();
    assertThatThrownBy(() -> mark(-1L)).isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(404));
    FundTx t = funds.create(NewFundTx.of(FundTxType.WALLET_TO_MT5).customer(c).login(80000001L).amount(new BigDecimal("10.00"))
        .walletKind("MAIN").request("CUSTOMER", c, "req-" + UUID.randomUUID()).actor(ACTOR));
    assertThatThrownBy(() -> mark(t.id())).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.status()).isEqualTo(409);
      assertThat(e.code()).isEqualTo(FundTxService.TRANSITION_INVALID);
    });
    assertThat(funds.byId(t.id()).reversed()).isFalse();
  }

  @Test
  @DisplayName("同一张入金单 8 个冲正并发（真多线程，5 轮）：只有 1 个返回 true，审计\"入金冲正\"只有 1 条")
  void concurrentOnlyOnce() throws Exception {
    for (int round = 0; round < 5; round++) {
      long c = customer();
      FundTx d = deposit(c);
      ExecutorService pool = Executors.newFixedThreadPool(8);
      CountDownLatch go = new CountDownLatch(1);
      List<Future<Boolean>> fs = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        fs.add(pool.submit(() -> {
          go.await();
          return mark(d.id());
        }));
      }
      go.countDown();
      int wins = 0;
      for (Future<Boolean> f : fs) if (f.get(30, TimeUnit.SECONDS)) wins++;
      pool.shutdown();
      assertThat(wins).as("第 %d 轮", round).isEqualTo(1);
      assertThat(audits(d.id())).extracting(m -> m.get("action")).as("第 %d 轮", round).containsExactly("创建资金单", "入金冲正");
    }
  }
}
