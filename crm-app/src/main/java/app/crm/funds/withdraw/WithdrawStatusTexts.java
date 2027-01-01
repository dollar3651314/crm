package app.crm.funds.withdraw;

/** 门户出金记录的状态文字（服务端给的兜底，门户按 i18n 显示同一套说法） */
final class WithdrawStatusTexts {
  private WithdrawStatusTexts() {}

  /** 门户看到的出金状态码（对外，和内部状态名脱钩） */
  static final java.util.Set<String> CODES = java.util.Set.of("REVIEWING", "PAYING", "UNCONFIRMED", "DONE", "PAY_FAILED", "REJECTED", "CANCELLED", "FAILED",
      "PROCESSING");

  /**
   * 内部状态 → 门户状态码（crm-batch-b#1，遗留 资金 B10：门户出金接口以前直接回内部状态名）。
   * 待审批 REVIEWING；待付款 / 付款中 / 恢复数据待财务确认都是 PAYING；付款结果不明 UNCONFIRMED（页上提示别重复提交）；
   * 付款失败退回 PAY_FAILED、撤回 CANCELLED（和门户资金记录同一套）；没见过的状态 PROCESSING
   */
  static String code(String status) {
    return switch (status == null ? "" : status) {
      case "PENDING" -> "REVIEWING";
      case "PAYING", "WAIT_PAYMENT", "PENDING_FIN_CONFIRM" -> "PAYING";
      case "PAYOUT_UNKNOWN" -> "UNCONFIRMED";
      case "REFUNDED" -> "PAY_FAILED";
      case "DONE" -> "DONE";
      case "REJECTED" -> "REJECTED";
      case "WITHDRAWN" -> "CANCELLED";
      case "FAILED", "FAILED_VOID" -> "FAILED";
      default -> "PROCESSING";
    };
  }

  /** 门户出金记录的状态说法（crm-regression-fix-a#1 🟡14：和门户资金记录、站内信同一套——审批驳回"已驳回"，付款失败退回"付款失败，已退回钱包"） */
  static String of(String status) {
    return switch (status == null ? "" : status) {
      case "PENDING" -> "待审批";
      case "PAYING", "WAIT_PAYMENT", "PAYOUT_UNKNOWN", "PENDING_FIN_CONFIRM" -> "付款处理中";
      case "REFUNDED" -> "付款失败，已退回钱包";
      case "DONE" -> "已完成";
      case "REJECTED" -> "已驳回";
      case "WITHDRAWN" -> "已撤回";
      // #265 审查 🟡2：单子标失败（运维 / 恢复数据标的）写明"失败"，和门户资金记录的 FAILED 同一个说法；门户 i18n 也有这个键，英文界面不会落回中文兜底
      case "FAILED", "FAILED_VOID" -> "失败";
      default -> "处理中";
    };
  }
}
