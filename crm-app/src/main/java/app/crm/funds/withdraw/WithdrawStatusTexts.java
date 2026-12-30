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
      // #265 审查 🟡2：单子标失败（运维 / 恢复数据标的）写明"失败"，和门户资金记录的 FAILED 同一个说法；门户 i18n 也有这个键，英文界面不会落回中文兜底
      case "FAILED", "FAILED_VOID" -> "失败";
      default -> "处理中";
    };
  }
}
