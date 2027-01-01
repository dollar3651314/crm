package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.docno.DocNo;
import app.crm.funds.api.AccountTransferOps;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * 契约 B：账号互转（第 3 批 B3-6；说明书 06 的 R-06-11、R-06-12、6.3、6.6，AC-06-05、10、11、52、54、57、63、64；技术方案 5.4 第 3 点；P10）。
 * 我方写，外包原样放进仓库、不许改。共同前置照 06-划转与互转-2.md：主钱包 1,000.00；账号 A（余额 500.00、可用保证金 300.00）、账号 B（余额 0）。
 * 定时任务（B3-5 的两条）在这套上下文里关掉，用例自己调 {@link AccountTransferOps#resolveRound}。
 */
@SpringBootTest(properties = {
    "crm.transfer.stale-scan-ms=3600000", "crm.transfer.stale-scan-initial-delay-ms=3600000",
    "crm.transfer.unknown-query-ms=3600000", "crm.transfer.unknown-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-account-transfer-b"})
@ActiveProfiles("test")
@Import(AccountTransferContractSupport.Config.class)
class AccountTransferContractTest extends AccountTransferContractSupport {

  @Test
  @DisplayName("AC-06-05 正常两段都完成：父单完成、两子单完成并记 deal 号；A 400、B 100；钱包仍 1,000.00（CREDIT → FREEZE → SETTLE）；不写业绩")
  void ac0605BothLegsDone() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    int mark = ledger(c).size();

    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    long pid = v.parent().id();
    rounds();
    v = view(c, pid);

    assertThat(v.parent().type().name()).isEqualTo("TRANSFER_PARENT");
    assertThat(v.parent().customerId()).isEqualTo(c);
    assertThat(v.parent().amount()).isEqualByComparingTo("100.00");
    assertThat(v.fromLogin()).isEqualTo(a);
    assertThat(v.toLogin()).isEqualTo(b);
    assertThat(v.parent().status()).as("父单").isEqualTo(FundTxStatus.DONE);
    assertChild(v.first(), pid, c, a);
    assertChild(v.second(), pid, c, b);
    assertThat(v.first().status()).as("第一段").isEqualTo(FundTxStatus.DONE);
    assertThat(v.second().status()).as("第二段").isEqualTo(FundTxStatus.DONE);
    assertThat(children(pid)).as("库里两张子单").hasSize(2).allSatisfy(r -> assertThat(r.get("type")).isEqualTo("TRANSFER_CHILD"));

    ContractMt5Fake.Send out = onlySendTo(a);
    ContractMt5Fake.Send in = onlySendTo(b);
    assertThat(mt5.sendsTo(a, b)).as("先 A 后 B").containsExactly(out, in);
    assertThat(out.signedAmount()).as("第一段：A 减 100.00").isEqualByComparingTo("-100.00");
    assertThat(in.signedAmount()).as("第二段：B 加 100.00").isEqualByComparingTo("100.00");
    assertThat(out.comment()).isEqualTo(DocNo.mt5Comment(v.first().txNo()));
    assertThat(in.comment()).isEqualTo(DocNo.mt5Comment(v.second().txNo()));
    assertThat(v.first().mt5Deal()).as("第一段 deal 号（answer.ticket）").isEqualTo(out.ticket());
    assertThat(v.second().mt5Deal()).as("第二段 deal 号（answer.ticket）").isEqualTo(in.ticket());
    assertThat(mt5.balanceOf(a)).as("A").isEqualByComparingTo("400.00");
    assertThat(mt5.balanceOf(b)).as("B").isEqualByComparingTo("100.00");

    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(ledgerKindsFrom(c, mark)).containsExactly("CREDIT", "FREEZE", "SETTLE");
    assertLedgerChain(c);
    assertThat(counting.freezesOf(c)).containsExactly(m("100.00"));
    assertThat(perfEvents(c)).as("互转不写业绩事件（R-06-13）").isZero();
    assertThat(notices(c, "E-16")).as("互转完成：站内信 E-16").isNotEmpty();
    assertThat(notices(c, "E-42")).isEmpty();
  }

  @Test
  @DisplayName("AC-06-10 第一段明确拒绝：父单失败、第二段不建、只发了一笔；A 500、B 0，钱包 1,000.00 不动、没有流水")
  void ac0610FirstLegRefused() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    int mark = ledger(c).size();
    mt5.next(a, ContractMt5Fake.Mode.REFUSED);

    long pid = ops.submit(c, a, b, m("100.00"), rid()).parent().id();
    rounds();
    AccountTransferOps.View v = view(c, pid);

    assertThat(v.parent().status()).as("父单").isEqualTo(FundTxStatus.FAILED);
    assertChild(v.first(), pid, c, a);
    assertThat(v.first().status()).as("第一段").isIn(FundTxStatus.FAILED, FundTxStatus.FAILED_VOID);
    assertThat(v.second()).as("第二段不建").isNull();
    assertThat(children(pid)).hasSize(1);
    assertThat(onlySendTo(a).signedAmount()).isEqualByComparingTo("-100.00");
    assertThat(mt5.sendsTo(b)).as("B 没有余额操作").isEmpty();
    assertThat(mt5.balanceOf(a)).isEqualByComparingTo("500.00");
    assertThat(mt5.balanceOf(b)).isEqualByComparingTo("0.00");
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(ledgerKindsFrom(c, mark)).as("钱包没有新流水").isEmpty();
    assertThat(counting.freezesOf(c)).isEmpty();
    assertThat(notices(c, "E-16")).as("互转失败：站内信 E-16").isNotEmpty();
  }

  @Test
  @DisplayName("AC-06-11 第二段明确拒绝：解冻、父单部分完成；A 400、B 0，钱包 1,100.00、冻结 0（CREDIT → FREEZE → UNFREEZE）")
  void ac0611SecondLegRefused() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    int mark = ledger(c).size();
    mt5.next(b, ContractMt5Fake.Mode.REFUSED);

    long pid = ops.submit(c, a, b, m("100.00"), rid()).parent().id();
    rounds();
    AccountTransferOps.View v = view(c, pid);

    assertThat(v.parent().status()).as("父单").isEqualTo(FundTxStatus.PARTIAL);
    assertThat(v.first().status()).isEqualTo(FundTxStatus.DONE);
    assertChild(v.second(), pid, c, b);
    assertThat(v.second().status()).as("第二段").isIn(FundTxStatus.FAILED, FundTxStatus.FAILED_VOID);
    assertThat(v.second().sentAtUtc()).as("第二段发过").isNotNull();
    assertThat(onlySendTo(b).signedAmount()).isEqualByComparingTo("100.00");
    assertThat(mt5.balanceOf(a)).isEqualByComparingTo("400.00");
    assertThat(mt5.balanceOf(b)).isEqualByComparingTo("0.00");
    assertWallet(c, "1100.00", "0.00", "1100.00", "0.00");
    assertThat(ledgerKindsFrom(c, mark)).containsExactly("CREDIT", "FREEZE", "UNFREEZE");
    assertLedgerChain(c);
    assertThat(notices(c, "E-16")).as("互转部分完成：站内信 E-16").isNotEmpty();
  }

  @Test
  @DisplayName("AC-06-54 第二段状态不明：父单处理中、钱包 1,100.00 冻结 100.00 可用 1,000.00，不重发；查到后父单完成、B 100、钱包 1,000.00 冻结 0；"
      + "#337 审查 🟡2（crm-batch-b#1）：前面积压 200 张以上没人处理的待人工子单，也不挤掉这张状态不明子单")
  void ac0654SecondLegUnknownThenFound() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    // #337 审查 🟡2：先造 201 张更早（id 更小）的待人工子单（没有对应成交，不会被改），以前合在一个 ORDER BY id LIMIT 200 里会把下面那张挤掉
    String prefix = "TSTCM" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    // #337 复审 🟢1：子单挂在一张真的父单上（以前 parent_tx_id 为空，以后补查对父单为空不容错时会误报）
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, login, to_login, created_at, updated_at)"
        + " VALUES (?, 'TRANSFER_PARENT', 'PROCESSING', ?, 1.00, ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", prefix + "P", c, a, b);
    long backlogParent = jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, prefix + "P");
    List<Object[]> backlog = new java.util.ArrayList<>();
    for (int i = 0; i <= 200; i++) backlog.add(new Object[] {prefix + i, c, b, backlogParent});
    try {
      jdbc.batchUpdate("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, login, leg, parent_tx_id, sent_at_utc, created_at, updated_at)"
          + " VALUES (?, 'TRANSFER_CHILD', 'MANUAL', ?, 1.00, ?, 2, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", backlog);
      secondLegUnknownThenFound(c, a, b);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE tx_no LIKE ? AND status = 'MANUAL'", Integer.class, prefix + "%"))
          .as("待人工子单不动").isEqualTo(201);
      assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, backlogParent)).as("它们的父单也不动").isEqualTo("PROCESSING");
    } finally {
      jdbc.update("DELETE FROM fund_tx WHERE tx_no LIKE ? AND type = 'TRANSFER_CHILD'", prefix + "%");
      jdbc.update("DELETE FROM fund_tx WHERE id = ?", backlogParent);
    }
  }

  private void secondLegUnknownThenFound(long c, long a, long b) {
    int mark = ledger(c).size();
    mt5.next(b, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);

    long pid = ops.submit(c, a, b, m("100.00"), rid()).parent().id();
    rounds();
    AccountTransferOps.View v = view(c, pid);
    assertThat(v.parent().status()).as("父单处理中").isEqualTo(FundTxStatus.PROCESSING);
    assertThat(v.first().status()).isEqualTo(FundTxStatus.DONE);
    assertChild(v.second(), pid, c, b);
    assertThat(v.second().status()).as("第二段未结").isIn(FundTxStatus.PROCESSING, FundTxStatus.UNKNOWN);
    assertWallet(c, "1100.00", "100.00", "1000.00", "0.00");
    assertThat(mt5.balanceOf(a)).isEqualByComparingTo("400.00");
    ContractMt5Fake.Send in = onlySendTo(b);

    mt5.reveal(b);
    rounds();
    v = view(c, pid);
    assertThat(v.parent().status()).as("查到后父单完成").isEqualTo(FundTxStatus.DONE);
    assertThat(v.second().status()).isEqualTo(FundTxStatus.DONE);
    assertThat(v.second().mt5Deal()).as("按单号查到的 deal 号").isEqualTo(in.ticket());
    assertThat(onlySendTo(b)).as("只查不重发").isEqualTo(in);
    assertThat(mt5.balanceOf(b)).isEqualByComparingTo("100.00");
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(ledgerKindsFrom(c, mark)).containsExactly("CREDIT", "FREEZE", "SETTLE");
    assertLedgerChain(c);
  }

  @Test
  @DisplayName("AC-06-63（测试 🔴4、P10）第一段不明期间扣回出欠款 30.00，之后查到完成：credit 不回滚先还欠款、不调 freeze；第二段失败·未发、B 没有加余额；"
      + "父单部分完成·已归还欠款；A 400、钱包 70.00、冻结 0、欠款 0；站内信 E-42")
  void ac0663DebtArrivesBeforeFirstLegDone() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(a, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);

    long pid = ops.submit(c, a, b, m("100.00"), rid()).parent().id();
    rounds();
    AccountTransferOps.View v = view(c, pid);
    assertThat(v.parent().status()).as("第一段不明：父单处理中").isEqualTo(FundTxStatus.PROCESSING);
    assertThat(v.first().status()).isIn(FundTxStatus.PROCESSING, FundTxStatus.UNKNOWN);
    assertThat(v.second()).as("第一段不明：第二段不建").isNull();
    assertThat(children(pid)).hasSize(1);
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(mt5.balanceOf(a)).as("MT5 那边已经扣了").isEqualByComparingTo("400.00");

    claw(c, "1030.00");
    assertWallet(c, "0.00", "0.00", "0.00", "30.00");
    int mark = ledger(c).size();

    mt5.reveal(a);
    rounds();
    v = view(c, pid);
    assertThat(v.parent().status()).as("父单").isEqualTo(FundTxStatus.PARTIAL_DEBT_REPAID);
    assertThat(v.first().status()).isEqualTo(FundTxStatus.DONE);
    assertThat(v.first().mt5Deal()).isEqualTo(onlySendTo(a).ticket());
    assertChild(v.second(), pid, c, b);
    assertThat(v.second().status()).as("第二段失败·未发").isEqualTo(FundTxStatus.FAILED);
    assertThat(v.second().sentAtUtc()).as("未发：没有发送时刻").isNull();
    assertThat(v.second().mt5Deal()).as("未发：没有 deal 号").isNull();
    assertThat(mt5.sendsTo(b)).as("MT5 没有第二笔加余额").isEmpty();
    assertThat(counting.freezesOf(c)).as("不调 freeze（调了会抛错，测试 🔴4）").isEmpty();

    assertWallet(c, "70.00", "0.00", "70.00", "0.00");
    assertThat(ledgerKindsFrom(c, mark)).as("credit 先还欠款 30.00、余下 70.00 进余额，没有回滚").containsExactly("REPAY", "CREDIT");
    assertLedgerChain(c);
    assertThat(mt5.balanceOf(a)).isEqualByComparingTo("400.00");
    assertThat(mt5.balanceOf(b)).isEqualByComparingTo("0.00");
    List<String> e42 = notices(c, "E-42");
    assertThat(e42).as("站内信 E-42 一条").hasSize(1);
    assertThat(e42.get(0)).contains("100.00").contains("30.00").contains("归还欠款").contains("没有转入").contains(String.valueOf(b));
  }

  @Test
  @DisplayName("AC-06-64 第一段不明期间扣回但没出欠款，之后查到完成：第二段照常冻结、发出，父单完成；钱包 0、B 100")
  void ac0664ClawWithoutDebt() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(a, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);

    long pid = ops.submit(c, a, b, m("100.00"), rid()).parent().id();
    rounds();
    claw(c, "1000.00");
    assertWallet(c, "0.00", "0.00", "0.00", "0.00");
    int mark = ledger(c).size();

    mt5.reveal(a);
    rounds();
    AccountTransferOps.View v = view(c, pid);
    assertThat(v.parent().status()).as("父单").isEqualTo(FundTxStatus.DONE);
    assertThat(v.first().status()).isEqualTo(FundTxStatus.DONE);
    assertThat(v.second().status()).isEqualTo(FundTxStatus.DONE);
    assertThat(counting.freezesOf(c)).containsExactly(m("100.00"));
    assertThat(onlySendTo(b).signedAmount()).isEqualByComparingTo("100.00");
    assertThat(mt5.balanceOf(a)).isEqualByComparingTo("400.00");
    assertThat(mt5.balanceOf(b)).isEqualByComparingTo("100.00");
    assertWallet(c, "0.00", "0.00", "0.00", "0.00");
    assertThat(ledgerKindsFrom(c, mark)).containsExactly("CREDIT", "FREEZE", "SETTLE");
    assertLedgerChain(c);
    assertThat(notices(c, "E-42")).isEmpty();
  }

  @Test
  @DisplayName("AC-06-52 不是本人的账号（别人的、不存在的、从别人的转出）：404 只能在自己的账号之间互转；不建单、不调网关、钱包不动")
  void ac0652NotOwnAccounts() {
    long c = customer("1000.00");
    long other = customer("0.00");
    long a = account(c, "500.00", "300.00");
    long b = account(other, "0.00", "0.00");
    long missing = 9_000_000_000L + Math.floorMod(System.nanoTime(), 900_000_000L);

    assertRejected(() -> ops.submit(c, a, b, m("100.00"), rid()), 404, AccountTransferOps.NOT_OWN_ACCOUNT, "只能在自己的账号之间互转");
    assertRejected(() -> ops.submit(c, b, a, m("100.00"), rid()), 404, AccountTransferOps.NOT_OWN_ACCOUNT, "只能在自己的账号之间互转");
    assertRejected(() -> ops.submit(c, a, missing, m("100.00"), rid()), 404, AccountTransferOps.NOT_OWN_ACCOUNT, "只能在自己的账号之间互转");

    assertThat(fundTxCount(c)).as("不建单").isZero();
    assertThat(fundTxCount(other)).isZero();
    assertThat(mt5.sendsTo(a, b, missing)).as("不调网关").isEmpty();
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(counting.freezesOf(c)).isEmpty();
  }

  @Test
  @DisplayName("AC-06-57 前半 钱包有欠款 70.00：409 请先处理欠款；不建单、不调网关、钱包不动")
  void ac0657DebtBlocksSubmit() {
    long c = customer("0.00");
    claw(c, "70.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    assertWallet(c, "0.00", "0.00", "0.00", "70.00");

    assertRejected(() -> ops.submit(c, a, b, m("100.00"), rid()), 409, AccountTransferOps.DEBT_OUTSTANDING, "请先处理欠款");

    assertThat(fundTxCount(c)).as("不建单").isZero();
    assertThat(mt5.sendsTo(a, b)).as("不调网关").isEmpty();
    assertWallet(c, "0.00", "0.00", "0.00", "70.00");
  }

  @Test
  @DisplayName("R-06-04 同一请求编号提交两次：同一张父单，只有父单 + 两子单，A、B 各只发一笔")
  void sameRequestIdOneTransfer() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    String r = rid();

    long p1 = ops.submit(c, a, b, m("100.00"), r).parent().id();
    rounds();
    long p2 = ops.submit(c, a, b, m("100.00"), r).parent().id();
    rounds();

    assertThat(p2).isEqualTo(p1);
    assertThat(fundTxCount(c)).as("父单 + 两子单").isEqualTo(3);
    onlySendTo(a);
    onlySendTo(b);
    assertThat(view(c, p1).parent().status()).isEqualTo(FundTxStatus.DONE);
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
  }

  @Test
  @DisplayName("别人的父单读不到：get 回 404 FUND_TX_NOT_FOUND")
  void getOthersTransfer() {
    long c = customer("1000.00");
    long other = customer("0.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    long pid = ops.submit(c, a, b, m("100.00"), rid()).parent().id();
    assertRejected(() -> ops.get(other, pid), 404, FundTxService.FUND_TX_NOT_FOUND, "");
  }
}
