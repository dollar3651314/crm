package app.crm.payment.api;

import java.math.BigDecimal;

/**
 * 第 4 批 B4-1：出金付款要用的 TopUP 能力（funds 模块只依赖 payment 的 api 包）。
 * 实现在 {@code app.crm.payment.topup.TopUpClient}；200 以外的回应不抛异常，把原始状态码 / error.code 交给调用方。
 */
public interface TopUpPayout {
  record PayoutResponse(int httpStatus, String status, String withdrawalNo, String txid, String reason,
      String errorCode, boolean transport) {
    public boolean ok() {
      return httpStatus == 200 && !transport;
    }
  }

  PayoutResponse payout(String crmChain, String address, BigDecimal amount, String customerId, String merchantRef,
      String idempotencyKey);

  PayoutResponse queryWithdrawal(String payoutNo);
}
