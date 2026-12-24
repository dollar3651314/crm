package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.rebate.api.CommissionCalcOps.Outcome;
import app.crm.rebate.api.CommissionCalcOps.Round;
import app.crm.testsupport.LockWaits;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * 规则 15 存量 #13（crm-rule15-legacy#1，PR④）：算佣一批以前在事务里先普通读"成交 → 账号 → 客户号"（快照定在这里），再对客户行 FOR SHARE。
 * 等客户锁期间别人提交了"账号换主人"，锁上后读到的还是等锁前的主人，业绩（perf_event）记给旧主人。
 * 现在客户号事务外先看，事务第一句加锁；锁上后账号主人变了（新主人没锁上）→ 当锁冲突整批回滚、逐笔重来，按提交后的主人记。
 * 闸门：另一条连接锁住旧主人的客户行、改账号的 customer_id 后先不提交；算佣排到闸门的锁上（{@link LockWaits#await}，不用 sleep）后闸门提交。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-r15-13"})
@ActiveProfiles("test")
@Import(CommissionCalcContractSupport.Config.class)
// #145 收尾（主会话 12-24 授权改别人用例，只改收尾不改断言）：类结束把本类造的、能删的客户 / 员工 / 资金单删掉，只增表挡住的留下进名单
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class CommissionRule15DbTest extends CommissionCalcContractSupport {
  @Autowired
  Environment env;

  long customerOf(long login) {
    return jdbc.queryForObject("SELECT customer_id FROM mt_account WHERE login = ?", Long.class, login);
  }

  @Test
  @DisplayName("规则 15 #13：算佣在等客户锁期间账号换了主人（已提交），业绩记给新主人（改前记给等锁前的旧主人）")
  void calcSeesOwnerChangedWhileQueued() throws Exception {
    long oldOwner = customerOf(w.sari);
    long newOwner = newCustomer();
    var deal = out(w.sari, now.minusSeconds(300), w.eur, 10_000);
    try (Connection g = LockWaits.connect(env)) {
      long gate = LockWaits.threadId(g);
      g.setAutoCommit(false);
      try (PreparedStatement p = g.prepareStatement("SELECT id FROM customer WHERE id = ? FOR UPDATE")) {
        p.setLong(1, oldOwner);
        p.executeQuery().close();
      }
      try (PreparedStatement p = g.prepareStatement("UPDATE mt_account SET customer_id = ? WHERE login = ?")) {
        p.setLong(1, newOwner);
        p.setLong(2, w.sari);
        assertThat(p.executeUpdate()).isOne();
      }
      CompletableFuture<Round> round = CompletableFuture.supplyAsync(() -> ops.runRound());
      LockWaits.await(env, gate, () -> LockWaits.waitingFor(env, gate), 1, List.of(round), "等闸门客户锁的算佣事务");
      assertThat(round).as("算佣真的排在闸门的客户锁上").isNotDone();
      g.commit();
      assertThat(round.get(30, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.DONE);
    }
    assertThat(jdbc.queryForList("SELECT customer_id FROM perf_event WHERE event_type = 'CLOSE' AND source_id = ?", Long.class, String.valueOf(deal.deal())))
        .as("业绩记给提交后的主人").containsExactly(newOwner);
  }
}
