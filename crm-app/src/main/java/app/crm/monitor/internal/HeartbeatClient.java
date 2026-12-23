package app.crm.monitor.internal;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 外部心跳的发送（第 6 批 B6-7，N14）：对 {@code crm.monitor.heartbeat-url}（环境变量 {@code CRM_HEARTBEAT_URL}）发一次 GET，连接和整个请求都限 10 秒。
 * 网址按密钥对待（底线 1：生产值由 Amos 填进服务器，仓库和日志里都没有），这里不打印网址。测试环境指向 mt5-sim 的 {@code /sim/heartbeat/{id}}。
 */
@Component
class HeartbeatClient {
  static final Duration TIMEOUT = Duration.ofSeconds(10);

  private final String url;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NORMAL).build();

  /** 第 7 批 B7-6：演练模式（verify profile）只记录、不发出；平时照常发 */
  private app.crm.common.outbound.OutboundGate gate = app.crm.common.outbound.OutboundGate.SEND;

  HeartbeatClient(@Value("${crm.monitor.heartbeat-url:}") String url) {
    this.url = url == null ? "" : url.strip();
  }

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setOutboundGate(app.crm.common.outbound.OutboundGate gate) {
    if (gate != null) this.gate = gate;
  }

  boolean configured() {
    return !url.isEmpty();
  }

  /** 发一次；回 2xx 返回 null，否则返回失败原因（不含网址） */
  String ping() {
    return ping(url);
  }

  /** 同上，网址由调用方给（只给同包的用例用：起本机假服务的端口每次不同） */
  static String ping(HttpClient http, String url) {
    try {
      HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT).GET().build();
      HttpResponse<Void> res = http.send(req, HttpResponse.BodyHandlers.discarding());
      return res.statusCode() / 100 == 2 ? null : "回了 HTTP " + res.statusCode();
    } catch (IllegalArgumentException e) {
      return "网址格式不对";
    } catch (java.io.IOException e) {
      return "连不上（" + e.getClass().getSimpleName() + "）";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "被中断";
    }
  }

  String ping(String target) {
    // 网址按密钥对待，记录里不写网址
    if (gate.recordOnly()) {
      gate.record(app.crm.common.outbound.OutboundGate.Channel.HEARTBEAT, "GET", "heartbeat", "");
      return "演练模式只记录、不发出";
    }
    return ping(http, target);
  }
}
