package app.crm.common.guard;

import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * 生产防误用（技术方案 1.3、12.4；照 Trading 的 E2eGuard）：带 {@code prod} profile 启动时，下面任何一条成立就在连数据库之前拒绝启动：
 * <ul>
 *   <li>启用了假支付（{@code crm.payment.mode=fake}）或假邮件（{@code crm.mail.mode=fake}）；</li>
 *   <li>mt-gateway 地址指向模拟器（主机名含 {@code mt5-sim}）——crm-app 不直接连 MT5，真正的 MT5 地址只在 mt-gateway，那边另有一道检查；</li>
 *   <li>配置了测试管理员令牌（{@code crm.e2e.admin-token-sha256}，只给测试环境的 staging-e2e 用）；</li>
 *   <li>同时带了 {@code dev}、{@code test}、{@code e2e}、{@code staging} profile。</li>
 * </ul>
 * 不带 prod 时什么都不做（开发、CI、测试环境用假的外部服务是正常的）。
 */
@Component
public class ProductionGuard implements BeanFactoryPostProcessor, EnvironmentAware {
  public static final String PROFILE = "prod";
  private Environment env;

  @Override
  public void setEnvironment(Environment environment) {
    this.env = environment;
  }

  /** 不满足的条件（空表示可以启动）。 */
  public static List<String> problems(Environment env) {
    List<String> out = new ArrayList<>();
    if (!env.acceptsProfiles(Profiles.of(PROFILE))) return out;
    if (env.acceptsProfiles(Profiles.of("dev | test | e2e | staging"))) out.add("prod 不能和 dev、test、e2e、staging profile 同时使用");
    if ("fake".equalsIgnoreCase(env.getProperty("crm.payment.mode", ""))) out.add("生产启用了假支付（crm.payment.mode=fake）");
    if ("fake".equalsIgnoreCase(env.getProperty("crm.mail.mode", ""))) out.add("生产启用了假邮件（crm.mail.mode=fake）");
    if (env.getProperty("crm.gateway.url", "").toLowerCase().contains("mt5-sim")) out.add("生产的 mt-gateway 地址指向了 MT5 模拟器");
    if (!env.getProperty("crm.e2e.admin-token-sha256", "").isBlank()) out.add("生产配置了测试管理员令牌（crm.e2e.admin-token-sha256）");
    return out;
  }

  @Override
  public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    List<String> p = problems(env);
    if (!p.isEmpty()) throw new IllegalStateException("拒绝以生产配置启动：" + String.join("；", p));
  }
}
