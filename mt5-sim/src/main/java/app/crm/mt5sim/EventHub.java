package app.crm.mt5sim;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 事件：成交（DealAdd）、开户 / 改账号（UserAdd / UserUpdate）、持仓（PositionAdd / PositionDelete）。
 * 两种拿法：拉取（GET /sim/events?after=序号）和推送（POST 到 /sim/subscriptions 登记的地址）。
 * 每个事件有 EventId（同一件事重复投递时不变）和 Seq（投递序号，每次投递都加一）。
 * 可注入"重复投递"（Faults 的 events/duplicate）：同一事件投两次，接收方必须按 EventId 或 deal 号去重。
 * 推送只投一次、不重试；漏了的靠拉取或按时间段拉 deal 补（和真实网关要做的一样）。
 */
@Component
public class EventHub {
  private final ServerClock clock;
  private final Faults faults;
  private final List<Map<String, Object>> log = new ArrayList<>();
  private final List<String> subscribers = new CopyOnWriteArrayList<>();
  private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(r, "mt5-sim-webhook");
    t.setDaemon(true);
    return t;
  });
  private final HttpClient http;
  private final List<String> callbackHosts;
  private final JsonMapper json = JsonMapper.builder().build();
  private long nextSeq = 1;
  private long nextId = 1;

  public EventHub(ServerClock clock, Faults faults, SimProperties props) {
    this.callbackHosts = props.callbackHosts() == null ? List.of("localhost", "127.0.0.1", "[::1]") : props.callbackHosts();
    this.clock = clock;
    this.faults = faults;
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(props.webhookTimeoutMs())).build();
  }

  public synchronized void publish(String type, long login, Map<String, Object> data) {
    long id = nextId++;
    int copies = faults.takeEventDuplicate() ? 2 : 1;
    for (int i = 0; i < copies; i++) {
      Map<String, Object> e = new LinkedHashMap<>();
      e.put("Seq", nextSeq++);
      e.put("EventId", id);
      e.put("Type", type);
      e.put("Login", login);
      e.put("Time", clock.nowServerSeconds());
      e.put("Data", data);
      log.add(e);
      for (String url : subscribers) sender.submit(() -> post(url, e));
    }
  }

  public synchronized List<Map<String, Object>> after(long seq, int limit) {
    List<Map<String, Object>> out = new ArrayList<>();
    for (Map<String, Object> e : log) {
      if (((Number) e.get("Seq")).longValue() > seq) out.add(e);
      if (out.size() >= limit) break;
    }
    return out;
  }

  public void subscribe(String url) {
    URI u = URI.create(url);
    if (!"http".equals(u.getScheme()) && !"https".equals(u.getScheme())) throw new Mt5Error(Mt5Error.PARAMS, "只支持 http / https 地址");
    // 防 SSRF：只许推到配置里的主机（默认只有本机）
    if (u.getHost() == null || !callbackHosts.contains(u.getHost().toLowerCase(java.util.Locale.ROOT))) {
      throw new Mt5Error(Mt5Error.PARAMS, "回调主机不在允许名单里：" + u.getHost());
    }
    if (!subscribers.contains(url)) subscribers.add(url);
  }

  public synchronized void reset() {
    log.clear();
    subscribers.clear();
    nextSeq = 1;
    nextId = 1;
  }

  private void post(String url, Map<String, Object> event) {
    try {
      HttpRequest req = HttpRequest.newBuilder(URI.create(url))
          .timeout(Duration.ofSeconds(5))
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(event)))
          .build();
      http.send(req, HttpResponse.BodyHandlers.discarding());
    } catch (Exception e) {
      // 推送失败只记日志，不重试：接收方靠拉取补漏
      System.err.println("mt5-sim 推送失败 " + url + "：" + e.getMessage());
    }
  }
}
