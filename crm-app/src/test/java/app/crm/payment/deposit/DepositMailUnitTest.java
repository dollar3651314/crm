package app.crm.payment.deposit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import app.crm.common.docno.DocNoAllocator;
import app.crm.common.monitor.MonitorCounts;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.ReversalSuspendOps;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.funds.api.WithdrawalPayoutApply;
import app.crm.mtsync.api.MtAlerts;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.Notices;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import app.crm.recon.api.ReconDiffs;
import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * crm-proto-gap#1 第 2 项：E-11 入金到账给客户发邮件（说明书 32 的 E-11"客户：邮件 + 站内信（写实付金额）"）的分支：
 * 不是首次入金也发；客户已禁用（站内信没写进去，{@link Customers#addNotice} 回 false，TZ-7）不发；
 * 金额按 TopUP 原始精度（crm-usdt-wording#1，#222 审查 🟡2），没有原始金额或读不懂时退回入账金额。
 * 真库上的首次入金邮件、重复投递只发一封在 {@link TopUpCallbackDbTest}（入金写只增的业绩事件删不掉，这两种情况不在那里多造客户和入金单）。
 */
class DepositMailUnitTest {
  final Customers customers = mock(Customers.class);
  final FundTxService funds = mock(FundTxService.class);
  final TemplateMailer mailer = mock(TemplateMailer.class);
  final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  final PerfEvents perf = mock(PerfEvents.class);
  final TopUpCallbackService service = new TopUpCallbackService(jdbc, funds, mock(WalletOps.class), mock(Wallets.class), customers, perf,
      mock(Notices.class), mock(ReconDiffs.class), mock(DocNoAllocator.class), mock(TransactionTemplate.class), Clock.fixed(Instant.parse("2027-01-05T08:00:00Z"), ZoneOffset.UTC),
      mock(WithdrawalPayoutApply.class), mock(ReversalSuspendOps.class), mock(MonitorCounts.class), mock(MtAlerts.class), mailer, "s");

  private TopUpCallbackService.CustomerRow row(String status) {
    return new TopUpCallbackService.CustomerRow(7L, "C8M3QZ7KD2X6", "c7@example.test", "客户", status, null, null, 1L);
  }

  private static app.crm.funds.api.NewFundTx deposit(boolean makeup) {
    return app.crm.funds.api.NewFundTx.of(app.crm.funds.api.FundTxType.DEPOSIT).makeup(makeup);
  }

  private void booked(String paid) {
    booked(paid, null);
  }

  private void booked(String paid, String raw) {
    FundTx fund = mock(FundTx.class);
    when(fund.id()).thenReturn(99L);
    when(fund.txNo()).thenReturn("DEP-1");
    when(fund.paidAmount()).thenReturn(new BigDecimal(paid));
    when(fund.paidRaw()).thenReturn(raw);
    when(funds.createInTx(any())).thenReturn(fund);
    when(jdbc.update(anyString(), any(), any(), any(), any(), any(), any())).thenReturn(1);
  }

  @Test
  @DisplayName("不是首次入金：站内信写进去了就发 E-11 邮件；实付 5.123456 和入账 5.12 不同，站内信和邮件都写\"实付 5.123456 USDT，入账 5.12 USDT\"（#240 审查 🟡2，和门户一致）")
  void 非首次也发邮件() {
    booked("5.12", " 5.123456 ");
    when(customers.markFirstDepositLocked(anyLong(), anyLong(), any())).thenReturn(false);
    when(customers.addNotice(eq(7L), eq("E-11"), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
    service.book(row("ACTIVE"), deposit(false), new BigDecimal("5.12"), Instant.parse("2027-01-05T08:00:00Z"), null, 1L, null, false);
    verify(customers).addNotice(7L, "E-11", "入金到账", "Deposit received", "你的入金 实付 5.123456 USDT，入账 5.12 USDT 已到账。", "Your deposit of 5.123456 USDT paid, 5.12 USDT has been credited.");
    ArgumentCaptor<MailVars> vars = ArgumentCaptor.forClass(MailVars.class);
    verify(mailer).send(eq(TemplateKey.CUST_DEPOSIT_RECEIVED), eq("c7@example.test"), vars.capture());
    assertThat(vars.getValue().get("amount", "zh")).isEqualTo("实付 5.123456 USDT，入账 5.12");
    assertThat(vars.getValue().get("amount", "en")).isEqualTo("5.123456 USDT paid, 5.12");
  }

  @Test
  @DisplayName("crm-usdt-wording#2（#240 审查 🟡2）：实付和入账数值相同（100.50 / 100.500000 对 100.50）或没有实付时只写一个数；不同写实付和入账两个数")
  void 实付入账相同只写一个数() {
    assertThat(TopUpCallbackService.amountText("100.50", new BigDecimal("100.50"))).containsExactly("100.50", "100.50");
    assertThat(TopUpCallbackService.amountText("100.500000", new BigDecimal("100.50"))).containsExactly("100.50", "100.50");
    assertThat(TopUpCallbackService.amountText(null, new BigDecimal("7.00"))).containsExactly("7.00", "7.00");
    assertThat(TopUpCallbackService.amountText("abc", new BigDecimal("7.00"))).containsExactly("7.00", "7.00");
    assertThat(TopUpCallbackService.amountText("10.123456", new BigDecimal("10.12")))
        .containsExactly("实付 10.123456 USDT，入账 10.12", "10.123456 USDT paid, 10.12");
  }

  @Test
  @DisplayName("原始金额保留 TopUP 给的小数位（100.50 不改成 100.5）；没有或读不懂、不是正数时退回入账金额")
  void 原始精度() {
    assertThat(TopUpCallbackService.paidText("100.50", new BigDecimal("100.50"))).isEqualTo("100.50");
    assertThat(TopUpCallbackService.paidText("100.123456789012345678", new BigDecimal("100.12"))).isEqualTo("100.123456789012345678");
    assertThat(TopUpCallbackService.paidText(null, new BigDecimal("7.00"))).isEqualTo("7.00");
    assertThat(TopUpCallbackService.paidText(" ", new BigDecimal("7.00"))).isEqualTo("7.00");
    assertThat(TopUpCallbackService.paidText("abc", new BigDecimal("7.00"))).isEqualTo("7.00");
    assertThat(TopUpCallbackService.paidText("0", new BigDecimal("7.00"))).isEqualTo("7.00");
  }

  @Test
  @DisplayName("客户已禁用：站内信没写（addNotice 回 false）→ 也不发邮件（TZ-7）；入账照常")
  void 禁用客户不发() {
    booked("7.00");
    when(customers.markFirstDepositLocked(anyLong(), anyLong(), any())).thenReturn(true);
    when(customers.addNotice(anyLong(), anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(false);
    service.book(row("DISABLED"), deposit(false), new BigDecimal("7.00"), Instant.parse("2027-01-05T08:00:00Z"), null, 1L, null, false);
    verify(funds).createInTx(any());
    verify(mailer, never()).send(any(), any(), any());
  }

  @Test
  @DisplayName("crm-a-batch#2#4（#294 审查 🟡4）：回调实时入账的业绩按\"现在\"的 MT5 时钟记（recordNow，不传 TopUP 时间）；事后补单按 TopUP 到账时刻记（record）；首次入金同样分开")
  void 业绩时刻来源() {
    booked("5.00");
    when(customers.markFirstDepositLocked(anyLong(), anyLong(), any())).thenReturn(true);
    Instant topUpAt = Instant.parse("2027-01-05T07:00:00Z");
    service.book(row("ACTIVE"), deposit(false), new BigDecimal("5.00"), topUpAt, null, 1L, null, false);
    verify(perf).recordNow(PerfEvents.DEPOSIT, "DEP-1", 7L, new BigDecimal("5.00"));
    verify(perf).recordNow(PerfEvents.FIRST_DEPOSIT, "DEP-1", 7L, new BigDecimal("5.00"));
    verify(perf, never()).record(anyString(), anyString(), anyLong(), any(), any());

    service.book(row("ACTIVE"), deposit(true), new BigDecimal("5.00"), topUpAt, topUpAt, 2L, null, false);
    verify(perf).record(PerfEvents.DEPOSIT, "DEP-1", 7L, topUpAt, new BigDecimal("5.00"));
    verify(perf).record(PerfEvents.FIRST_DEPOSIT, "DEP-1", 7L, topUpAt, new BigDecimal("5.00"));
  }

  @Test
  @DisplayName("crm-a-batch#2#6（#302 审查 🟡1）：TopUP 到账时刻和现在相差超过门槛（默认 60 秒）才按 TopUP 时刻记；延迟 5 秒、刚好 60 秒、没给按现在；TopUP 时刻在将来 10 分钟也算超过")
  void 迟到门槛() {
    Instant now = Instant.parse("2027-01-05T08:00:00Z");
    assertThat(TopUpCallbackService.lateAt(now.minusSeconds(5), now, 60)).as("延迟 5 秒").isNull();
    assertThat(TopUpCallbackService.lateAt(now.minusSeconds(60), now, 60)).as("刚好 60 秒不算迟到").isNull();
    assertThat(TopUpCallbackService.lateAt(now.minusSeconds(61), now, 60)).isEqualTo(now.minusSeconds(61));
    assertThat(TopUpCallbackService.lateAt(now.minusSeconds(600), now, 60)).as("延迟 10 分钟").isEqualTo(now.minusSeconds(600));
    // crm-a-batch#2#7（#302 复审 🟢2）：只看晚的一边，TopUP 时刻在将来按现在记（业绩时刻不落在将来、不跨到第二天）
    assertThat(TopUpCallbackService.lateAt(now.plusSeconds(600), now, 60)).as("TopUP 时刻在将来 10 分钟").isNull();
    assertThat(TopUpCallbackService.lateAt(now.plusSeconds(86_400), now, 60)).as("TopUP 时刻在将来 1 天").isNull();
    assertThat(TopUpCallbackService.lateAt(null, now, 60)).as("没给").isNull();
    assertThat(service.lateSeconds).as("单元测试里没有 Spring，也是默认 60").isEqualTo(60);
    // 回调入口用的那一个（服务的时钟固定在 08:00:00）
    assertThat(service.perfAt(now.minusSeconds(5))).isNull();
    assertThat(service.perfAt(now.minusSeconds(600))).isEqualTo(now.minusSeconds(600));
    assertThat(service.perfAt(null)).isNull();
  }

  @Test
  @DisplayName("crm-a-batch#2#6：TopUP 时刻没给、空白、解析不出 → null（按现在记，回调照常入账，不再整个抛错）")
  void 时刻解析() throws Exception {
    tools.jackson.databind.json.JsonMapper m = tools.jackson.databind.json.JsonMapper.builder().build();
    assertThat(TopUpCallbackService.topUpTime(m.readTree("{\"time\":\"2027-01-05T07:00:00Z\"}"))).isEqualTo(Instant.parse("2027-01-05T07:00:00Z"));
    assertThat(TopUpCallbackService.topUpTime(m.readTree("{}"))).isNull();
    assertThat(TopUpCallbackService.topUpTime(m.readTree("{\"time\":\" \"}"))).isNull();
    assertThat(TopUpCallbackService.topUpTime(m.readTree("{\"time\":\"昨天\"}"))).isNull();
  }

  @Test
  @DisplayName("crm-a-batch#2#8（#312 审查 🟢2）：迟到门槛只许 1～3600 秒，写错（0、负数、超上限）拒绝启动；Spring 经 setter 注入，同一个检查")
  void 门槛范围() {
    assertThat(TopUpCallbackService.checkLateSeconds(1)).isEqualTo(1);
    assertThat(TopUpCallbackService.checkLateSeconds(60)).isEqualTo(60);
    assertThat(TopUpCallbackService.checkLateSeconds(3600)).isEqualTo(3600);
    for (long bad : new long[] {0, -1, 3601})
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> TopUpCallbackService.checkLateSeconds(bad))
          .as("门槛 %d", bad).isInstanceOf(IllegalStateException.class).hasMessageContaining("callback-late-seconds");
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.setLateSeconds(0)).isInstanceOf(IllegalStateException.class);
    assertThat(service.lateSeconds).as("写错的值没被收下").isEqualTo(60);
    service.setLateSeconds(120);
    assertThat(service.lateSeconds).isEqualTo(120);
  }

  @Test
  @DisplayName("crm-a-batch#2#7（#302 复审 🟢3）：回调入口的两个时刻 times()——迟到、不迟到、解析不出（固定时钟 08:00:00，不碰数据库）")
  void 回调入口的时刻() throws Exception {
    tools.jackson.databind.json.JsonMapper m = tools.jackson.databind.json.JsonMapper.builder().build();
    Instant now = Instant.parse("2027-01-05T08:00:00Z");
    // 迟到 10 分钟：首次入金和业绩都按 TopUP 到账时刻
    TopUpCallbackService.Times late = service.times(m.readTree("{\"time\":\"2027-01-05T07:50:00Z\"}"));
    assertThat(late.at()).isEqualTo(Instant.parse("2027-01-05T07:50:00Z"));
    assertThat(late.perfAt()).as("迟到：业绩按 TopUP 时刻").isEqualTo(Instant.parse("2027-01-05T07:50:00Z"));
    // 不迟到（晚 5 秒）：首次入金按 TopUP 时刻，业绩按现在（null → recordNow）
    TopUpCallbackService.Times onTime = service.times(m.readTree("{\"time\":\"2027-01-05T07:59:55Z\"}"));
    assertThat(onTime.at()).isEqualTo(Instant.parse("2027-01-05T07:59:55Z"));
    assertThat(onTime.perfAt()).as("不迟到：业绩按现在").isNull();
    // 解析不出：首次入金用 crm 时钟兜底，业绩按现在——兜底值不当业绩时刻
    TopUpCallbackService.Times bad = service.times(m.readTree("{\"time\":\"昨天\"}"));
    assertThat(bad.at()).isEqualTo(now);
    assertThat(bad.perfAt()).as("解析不出：业绩按现在").isNull();
    // TopUP 时刻在将来 10 分钟：首次入金照 TopUP 给的写，业绩按现在
    TopUpCallbackService.Times future = service.times(m.readTree("{\"time\":\"2027-01-05T08:10:00Z\"}"));
    assertThat(future.at()).isEqualTo(Instant.parse("2027-01-05T08:10:00Z"));
    assertThat(future.perfAt()).as("将来：业绩按现在").isNull();
  }

  @Test
  @DisplayName("#302 审查 🟢2：补单必须带 TopUP 到账时刻当业绩时刻（不能落到 crm 时钟兜底的 recordNow），没带直接抛错、不写业绩")
  void 补单必须带时刻() {
    booked("5.00");
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
        service.book(row("ACTIVE"), deposit(true), new BigDecimal("5.00"), Instant.parse("2027-01-05T07:00:00Z"), null, 3L, null, false))
        .isInstanceOf(IllegalArgumentException.class);
    verify(perf, never()).recordNow(anyString(), anyString(), anyLong(), any());
    verify(perf, never()).record(anyString(), anyString(), anyLong(), any(), any());
  }
}
