package app.crm.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 会话探活（技术方案 4.1）：每 60 秒用 {@code test/access} 探一次；失败就把会话标成不可用，下一次调用重新握手。
 * 会话不可用时（刚启动、上次断开）也探：{@link Mt5Client#execute} 先握手再发 {@code test/access}，这样 {@code /internal/status} 的
 * {@code connected} 能反映 MT5 真实连没连上——crm-app 据此在门户显示"开户暂停中"（R-03-03、AC-03-06，第 2 批开户缺口）。
 * 以前不可用时跳过探活，没有业务调用就一直是"断开"。
 *
 * <p>MT5 重启后的恢复不靠探活：业务调用第一次遇到连接层出错就当场作废会话和连接、下一次重新连接握手（{@link Mt5Client}）。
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
    Mt5Client.Result r = client.execute("test/access", java.util.Map.of());
    if (r.outcome() != Outcomes.Outcome.DONE) {
      // 探不通就标成断开，/internal/status 回 connected=false，下一次探活或调用重新握手。连接层出错时 execute 自己已经作废会话和连接
      // （crm-gateway-reconnect#1），这里管的是读超时、HTTP 非 200 这类 execute 不作废会话的情况
      client.markLost();
      log.warn("MT5 会话探活失败：{} {}", r.outcome(), r.retcode());
    }
  }
}
