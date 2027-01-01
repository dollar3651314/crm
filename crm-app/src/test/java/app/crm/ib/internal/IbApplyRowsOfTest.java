package app.crm.ib.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.ib.internal.IbApplyService.RowReq;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-accept-fix#1（整体验收 🟡1 同类入口）：成为 IB 申请里每手额度的写法——半角数字、可选小数点；科学计数、全角、正号、千分位都 400 "额度要填数字" */
class IbApplyRowsOfTest {
  static List<RowReq> row(String... values) {
    return List.of(new RowReq("g", "sg", null, Arrays.asList(values)));
  }

  @Test
  @DisplayName("正常写法（含首尾空白）照收，空 / 空白 = 没填（null）；1e1、1E0、全角１、+1、1,5、.5 都 400 AMOUNT_INVALID \"额度要填数字\"")
  void strictQuota() {
    var ok = IbApplyService.rowsOf(row("5", " 2.50 ", "", null, "0"));
    assertThat(ok.get(0).values()).hasSize(5);
    assertThat(ok.get(0).values().get(0)).isEqualByComparingTo("5");
    assertThat(ok.get(0).values().get(1).toPlainString()).isEqualTo("2.50");
    assertThat(ok.get(0).values().get(2)).isNull();
    assertThat(ok.get(0).values().get(3)).isNull();
    for (String bad : List.of("1e1", "1E0", "\uFF11", "+1", "1,5", ".5", "1.", "abc")) {
      assertThatThrownBy(() -> IbApplyService.rowsOf(row("5", bad))).as(bad).isInstanceOfSatisfying(BizException.class, e -> {
        assertThat(e.status()).isEqualTo(400);
        assertThat(e.code()).isEqualTo("AMOUNT_INVALID");
        assertThat(e.getMessage()).isEqualTo("额度要填数字");
      });
    }
  }
}
