package app.crm.gateway;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** 组装 {@link Mt5Client}：生产时拒绝模拟器的响应。 */
@Configuration
public class GatewayConfig {
  @Bean
  Mt5Client mt5Client(GatewayProperties props, GatewayLimits limits, Environment env) {
    return new Mt5Client(props, limits, ProductionGuard.isProduction(env));
  }
}
