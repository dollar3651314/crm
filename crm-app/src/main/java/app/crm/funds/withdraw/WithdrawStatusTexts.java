package app.crm.funds.withdraw;

/** 门户出金记录的状态文字（服务端给的兜底，门户按 i18n 显示同一套说法） */
final class WithdrawStatusTexts {
  private WithdrawStatusTexts() {}

  /** 门户出金记录的状态说法（crm-regression-fix-a#1 🟡14：和门户资金记录、站内信同一套——审批驳回"已驳回"，付款失败退回"付款失败，已退回钱包"） */
  static String of(String status) {
    return switch (status == null ? "" : status) {
      case "PENDING" -> "待审批";
      case "PAYING", "WAIT_PAYMENT", "PAYOUT_UNKNOWN", "PENDING_FIN_CONFIRM" -> "付款处理中";
      case "REFUNDED" -> "付款失败，已退回钱包";
      case "DONE" -> "已完成";
      case "REJECTED" -> "已驳回";
      case "WITHDRAWN" -> "已撤回";
      default -> "处理中";
    };
  }
}
