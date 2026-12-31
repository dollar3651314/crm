package app.crm.payment.deposit;

import app.crm.common.audit.Audit;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.monitor.MonitorCounts;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.customer.api.MaskedName;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.funds.api.WithdrawalPayoutApply;
import app.crm.funds.api.ReversalSuspendOps;
import app.crm.mtsync.api.MtAlerts;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.Notices;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import app.crm.recon.api.ReconDiffs;
import app.crm.recon.api.ReconDiffs.NewDiff;
import app.crm.sales.api.PerfEvents;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * B3-3 TopUP 到账回调（技术方案 5.7、5.8 主路回调；说明书 R-04-05～09）。
 *
 * <p>验签 → 核对客户 / 地址 / 链 / 金额 → 按事件号去重 → 同一事务建入金单并调 {@link WalletOps#credit}。
 * 钱不在这里直接 UPDATE wallet；重复回调只写 {@code provider_callback}，不再建第二张入账单。
 */
@Service
public class TopUpCallbackService {
  private static final Logger log = LoggerFactory.getLogger(TopUpCallbackService.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final long MAX_SKEW_SECONDS = 300;

  private final JdbcTemplate jdbc;
  private final FundTxService funds;
  private final WalletOps wallet;
  private final Wallets wallets;
  private final Customers customers;
  private final PerfEvents perf;
  private final Notices notices;
  private final ReconDiffs reconDiffs;
  private final DocNoAllocator docNo;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final String secret;
  private final WithdrawalPayoutApply withdrawals;
  private final ReversalSuspendOps suspends;
  private final MonitorCounts counts;
  private final MtAlerts alerts;
  private final TemplateMailer mailer;
  /**
   * 回调"迟到"的门槛（秒，默认 60，application.yml 的 crm.payment.topup.callback-late-seconds；crm-a-batch#2#6，#302 审查 🟡1）：crm 现在比 TopUP 给的到账时刻
   * 晚了超过它，业绩按 TopUP 到账时刻记（{@code record}），否则按"现在"的 MT5 时钟记（{@code recordNow}）。只看"晚"这一边（crm-a-batch#2#7，#302 复审 🟢2）：
   * TopUP 时刻在未来（TopUP 时钟快）按现在记，业绩时刻不会落在未来、跨到第二天。60 秒的理由：正常回调到账后几秒内就到，网关取样的时钟偏差告警线也在秒级，60 秒远大于两者；
   * 超过 60 秒基本是 TopUP 重发（crm 回错、超时）——这时 TopUP 的到账时刻才是钱真正到的时候，按"现在"记会把中途换了销售的入金记给新销售。
   * 门槛内仍用 MT5 时钟，是为了和销售分配段同一把钟（TopUP 时钟和 MT5 时钟的差没取样）。
   */
  long lateSeconds = 60;

  /** 门槛的合法范围（crm-a-batch#2#8，#312 审查 🟢2）：写错（0、负数、超过上限）就拒绝启动，不悄悄用一个怪值 */
  static final long LATE_SECONDS_MIN = 1;
  /**
   * 上限 1 小时：门槛内的回调都按"现在"记，门槛太大就等于没有门槛（迟到一小时内的重发都会记给新销售）；
   * 正常回调几秒内就到，要调大到一小时以上说明 TopUP 那边出了别的问题，该去查而不是放宽
   */
  static final long LATE_SECONDS_MAX = 3600;

  @Value("${crm.payment.topup.callback-late-seconds:60}")
  void setLateSeconds(long v) {
    this.lateSeconds = checkLateSeconds(v);
  }

  static long checkLateSeconds(long v) {
    if (v < LATE_SECONDS_MIN || v > LATE_SECONDS_MAX)
      throw new IllegalStateException("crm.payment.topup.callback-late-seconds 要在 " + LATE_SECONDS_MIN + "～" + LATE_SECONDS_MAX + " 秒之间，现在是 " + v);
    return v;
  }

  public TopUpCallbackService(JdbcTemplate jdbc, FundTxService funds, WalletOps wallet, Wallets wallets, Customers customers,
      PerfEvents perf, Notices notices, ReconDiffs reconDiffs, DocNoAllocator docNo, TransactionTemplate tx, Clock clock,
      WithdrawalPayoutApply withdrawals, ReversalSuspendOps suspends, MonitorCounts counts, MtAlerts alerts, TemplateMailer mailer,
      @Value("${crm.payment.topup.secret:${CRM_TOPUP_SECRET:}}") String secret) {
    this.counts = counts;
    this.jdbc = jdbc;
    this.funds = funds;
    this.wallet = wallet;
    this.wallets = wallets;
    this.customers = customers;
    this.perf = perf;
    this.notices = notices;
    this.reconDiffs = reconDiffs;
    this.docNo = docNo;
    this.tx = tx;
    this.clock = clock;
    this.secret = secret == null ? "" : secret.strip();
    this.withdrawals = withdrawals;
    this.suspends = suspends;
    this.alerts = alerts;
    this.mailer = mailer;
  }

  public Map<String, Object> handle(String raw, Map<String, String> headers) {
    String eventId = header(headers, "X-TopUP-Event-Id");
    String ts = header(headers, "X-TopUP-Timestamp");
    String signature = header(headers, "X-TopUP-Signature");

    JsonNode body = parse(raw);
    if (!verifiable(ts, signature, raw, eventId, body)) {
      recordInvalid(eventId, "unknown", raw, "签名或时间戳不对");
      throw new BizException(401, "TOPUP_SIGNATURE", "回调验签失败");
    }

    String type = body.path("type").asString("");
    JsonNode data = body.path("data");
    if ("deposit.reversed".equals(type)) return reversed(raw, eventId, type, data);
    if ("withdrawal.updated".equals(type) && data.hasNonNull("status")) return withdrawal(raw, eventId, type, data);
    if (!"deposit".equals(type)) {
      tx.executeWithoutResult(s -> insertCallback(eventId, type, "VALID", "UNKNOWN_TYPE", null, null, null, null, null, null, raw,
          "不认识的回调类型，只记日志", now()));
      log.info("TopUP 未处理回调类型 eventId={} type={}", eventId, type);
      return Map.of("accepted", true, "type", type);
    }

    CustomerRow customer = matchCustomer(data);
    BigDecimal paidRaw = requireAmount(data, "amount");
    BigDecimal fee = optionalAmount(data, "fee");
    BigDecimal paid = paidRaw.setScale(2, RoundingMode.HALF_UP);

    FundTx existing = funds.byProviderEvent("TOPUP", eventId);
    if (existing != null) {
      String result = existing.paidAmount() != null && existing.paidAmount().compareTo(paid) == 0
          ? "DUPLICATE_SAME" : "DIFFERENT_AMOUNT";
      tx.executeWithoutResult(s -> {
        customers.lockForUpdate(customer.id());
        insertCallback(eventId, type, "VALID", result, existing.id(), customer.id(), customer.no(),
            chain(data), data.path("address").asString(null), data.path("txid").asString(null), raw,
            "同一事件号重复回调", now());
        if ("DIFFERENT_AMOUNT".equals(result)) markFinancePending(paid);
      });
      return Map.of("accepted", true, "duplicate", true, "result", result, "fundTxId", existing.id());
    }

    String crmChain = chain(data);
    String address = data.path("address").asString(null);
    String txid = data.path("txid").asString(null);
    Times times = times(data);
    Instant at = times.at();
    Instant perfAt = times.perfAt();
    String no = docNo.next(FundTxType.DEPOSIT.docNoType(), ServerTime.serverDay(clock.instant()));
    NewFundTx cmd = NewFundTx.of(FundTxType.DEPOSIT).customer(customer.id()).amount(paid)
        .provider("TOPUP", eventId).paid(paidRaw.toPlainString(), paid, fee).source("CALLBACK")
        .to(crmChain, address).actor(Audit.Actor.system()).txNo(no);
    Map<String, Object> out;
    // 钱包在入账事务之前建好、每句单独提交（crm-wallet-odku-deadlock#1）：事务里 ODKU 撞上已有的钱包时，InnoDB 把这次插入的锁留在钱包主键的 supremum 上，
    // 两位客户同时入账，各自第二句 ODKU（COMMISSION）的插入意向锁互等 → 1213（INNODB STATUS 实测）。建钱包幂等；事务里不再建，
    // 钱包不在时 credit 锁钱包报 404 WALLET_NOT_FOUND（不悄悄再建）
    wallets.ensureBoth(customer.id());
    try {
      out = app.crm.customer.api.CustomerLocks.retrying(customer.parentIbId(), guess -> tx.execute(s -> {
        // 第一句：锁客户行（同一客户的钱包只建一次；和补单同一把锁排队，B6-4）。#177 方向 B 复审 ②：连上级 IB 一起按升序锁
        //（首次入金给上级发站内信），上级按锁住时读到的核对，变了在这里整体重试
        CustomerRow cur = customer.withParent(customers.lockWithParent(customer.id(), guess).customer().parentIbId());
        // #194 审查 🔴1：先插这次回调的占位行、再加锁读回调记录（不然两位客户都读完同一段间隙、再各自往里插 → 死锁）；结果最后按主键改上
        long callbackId = insertPending(eventId, type, customer.id(), customer.no(), crmChain, address, txid, raw, null);
        // B6-4 AC-04-52：这笔到账（链、交易哈希）已经由补单（或别的事件号）入过账 → 只记一条"已去重"指向那张单，不入账、不通知
        Long prior = bookedFund(jdbc, customer.id(), crmChain, txid);
        boolean ftdReversed = ftdReversedBefore(jdbc, customer.id());
        // 规则 15 #3（crm-rule15-legacy#1 PR②）：入账分支写在前、"已去重"分支写在后——锁顺序检查把两支按源码先后都算走到，
        // 去重分支普通读入金单排在入账分支的锁钱包之前会被当成"普通读之后加锁"；两支互斥，换先后不改行为
        if (prior == null) {
          FundTx fund = book(cur, cmd, paid, at, perfAt, callbackId, null, ftdReversed);
          return Map.<String, Object>of("accepted", true, "fundTxId", fund.id(), "paidAmount", paid.toPlainString());
        } else {
          FundTx done = funds.byId(prior);
          BigDecimal booked = done.paidAmount() == null ? done.amount() : done.paidAmount();
          String result = booked.compareTo(paid) == 0 ? "DUPLICATE_SAME" : "DIFFERENT_AMOUNT";
          finishCallback(callbackId, result, prior, "已去重：这笔到账已入账（入金单 " + done.txNo() + "）");
          if ("DIFFERENT_AMOUNT".equals(result)) markFinancePending(callbackId, paid);
          return Map.<String, Object>of("accepted", true, "duplicate", true, "result", result, "fundTxId", prior);
        }
      }));
    } catch (org.springframework.dao.DuplicateKeyException e) {
      FundTx again = funds.byProviderEvent("TOPUP", eventId);
      if (again == null) throw e;
      String result = again.paidAmount() != null && again.paidAmount().compareTo(paid) == 0
          ? "DUPLICATE_SAME" : "DIFFERENT_AMOUNT";
      tx.executeWithoutResult(s -> {
        customers.lockForUpdate(customer.id());
        insertCallback(eventId, type, "VALID", result, again.id(), customer.id(), customer.no(),
            crmChain, address, txid, raw, "并发到达：同一事件号已入账", now());
        if ("DIFFERENT_AMOUNT".equals(result)) markFinancePending(paid);
      });
      return Map.of("accepted", true, "duplicate", true, "result", result, "fundTxId", again.id());
    }
    return out;
  }


  /**
   * 回调入账用的两个时刻（crm-a-batch#2#7，#302 复审 🟢3：从 {@code handle} 抽出来，单元测试用固定时钟测）。
   * {@code at}：首次入金时刻（customer.ftd_at）用；TopUP 没给、解析不出时用 crm 时钟兜底。这个兜底值只写 ftd_at，不当业绩时刻（#302 审查 🟢2）。
   * {@code perfAt}：业绩时刻——迟到超过门槛才是 TopUP 时刻（{@link #lateAt}），否则（含没给）为 null，{@code book} 里按"现在"的 MT5 时钟记。
   */
  record Times(Instant at, Instant perfAt) {}

  Times times(JsonNode data) {
    // TopUP 给的到账时刻；没给或解析不出为 null（crm-a-batch#2#6：以前解析不出整个回调抛错）
    Instant topUpAt = topUpTime(data);
    Instant now = clock.instant();
    return new Times(topUpAt != null ? topUpAt : now, lateAt(topUpAt, now, lateSeconds));
  }

  /** TopUP 回调里的到账时刻（ISO-8601）；没给、解析不出返回 null */
  static Instant topUpTime(JsonNode data) {
    String t = data.path("time").asString(null);
    if (t == null || t.isBlank()) return null;
    try {
      return Instant.parse(t.strip());
    } catch (java.time.format.DateTimeParseException e) {
      return null;
    }
  }

  /**
   * 业绩按哪个时刻记（crm-a-batch#2#6，#302 审查 🟡1）：crm 现在比 TopUP 到账时刻晚了超过 {@code lateSeconds}（迟到的重发）→ 返回 TopUP 时刻（{@code record}）；
   * 没超过、TopUP 时刻在未来、没给 → null（{@code recordNow}，MT5 时钟）。只看晚的一边（crm-a-batch#2#7，#302 复审 🟢2）。
   */
  static Instant lateAt(Instant topUpAt, Instant now, long lateSeconds) {
    if (topUpAt == null) return null;
    return java.time.Duration.between(topUpAt, now).getSeconds() > lateSeconds ? topUpAt : null;
  }

  /** 实时回调的业绩时刻：按 crm 现在和 {@link #lateSeconds} 判（{@link #lateAt}） */
  Instant perfAt(Instant topUpAt) {
    return lateAt(topUpAt, clock.instant(), lateSeconds);
  }

  /**
   * 入金入账的公共一段（回调入账和补单入账共用，B6-4 任务书"抽成一个方法，不复制"）：建入金单 → 标首次入金 → {@link WalletOps#credit}（先还欠款）
   * → 业绩入金事件（按 TopUP 到账时刻 {@code at}，7.7）/ 首次入金事件 → 客户入账通知（首次入金另通知销售、上级 IB）→ 把调用方先插的占位回调记录
   * （{@code callbackId}，{@link #insertPending}）按主键改成已接受、指向这张入金单（{@code message} 为 null 时保留占位行原来的说明）。
   * <b>必须在调用方事务里、调用方已锁客户行（和上级 IB，{@code customer.parentIbId()} 要是锁住时读到的）并建好钱包之后调</b>（锁顺序：客户行 → 资金单 → 钱包 → 流水）。
   */
  FundTx book(CustomerRow customer, NewFundTx cmd, BigDecimal paid, Instant at, Instant perfAt, long callbackId, String message, boolean ftdReversedBefore) {
    // #302 审查 🟢2：补单的业绩时刻只能是 TopUP 到账时刻（DepositMakeupService 传 it.at()），不能落到 crm 时钟兜底
    if (cmd.makeup() && perfAt == null) throw new IllegalArgumentException("补单要带 TopUP 到账时刻（不能用 crm 时钟兜底）");
    FundTx fund = funds.createInTx(cmd);
    boolean first = customers.markFirstDepositLocked(customer.id(), fund.id(), LocalDateTime.ofInstant(at, ZoneOffset.UTC));
    wallet.credit(customer.id(), "MAIN", paid, fund.id());
    BigDecimal amount = fund.paidAmount() == null ? fund.amount() : fund.paidAmount();
    // crm-a-batch#2#4 / #2#6：perfAt 不为空（事后补单 = TopUP 到账时刻；迟到超过门槛的回调 = TopUP 到账时刻）→ 按它记；
    // 为空（实时回调）→ 按"现在"的 MT5 时钟（PerfEvents 取，和销售分配段同一把时钟）。首次入金时刻（customer.ftd_at）写 at
    if (perfAt != null) {
      perf.record(PerfEvents.DEPOSIT, fund.txNo(), customer.id(), perfAt, amount);
      if (first) perf.record(PerfEvents.FIRST_DEPOSIT, fund.txNo(), customer.id(), perfAt, amount);
    } else {
      perf.recordNow(PerfEvents.DEPOSIT, fund.txNo(), customer.id(), amount);
      if (first) perf.recordNow(PerfEvents.FIRST_DEPOSIT, fund.txNo(), customer.id(), amount);
    }
    // AC-04-56：以前的首次入金被冲正过，这笔成为新的 FTD（业绩照记首次入金），但不再给销售、上级 IB 发首次入金通知
    notifyDeposit(customer, fund, amount, first && !ftdReversedBefore);
    finishCallback(callbackId, "ACCEPTED", fund.id(), message);
    return fund;
  }

  /**
   * 交易哈希统一写法（#118 审查）：入库和查询都经这里——去首尾空白；EVM 链（ERC20、BSC）的哈希是十六进制、大小写不区分，统一转小写；
   * 别的链（TRC20）不动大小写。{@code provider_callback.txid} 是 utf8mb4_bin（区分大小写），写法不统一就查不到"已入账"、补单会双入账。
   */
  static String normTxid(String crmChain, String txid) {
    if (txid == null) return null;
    String t = txid.strip();
    return "ERC20".equals(crmChain) || "BSC".equals(crmChain) ? t.toLowerCase(java.util.Locale.ROOT) : t;
  }

  /**
   * 这笔到账（链、交易哈希）crm 有没有入过账：已接受的入金回调或补单那一行（{@code callback_type} = deposit / makeup）指向的入金单；没有为 null。
   * 加锁读（FOR SHARE，「回调记录」层；规则 15 #8，crm-rule15-legacy#1 PR②）：入账路径里锁住客户行之后、建钱包 / 锁钱包之前读。
   * 以前是普通读，定了快照：等客户锁期间别的事务（补单 / 回调）入了账，锁后普通读看不到、会双入账（推断，代码走查；改回普通读 PlainReadFirstTest 会红）。
   * 走 idx_provider_callback_customer（FORCE INDEX）：只锁这位客户的回调行和两边间隙；写这张表的入账路径都先锁了同一位客户的客户行。
   * <b>调用前本事务要先插好这次回调的占位行</b>（{@link #insertPending}），见那里的"单向等、不成环"（#194 审查 🔴1）。占位行 handle_result=PENDING、fund_tx_id 为空，这里不会认成已入账
   */
  static Long bookedFund(JdbcTemplate jdbc, long customerId, String crmChain, String txid) {
    if (crmChain == null || txid == null || txid.isBlank()) return null;
    // 限定本客户：调用方锁的是客户行，查的范围要和锁的范围一样（别的客户同一 txid 的行不归这把锁管，也不能当成本客户已入账）
    List<Long> ids = jdbc.queryForList("SELECT p.fund_tx_id FROM provider_callback p FORCE INDEX (idx_provider_callback_customer)"
        + " WHERE p.customer_id=? AND p.provider='TOPUP' AND p.handle_result='ACCEPTED'"
        + " AND p.callback_type IN ('deposit','makeup') AND p.chain=? AND p.txid=? AND p.fund_tx_id IS NOT NULL ORDER BY p.id LIMIT 1 FOR SHARE OF p",
        Long.class, customerId, crmChain, normTxid(crmChain, txid));
    return ids.isEmpty() ? null : ids.get(0);
  }

  /** 冲正回调那一行的说明：冲正掉的是当时的首次入金（AC-04-56 据此不再给销售、IB 发第二次首次入金通知） */
  static final String FTD_REVERSED = "冲正的是首次入金";

  /**
   * 这个客户以前的首次入金被冲正过（看本模块的冲正回调记录）。加锁读（「回调记录」层，规则 15 #8）：入账路径里紧跟 {@link #bookedFund}、
   * 在建钱包 / 锁钱包之前查好传给 {@link #book}（以前在 book 里锁完钱包后普通读）。同样要先插占位行（{@link #insertPending}）；占位行的类型是 deposit / makeup，不会算进来
   */
  static boolean ftdReversedBefore(JdbcTemplate jdbc, long customerId) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback p FORCE INDEX (idx_provider_callback_customer) WHERE p.customer_id=?"
        + " AND p.callback_type='deposit.reversed' AND p.handle_result='ACCEPTED' AND p.message=? FOR SHARE OF p", Integer.class, customerId, FTD_REVERSED);
    return n != null && n > 0;
  }

  /** 补单要用：按客户 id 拿通知要的几样（客户号、销售、上级 IB） */
  CustomerRow customerRow(long customerId) {
    Customers.Customer c = customers.get(customerId);
    return new CustomerRow(c.id(), c.no(), c.email(), c.name(), c.status(), c.salesId(), c.parentIbId(), null);
  }

  /**
   * 出金付款回调（withdrawal.updated，技术方案 5.5：“回调和查询走同一个函数”）。和入金共用一个回调入口，按 type 分。
   * 找不到付款编号只记 UNKNOWN_WITHDRAWAL 并回 200：TopUP 可能先于 crm 落库回调，查询会补上；这里不抛给对端。
   */
  private Map<String, Object> withdrawal(String raw, String eventId, String type, JsonNode data) {
    String payoutNo = data.path("withdrawal_no").asString(null);
    WithdrawalPayoutApply.Target row = payoutNo == null ? null : withdrawals.byPayoutNo(payoutNo);
    String status = data.path("status").asString(null);
    String txid = data.path("txid").asString(null);
    String reason = data.path("reason").asString(null);
    if (row == null) {
      tx.executeWithoutResult(s -> insertCallback(eventId, type, "VALID", "UNKNOWN_WITHDRAWAL", null, null, null,
          chainOrNull(data), data.path("to").asString(null), txid, raw, "出金回调找不到付款编号", now()));
      return Map.of("accepted", true, "unknownWithdrawal", true);
    }
    // B7-2（R-43-02）：恢复数据后待财务确认的出金——apply 不改状态、不解冻；这里照常记一行，结果标 RESTORE_HELD 给核对页看
    boolean held = withdrawals.heldForRestore(payoutNo);
    boolean changed = withdrawals.apply(payoutNo, status, txid, reason);
    String result = held && !changed ? "RESTORE_HELD" : changed ? "ACCEPTED" : "DUPLICATE_SAME";
    tx.executeWithoutResult(s -> {
      customers.lockForUpdate(row.customerId());
      insertCallback(eventId, type, "VALID", result, row.id(), row.customerId(), null, row.chain(), row.address(), txid, raw, null, now());
    });
    return Map.of("accepted", true, "fundTxId", row.id(), "changed", changed);
  }

  private static String chainOrNull(JsonNode data) {
    String provider = data.path("chain").asString("").strip().toLowerCase();
    return switch (provider) {
      case "tron" -> "TRC20";
      case "eth", "erc20" -> "ERC20";
      case "bsc" -> "BSC";
      default -> null;
    };
  }

  /**
   * 冲正对的是哪张入金单（#118 审查）：同一笔链上交易可以给几个客户各入一次（批量转账），只按（链、交易哈希）会标到别人的单、扣别人的钱。
   * 先找（链、交易哈希）下已接受的入金 / 补单行；回调带客户编号（{@code customer_id}，假 TopUP 带；真 TopUP 的 TG-11 只写了链、交易哈希、金额、
   * 冲正时间，带不带客户编号【推断】未查到）就只看这个客户的；还有几张时再按金额（取到分）挑；仍不止一张抛 409 让调用方记"人工处理"。
   */
  private FundTx reversedFund(String crmChain, String txid, JsonNode data) {
    if (txid == null || txid.isEmpty()) return null;
    List<Long> ids = jdbc.queryForList("SELECT DISTINCT fund_tx_id FROM provider_callback WHERE provider='TOPUP' AND handle_result='ACCEPTED'"
        + " AND callback_type IN ('deposit','makeup') AND chain=? AND txid=? AND fund_tx_id IS NOT NULL", Long.class, crmChain, txid);
    List<FundTx> found = new java.util.ArrayList<>();
    for (Long id : ids) {
      FundTx f = funds.byId(id);
      if (f != null) found.add(f);
    }
    String customerNo = data.path("customer_id").asString("").strip();
    if (!customerNo.isEmpty()) {
      found.removeIf(f -> !customerNo.equals(customers.get(f.customerId()).no()));
    }
    if (found.size() > 1) {
      BigDecimal amount;
      try {
        amount = new BigDecimal(data.path("amount").asString("")).setScale(2, RoundingMode.HALF_UP);
      } catch (NumberFormatException e) {
        amount = null;
      }
      final BigDecimal want = amount;
      List<FundTx> same = want == null ? List.of() : found.stream()
          .filter(f -> want.compareTo(f.paidAmount() == null ? f.amount() : f.paidAmount()) == 0).toList();
      if (same.size() == 1) return same.get(0);
      throw new BizException(409, "REVERSAL_AMBIGUOUS", "冲正对上 " + found.size() + " 张入金单（同一笔链上交易给多个客户入账），分不出是哪张，需人工处理");
    }
    return found.isEmpty() ? null : found.get(0);
  }

  /** 入金被冲正（deposit.reversed）：只加标记、记差异、写负业绩、清 FTD、发站内信；不扣钱、不调 WalletOps。 */
  private Map<String, Object> reversed(String raw, String eventId, String type, JsonNode data) {
    String crmChain = chain(data);
    String txid = normTxid(crmChain, data.path("txid").asString(""));
    FundTx fund;
    try {
      fund = reversedFund(crmChain, txid, data);
    } catch (BizException ambiguous) {
      // 同一笔链上交易给几个客户各入了账（批量转账），冲正回调又分不出是哪个：不猜、不标任何一张，记下来人工处理
      tx.executeWithoutResult(s -> insertCallback(eventId, type, "VALID", "UNKNOWN_DEPOSIT", null, null, null, crmChain, null,
          txid, raw, ambiguous.getMessage(), now()));
      log.warn("TopUP 冲正对上多张入金单，没有自动标：eventId={} {}", eventId, ambiguous.getMessage());
      return Map.of("accepted", true, "type", type);
    }
    if (fund == null) {
      tx.executeWithoutResult(s -> insertCallback(eventId, type, "VALID", "UNKNOWN_DEPOSIT", null, null, null, null, null,
          data.path("txid").asString(null), raw, "冲正找不到原入金单", now()));
      return Map.of("accepted", true, "type", type);
    }
    app.crm.customer.api.Customers.Customer customer = customers.get(fund.customerId());
    BigDecimal amount = fund.paidAmount() == null ? fund.amount() : fund.paidAmount();
    String reason = data.path("reason").asString("");
    boolean[] applied = {false};
    tx.executeWithoutResult(s -> {
      customers.lockForUpdate(fund.customerId());
      // 清首次入金放在标冲正之前（rule15-fix #3）：标冲正先锁入金单（「资金单」层），clearFirstDeposit 自己再锁客户行，放后面就是"锁过资金单再锁客户行"。
      // 同一笔已经冲正过时这里改不到（首次入金早已清掉、ftd_deposit_id 不再是这张单），下面照旧按"重复冲正"返回
      boolean wasFtd = customers.clearFirstDeposit(fund.customerId(), fund.id());
      boolean marked = funds.markReversed(fund.id(), Audit.Actor.system(), "TopUP 冲正 事件号 " + eventId);
      if (!marked) {
        insertCallback(eventId, type, "VALID", "DUPLICATE_REVERSED", fund.id(), fund.customerId(), customer.no(), crmChain,
            null, txid, raw, "同一笔入金已经冲正过", now());
        return;
      }
      reconDiffs.record(new NewDiff(fund.serverDay(), ReconDiffs.PARTY_TOPUP, ReconDiffs.TOPUP_REVERSED, fund.txNo(),
          fund.customerId(), fund.id(), amount, null, null, "TopUP 冲正 事件号 " + eventId
              + (reason == null || reason.isBlank() ? "" : "，原因：" + reason)));
      // 客户有待审批 / 待付款的出金先挂起“冲正”，扣回调账执行后才撤（R-04-13）。
      // R-04-13 / 开工说明第三节：冲正挂起必须在回调同一个事务里做完；这里失败就整个回调回滚，
      // 不能放到提交后再挂，否则挂起失败会漏掉出金、冲正的钱还没扣回就付出去了。
      suspends.addReversalForCustomer(fund.customerId());
      // crm-a-batch#2#4：冲正那一刻按 MT5 时钟（PerfEvents 取），和销售分配段同一把时钟
      perf.recordNow(PerfEvents.DEPOSIT_REVERSED, fund.txNo(), fund.customerId(), amount.negate());
      if (wasFtd) {
        perf.recordNow(PerfEvents.FIRST_DEPOSIT_REVERSED, fund.txNo(), fund.customerId(), amount.negate());
      }
      customers.addNotice(fund.customerId(), "E-41", "入金已冲正", "Deposit reversed",
          "你 " + fund.createdAt().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + "（UTC）到账的 "
              + amount.toPlainString() + " USDT 已被支付通道冲正，如有疑问请联系客服。",
          "Your deposit of " + amount.toPlainString() + " USDT credited on "
              + fund.createdAt().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
              + " (UTC) was reversed by the payment provider. Please contact support if you have questions.");
      // B6-4 AC-04-55：冲正发高级提醒（后台 MT5 › 提醒、首页待办；同一张单只一条）
      alerts.raise(new MtAlerts.Alert(MtAlerts.Level.HIGH, "REVERSAL", "REVERSED:" + fund.txNo(),
          "TopUP 冲正：入金 " + fund.txNo() + " " + amount.toPlainString() + " USDT", "TopUP reversal: deposit " + fund.txNo() + " " + amount.toPlainString() + " USDT",
          "客户 " + customer.no() + " 的入金 " + fund.txNo() + " 被 TopUP 冲正（事件号 " + eventId + "），钱包没有自动扣回；请到对账差异领取这条\"TopUP 冲正\"，发起扣回调账。",
          "Deposit " + fund.txNo() + " of customer " + customer.no() + " was reversed by TopUP (event " + eventId
              + "). The wallet was not debited automatically; claim the \"TopUP reversal\" reconciliation difference and submit a clawback adjustment."));
      insertCallback(eventId, type, "VALID", "ACCEPTED", fund.id(), fund.customerId(), customer.no(), crmChain, null,
          txid, raw, wasFtd ? FTD_REVERSED : null, now());
      applied[0] = true;
    });
    return Map.of("accepted", true, "reversed", applied[0], "fundTxId", fund.id());
  }

  private boolean verifiable(String ts, String signature, String raw, String headerEvent, JsonNode body) {
    if (secret.isEmpty()) return false;
    long at;
    try {
      at = Long.parseLong(ts);
    } catch (NumberFormatException e) {
      return false;
    }
    if (Math.abs(clock.instant().getEpochSecond() - at) > MAX_SKEW_SECONDS) return false;
    String expected = app.crm.payment.topup.TopUpSigner.signCallback(secret, ts, raw);
    if (!app.crm.payment.topup.TopUpSigner.same(expected, signature)) return false;
    String bodyEvent = body.path("id").asString(null);
    return headerEvent != null && headerEvent.equals(bodyEvent);
  }

  private JsonNode parse(String raw) {
    try {
      return JSON.readTree(raw == null ? "{}" : raw);
    } catch (tools.jackson.core.JacksonException e) {
      throw new BizException(400, "CALLBACK_BODY", "回调不是 JSON");
    }
  }

  private CustomerRow matchCustomer(JsonNode data) {
    String customerRef = data.path("customer_id").asString(null);
    String crmChain = chain(data);
    String address = data.path("address").asString(null);
    if (customerRef == null || customerRef.isBlank()) throw new BizException(422, "CALLBACK_CUSTOMER", "回调缺客户号");
    if (address == null || address.isBlank()) throw new BizException(422, "CALLBACK_ADDRESS", "回调缺地址");
    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT c.id, c.customer_no, c.email, c.name, c.status, c.sales_id, c.parent_ib_id, c.ftd_deposit_id"
            + " FROM customer c JOIN deposit_address d ON d.customer_id = c.id"
            + " WHERE c.customer_no = ? AND d.chain = ? AND d.address = ?",
        customerRef, crmChain, address);
    if (rows.isEmpty()) throw new BizException(422, "CALLBACK_ADDRESS_MISMATCH", "回调地址不属于这个客户");
    Map<String, Object> r = rows.get(0);
    return new CustomerRow(((Number) r.get("id")).longValue(), (String) r.get("customer_no"), (String) r.get("email"),
        (String) r.get("name"), (String) r.get("status"), r.get("sales_id") == null ? null : ((Number) r.get("sales_id")).longValue(),
        r.get("parent_ib_id") == null ? null : ((Number) r.get("parent_ib_id")).longValue(),
        r.get("ftd_deposit_id") == null ? null : ((Number) r.get("ftd_deposit_id")).longValue());
  }

  static String chain(JsonNode data) {
    String provider = data.path("chain").asString("").strip().toLowerCase();
    return switch (provider) {
      case "tron" -> "TRC20";
      case "eth", "erc20" -> "ERC20";
      case "bsc" -> "BSC";
      default -> throw new BizException(422, "CALLBACK_CHAIN", "回调链不支持");
    };
  }

  private static BigDecimal requireAmount(JsonNode data, String field) {
    String s = data.path(field).asString(null);
    if (s == null || s.isBlank()) throw new BizException(422, "CALLBACK_AMOUNT", "回调缺金额");
    try {
      BigDecimal v = new BigDecimal(s);
      if (v.signum() <= 0) throw new BizException(422, "CALLBACK_AMOUNT", "入账金额必须大于 0");
      return v;
    } catch (NumberFormatException e) {
      throw new BizException(422, "CALLBACK_AMOUNT", "回调金额格式不对");
    }
  }

  private static BigDecimal optionalAmount(JsonNode data, String field) {
    if (data == null || !data.hasNonNull(field)) return BigDecimal.ZERO;
    try {
      return new BigDecimal(data.path(field).asString("0"));
    } catch (NumberFormatException e) {
      return BigDecimal.ZERO;
    }
  }

  private void notifyDeposit(CustomerRow customer, FundTx fund, BigDecimal amount, boolean first) {
    // crm-usdt-wording#1（#222 审查 🟡2）：客户的站内信、邮件金额都按 TopUP 回调的原始精度写（= 后台资金列表"实付"），站内信单位 USDT
    // crm-usdt-wording#2（#240 审查 🟡2）：实付和入账不同时写"实付 10.123456 USDT，入账 10.12 USDT"（和门户资金记录一致），相同时只写一个数
    String[] amountText = amountText(fund.paidRaw(), amount);
    boolean sent = customers.addNotice(customer.id(), first ? "E-11_FTD" : "E-11", "入金到账", "Deposit received",
        "你的入金 " + amountText[0] + " USDT 已到账。", "Your deposit of " + amountText[1] + " USDT has been credited.");
    // crm-proto-gap#1 第 2 项：E-11 客户"邮件 + 站内信"，以前只有站内信。客户已禁用时 addNotice 不写（TZ-7），邮件也不发；
    // 发信只是进 mail_outbox（同一事务，回调回滚就不发）；模板种子里的单位还是"USD"，上生产前在后台 › 通知模板改成"USDT"（《运维/上线检查清单》G1、项目索引第 9 节）
    if (sent && customer.email() != null) {
      mailer.send(TemplateKey.CUST_DEPOSIT_RECEIVED, customer.email(), MailVars.of().put("amount", amountText[0], amountText[1]));
    }
    if (first && customer.salesId() != null) {
      // 给销售的首次入金通知照旧写入账金额（这次只统一客户的站内信和邮件）
      notices.add(customer.salesId(), "FUNDS", "E-11", Map.of("customerNo", customer.no(), "amount", amount.toPlainString(), "fundTxNo", fund.txNo()),
          "fund_tx", String.valueOf(fund.id()), "E-11_FTD:sales:" + customer.salesId() + ":" + fund.txNo());
    }
    if (first && customer.parentIbId() != null) {
      // 给上级 IB 的门户站内信：说明书 36 的 MG-6（IB 门户新客户通知只给打码名、只说"已入金"，不显示入金金额）、C162（不带客户号）
      String masked = MaskedName.of(customer.name(), customer.email());
      customers.addNotice(customer.parentIbId(), "E-11_FTD", "名下客户首次入金", "Referral first deposit",
          "名下客户 " + masked + " 已完成首次入金。", "Your referral " + masked + " has made a first deposit.");
    }
  }

  /**
   * 入金通知里的金额：TopUP 给的原始金额（{@code paid_raw}，保留它给的小数位，例如 100.123456 或 100.50），读不懂或没有时退回入账金额。
   * 和后台资金列表"实付"同一个来源（{@code FundLedgerService} 也是 {@code new BigDecimal(raw.strip()).toPlainString()}）。
   */
  /**
   * 客户站内信、邮件里的金额（中、英），后面由调用方 / 模板接单位：实付（{@link #paidText}）和入账数值相同只写入账金额；
   * 不同写"实付 x USDT，入账 y"（英文"x USDT paid, y"），接上单位就是"实付 x USDT，入账 y USDT"。
   */
  static String[] amountText(String raw, BigDecimal credited) {
    String c = credited.toPlainString();
    String paid = paidText(raw, credited);
    if (new BigDecimal(paid).compareTo(credited) == 0) return new String[] {c, c};
    return new String[] {"实付 " + paid + " USDT，入账 " + c, paid + " USDT paid, " + c};
  }

  static String paidText(String raw, BigDecimal fallback) {
    if (raw != null && !raw.isBlank()) {
      try {
        BigDecimal v = new BigDecimal(raw.strip());
        if (v.signum() > 0) return v.toPlainString();
      } catch (NumberFormatException e) {
        // 退回入账金额
      }
    }
    return fallback.toPlainString();
  }

  /** 同号不同额：这条回调进财务待办，可领取后标不入账，或从这条记录发起补差调账（AC-04-07）。 */
  private void markFinancePending(BigDecimal amount) {
    jdbc.update("UPDATE provider_callback SET finance_status='PENDING', paid_amount=? WHERE id=LAST_INSERT_ID()", amount);
  }

  private void recordInvalid(String eventId, String type, String raw, String message) {
    tx.executeWithoutResult(s -> insertCallback(eventId, "unknown", "INVALID", "SIGNATURE_FAILED", null, null, null, null, null, null, raw,
        message, now()));
    log.warn("TopUP 回调验签失败 eventId={}", eventId == null ? "" : eventId);
    // 13.7：每小时 ≥ 5 次高级提醒（运行监控按这个计数判，B6-7）
    counts.hit(MonitorCounts.TOPUP_SIG_FAIL);
  }

  /** 占位回调记录的处理结果：只在插入它的事务里存在，同一事务里由 {@link #finishCallback} 改成最终结果，或者整个事务回滚；提交出去的行里没有它 */
  static final String PENDING = "PENDING";

  /**
   * 入账事务（回调入账、补单入账）锁客户行之后的<b>第一件事</b>：插这次回调的占位行（handle_result = {@link #PENDING}、fund_tx_id 为空），返回行号；
   * 之后才 {@link #bookedFund} / {@link #ftdReversedBefore} 加锁读，结果最后由 {@link #finishCallback} 按主键改上（#194 审查 🔴1）。
   * <p>为什么先插：两句加锁读走普通索引 idx_provider_callback_customer（customer_id, id），会锁"这位客户的行 + 后面到下一条记录之前的间隙"；
   * 两位客户在索引里相邻（新客户都在最后）时锁的是同一段间隙（间隙锁彼此兼容），以前之后再各自往这段间隙里插 → 插入意向锁互等 → 死锁 1213。
   * 先插再读后只会<b>单向等</b>：插入只等排在前面那位的间隙锁（前一位已经读过、它的间隙盖住了新行的位置），扫描只等索引里排在后面的行
   * （后一位刚插、还没提交的占位行）；每个事务只插这一行、插完不再往这张表插，所以"等的人"永远在索引里一个方向上，形不成环。
   * 纯 SQL 实测（两会话所有 20 种交错 × 6 组客户对）0 死锁，旧写法 4 组里每组 12/20 死锁（#194 正文）。
   * <p>占位行不会被当成已入账、已冲正：{@link #bookedFund} 只认 ACCEPTED 且 fund_tx_id 非空的，{@link #ftdReversedBefore} 只认 deposit.reversed。
   * 本表没有唯一键，同一事件号的重复由 {@code fund_tx} 的 (provider, provider_event_id) 唯一键挡（建入金单时撞），撞了整个事务连占位行回滚，处理和以前一样
   */
  long insertPending(String eventId, String type, long customerId, String customerRef, String chain, String address, String txid, String raw,
      String message) {
    insertCallback(eventId, type, "VALID", PENDING, null, customerId, customerRef, chain, address, txid, raw, message, now());
    Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    return id == null ? 0 : id;
  }

  /** 把占位行按主键改成最终结果（不改客户、事件号等）；{@code message} 为 null 时保留原来的说明 */
  private void finishCallback(long id, String handle, Long fundTxId, String message) {
    int n = jdbc.update("UPDATE provider_callback SET handle_result=?, fund_tx_id=?, message=COALESCE(?, message), processed_at_utc=? WHERE id=? AND handle_result=?",
        handle, fundTxId, message, Timestamp.valueOf(now()), id, PENDING);
    if (n != 1) throw new IllegalStateException("回调占位行 " + id + " 不在（或已经改过），不应该发生");
  }

  private void markFinancePending(long id, BigDecimal amount) {
    jdbc.update("UPDATE provider_callback SET finance_status='PENDING', paid_amount=? WHERE id=?", amount, id);
  }

  private void insertCallback(String eventId, String type, String verify, String handle, Long fundTxId, Long customerId,
      String customerRef, String chain, String address, String txid, String raw, String message, LocalDateTime at) {
    if (customerId != null) app.crm.customer.api.CustomerLocks.requireHeld(customerId, "记回调 provider_callback");
    jdbc.update("INSERT INTO provider_callback (provider,event_id,callback_type,verify_result,handle_result,fund_tx_id,customer_id,"
            + "customer_ref,chain,address,txid,raw_body,message,received_at_utc,processed_at_utc) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        "TOPUP", eventId == null ? "" : eventId, type, verify, handle, fundTxId, customerId, customerRef, chain, address, normTxid(chain, txid), raw, message,
        Timestamp.valueOf(at), Timestamp.valueOf(at));
  }

  private LocalDateTime now() {
    return ClockConfig.utc(clock);
  }

  private static String header(Map<String, String> headers, String name) {
    String v = headers.get(name);
    if (v != null) return v;
    for (Map.Entry<String, String> e : headers.entrySet()) if (e.getKey().equalsIgnoreCase(name)) return e.getValue();
    return "";
  }

  record CustomerRow(long id, String no, String email, String name, String status, Long salesId, Long parentIbId, Long ftdDepositId) {
    /** 换成锁住时读到的上级（#177 方向 B 复审 ②） */
    CustomerRow withParent(Long parent) {
      return new CustomerRow(id, no, email, name, status, salesId, parent, ftdDepositId);
    }
  }
}
