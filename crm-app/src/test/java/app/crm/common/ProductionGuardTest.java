package app.crm.common;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.guard.ProductionGuard;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** 生产防误用（技术方案 1.3、12.4）：默认按生产检查；生产下开假支付、假邮件、指向模拟器、带测试管理员令牌 → 拒绝启动。 */
class ProductionGuardTest {

  static MockEnvironment real(String... profiles) {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles(profiles);
    env.setProperty("crm.payment.mode", "topup");
    env.setProperty("crm.mail.mode", "smtp");
    env.setProperty("crm.gateway.url", "http://mt-gateway:8090");
    return env;
  }

  @Test
  void 真实配置可以启动_带不带prod都一样() {
    assertThat(ProductionGuard.problems(real("prod"))).isEmpty();
    assertThat(ProductionGuard.problems(real())).isEmpty();
  }

  @Test
  void 每一种误用都拦_逐条看原因() {
    var env = real("prod", "e2e");
    env.setProperty("crm.payment.mode", "fake");
    env.setProperty("crm.mail.mode", "fake");
    env.setProperty("crm.gateway.url", "http://mt5-sim:8095");
    env.setProperty("crm.e2e.admin-token-sha256", "abc");
    assertThat(ProductionGuard.problems(env)).satisfiesExactly(
        p -> assertThat(p).contains("prod 不能和 dev、test、e2e、staging"),
        p -> assertThat(p).contains("支付模式必须是 topup").contains("\"fake\""),
        p -> assertThat(p).contains("邮件模式必须是 smtp").contains("\"fake\""),
        p -> assertThat(p).contains("mt-gateway 地址指向了 MT5 模拟器"),
        p -> assertThat(p).contains("测试管理员令牌"));
  }

  @Test
  void 忘了设profile_也按生产查() {
    var env = real();
    env.setProperty("crm.payment.mode", "fake");
    assertThat(ProductionGuard.isProduction(env)).isTrue();
    assertThat(ProductionGuard.problems(env)).singleElement().asString().contains("支付模式必须是 topup");
  }

  @Test
  void 白名单_写错大小写空格以外的任何值都拦() {
    for (String v : new String[] {"FAKE", " fake ", "mock", "", "topup2", "sandbox"}) {
      var env = real();
      env.setProperty("crm.mail.mode", v);
      assertThat(ProductionGuard.problems(env)).as(v).singleElement().asString().contains("邮件模式必须是 smtp");
    }
    var ok = real();
    ok.setProperty("crm.payment.mode", " TopUP ");
    assertThat(ProductionGuard.problems(ok)).isEmpty();
  }

  @Test
  void 显式带测试类profile才不管() {
    for (String p : new String[] {"dev", "test", "e2e", "staging"}) {
      var env = real(p);
      env.setProperty("crm.payment.mode", "fake");
      assertThat(ProductionGuard.problems(env)).as(p).isEmpty();
    }
  }
}
