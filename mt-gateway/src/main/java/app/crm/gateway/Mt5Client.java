package app.crm.gateway;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.StringJoiner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * MT5 Web API 客户端（第 0 批骨架）：命令白名单、握手、调用、认出模拟器。
 * <ul>
 *   <li>只调 {@link GatewayProperties#commands()} 里的命令，别的直接拒绝（不做通用转发）。</li>
 *   <li>响应头带 {@code X-Mt5-Sim} 说明对面是模拟器：{@code refuseSimulator} 打开（生产）时直接报错，不把模拟器的数据当真。</li>
 *   <li>握手（auth/start → auth/answer）的密码挑战算法要等官方文档（Q6），现在只走调用顺序；会话、重新握手、限速、单号防重复在第 2 批。</li>
 *   <li>HTTP 层出错（超时、断连接、非 200）抛 {@link Mt5Unknown}：对余额操作来说是"状态不明"，不能当失败重试（技术方案 4.2）。</li>
 * </ul>
 */
public class Mt5Client {
  public static final String SIM_HEADER = "X-Mt5-Sim";
  public static final String INFERRED_HEADER = "X-Mt5-Sim-Inferred";

  /** 一次调用的结果：retcode、answer，和对面是否模拟器、这个接口在模拟器里是不是"推断实现"。 */
  public record Result(String retcode, JsonNode answer, boolean simulator, boolean inferred) {
    public boolean done() {
      return retcode != null && retcode.startsWith("0 ");
    }
  }

  /** HTTP 层出错：不知道 MT5 那边做没做。 */
  public static final class Mt5Unknown extends IOException {
    public Mt5Unknown(String msg, Throwable cause) {
      super(msg, cause);
    }
  }

  private final GatewayProperties props;
  private final boolean refuseSimulator;
  private final HttpClient http;
  private final JsonMapper json = JsonMapper.builder().build();

  public Mt5Client(GatewayProperties props, boolean refuseSimulator) {
    this.props = props;
    this.refuseSimulator = refuseSimulator;
    this.http = HttpClient.newBuilder().connectTimeout(props.timeout()).build();
  }

  /** 握手（顺序和真实一致；挑战应答算法等官方文档）。 */
  public void handshake() throws Mt5Unknown {
    call("auth/start", Map.of("version", "1", "agent", "crm-mt-gateway", "login", props.managerLogin() == null ? "" : props.managerLogin()));
    call("auth/answer", Map.of());
  }

  public Result call(String command, Map<String, ?> params) throws Mt5Unknown {
    if (!props.commands().contains(command)) throw new IllegalArgumentException("命令不在白名单里：" + command);
    StringJoiner q = new StringJoiner("&", "?", "");
    q.setEmptyValue("");
    params.forEach((k, v) -> q.add(k + "=" + URLEncoder.encode(String.valueOf(v), StandardCharsets.UTF_8)));
    HttpRequest req = HttpRequest.newBuilder(URI.create(props.mt5Url() + "/api/" + command + q)).timeout(props.timeout()).GET().build();
    HttpResponse<String> res;
    try {
      res = http.send(req, HttpResponse.BodyHandlers.ofString());
    } catch (IOException e) {
      throw new Mt5Unknown(command + " 连接出错：" + e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Mt5Unknown(command + " 被中断", e);
    }
    boolean sim = res.headers().firstValue(SIM_HEADER).isPresent();
    if (sim && refuseSimulator) throw new IllegalStateException("生产配置的 mt-gateway 连到了 MT5 模拟器，拒绝使用（技术方案 1.3）");
    if (res.statusCode() != 200) throw new Mt5Unknown(command + " HTTP " + res.statusCode(), null);
    JsonNode body;
    try {
      body = json.readTree(res.body());
    } catch (RuntimeException e) {
      throw new Mt5Unknown(command + " 响应不完整", e);
    }
    return new Result(body.path("retcode").asString(null), body.path("answer"), sim, res.headers().firstValue(INFERRED_HEADER).isPresent());
  }
}
