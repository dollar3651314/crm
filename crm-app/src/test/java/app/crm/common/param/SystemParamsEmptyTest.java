package app.crm.common.param;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * crm-sysparam-fix#1 第 2 项：不接受的国家能不能设成空，和 .env 的要求一致（ProductionGuard：生产必须填 CRM_EXCLUDED_COUNTRIES）。
 * 非生产 profile 允许空；生产（没带非生产 profile、或只带 prod）拒绝，二次确认也没用。
 */
class SystemParamsEmptyTest {
  static SystemParams withProfiles(String... profiles) {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles(profiles);
    return new SystemParams(null, null, null, "US", 30, false, env);
  }

  @Test
  @DisplayName("按 profile 判：dev / test / e2e / staging 允许空；prod、没带 profile 不允许")
  void 按profile() {
    for (String p : new String[] {"dev", "test", "e2e", "staging"}) assertThat(withProfiles(p).allowEmptyCountries()).as(p).isTrue();
    assertThat(withProfiles("prod").allowEmptyCountries()).isFalse();
    assertThat(withProfiles().allowEmptyCountries()).isFalse();
  }

  @Test
  @DisplayName("生产把清单设成空：带了二次确认也 400 PARAM_INVALID（EMPTY_IN_PRODUCTION），不进事务")
  void 生产拒空() {
    SystemParams prod = withProfiles("prod");
    for (String v : new String[] {"", " , ; ", null}) {
      assertThatThrownBy(() -> prod.update(SystemParams.EXCLUDED_COUNTRIES, v, "清空", 0, true, 1, "超管", "203.0.113.9", null))
          .isInstanceOfSatisfying(BizException.class, e -> {
            assertThat(e.code()).isEqualTo("PARAM_INVALID");
            assertThat(e.extra()).containsEntry("reason", SystemParams.EMPTY_IN_PRODUCTION);
            assertThat(e.getMessage()).contains("生产").contains("CRM_EXCLUDED_COUNTRIES");
          });
    }
  }
}
