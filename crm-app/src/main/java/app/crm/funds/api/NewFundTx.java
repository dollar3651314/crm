package app.crm.funds.api;

import app.crm.common.audit.Audit;
import java.math.BigDecimal;
import java.util.Objects;

/**
 * 新建资金单的入参。用 {@link #of(FundTxType)} 起头、链式补字段；只填这张单需要的，其余留空。
 * 状态由 {@link FundTxService} 按类型决定（入金 = 已到账；钱包 → MT5 / MT5 → 钱包 / 互转子单 = 待发 PENDING，由 TransferService 认领后发），调用方不能指定。
 */
public final class NewFundTx {
  private final FundTxType type;
  private Long customerId;
  private Long login;
  private Long toLogin;
  private Integer leg;
  private BigDecimal amount;
  private String walletKind;
  private String requestId;
  private String submitterKind;
  private Long submitterId;
  private Audit.Actor actor;
  private String reason;
  private String source;
  private Long parentTxId;
  private String provider;
  private String providerEventId;
  private String mt5Deal;
  private String paidRaw;
  private BigDecimal paidAmount;
  private BigDecimal providerFee;
  private String toChain;
  private String toAddress;
  private String payoutNo;
  private Integer payoutAttempt;
  private String txNo;
  private boolean makeup;

  private NewFundTx(FundTxType type) {
    this.type = Objects.requireNonNull(type, "type");
  }

  public static NewFundTx of(FundTxType type) {
    return new NewFundTx(type);
  }

  public FundTxType type() {
    return type;
  }

  public NewFundTx customer(long v) {
    customerId = v;
    return this;
  }

  public NewFundTx login(Long v) {
    login = v;
    return this;
  }

  public NewFundTx toLogin(Long v) {
    toLogin = v;
    return this;
  }

  public NewFundTx leg(Integer v) {
    leg = v;
    return this;
  }

  public NewFundTx amount(BigDecimal v) {
    amount = v;
    return this;
  }

  public NewFundTx walletKind(String v) {
    walletKind = v;
    return this;
  }

  /** 请求编号和提交人一起给：唯一键是（提交人类型、提交人编号、请求编号）。 */
  public NewFundTx request(String kind, long id, String no) {
    submitterKind = kind;
    submitterId = id;
    requestId = no;
    return this;
  }

  public NewFundTx actor(Audit.Actor v) {
    actor = v;
    return this;
  }

  public NewFundTx reason(String v) {
    reason = v;
    return this;
  }

  public NewFundTx source(String v) {
    source = v;
    return this;
  }

  public NewFundTx parent(long id) {
    parentTxId = id;
    return this;
  }

  public NewFundTx provider(String name, String eventId) {
    provider = name;
    providerEventId = eventId;
    return this;
  }

  public NewFundTx mt5Deal(String v) {
    mt5Deal = v;
    return this;
  }

  public NewFundTx paid(String raw, BigDecimal paid, BigDecimal fee) {
    paidRaw = raw;
    paidAmount = paid;
    providerFee = fee;
    return this;
  }

  public NewFundTx to(String chain, String address) {
    toChain = chain;
    toAddress = address;
    return this;
  }

  public NewFundTx payout(String no, Integer attempt) {
    payoutNo = no;
    payoutAttempt = attempt;
    return this;
  }

  /** 回调等调用方先在事务外取好单号，再把建单和钱包记账放进同一事务。 */
  /** 补单入账（B6-4，N12 ②：makeup = 1 的入账 24 小时内不能出金） */
  public NewFundTx makeup(boolean v) {
    this.makeup = v;
    return this;
  }

  public boolean makeup() { return makeup; }

  public NewFundTx txNo(String v) {
    txNo = v;
    return this;
  }

  public Long customerId() { return customerId; }
  public Long login() { return login; }
  public Long toLogin() { return toLogin; }
  public Integer leg() { return leg; }
  public BigDecimal amount() { return amount; }
  public String walletKind() { return walletKind; }
  public String requestId() { return requestId; }
  public String submitterKind() { return submitterKind; }
  public Long submitterId() { return submitterId; }
  public Audit.Actor actor() { return actor; }
  public String reason() { return reason; }
  public String source() { return source; }
  public Long parentTxId() { return parentTxId; }
  public String provider() { return provider; }
  public String providerEventId() { return providerEventId; }
  public String mt5Deal() { return mt5Deal; }
  public String paidRaw() { return paidRaw; }
  public BigDecimal paidAmount() { return paidAmount; }
  public BigDecimal providerFee() { return providerFee; }
  public String toChain() { return toChain; }
  public String toAddress() { return toAddress; }
  public String payoutNo() { return payoutNo; }
  public Integer payoutAttempt() { return payoutAttempt; }
  public String txNo() { return txNo; }
}
