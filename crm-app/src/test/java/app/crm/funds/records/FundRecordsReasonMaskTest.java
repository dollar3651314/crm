package app.crm.funds.records;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-scope-fix#3#2（#285 审查 🟡2）：门户资金记录里人工调整的原因摘要，钱包地址只留前 6 后 4，和后台、门户改杠杆驳回原因同一口径 */
class FundRecordsReasonMaskTest {
  @Test
  @DisplayName("人工调整原因里的 EVM / 夹空格的 TRON 地址只留前 6 后 4；单号照旧换成（单号）")
  void 原因打码() {
    assertThat(FundRecordsService.summary("退回误入账，客户地址 0x52908400098527886E0F7030069857D2E4169EE7 对应 DEP-261209-000123"))
        .isEqualTo("退回误入账，客户地址 0x5290…9EE7 对应 （单号）");
    assertThat(FundRecordsService.summary("补发到\nTvd9 ERMQ iVtG xUa8 hzkc 1kY3 ZFmv tCeS Zv"))
        .isEqualTo("补发到 Tvd9ER…eSZv");
  }
}
