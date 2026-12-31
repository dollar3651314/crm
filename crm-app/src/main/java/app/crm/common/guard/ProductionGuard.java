package app.crm.common.guard;

import app.crm.common.crypto.DocCrypto;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;

/**
 * 生产防误用（技术方案 1.3、12.4；照 Trading 的 E2eGuard）。<b>默认按生产对待</b>：只有显式带了 {@code dev}、{@code test}、{@code e2e}、{@code staging}
 * 其中一个 profile 才算非生产；忘了设 profile、或者只带 {@code prod}，都按生产检查。生产下面任何一条成立，就在连数据库之前拒绝启动：
 * <ul>
 *   <li>支付模式不是 {@code topup}、邮件模式不是 {@code smtp}（白名单：只认真的那一种，写错、写成 fake / mock / 空都拦）；</li>
 *   <li>mt-gateway 地址指向模拟器（主机名含 {@code mt5-sim}）——crm-app 不直接连 MT5，真正的 MT5 地址只在 mt-gateway，那边另有一道检查；</li>
 *   <li>TopUP 地址（{@code crm.payment.topup.url}）指向 mt5-sim 里的 TopUP 模拟器（crm-demo-env#1）；</li>
 *   <li>配置了测试管理员令牌（{@code crm.e2e.admin-token-sha256}，只给测试环境的 staging-e2e 用）；</li>
 *   <li>{@code prod} 和非生产 profile 同时带；</li>
 *   <li>员工 2FA 的加密密钥（{@code CRM_TOTP_KEY}）没填，或者不是 32 字节的 Base64（第 1 批 B，开发计划 07 第 1 节；仓库里没有这个值）；</li>
 *   <li>安全类提醒收件人（{@code SECURITY_ALERT_EMAILS}）没填，或者一个像样的邮箱地址都没有（PR #8 运维安全 🟡4：没填时 2FA 被重置等提醒一封都发不出去）；</li>
 *   <li>后台会话 Cookie 不带 Secure；邮件服务器指向 mt5-sim 里的 SMTP 模拟；</li>
 *   <li>客户端 IP 的两项没配（PR #8 运维安全复审 🟡2）：{@code crm.net.trusted-proxies}（web 的固定地址）为空 → 所有人都是 web 的地址，白名单和按 IP 限次失效；
 *       {@code crm.net.unreliable-client-ips}（网桥网关）为空 → "取不到真实 IP"的判断悄悄失效；</li>
 *   <li>后台地址 {@code crm.admin.public-url}（{@code CRM_ADMIN_URL}，邀请邮件里的链接）没填或不是 https；</li>
 *   <li>注册了只给测试环境的 Bean（类上有 {@link NonProductionOnly}，例如测试审批类型的处理器；第 1 批 D2，本来靠 {@code @Profile} 不注册，这是第二道）。</li>
 * </ul>
 * <p><b>演练模式</b>（第 7 批 B7-6，{@link #VERIFY} profile，{@code crm restore --verify-only} 起的 crm-app：TopUP、MT5 网关、邮件只记录、不发出）：
 * 只许和非生产 profile 一起用（演练机按测试配置起，技术方案 13.6"不是生产配置"）。带了 {@code verify} 却按生产判（没带非生产 profile，或同时带了 {@code prod}）→ 拒绝启动；
 * 这一条在非生产时也查（别处的非生产直接放行）。
 * <p><b>能被怎么骗</b>（只靠代码审查，PR #17 测试审查 🟢5）：只给测试环境的 Bean 这一条按 Bean 定义的类名（{@code getBeanClassName}）认——
 * <ul>
 *   <li>{@code @Bean} 工厂方法注册的 Bean：定义上的类名是空的，直接跳过，认不出；</li>
 *   <li>子类：{@link NonProductionOnly} 没有 {@code @Inherited}，继承带注解的类、自己不带注解的子类认不出；</li>
 *   <li>代理、{@code FactoryBean} 造出来的 Bean：看的是定义上的类，不是最后的实例。</li>
 * </ul>
 * 测试审批类型的处理器另外有 {@code @Profile}（生产不注册）、{@code ApprovalCenter} 在生产拒建、在生产当这个类型不存在，三道都有测试守着。
 */
@Component
public class ProductionGuard implements BeanFactoryPostProcessor, EnvironmentAware {
  public static final String NON_PROD = "dev | test | e2e | staging";
  /** 演练模式（只校验、不外发）的 profile 名（第 7 批 B7-6） */
  public static final String VERIFY = "verify";
  static final Set<String> REAL_PAYMENT = Set.of("topup");
  static final Set<String> REAL_MAIL = Set.of("smtp");
  static final Pattern EMAIL = Pattern.compile("[^@\\s,;，]+@[^@\\s,;，]+\\.[^@\\s,;，]+");
  private Environment env;

  @Override
  public void setEnvironment(Environment environment) {
    this.env = environment;
  }

  /** 显式带了非生产 profile 才是 false；其余（没设 profile、只带 prod）一律当生产。 */
  public static boolean isProduction(Environment env) {
    return !env.acceptsProfiles(Profiles.of(NON_PROD));
  }

  /** 不满足的条件（空表示可以启动）。 */
  public static List<String> problems(Environment env) {
    List<String> out = new ArrayList<>();
    boolean nonProd = env.acceptsProfiles(Profiles.of(NON_PROD));
    // B7-6：演练模式只许在非生产配置（生产配置 + verify → 拒绝启动；prod 和非生产一起带也算生产）
    if (env.acceptsProfiles(Profiles.of(VERIFY)) && (!nonProd || env.acceptsProfiles(Profiles.of("prod")))) {
      out.add("演练模式（verify profile：外部只记录、不发出）不能用生产配置启动；只在演练机 / 测试环境和 dev、test、e2e、staging 之一一起用（crm restore --verify-only）");
    }
    if (nonProd && env.acceptsProfiles(Profiles.of("prod"))) {
      out.add("prod 不能和 dev、test、e2e、staging profile 同时使用");
    } else if (nonProd) {
      return out;
    }
    String pay = env.getProperty("crm.payment.mode", "").trim().toLowerCase();
    if (!REAL_PAYMENT.contains(pay)) out.add("生产的支付模式必须是 topup，现在是\"" + pay + "\"（假支付 fake 只许在测试环境）");
    String mail = env.getProperty("crm.mail.mode", "").trim().toLowerCase();
    if (!REAL_MAIL.contains(mail)) out.add("生产的邮件模式必须是 smtp，现在是\"" + mail + "\"（假邮件 fake 只许在测试环境）");
    if (env.getProperty("crm.gateway.url", "").toLowerCase().contains("mt5-sim")) out.add("生产的 mt-gateway 地址指向了 MT5 模拟器");
    // crm-demo-env#1：测试环境的 TopUP 模拟器在 mt5-sim 里（http://mt5-sim:8096），生产的 TopUP 地址不许指向它
    if (env.getProperty("crm.payment.topup.url", "").toLowerCase().contains("mt5-sim")) out.add("生产的 TopUP 地址指向了 mt5-sim 里的 TopUP 模拟器");
    if (!env.getProperty("crm.e2e.admin-token-sha256", "").isBlank()) out.add("生产配置了测试管理员令牌（crm.e2e.admin-token-sha256）");
    String totp = env.getProperty("crm.admin.totp-key", "").strip();
    if (totp.isEmpty()) out.add("缺变量 CRM_TOTP_KEY（员工 2FA 密钥的加密密钥）");
    else if (base64Length(totp) != 32) out.add("CRM_TOTP_KEY 要是 32 字节的 Base64（openssl rand -base64 32）");
    String alerts = env.getProperty("crm.security-alert-emails", "");
    if (Arrays.stream(alerts.split("[,，;\\s]+")).noneMatch(a -> EMAIL.matcher(a.strip()).matches())) {
      out.add("缺变量 SECURITY_ALERT_EMAILS（安全类提醒收件人，至少一个邮箱地址）");
    }
    if (!"true".equalsIgnoreCase(env.getProperty("crm.admin.cookie-secure", "true").strip())) out.add("生产的后台会话 Cookie 必须带 Secure（crm.admin.cookie-secure=true）");
    if (env.getProperty("spring.mail.host", "").toLowerCase().contains("mt5-sim")) out.add("生产的邮件服务器指向了 mt5-sim 里的 SMTP 模拟");
    if (env.getProperty("crm.net.trusted-proxies", "").isBlank()) out.add("缺变量 CRM_TRUSTED_PROXIES（web 容器的固定地址；不填时客户端 IP 全是 web 的地址）");
    if (env.getProperty("crm.net.unreliable-client-ips", "").isBlank()) out.add("缺变量 CRM_UNRELIABLE_CLIENT_IPS（Docker 网桥网关地址；不填时认不出\"取不到真实 IP\"）");
    if (!env.getProperty("crm.admin.public-url", "").strip().toLowerCase().startsWith("https://")) out.add("CRM_ADMIN_URL（后台地址，邀请链接用）要填 https:// 开头的地址");
    // 证件加密（PR-③ 返工 🔴3）：统一在这里检查，Bean 里不再自查。DocCrypto.problems 只写变量名、不写值。
    out.addAll(DocCrypto.problems(env.getProperty("crm.doc.keys", ""), intOf(env.getProperty("crm.doc.current-key", "0")), env.getProperty("crm.doc.hmac-key", "")));
    // 门户会话 Cookie（PR-③ 返工 🟡2）：客户登录 Cookie 也必须带 Secure
    if (!"true".equalsIgnoreCase(env.getProperty("crm.portal.cookie-secure", "true").strip())) out.add("生产的门户会话 Cookie 必须带 Secure（crm.portal.cookie-secure=true）");
    // 不接受的国家 / 地区（Amos 裁决 3）：默认留空，生产必须填
    // crm-a-batch#1#2（Amos 2026-12-31 定：所有国家都能注册）：明确写 NONE = 不排除任何国家；留空仍按"忘了填"拒绝；NONE 不能和国家混写
    String countries = env.getProperty("crm.registration.excluded-countries", "");
    if (countries.isBlank()) out.add("缺变量 CRM_EXCLUDED_COUNTRIES（不接受的国家 / 地区清单，生产必须填；所有国家都接受就明确写 NONE）");
    else if (!countries.strip().equalsIgnoreCase("NONE") && Arrays.stream(countries.split("[,;\\s]+")).anyMatch(c -> c.strip().equalsIgnoreCase("NONE")))
      out.add("CRM_EXCLUDED_COUNTRIES 里 NONE 只能单独写（表示不排除任何国家），不能和国家代码混写");
    return out;
  }

  private static int intOf(String v) {
    try {
      return Integer.parseInt(v.strip());
    } catch (RuntimeException e) {
      return 0;
    }
  }

  private static int base64Length(String v) {
    try {
      return Base64.getDecoder().decode(v).length;
    } catch (IllegalArgumentException e) {
      return -1;
    }
  }

  /** 生产里注册了的只给测试环境的 Bean（类上有 {@link NonProductionOnly}）：每个一条 */
  public static List<String> testOnlyBeans(ConfigurableListableBeanFactory beanFactory) {
    List<String> out = new ArrayList<>();
    for (String name : beanFactory.getBeanDefinitionNames()) {
      String cls = beanFactory.getBeanDefinition(name).getBeanClassName();
      if (cls == null) continue;
      try {
        Class<?> c = ClassUtils.forName(cls, beanFactory.getBeanClassLoader());
        if (c.isAnnotationPresent(NonProductionOnly.class)) out.add("生产里注册了只给测试环境的 Bean：" + c.getSimpleName() + "（检查 SPRING_PROFILES_ACTIVE 和这个类上的 @Profile）");
      } catch (ClassNotFoundException | LinkageError e) {
        // 认不出的类不是我们的，跳过
      }
    }
    return out;
  }

  @Override
  public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    List<String> p = new ArrayList<>(problems(env));
    if (isProduction(env)) p.addAll(testOnlyBeans(beanFactory));
    if (!p.isEmpty()) throw new IllegalStateException("拒绝以生产配置启动：" + String.join("；", p));
  }
}
