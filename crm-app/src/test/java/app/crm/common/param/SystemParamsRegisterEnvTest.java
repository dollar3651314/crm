package app.crm.common.param;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-a-batch#1#9（#304 审查 🟡1）：注册按地址上限的 .env 值（后台没设过时用、第一次启动导入）写错拒绝启动；后台没有行时读 .env 的值 */
class SystemParamsRegisterEnvTest {
  @Test
  @DisplayName(".env 写成 0、负数、每小时大于每天、超范围：构造就抛错（crm-app 起不来），错误里写明变量名")
  void 写错拒绝启动() {
    for (int[] bad : new int[][] {{0, 30}, {-1, 30}, {31, 30}, {10_001, 20_000}, {10, 100_001}}) {
      assertThatThrownBy(() -> new SystemParams(null, null, null, "", 30, bad[0], bad[1], false, true)).as(bad[0] + " / " + bad[1])
          .isInstanceOf(IllegalStateException.class).hasMessageContaining("CRM_REGISTER_IP_PER_HOUR").hasMessageContaining("CRM_REGISTER_IP_PER_DAY");
    }
    assertThatCode(() -> new SystemParams(null, null, null, "", 30, 1, 1, false, true)).doesNotThrowAnyException();
    assertThatCode(() -> new SystemParams(null, null, null, "", 30, 10_000, 100_000, false, true)).doesNotThrowAnyException();
  }

  @Test
  @DisplayName("后台没有行：读 .env 的值，来源 ENV；单元用例的老构造默认 30 / 200（crm-a-batch#1#12 生产默认）")
  void 没有行读env() {
    SystemParams p = new SystemParams(null, null, null, "", 30, 25, 80, false, true);
    assertThat(p.registerIpPerHour()).isEqualTo(25);
    assertThat(p.registerIpPerDay()).isEqualTo(80);
    assertThat(p.list().stream().filter(i -> i.key().equals(SystemParams.REGISTER_IP_PER_HOUR)).findFirst().orElseThrow().source()).isEqualTo(SystemParams.Source.ENV);
    SystemParams d = SystemParams.fixed("", 30);
    assertThat(d.registerIpPerHour()).isEqualTo(30);
    assertThat(d.registerIpPerDay()).isEqualTo(200);
    assertThat(SystemParams.DEFAULT_REGISTER_PER_HOUR).isEqualTo(30);
    assertThat(SystemParams.DEFAULT_REGISTER_PER_DAY).isEqualTo(200);
  }
}
