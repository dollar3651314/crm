package app.crm.mt5sim;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 测试用的 HTTP 客户端：调模拟器的 /api 和 /sim 接口。 */
final class SimClient {
  private final String base;
  private final HttpClient http = HttpClient.newHttpClient();
  private final JsonMapper json = JsonMapper.builder().build();

  SimClient(int port) {
    this.base = "http://127.0.0.1:" + port;
  }

  /** GET /api/...?k=v...（timeoutMs 内没回就抛 java.net.http.HttpTimeoutException）。 */
  JsonNode apiT(String path, long timeoutMs, Object... kv) throws Exception {
    StringBuilder q = new StringBuilder();
    for (int i = 0; i < kv.length; i += 2) {
      q.append(q.isEmpty() ? "?" : "&").append(kv[i]).append('=')
          .append(URLEncoder.encode(String.valueOf(kv[i + 1]), StandardCharsets.UTF_8));
    }
    HttpRequest req = HttpRequest.newBuilder(URI.create(base + path + q)).timeout(Duration.ofMillis(timeoutMs)).GET().build();
    return send(req);
  }

  JsonNode api(String path, Object... kv) throws Exception {
    return apiT(path, 10_000, kv);
  }

  JsonNode sim(String path, Object... kv) throws Exception {
    Map<String, Object> body = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) body.put((String) kv[i], kv[i + 1]);
    HttpRequest req = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
    return send(req);
  }

  JsonNode simGet(String path) throws Exception {
    return send(HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10)).GET().build());
  }

  /** 任意方法调 /sim/（PATCH、DELETE 等）。 */
  JsonNode call(String method, String path, Map<String, Object> body) throws Exception {
    HttpRequest.BodyPublisher pub = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body));
    HttpRequest req = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10))
        .header("Content-Type", "application/json").method(method, pub).build();
    return send(req);
  }

  /** 原样的 GET /api/ 响应（看响应头用）。 */
  HttpResponse<String> raw(String pathAndQuery) throws Exception {
    return http.send(HttpRequest.newBuilder(URI.create(base + pathAndQuery)).timeout(Duration.ofSeconds(10)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  /** 带一个请求头的 GET（#94：来源头 X-Crm-Origin） */
  HttpResponse<String> raw(String pathAndQuery, String header, String value) throws Exception {
    return http.send(HttpRequest.newBuilder(URI.create(base + pathAndQuery)).timeout(Duration.ofSeconds(10)).header(header, value).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  int status(String path) throws Exception {
    return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode();
  }

  private JsonNode send(HttpRequest req) throws Exception {
    HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
    if (res.statusCode() != 200) throw new HttpError(res.statusCode(), res.body());
    return json.readTree(res.body());
  }

  /** HTTP 层出错（不是 MT5 的 retcode）：对余额操作来说是"状态不明"。 */
  static final class HttpError extends java.io.IOException {
    HttpError(int status, String body) {
      super("HTTP " + status + " " + body);
    }
  }

  static boolean done(JsonNode r) {
    return "0 Done".equals(r.path("retcode").asString());
  }
}
