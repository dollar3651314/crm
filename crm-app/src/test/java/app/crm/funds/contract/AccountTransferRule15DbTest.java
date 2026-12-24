package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.funds.api.AccountTransferOps;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.WalletOps;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.testsupport.LockWaits;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * crm-rule15-legacy#1 PR②（规则 15 #3，"RR 快照早于加锁"）：互转第一段回包入账 {@code AccountTransferService#applyFirst} 以前锁母单只锁 id、
 * 再普通读回母单（定下快照），然后锁子单、再普通读回子单——读回的是排队前的快照。造"等子单锁期间别人改了子单并提交"：
 * 假 MT5 收到第一段时，闸门（迁移账号另一条连接）锁住子单、把它改成状态不明（同超时扫描 {@code stale} 的做法，它只锁子单），
 * 回包 DONE；入账事务排上队（{@link LockWaits#await}）后闸门提交。
 * <p>改前：读回的子单还是"处理中"，按它改完成的条件更新改不到 → 409 资金单状态已变化，整个入账回滚，MT5 已执行的第一段没入账（母单卡在处理中）。
 * 改后：加锁读直接带回最新的子单（状态不明），状态不明 → 完成照常入账、发第二段。
 */
@SpringBootTest(properties = {
    "crm.transfer.stale-scan-ms=3600000", "crm.transfer.stale-scan-initial-delay-ms=3600000",
    "crm.transfer.unknown-query-ms=3600000", "crm.transfer.unknown-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-account-transfer-rule15"})
@ActiveProfiles("test")
@Import(AccountTransferRule15DbTest.Config.class)
// #145 收尾（主会话 12-24 授权改别人用例，只改收尾不改断言）：类结束把本类造的、能删的客户 / 员工 / 资金单删掉，只增表挡住的留下进名单
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class AccountTransferRule15DbTest extends AccountTransferContractSupport {
  @Autowired
  Environment env;

  @TestConfiguration
  static class Config {
    @Bean
    ContractMt5Fake contractMt5Fake(Clock clock) {
      return new ContractMt5Fake(clock);
    }

    /** 业务代码拿到的网关：转给假 MT5，发余额操作之前先跑一次钩子（{@link ContractMt5Fake} 是 final、契约原样不改，所以包一层） */
    @Bean
    @Primary
    HookedGateway hookedGateway(ContractMt5Fake fake) {
      return new HookedGateway(fake);
    }

    @Bean
    @Primary
    CountingWalletOps countingWalletOps(@Qualifier("walletOpsImpl") WalletOps real) {
      return new CountingWalletOps(real);
    }
  }

  static final class HookedGateway extends MtGatewayClient {
    private final ContractMt5Fake fake;
    volatile LongConsumer beforeSend;

    HookedGateway(ContractMt5Fake fake) {
      super("", "", Duration.ofSeconds(1), Duration.ofSeconds(1));
      this.fake = fake;
    }

    @Override
    public boolean connected() {
      return fake.connected();
    }

    @Override
    public GatewayResult tradeBalance(long login, BigDecimal signedAmount, String comment, boolean checkMargin) {
      LongConsumer hook = beforeSend;
      beforeSend = null;
      if (hook != null) hook.accept(login);
      return fake.tradeBalance(login, signedAmount, comment, checkMargin);
    }

    @Override
    public LiveAccount liveAccount(long login) {
      return fake.liveAccount(login);
    }

    @Override
    public List<Map<String, Object>> findBalanceDeals(long login, String remark, Instant fromUtc, Instant toUtc) {
      return fake.findBalanceDeals(login, remark, fromUtc, toUtc);
    }
  }

  @Autowired
  HookedGateway gateway;

  @Test
  @DisplayName("规则 15 #3：第一段回包入账排在子单锁后面，等锁期间子单被改成状态不明并提交——按锁住时最新的子单入账（改前 409 回滚、没入账）")
  void firstLegSeesChildChangedWhileQueued() throws Exception {
    long c = customer("0.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (Connection gate = LockWaits.connect(env)) {
      gate.setAutoCommit(false);
      try (Statement st = gate.createStatement()) {
        st.execute("SET SESSION innodb_lock_wait_timeout = 20");
      }
      long gateThread = LockWaits.threadId(gate);
      long[] child = {0};
      gateway.beforeSend = login -> {
        // 子单 id 先用应用连接查出来（不锁），闸门只按主键锁这一行（按客户号扫索引会把母单也锁上，入账就排在锁母单上、测不到"锁母单后读回"）
        child[0] = jdbc.queryForObject("SELECT id FROM fund_tx WHERE customer_id=? AND type='TRANSFER_CHILD' AND leg=1 AND login=?", Long.class, c, login);
        try (PreparedStatement ps = gate.prepareStatement("SELECT f.id FROM fund_tx f WHERE f.id=? FOR UPDATE OF f")) {
          ps.setLong(1, child[0]);
          try (ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
          }
          try (PreparedStatement up = gate.prepareStatement(
              "UPDATE fund_tx SET status='UNKNOWN', unknown_at_utc=UTC_TIMESTAMP(3) WHERE id=? AND status='PROCESSING'")) {
            up.setLong(1, child[0]);
            assertThat(up.executeUpdate()).isEqualTo(1);
          }
        } catch (java.sql.SQLException e) {
          throw new IllegalStateException(e);
        }
      };
      Future<AccountTransferOps.View> submit = pool.submit(() -> ops.submit(c, a, b, m("100.00"), rid()));
      LockWaits.await(env, gateThread, () -> LockWaits.waitingFor(env, gateThread), 1, List.of(submit), "第一段入账事务");
      assertThat(submit.isDone()).as("入账事务要排在闸门（子单锁）后面，不是先做完了").isFalse();
      gate.commit();
      AccountTransferOps.View v = submit.get(30, TimeUnit.SECONDS);
      assertThat(v.parent().status()).as("母单").isEqualTo(FundTxStatus.DONE);
      assertThat(children(v.parent().id())).hasSize(2).allMatch(x -> "DONE".equals(x.get("status")));
      assertWallet(c, "0.00", "0.00", "0.00", "0.00");
      assertThat(mt5.balanceOf(b)).isEqualByComparingTo("100.00");
    } finally {
      pool.shutdownNow();
    }
  }
}
