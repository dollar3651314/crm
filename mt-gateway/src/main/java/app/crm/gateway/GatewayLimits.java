package app.crm.gateway;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 网关自身的保护参数（技术方案 4.1）：对 MT5 的并发上限、每秒上限、三类超时、会话探活间隔。
 *
 * <p>这些值都是【推断】，上线前按真实 MT5 实测再调；放在配置里是为了实测后只改环境变量，不改代码。
 */
@ConfigurationProperties("mt-gateway.limits")
public record GatewayLimits(Integer maxConcurrent, Integer perSecond, Duration connectTimeout, Duration fundReadTimeout,
    Duration queryReadTimeout, Duration batchReadTimeout, java.time.Duration probeInterval) {

  public GatewayLimits {
    if (maxConcurrent == null || maxConcurrent < 1) maxConcurrent = 4;
    if (perSecond == null || perSecond < 1) perSecond = 20;
    if (connectTimeout == null) connectTimeout = Duration.ofSeconds(3);
    if (fundReadTimeout == null) fundReadTimeout = Duration.ofSeconds(10);
    if (queryReadTimeout == null) queryReadTimeout = Duration.ofSeconds(15);
    if (batchReadTimeout == null) batchReadTimeout = Duration.ofSeconds(60);
    if (probeInterval == null) probeInterval = Duration.ofSeconds(60);
  }
}
