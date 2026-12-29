package app.crm.rebate.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-deal-conflict#1 同一 deal 号比哪几项（纯函数）：登录号、时间（到秒）、类型、成交量各自不同都报；都相同回空 */
class DealConflictDiffersTest {
  static final LocalDateTime T = LocalDateTime.parse("2027-01-04T12:00:00");

  @Test
  @DisplayName("四项逐个不同、全不同、都相同；时间比到秒（毫秒差不算）")
  void differs() {
    assertThat(CommissionCalcService.differs(1, T, 1, 100, 1, T, 1, 100)).isEmpty();
    assertThat(CommissionCalcService.differs(1, T.withNano(500_000_000), 1, 100, 1, T, 1, 100)).as("同一秒").isEmpty();
    assertThat(CommissionCalcService.differs(2, T, 1, 100, 1, T, 1, 100)).isEqualTo("登录号");
    assertThat(CommissionCalcService.differs(1, T.plusSeconds(1), 1, 100, 1, T, 1, 100)).isEqualTo("时间");
    assertThat(CommissionCalcService.differs(1, T, 0, 100, 1, T, 1, 100)).isEqualTo("类型");
    assertThat(CommissionCalcService.differs(1, T, 1, 101, 1, T, 1, 100)).isEqualTo("成交量");
    assertThat(CommissionCalcService.differs(2, T.plusSeconds(1), 0, 101, 1, T, 1, 100)).isEqualTo("登录号、时间、类型、成交量");
  }
}
