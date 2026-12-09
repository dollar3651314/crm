package app.crm.common;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.guard.ProductionGuard;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** 生产防误用（技术方案 1.3、12.4）：生产配置下开假支付、假邮件、指向模拟器、带测试管理员令牌 → 拒绝启动。 */
class ProductionGuardTest {

  static MockEnvironment prod() {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles("prod");
    env.setProperty("crm.payment.mode", "topup");
    env.setProperty("crm.mail.mode", "smtp");
    env.setProperty("crm.gateway.url", "http://mt-gateway:8090");
    return env;
  }

  @Test
  void 真实配置可以启动() {
    assertThat(ProductionGuard.problems(prod())).isEmpty();
  }

  @Test
  void 每一种误用都拦() {
    var env = prod();
    env.setProperty("crm.payment.mode", "fake");
    env.setProperty("crm.mail.mode", "fake");
    env.setProperty("crm.gateway.url", "http://mt5-sim:8095");
    env.setProperty("crm.e2e.admin-token-sha256", "abc");
    env.setActiveProfiles("prod", "e2e");
    assertThat(ProductionGuard.problems(env)).hasSize(5);
  }

  @Test
  void 不是生产不管() {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles("test");
    env.setProperty("crm.payment.mode", "fake");
    assertThat(ProductionGuard.problems(env)).isEmpty();
  }
}
