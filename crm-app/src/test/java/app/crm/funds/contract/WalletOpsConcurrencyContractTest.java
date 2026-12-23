package app.crm.funds.contract;

import static app.crm.funds.api.Wallets.MAIN;
import static org.assertj.core.api.Assertions.assertThat;

import app.crm.funds.api.WalletOps;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/** 契约 A：同一钱包 8 线程 × 5 轮真并发，不丢更新、不超冻（技术方案 5.3"锁钱包行"）。我方写，外包原样放进仓库、不许改。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-wallet-a-concurrency")
@ActiveProfiles("test")
class WalletOpsConcurrencyContractTest extends WalletContractSupport {
  static final int THREADS = 8;
  static final int ROUNDS = 5;

  @Autowired
  Environment env;

  /** 每轮新客户；闸门锁住钱包行后放 8 个任务，排上队再放开；返回每个任务的结果（"OK" 或错误码） */
  private List<String> race(long customerId, IntFunction<Callable<WalletOps.State>> task) throws Exception {
    return race(customerId, task, false);
  }

  /**
   * customerFirst：每个任务的事务第一步先锁客户行（#177 方向 B：会还欠款、写站内信的钱包写入口，生产调用方都先锁客户行），
   * 闸门也先锁客户行再锁钱包行，8 个任务都排在闸门后面
   */
  private List<String> race(long customerId, IntFunction<Callable<WalletOps.State>> task, boolean customerFirst) throws Exception {
    int pool = env.getProperty("spring.datasource.hikari.maximum-pool-size", Integer.class, 10);
    ExecutorService ex = Executors.newFixedThreadPool(THREADS);
    try {
      List<Future<String>> fs = new ArrayList<>();
      try (WalletGate gate = customerFirst ? WalletGate.customerThenWallet(env, customerId, MAIN) : WalletGate.lock(env, customerId, MAIN)) {
        for (int i = 0; i < THREADS; i++) {
          Callable<WalletOps.State> t = task.apply(i);
          fs.add(ex.submit(() -> {
            Supplier<WalletOps.State> body = () -> {
              try {
                return t.call();
              } catch (RuntimeException e) {
                throw e;
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            };
            Object r = customerFirst ? callLocked(customerId, body) : call(body);
            return r instanceof String s ? s : "OK";
          }));
        }
        gate.await(Math.min(THREADS, pool), fs);
      }
      List<String> out = new ArrayList<>();
      for (Future<String> f : fs) out.add(f.get(60, TimeUnit.SECONDS));
      return out;
    } finally {
      ex.shutdownNow();
    }
  }

  @Test
  @DisplayName("8 个并发 credit 10.00：余额正好 +80.00，8 条 CREDIT，流水连成一条链")
  void concurrentCreditsDoNotLoseUpdates() throws Exception {
    for (int round = 1; round <= ROUNDS; round++) {
      long c = newCustomer();
      List<String> out = race(c, i -> () -> ops.credit(c, MAIN, m("10.00"), null));
      assertThat(out).as("第 " + round + " 轮").containsOnly("OK");
      assertWallet(c, MAIN, "80.00", "0.00", "0.00");
      assertThat(ledgerKinds(c, MAIN)).as("第 " + round + " 轮").hasSize(THREADS).containsOnly("CREDIT");
      assertLedgerChain(c, MAIN);
    }
  }

  @Test
  @DisplayName("可用 100.00，8 个并发各冻 20.00：正好 5 个成功、3 个可用不足，冻结 100.00")
  void concurrentFreezesNeverOverFreeze() throws Exception {
    for (int round = 1; round <= ROUNDS; round++) {
      long c = newCustomer();
      tx(() -> ops.credit(c, MAIN, m("100.00"), null));
      List<String> out = race(c, i -> () -> ops.freeze(c, MAIN, m("20.00"), null));
      assertThat(out.stream().filter("OK"::equals).count()).as("第 " + round + " 轮：" + out).isEqualTo(5);
      assertThat(out.stream().filter(WalletOps.AVAILABLE_INSUFFICIENT::equals).count()).as("第 " + round + " 轮：" + out).isEqualTo(3);
      assertWallet(c, MAIN, "100.00", "100.00", "0.00");
      assertLedgerChain(c, MAIN);
    }
  }

  @Test
  @DisplayName("有欠款时并发 credit 和 claw 交错：最后的余额、冻结、欠款和串行算的一样，流水连成一条链")
  void concurrentCreditAndClawStayConsistent() throws Exception {
    for (int round = 1; round <= ROUNDS; round++) {
      long c = customerWithDebt(); // balance 30、frozen 30、debt 130
      // 4 个 credit 50.00、4 个 claw 10.00：不管先后，进 200、扣 40
      List<String> out = race(c, i -> i % 2 == 0 ? () -> ops.credit(c, MAIN, m("50.00"), null) : () -> ops.claw(c, MAIN, m("10.00"), null), true);
      assertThat(out).as("第 " + round + " 轮").containsOnly("OK");
      assertLedgerChain(c, MAIN);
      // 净值 可用 − 欠款 和顺序无关：−130 + 200 − 40 = 30 > 0，所以最后欠款一定是 0、可用 30
      assertWallet(c, MAIN, "60.00", "30.00", "0.00");
    }
  }
}
