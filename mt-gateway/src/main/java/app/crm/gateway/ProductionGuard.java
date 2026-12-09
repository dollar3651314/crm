package app.crm.gateway;

import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * 生产防误用（技术方案 1.3）。<b>默认按生产对待</b>：只有显式带 {@code dev}、{@code test}、{@code e2e}、{@code staging} 之一才算非生产。生产下：
 * MT5 地址为空或指向模拟器（主机名含 mt5-sim，或本机 8095 端口）、MT5 Manager 登录名或密码为空，就在启动时拒绝（只看是否为空，不读不打印值）；
 * 运行中再由 {@link Mt5Client} 按响应头 X-Mt5-Sim 拦一道（地址改成 IP 也能认出来）。
 */
@Component
public class ProductionGuard implements BeanFactoryPostProcessor, EnvironmentAware {
  public static final String NON_PROD = "dev | test | e2e | staging";
  private Environment env;

  @Override
  public void setEnvironment(Environment environment) {
    this.env = environment;
  }

  /** 显式带了非生产 profile 才是 false；没设 profile、只带 prod 都当生产。 */
  public static boolean isProduction(Environment env) {
    return !env.acceptsProfiles(Profiles.of(NON_PROD));
  }

  public static List<String> problems(Environment env) {
    List<String> out = new ArrayList<>();
    boolean nonProd = env.acceptsProfiles(Profiles.of(NON_PROD));
    if (nonProd && env.acceptsProfiles(Profiles.of("prod"))) {
      out.add("prod 不能和 dev、test、e2e、staging profile 同时使用");
    } else if (nonProd) {
      return out;
    }
    String url = env.getProperty("mt-gateway.mt5-url", "").trim().toLowerCase();
    if (url.isBlank()) out.add("生产没有配置 MT5 地址");
    else if (url.contains("mt5-sim") || url.matches("https?://(127\\.0\\.0\\.1|localhost):8095.*")) out.add("生产的 MT5 地址指向了模拟器：" + url);
    if (env.getProperty("mt-gateway.manager-login", "").isBlank()) out.add("生产没有配置 MT5 Manager 登录名（MT5_MANAGER_LOGIN）");
    if (env.getProperty("mt-gateway.manager-password", "").isBlank()) out.add("生产没有配置 MT5 Manager 密码（MT5_MANAGER_PASSWORD）");
    return out;
  }

  @Override
  public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    List<String> p = problems(env);
    if (!p.isEmpty()) throw new IllegalStateException("拒绝以生产配置启动：" + String.join("；", p));
  }
}
