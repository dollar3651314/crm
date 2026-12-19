package app.crm.funds.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 一张资金单（技术方案 3.10 的 fund_tx）。字段口径见说明书 30 第 3 节。 */
public record FundTx(
    long id,
    String txNo,
    FundTxType type,
    FundTxStatus status,
    Long customerId,
    Long login,
    Long toLogin,
    Integer leg,
    BigDecimal amount,
    String walletKind,
    String requestId,
    String submitterKind,
    Long submitterId,
    String provider,
    String providerEventId,
    String mt5Deal,
    String paidRaw,
    BigDecimal paidAmount,
    BigDecimal providerFee,
    Long parentTxId,
    String source,
    String payoutNo,
    Integer payoutAttempt,
    String toChain,
    String toAddress,
    LocalDateTime sentAtUtc,
    LocalDateTime unknownAtUtc,
    LocalDate serverDay,
    boolean reversed,
    String reason,
    LocalDateTime createdAt,
    LocalDateTime updatedAt,
    String adjDirection,
    String adjSource,
    Long reconDiffId,
    BigDecimal actualAmount,
    BigDecimal debtAmount,
    Long initiatedBy,
    Long reviewedBy) {
}
