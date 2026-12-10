package app.crm.common;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.guard.ProductionGuard;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** 生产防误用（技术方案 1.3、12.4）：默认按生产检查；生产下开假支付、假邮件、指向模拟器、带测试管理员令牌 → 拒绝启动。 */
class ProductionGuardTest {

  /** 测试里的假密钥写明文再转 Base64（仓库里不放像密钥的串） */
  static String b64(String plain) {
    return java.util.Base64.getEncoder().encodeToString(plain.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
  }

  static MockEnvironment real(String... profiles) {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles(profiles);
    env.setProperty("crm.payment.mode", "topup");
    env.setProperty("crm.mail.mode", "smtp");
    env.setProperty("crm.gateway.url", "http://mt-gateway:8090");
    env.setProperty("crm.admin.totp-key", b64("real-key-value-for-unit-tests!!!"));
    env.setProperty("crm.security-alert-emails", "sec@example.com");
    env.setProperty("crm.net.trusted-proxies", "172.31.250.10");
    env.setProperty("crm.net.unreliable-client-ips", "172.31.250.1");
    env.setProperty("crm.admin.public-url", "https://crm.example.com");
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
    env.setProperty("crm.admin.totp-key", b64("only-16-bytes!!!"));
    env.setProperty("crm.security-alert-emails", "nobody");
    env.setProperty("crm.admin.cookie-secure", "false");
    env.setProperty("spring.mail.host", "mt5-sim");
    env.setProperty("crm.net.trusted-proxies", "");
    env.setProperty("crm.net.unreliable-client-ips", " ");
    env.setProperty("crm.admin.public-url", "http://crm.example.com");
    assertThat(ProductionGuard.problems(env)).satisfiesExactly(
        p -> assertThat(p).contains("prod 不能和 dev、test、e2e、staging"),
        p -> assertThat(p).contains("支付模式必须是 topup").contains("\"fake\""),
        p -> assertThat(p).contains("邮件模式必须是 smtp").contains("\"fake\""),
        p -> assertThat(p).contains("mt-gateway 地址指向了 MT5 模拟器"),
        p -> assertThat(p).contains("测试管理员令牌"),
        p -> assertThat(p).contains("CRM_TOTP_KEY 要是 32 字节"),
        p -> assertThat(p).contains("SECURITY_ALERT_EMAILS"),
        p -> assertThat(p).contains("Cookie 必须带 Secure"),
        p -> assertThat(p).contains("SMTP 模拟"),
        p -> assertThat(p).contains("CRM_TRUSTED_PROXIES"),
        p -> assertThat(p).contains("CRM_UNRELIABLE_CLIENT_IPS"),
        p -> assertThat(p).contains("CRM_ADMIN_URL").contains("https://"));
  }

  @Test
  void 生产没配客户端IP的两项或后台地址_逐项拒绝() {
    for (String k : new String[] {"crm.net.trusted-proxies", "crm.net.unreliable-client-ips", "crm.admin.public-url"}) {
      var env = real("prod");
      env.setProperty(k, "");
      assertThat(ProductionGuard.problems(env)).as(k).hasSize(1);
    }
  }

  @Test
  void 生产没填2FA加密密钥_拒绝启动_只写变量名() {
    var env = real("prod");
    env.setProperty("crm.admin.totp-key", "");
    assertThat(ProductionGuard.problems(env)).containsExactly("缺变量 CRM_TOTP_KEY（员工 2FA 密钥的加密密钥）");
  }

  @Test
  void 生产没填安全提醒收件人_拒绝启动() {
    for (String v : new String[] {"", " , ", "security-alert", "a@b"}) {
      var env = real("prod");
      env.setProperty("crm.security-alert-emails", v);
      assertThat(ProductionGuard.problems(env)).as(v).containsExactly("缺变量 SECURITY_ALERT_EMAILS（安全类提醒收件人，至少一个邮箱地址）");
    }
    var ok = real("prod");
    ok.setProperty("crm.security-alert-emails", "bad, sec@example.com");
    assertThat(ProductionGuard.problems(ok)).isEmpty();
  }

  @Test
  void 生产的2FA加密密钥不是32字节的Base64_拒绝启动() {
    for (String v : new String[] {"not base64!!", b64("short"), b64("this-is-33-bytes-long-key-value!!")}) {
      var env = real("prod");
      env.setProperty("crm.admin.totp-key", v);
      assertThat(ProductionGuard.problems(env)).as(v).containsExactly("CRM_TOTP_KEY 要是 32 字节的 Base64（openssl rand -base64 32）");
    }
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

  /** 第 1 批 D2：带 @NonProductionOnly 的 Bean（测试审批类型处理器）被注册进生产 → 拒绝启动；测试环境照常 */
  @Test
  void 生产里注册了只给测试环境的Bean就拒绝启动() {
    var bf = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    bf.registerBeanDefinition("testApprovalHandler", new org.springframework.beans.factory.support.RootBeanDefinition(app.crm.approval.internal.TestApprovalHandler.class));
    bf.registerBeanDefinition("plain", new org.springframework.beans.factory.support.RootBeanDefinition(String.class));
    assertThat(ProductionGuard.testOnlyBeans(bf)).containsExactly("生产里注册了只给测试环境的 Bean：TestApprovalHandler（检查 SPRING_PROFILES_ACTIVE 和这个类上的 @Profile）");
    ProductionGuard prod = new ProductionGuard();
    prod.setEnvironment(real("prod"));
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> prod.postProcessBeanFactory(bf)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("TestApprovalHandler");
    ProductionGuard test = new ProductionGuard();
    test.setEnvironment(real("test"));
    test.postProcessBeanFactory(bf);
    var clean = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    clean.registerBeanDefinition("plain", new org.springframework.beans.factory.support.RootBeanDefinition(String.class));
    prod.postProcessBeanFactory(clean);
  }
}
