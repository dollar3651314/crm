package app.crm.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 会话探活（技术方案 4.1）：每 60 秒用 {@code test/access} 探一次；失败就把会话标成不可用，下一次调用重新握手。
 *
 * <p>探活本身走限速、算同步类，不抢资金类的名额。日志只记成功/失败和命令名。
 */
@Component
public class SessionProbe {
  private static final Logger log = LoggerFactory.getLogger(SessionProbe.class);
  private final Mt5Client client;

  SessionProbe(Mt5Client client) {
    this.client = client;
  }

  @Scheduled(fixedDelayString = "${mt-gateway.limits.probe-interval:60s}")
  public void probe() {
    if (!client.sessionReady()) return;
    Mt5Client.Result r = client.execute("test/access", java.util.Map.of());
    if (r.outcome() != Outcomes.Outcome.DONE) log.warn("MT5 会话探活失败：{} {}", r.outcome(), r.retcode());
  }
}
