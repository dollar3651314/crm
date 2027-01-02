package app.crm.customer.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.tradeacct.api.LiveFunds.Funds;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 客户档案"MT5 净值"的加法（界面改版 PR2）：取到的相加、没取到的数个数、全没取到 null、没有账号 0.00 */
class CustomerSummaryServiceTest {
  static Funds f(String equity) {
    return new Funds(equity == null ? null : new BigDecimal(equity), new BigDecimal("1"), null);
  }

  @Test
  @DisplayName("部分账号取不到：显示取到的合计 + 没取到几个；全部取不到：null（页面\"—\"）；没有账号：0 个、0.00")
  void equity() {
    var part = CustomerSummaryService.equityOf(Arrays.asList(f("100.10"), null, f("0.90"), f(null)));
    assertThat(part.get("count")).isEqualTo(4);
    assertThat(part.get("missing")).isEqualTo(2);
    assertThat(part.get("equity")).isEqualTo("101.00");
    var none = CustomerSummaryService.equityOf(Arrays.asList(null, f(null)));
    assertThat(none.get("missing")).isEqualTo(2);
    assertThat(none.get("equity")).isNull();
    var empty = CustomerSummaryService.equityOf(List.of());
    assertThat(empty.get("count")).isEqualTo(0);
    assertThat(empty.get("equity")).isEqualTo("0.00");
  }
}
