package app.crm.alert.api;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 提醒邮箱的 6 个类别（原型 ⑧-9；需求 08 的 R-08-12）。类别是代码里的固定枚举，页面不能自己加。
 */
public enum AlertCategory {
  MT5("MT5 异常", "MT5 alerts"),
  RECON("对账差异", "Reconciliation differences"),
  UNK("资金单状态不明", "Unclear funding status"),
  NORULE("未配返佣的成交", "Trades without a rebate rule"),
  PAYOUT("出金付款异常", "Payout failures"),
  SIG("TopUP 回调验签失败", "TopUP callback signature failures");

  private final String nameZh;
  private final String nameEn;

  AlertCategory(String nameZh, String nameEn) {
    this.nameZh = nameZh;
    this.nameEn = nameEn;
  }

  public String nameZh() {
    return nameZh;
  }

  public String nameEn() {
    return nameEn;
  }

  public static Optional<AlertCategory> of(String code) {
    if (code == null) return Optional.empty();
    try {
      return Optional.of(valueOf(code.trim().toUpperCase(Locale.ROOT)));
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }

  public static List<String> codes() {
    return Arrays.stream(values()).map(Enum::name).toList();
  }
}
