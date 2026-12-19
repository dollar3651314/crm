package app.crm.payment.api;

import java.math.BigDecimal;

/**
 * 第 4 批 B4-1：出金付款要用的 TopUP 能力（funds 模块只依赖 payment 的 api 包）。
 * 实现在 {@code app.crm.payment.topup.TopUpClient}；200 以外的回应不抛异常，把原始状态码 / error.code 交给调用方。
 */
public interface TopUpPayout {
  record PayoutResponse(int httpStatus, String status, String withdrawalNo, String txid, String reason,
      String errorCode, boolean transport, String to, String chain, BigDecimal amount) {
    public boolean ok() {
      return httpStatus == 200 && !transport;
    }
  }

  PayoutResponse payout(String crmChain, String address, BigDecimal amount, String customerId, String merchantRef,
      String idempotencyKey);

  PayoutResponse queryWithdrawal(String payoutNo);

  /** TG-1 上线后按商户单号（crm 出金单号）查；未上线返回 422 invalid_param。 */
  PayoutResponse queryByMerchantRef(String merchantRef);

  /** TG-1 是否已上线（配置开关；决定 409 查回、24 小时退款门禁和人工核对要求）。 */
  boolean tg1Online();
}
