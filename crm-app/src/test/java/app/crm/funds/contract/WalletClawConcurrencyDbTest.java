package app.crm.funds.contract;

import static app.crm.funds.api.Wallets.MAIN;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * #183 审查（crm-b1-review#1，变异 M1a）补回钱包行的并发覆盖：契约 A 里"有欠款时并发 credit 和 claw"改成先锁客户行之后，8 个任务排在客户行上，
 * 去掉钱包行 FOR UPDATE 那条用例抓不到。扣回（claw）只加欠款、不还欠款，不写站内信，生产调用方也不要求先锁客户行——
 * 这里 8 个并发扣回只用钱包闸门（{@link WalletGate#lock}），任务事务里不锁客户行，丢更新照样暴露。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-wallet-claw-concurrency")
@ActiveProfiles("test")
class WalletClawConcurrencyDbTest extends WalletContractSupport {
  static final int THREADS = 8;
  static final int ROUNDS = 5;

  @Autowired
  Environment env;

  @Test
  @DisplayName("可用 100.00，8 个并发各扣回 20.00（只用钱包闸门）：扣走 100.00、欠款 60.00，8 条 CLAWBACK，流水连成一条链")
  void concurrentClawsDoNotLoseUpdates() throws Exception {
    for (int round = 1; round <= ROUNDS; round++) {
      String at = "第 " + round + " 轮";
      long c = newCustomer();
      tx(() -> ops.credit(c, MAIN, m("100.00"), null));
      ExecutorService ex = Executors.newFixedThreadPool(THREADS);
      List<Future<Object>> fs = new ArrayList<>();
      try {
        try (WalletGate gate = WalletGate.lock(env, c, MAIN)) {
          for (int i = 0; i < THREADS; i++) fs.add(ex.submit(() -> call(() -> ops.claw(c, MAIN, m("20.00"), null))));
          gate.await(THREADS, fs);
        }
        for (Future<Object> f : fs) assertThat(f.get(60, TimeUnit.SECONDS)).as(at).isInstanceOf(app.crm.funds.api.WalletOps.State.class);
      } finally {
        ex.shutdownNow();
      }
      assertWallet(c, MAIN, "0.00", "0.00", "60.00");
      assertThat(ledgerKinds(c, MAIN)).as(at).hasSize(THREADS + 1).containsOnly("CREDIT", "CLAWBACK");
      assertLedgerChain(c, MAIN);
    }
  }
}
