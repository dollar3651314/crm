package app.crm.common;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.guard.ProductionGuard;
import org.junit.jupiter.api.DisplayName;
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
    // 真格式的证件密钥（各 32 字节，和仓库里的测试假值不同）；这不算放宽，只是把生产配置补全（PR-③ 返工 🔴3）
    env.setProperty("crm.doc.keys", "v1:" + b64("doc-key-one-for-unit-tests-00001"));
    env.setProperty("crm.doc.current-key", "1");
    env.setProperty("crm.doc.hmac-key", b64("doc-hmac-key-for-unit-tests-0001"));
    env.setProperty("crm.portal.cookie-secure", "true");
    env.setProperty("crm.registration.excluded-countries", "US,KP,IR,SY");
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
    env.setProperty("crm.payment.topup.url", "http://mt5-sim:8096");
    env.setProperty("crm.net.trusted-proxies", "");
    env.setProperty("crm.net.unreliable-client-ips", " ");
    env.setProperty("crm.admin.public-url", "http://crm.example.com");
    assertThat(ProductionGuard.problems(env)).satisfiesExactly(
        p -> assertThat(p).contains("prod 不能和 dev、test、e2e、staging"),
        p -> assertThat(p).contains("支付模式必须是 topup").contains("\"fake\""),
        p -> assertThat(p).contains("邮件模式必须是 smtp").contains("\"fake\""),
        p -> assertThat(p).contains("mt-gateway 地址指向了 MT5 模拟器"),
        p -> assertThat(p).contains("TopUP 地址指向了 mt5-sim 里的 TopUP 模拟器"),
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
  void 生产的TopUP地址指向mt5sim里的模拟器_拒绝启动_测试环境照常() {
    // crm-demo-env#1：测试环境默认连 http://mt5-sim:8096（deploy/compose.yml）；生产不许。大小写、带路径都认
    for (String v : new String[] {"http://mt5-sim:8096", "HTTP://MT5-SIM:8096/", "http://mt5-sim:8096/api/v1"}) {
      var env = real("prod");
      env.setProperty("crm.payment.topup.url", v);
      assertThat(ProductionGuard.problems(env)).as(v).containsExactly("生产的 TopUP 地址指向了 mt5-sim 里的 TopUP 模拟器");
    }
    var ok = real("prod");
    ok.setProperty("crm.payment.topup.url", "https://topup.example.com");
    assertThat(ProductionGuard.problems(ok)).isEmpty();
    var staging = real("staging");
    staging.setProperty("crm.payment.topup.url", "http://mt5-sim:8096");
    assertThat(ProductionGuard.problems(staging)).as("测试环境连模拟器照常启动").isEmpty();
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
  void 生产用了仓库里的测试证件密钥_拒绝启动() {
    var env = real("prod");
    env.setProperty("crm.doc.keys", "v1:" + app.crm.common.crypto.DocCrypto.TEST_KEY_V1);
    assertThat(ProductionGuard.problems(env)).singleElement().asString().contains("CRM_DOC_KEYS 用了仓库里的测试假密钥");
    var hmac = real("prod");
    hmac.setProperty("crm.doc.hmac-key", app.crm.common.crypto.DocCrypto.TEST_HMAC_KEY);
    assertThat(ProductionGuard.problems(hmac)).singleElement().asString().contains("CRM_DOC_HMAC_KEY 用了仓库里的测试假密钥");
  }

  /** 32 个同样的字节 */
  static String repeated(int b) {
    byte[] k = new byte[32];
    java.util.Arrays.fill(k, (byte) b);
    return java.util.Base64.getEncoder().encodeToString(k);
  }

  @Test
  void 生产的证件密钥换个写法也认得出测试假值_低熵密钥也拒() {
    String v1 = app.crm.common.crypto.DocCrypto.TEST_KEY_V1;
    String hm = app.crm.common.crypto.DocCrypto.TEST_HMAC_KEY;
    // 第 2 轮 🟡4 审查用的三种绕法：去掉末尾的 =、换个版本号前缀、全 0；另加同一个字节重复、两个字节来回重复
    String two = java.util.Base64.getEncoder().encodeToString("abababababababababababababababab".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    java.util.Map<String, String> keys = new java.util.LinkedHashMap<>();
    keys.put("v1:" + v1.replace("=", ""), "CRM_DOC_KEYS 用了仓库里的测试假密钥（版本 1");
    keys.put("v2:" + v1, "CRM_DOC_KEYS 用了仓库里的测试假密钥（版本 2");
    keys.put("v1:" + hm, "CRM_DOC_KEYS 用了仓库里的测试假密钥（版本 1");
    keys.put("v1:" + repeated(0), "CRM_DOC_KEYS 太简单（版本 1");
    keys.put("v1:" + repeated(0x5a), "CRM_DOC_KEYS 太简单（版本 1");
    keys.put("v1:" + two, "CRM_DOC_KEYS 太简单（版本 1");
    for (var e : keys.entrySet()) {
      var env = real("prod");
      env.setProperty("crm.doc.keys", e.getKey());
      env.setProperty("crm.doc.current-key", e.getKey().substring(1, 2));
      assertThat(ProductionGuard.problems(env)).as(e.getKey()).singleElement().asString().startsWith(e.getValue());
    }
    java.util.Map<String, String> hmacs = new java.util.LinkedHashMap<>();
    hmacs.put(hm.replace("=", ""), "CRM_DOC_HMAC_KEY 用了仓库里的测试假密钥");
    hmacs.put(v1, "CRM_DOC_HMAC_KEY 用了仓库里的测试假密钥");
    hmacs.put(repeated(0), "CRM_DOC_HMAC_KEY 太简单");
    hmacs.put(two, "CRM_DOC_HMAC_KEY 太简单");
    for (var e : hmacs.entrySet()) {
      var env = real("prod");
      env.setProperty("crm.doc.hmac-key", e.getKey());
      assertThat(ProductionGuard.problems(env)).as(e.getKey()).singleElement().asString().startsWith(e.getValue());
    }
    // 正常随机生成的照样能启动（每次随机，不放常量）
    var ok = real("prod");
    byte[] r = new byte[32];
    new java.security.SecureRandom().nextBytes(r);
    ok.setProperty("crm.doc.keys", "v1:" + java.util.Base64.getEncoder().encodeToString(r));
    new java.security.SecureRandom().nextBytes(r);
    ok.setProperty("crm.doc.hmac-key", java.util.Base64.getEncoder().encodeToString(r));
    assertThat(ProductionGuard.problems(ok)).isEmpty();
  }

  @Test
  void 生产没填证件密钥或门户Cookie不带Secure或没填排除国家_逐项拒绝() {
    var noKeys = real("prod");
    noKeys.setProperty("crm.doc.keys", "");
    assertThat(ProductionGuard.problems(noKeys)).anySatisfy(p -> assertThat(p).contains("缺变量 CRM_DOC_KEYS"));
    var insecure = real("prod");
    insecure.setProperty("crm.portal.cookie-secure", "false");
    assertThat(ProductionGuard.problems(insecure)).singleElement().asString().contains("crm.portal.cookie-secure=true");
    var noCountries = real("prod");
    noCountries.setProperty("crm.registration.excluded-countries", "");
    assertThat(ProductionGuard.problems(noCountries)).singleElement().asString().contains("CRM_EXCLUDED_COUNTRIES");
  }

  @Test
  @DisplayName("crm-a-batch#1#2（Amos 2026-12-31 定：所有国家都能注册）：明确写 NONE 可以启动；留空、只有空白照旧拒绝；NONE 和国家混写拒绝")
  void 不接受的国家_明确写NONE() {
    for (String v : new String[] {"NONE", " none ", "None"}) {
      var env = real("prod");
      env.setProperty("crm.registration.excluded-countries", v);
      assertThat(ProductionGuard.problems(env)).as(v).isEmpty();
    }
    for (String v : new String[] {"", "   "}) {
      var env = real("prod");
      env.setProperty("crm.registration.excluded-countries", v);
      assertThat(ProductionGuard.problems(env)).as("[" + v + "]").singleElement().asString().contains("缺变量 CRM_EXCLUDED_COUNTRIES").contains("NONE");
    }
    for (String v : new String[] {"NONE,US", "us; none"}) {
      var env = real("prod");
      env.setProperty("crm.registration.excluded-countries", v);
      assertThat(ProductionGuard.problems(env)).as(v).singleElement().asString().contains("NONE 只能单独写");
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

  /** 第 7 批 B7-6：演练模式（verify）只许和非生产 profile 一起；生产配置（没带非生产、只带 prod、prod 和非生产一起）+ verify → 拒绝，别的配置再全对也拒 */
  @Test
  @org.junit.jupiter.api.DisplayName("B7-6 生产配置 + verify 模式 → 拒绝启动；verify + staging / test 照常")
  void 生产配置开演练模式_拒绝() {
    String why = "演练模式（verify profile：外部只记录、不发出）不能用生产配置启动";
    assertThat(ProductionGuard.problems(real("verify"))).containsExactly(why + "；只在演练机 / 测试环境和 dev、test、e2e、staging 之一一起用（crm restore --verify-only）");
    assertThat(ProductionGuard.problems(real("prod", "verify"))).singleElement().asString().startsWith(why);
    assertThat(ProductionGuard.problems(real("staging", "prod", "verify"))).anySatisfy(p -> assertThat(p).startsWith(why))
        .anySatisfy(p -> assertThat(p).contains("prod 不能和 dev、test、e2e、staging"));
    for (String p : new String[] {"dev", "test", "e2e", "staging"}) assertThat(ProductionGuard.problems(real(p, "verify"))).as(p).isEmpty();
    // 没带 verify 的生产配置不受影响
    assertThat(ProductionGuard.problems(real("prod"))).isEmpty();
  }

  /** crm-sim-mailbox#1：模拟邮箱页的接口和读假邮箱的客户端都带 @NonProductionOnly——万一 @Profile 被删、生产里注册了，拒绝启动 */
  @Test
  void 模拟邮箱注册进生产_拒绝启动() {
    var bf = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    bf.registerBeanDefinition("a", new org.springframework.beans.factory.support.RootBeanDefinition(classOf("app.crm.admin.auth.SimMailboxController")));
    bf.registerBeanDefinition("b", new org.springframework.beans.factory.support.RootBeanDefinition(classOf("app.crm.admin.auth.SimMailboxClient")));
    assertThat(ProductionGuard.testOnlyBeans(bf)).hasSize(2).anySatisfy(p -> assertThat(p).contains("SimMailboxController"))
        .anySatisfy(p -> assertThat(p).contains("SimMailboxClient"));
    ProductionGuard prod = new ProductionGuard();
    prod.setEnvironment(real("prod"));
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> prod.postProcessBeanFactory(bf)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("SimMailboxController");
    ProductionGuard test = new ProductionGuard();
    test.setEnvironment(real("staging"));
    test.postProcessBeanFactory(bf);
  }

  /** crm-sim-console#1：测试环境页的接口、调模拟器的客户端、查造成交目标的实现都带 @NonProductionOnly——万一 @Profile 被删、生产里注册了，拒绝启动 */
  @Test
  void 测试环境页注册进生产_拒绝启动() {
    var bf = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    String[] names = {"app.crm.admin.auth.SimConsoleController", "app.crm.admin.auth.SimConsoleClient", "app.crm.mtsync.internal.SimTradeTargetsRepo"};
    for (int i = 0; i < names.length; i++) bf.registerBeanDefinition("b" + i, new org.springframework.beans.factory.support.RootBeanDefinition(classOf(names[i])));
    assertThat(ProductionGuard.testOnlyBeans(bf)).hasSize(3).anySatisfy(p -> assertThat(p).contains("SimConsoleController"))
        .anySatisfy(p -> assertThat(p).contains("SimConsoleClient")).anySatisfy(p -> assertThat(p).contains("SimTradeTargetsRepo"));
    for (String profile : new String[] {"prod", ""}) {
      ProductionGuard prod = new ProductionGuard();
      prod.setEnvironment(profile.isEmpty() ? real() : real(profile));
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> prod.postProcessBeanFactory(bf)).isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("SimConsoleController");
    }
    ProductionGuard test = new ProductionGuard();
    test.setEnvironment(real("staging"));
    test.postProcessBeanFactory(bf);
  }

  private static Class<?> classOf(String name) {
    try {
      return Class.forName(name);
    } catch (ClassNotFoundException e) {
      throw new AssertionError(e);
    }
  }

  /** 第 7 批 B7-6：只记录的两个 Bean 都带 @NonProductionOnly——万一 @Profile 被删、生产里注册了，第二道照样拦 */
  @Test
  void 演练模式的只记录Bean注册进生产_拒绝() {
    var bf = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    bf.registerBeanDefinition("a", new org.springframework.beans.factory.support.RootBeanDefinition(app.crm.common.outbound.RecordOnlyOutbound.class));
    bf.registerBeanDefinition("b", new org.springframework.beans.factory.support.RootBeanDefinition(app.crm.common.outbound.RecordOnlyMailSender.class));
    assertThat(ProductionGuard.testOnlyBeans(bf)).hasSize(2).anySatisfy(p -> assertThat(p).contains("RecordOnlyOutbound"))
        .anySatisfy(p -> assertThat(p).contains("RecordOnlyMailSender"));
  }
}
