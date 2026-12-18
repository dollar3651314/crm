package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.funds.api.AccountTransferOps;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.WalletOps;
import app.crm.funds.transfer.TransferService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/** B3-6 自己的证明：主流程、两段拒绝、状态不明、欠款、并发、后台/门户读。 */
@SpringBootTest(properties = {
    "crm.transfer.stale-scan-ms=3600000", "crm.transfer.stale-scan-initial-delay-ms=3600000",
    "crm.transfer.unknown-query-ms=3600000", "crm.transfer.unknown-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-account-transfer-db"})
@ActiveProfiles("test")
@Import(AccountTransferContractSupport.Config.class)
class AccountTransferDbTest extends AccountTransferContractSupport {
  @org.springframework.beans.factory.annotation.Autowired TransferService transfers;
  @Test
  @DisplayName("AC-06-05 账号互转成功：父单 DONE、两段 DONE、第二段结算冻结、钱包流水 3 条、E-16 1 条")
  void ac0605BothLegsDone() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    int mark = ledger(c).size();
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.DONE);
    assertThat(children(v.parent().id())).hasSize(2)
        .allMatch(x -> "DONE".equals(x.get("status")));
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(ledgerKindsFrom(c, mark)).containsExactly("CREDIT", "FREEZE", "SETTLE");
    assertThat(notices(c, "E-16")).hasSize(1);
    assertThat(perfEvents(c)).isZero();
    assertThat(mt5.balanceOf(a)).isEqualByComparingTo("400.00");
    assertThat(mt5.balanceOf(b)).isEqualByComparingTo("100.00");
  }

  @Test
  @DisplayName("AC-06-10 第一段明确拒绝：父单 FAILED、只有一张子单、钱包不动、E-16 1 条")
  void ac0610FirstLegRefused() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(a, ContractMt5Fake.Mode.REFUSED);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.FAILED);
    assertThat(children(v.parent().id())).hasSize(1);
    assertThat(children(v.parent().id()).get(0).get("status")).isEqualTo("FAILED");
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(notices(c, "E-16")).hasSize(1);
  }

  @Test
  @DisplayName("AC-06-11 第二段明确拒绝：父单 PARTIAL、钱包 100、冻结释放、E-16 1 条")
  void ac0611SecondLegRefused() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(b, ContractMt5Fake.Mode.REFUSED);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.PARTIAL);
    assertThat(children(v.parent().id())).hasSize(2);
    assertThat(children(v.parent().id()).get(1).get("status")).isEqualTo("FAILED");
    assertWallet(c, "1100.00", "0.00", "1100.00", "0.00");
    assertThat(notices(c, "E-16")).hasSize(1);
  }

  @Test
  @DisplayName("AC-06-54 第二段不明：父单处理中、冻结不动；查到成交后父单 DONE、结算、E-16")
  void ac0654SecondLegUnknownThenFound() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(b, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.PROCESSING);
    assertThat(children(v.parent().id()).get(1).get("status")).isEqualTo("UNKNOWN");
    assertWallet(c, "1100.00", "100.00", "1000.00", "0.00");
    mt5.reveal(b);
    rounds();
    assertThat(view(c, v.parent().id()).parent().status()).isEqualTo(FundTxStatus.DONE);
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(notices(c, "E-16")).hasSize(1);
  }

  @Test
  @DisplayName("AC-06-63 第一段完成时已有欠款：credit 先还 30，父单部分完成·已归还欠款，不再 freeze，E-42")
  void ac0663DebtArrivesBeforeFirstLegDone() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(a, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    rounds();
    assertThat(view(c, v.parent().id()).parent().status()).isEqualTo(FundTxStatus.PROCESSING);
    claw(c, "1030.00");
    assertWallet(c, "0.00", "0.00", "0.00", "30.00");
    int mark = ledger(c).size();
    mt5.reveal(a);
    rounds();
    v = view(c, v.parent().id());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.PARTIAL_DEBT_REPAID);
    assertThat(children(v.parent().id())).hasSize(2);
    assertThat(children(v.parent().id()).get(1).get("status")).isEqualTo("FAILED");
    assertWallet(c, "70.00", "0.00", "70.00", "0.00");
    assertThat(ledgerKindsFrom(c, mark)).containsExactly("REPAY", "CREDIT");
    assertThat(counting.freezesOf(c)).isEmpty();
    assertThat(notices(c, "E-42")).hasSize(1);
    assertThat(notices(c, "E-16")).isEmpty();
  }

  @Test
  @DisplayName("AC-06-64 无欠款扣回后互转：余额 100、扣回后钱包 100，两段完成")
  void ac0664ClawWithoutDebt() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    claw(c, "1000.00");
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.DONE);
    assertWallet(c, "0.00", "0.00", "0.00", "0.00");
  }

  @Test
  @DisplayName("AC-06-52 只能自己的账号：别人账号 404，不建单")
  void ac0652NotOwnAccounts() {
    long c = customer("1000.00");
    long other = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(other, "0.00", "0.00");
    long before = fundTxCount(c);
    assertRejected(() -> ops.submit(c, a, b, m("100.00"), rid()), 404, "NOT_OWN_ACCOUNT", "只能在自己的账号");
    assertRejected(() -> ops.submit(c, b, a, m("100.00"), rid()), 404, "NOT_OWN_ACCOUNT", "只能在自己的账号");
    assertRejected(() -> ops.submit(c, a, a, m("100.00"), rid()), 400, "SAME_ACCOUNT", "同一个账号");
    assertThat(fundTxCount(c)).isEqualTo(before);
  }

  @Test
  @DisplayName("AC-06-57 有欠款提交 409；同一请求编号内容不同 409")
  void ac0657DebtAndRequestMismatch() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    claw(c, "1010.00");
    assertRejected(() -> ops.submit(c, a, b, m("50.00"), rid()), 409, "DEBT_OUTSTANDING", "欠款");
    long c2 = customer("1000.00");
    long a2 = account(c2, "500.00", "300.00");
    long b2 = account(c2, "0.00", "0.00");
    String req = "mismatch-" + UUID.randomUUID();
    ops.submit(c2, a2, b2, m("10.00"), req);
    assertRejected(() -> ops.submit(c2, a2, b2, m("20.00"), req), 409, "REQUEST_ID_USED", "请求编号");
  }

  @Test
  @DisplayName("AC-06-05 同一请求编号 8 线程并发 5 轮：只一张父单、只发第一段一次")
  void sameRequestConcurrent() throws Exception {
    for (int round = 0; round < 5; round++) {
      long c = customer("1000.00");
      long a = account(c, "500.00", "300.00");
      long b = account(c, "0.00", "0.00");
      mt5.next(a, ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
      String req = "concurrent-" + UUID.randomUUID();
      int threads = 8;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> fs = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        fs.add(pool.submit(() -> {
          start.await();
          try { ops.submit(c, a, b, m("10.00"), req); } catch (RuntimeException ignored) { }
          return null;
        }));
      }
      start.countDown();
      for (Future<?> f : fs) f.get();
      pool.shutdown();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND request_id=?", Long.class, c, req))
          .as("父单只一张").isEqualTo(1);
      assertThat(mt5.sendsTo(a)).as("第一段只发一次").hasSize(1);
      assertThat(children(view(c, jdbc.queryForObject("SELECT id FROM fund_tx WHERE customer_id=? AND request_id=?", Long.class, c, req)).parent().id()))
          .as("子单只一张").hasSize(1);
    }
  }

  @Test
  @DisplayName("B3-6 后台列表能看到父单和子单，详情带 children；门户记录只返回父单一行")
  void adminListAndPortalHistory() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    AccountTransferOps.View v = ops.submit(c, a, b, m("10.00"), rid());
    assertThat(v.parent().type().name()).isEqualTo("TRANSFER_PARENT");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND type='TRANSFER_CHILD'", Long.class, c))
        .isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND type='TRANSFER_PARENT'", Long.class, c))
        .isEqualTo(1);
    Map<String, Object> row = jdbc.queryForMap("SELECT to_login, leg FROM fund_tx WHERE id=?", v.parent().id());
    assertThat(((Number) row.get("to_login")).longValue()).isEqualTo(b);
    assertThat(row.get("leg")).isNull();
    List<Map<String, Object>> history = transfers.history(c);
    assertThat(history).as("门户最近记录只显示父单一行").hasSize(1);
    assertThat(history.get(0).get("type")).isEqualTo("TRANSFER_PARENT");
    assertThat(((Number) history.get(0).get("toLogin")).longValue()).isEqualTo(b);

    AdminContext staff = new AdminContext(1L, "财务", "finance@example.test", "sa",
        Set.of("KH-17", "ZJ-04"), "127.0.0.1", "x", false, "ALL");
    var page = transfers.list(staff, 50, null);
    assertThat(page.items().stream().filter(x -> ((Number) x.get("customerId")).longValue() == c).count())
        .as("后台列表父单和两张子单都在").isEqualTo(3);
    Map<String, Object> detail = transfers.detail(staff, v.parent().id());
    assertThat(detail.get("type")).isEqualTo("TRANSFER_PARENT");
    assertThat((List<?>) detail.get("children")).hasSize(2);
  }

}
