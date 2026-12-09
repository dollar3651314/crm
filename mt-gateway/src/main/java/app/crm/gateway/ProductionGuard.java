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
 * 生产防误用（技术方案 1.3）：带 {@code prod} profile 时，MT5 地址指向模拟器（主机名含 mt5-sim，或本机 8095 端口）就在启动时拒绝；
 * 运行中再由 {@link Mt5Client} 按响应头 X-Mt5-Sim 拦一道（地址改成 IP 也能认出来）。
 */
@Component
public class ProductionGuard implements BeanFactoryPostProcessor, EnvironmentAware {
  private Environment env;

  @Override
  public void setEnvironment(Environment environment) {
    this.env = environment;
  }

  public static boolean isProd(Environment env) {
    return env.acceptsProfiles(Profiles.of("prod"));
  }

  public static List<String> problems(Environment env) {
    List<String> out = new ArrayList<>();
    if (!isProd(env)) return out;
    if (env.acceptsProfiles(Profiles.of("dev | test | e2e | staging"))) out.add("prod 不能和 dev、test、e2e、staging profile 同时使用");
    String url = env.getProperty("mt-gateway.mt5-url", "").toLowerCase();
    if (url.contains("mt5-sim") || url.matches("https?://(127\\.0\\.0\\.1|localhost):8095.*")) out.add("生产的 MT5 地址指向了模拟器：" + url);
    if (url.isBlank()) out.add("生产没有配置 MT5 地址");
    return out;
  }

  @Override
  public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    List<String> p = problems(env);
    if (!p.isEmpty()) throw new IllegalStateException("拒绝以生产配置启动：" + String.join("；", p));
  }
}
