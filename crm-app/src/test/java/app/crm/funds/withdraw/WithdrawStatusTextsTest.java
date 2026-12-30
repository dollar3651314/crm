package app.crm.funds.withdraw;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** crm-regression-fix-a#1 🟡14：门户出金页的状态文字和资金记录同一个说法 */
class WithdrawStatusTextsTest {
  @Test
  @DisplayName("🟡14 出金页：驳回写\"已驳回\"、付款失败写\"付款失败，已退回钱包\"（以前分别是\"已拒绝\"\"已退回钱包\"）")
  void withdrawPageTexts() {
    assertThat(WithdrawStatusTexts.of("REJECTED")).isEqualTo("已驳回");
    assertThat(WithdrawStatusTexts.of("REFUNDED")).isEqualTo("付款失败，已退回钱包");
    assertThat(WithdrawStatusTexts.of("WITHDRAWN")).isEqualTo("已撤回");
    assertThat(WithdrawStatusTexts.of("PENDING_FIN_CONFIRM")).isEqualTo("付款处理中");
  }

  /** 出金单会有的全部状态（fund_tx.type='WITHDRAW'；FAILED / FAILED_VOID 由运维、恢复数据标） */
  static final List<String> STATUSES = List.of("PENDING", "PAYING", "WAIT_PAYMENT", "PAYOUT_UNKNOWN", "PENDING_FIN_CONFIRM", "REFUNDED", "DONE",
      "REJECTED", "WITHDRAWN", "FAILED", "FAILED_VOID");

  @Test
  @DisplayName("#265 审查 🟡2：每种出金状态都有明确说法（不落到\"处理中\"兜底），门户中英 i18n 的 wd.status 都有这个键（英文界面不显示中文）")
  void everyStatusHasTextAndI18nKey() throws Exception {
    assertThat(WithdrawStatusTexts.of("FAILED")).isEqualTo("失败");
    assertThat(WithdrawStatusTexts.of("FAILED_VOID")).isEqualTo("失败");
    List<String> bad = new ArrayList<>();
    for (String st : STATUSES) if (WithdrawStatusTexts.of(st).equals(WithdrawStatusTexts.of("NO_SUCH_STATUS"))) bad.add("服务端兜底：" + st);
    for (String lang : List.of("zh-CN", "en")) {
      JsonNode m = JsonMapper.builder().build().readTree(Files.readString(Path.of("../web/portal/src/i18n/" + lang + ".json"))).path("wd").path("status");
      for (String st : STATUSES) if (!m.has(st) || m.get(st).asString().isBlank()) bad.add(lang + " 少 wd.status." + st);
    }
    assertThat(bad).isEmpty();
  }
}
