package app.crm.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** mt-gateway 启动入口。 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class GatewayApplication {
  public static void main(String[] args) {
    // 先于任何域名解析：DNS 缓存改短（crm-gateway-reconnect#1，见 GatewayDns）
    GatewayDns.apply();
    // 先于任何 HttpClient 请求：JDK 不许自己重发（资金命令只发一次，crm-gateway-fund-replay#1，见 NoAutoResend）
    NoAutoResend.apply();
    SpringApplication.run(GatewayApplication.class, args);
  }
}
