package app.crm.gateway;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.StringJoiner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * MT5 Web API 客户端（第 2 批 B2-1）：命令白名单、握手、会话复用、限速、三类超时、结果判定。
 *
 * <p>边界（技术方案 4.1）：只做翻译和保护，业务判断在 crm-app。资金类（{@code trade/balance}、{@code user/add}、
 * {@code user/update}）**不自动重试**：会话失效后不重放，超时一律"不明"；只有"连接还没建立就失败"算确定没发出。
 * 查询类在会话失效后可以重新握手再查一次。
 */
public class Mt5Client {
  public static final String SIM_HEADER = "X-Mt5-Sim";
  public static final String INFERRED_HEADER = "X-Mt5-Sim-Inferred";
  /** 调用来源（crm-app 的 CallOrigin）：定时任务发起的值是 {@link #JOB_ORIGIN}；真 MT5 不认这个头 */
  public static final String ORIGIN_HEADER = "X-Crm-Origin";
  public static final String JOB_ORIGIN = "job";

  /** 一次调用的结果：retcode、answer、判定、对面是否模拟器、这个接口在模拟器里是不是"推断实现"。 */
  public record Result(Outcomes.Outcome outcome, String retcode, JsonNode answer, boolean simulator, boolean inferred) {
    public boolean done() {
      return outcome == Outcomes.Outcome.DONE;
    }

    static Result unknown(String why) {
      return new Result(Outcomes.Outcome.UNKNOWN, null, null, false, false);
    }
  }

  /** HTTP 层出错：不知道 MT5 那边做没做。 */
  public static final class Mt5Unknown extends IOException {
    public Mt5Unknown(String msg, Throwable cause) {
      super(msg, cause);
    }
  }

  /** 会话失效（retcode 8）：内部用，execute 决定重握手还是直接报不明 */
  static final class SessionLost extends Exception {
    SessionLost(String msg) {
      super(msg, null, false, false);
    }
  }

  private final GatewayProperties props;
  private final GatewayLimits limits;
  private final RateLimiter limiter;
  private final boolean refuseSimulator;
  private final HttpClient http;
  private final JsonMapper json = JsonMapper.builder().build();
  private volatile boolean sessionReady;
  private volatile String lastHandshake;

  /** 老构造器（第 0 批的测试和骨架用）：默认上限 4 / 20，无服务令牌 */
  public Mt5Client(GatewayProperties props, boolean refuseSimulator) {
    this(props, new GatewayLimits(4, 20, Duration.ofSeconds(3), Duration.ofSeconds(10), Duration.ofSeconds(15),
        Duration.ofSeconds(60), Duration.ofSeconds(60)), refuseSimulator);
  }

  public Mt5Client(GatewayProperties props, GatewayLimits limits, boolean refuseSimulator) {
    this.props = props;
    this.limits = limits;
    this.limiter = new RateLimiter(limits.maxConcurrent(), limits.perSecond());
    this.refuseSimulator = refuseSimulator;
    this.http = HttpClient.newBuilder().connectTimeout(limits.connectTimeout()).build();
  }

  /** 握手（顺序和真实一致；挑战应答算法等官方文档）。走限速，失败抛 Mt5Unknown。 */
  public void handshake() throws Mt5Unknown {
    try {
      limiter.acquire(RateLimiter.Kind.SYNC);
      try {
        sendRaw("auth/start", Map.of("version", "1", "agent", "crm-mt-gateway", "login",
            props.managerLogin() == null ? "" : props.managerLogin()), limits.queryReadTimeout(), null);
        sendRaw("auth/answer", Map.of(), limits.queryReadTimeout(), null);
        sessionReady = true;
        lastHandshake = java.time.Instant.now().toString();
      } finally {
        limiter.release();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Mt5Unknown("握手被中断", e);
    }
  }

  public boolean sessionReady() {
    return sessionReady;
  }

  /** 探活失败时标成断开（{@link SessionProbe}）：下一次调用先重新握手 */
  public void markLost() {
    sessionReady = false;
  }

  public String lastHandshake() {
    return lastHandshake;
  }

  /**
   * 给网关控制器用：带会话、限速、超时和结果判定。不抛 HTTP 异常——所有失败都变成 {@link Outcomes.Outcome}。
   */
  public Result execute(String command, Map<String, ?> params) {
    return execute(command, params, null);
  }

  /** 同 {@link #execute(String, Map)}；origin 非空时发给 MT5 的业务请求带 {@link #ORIGIN_HEADER}（握手不带） */
  public Result execute(String command, Map<String, ?> params, String origin) {
    if (!props.commands().contains(command)) throw new IllegalArgumentException("命令不在白名单里：" + command);
    boolean fund = Outcomes.FUND.contains(command);
    try {
      if (!sessionReady) handshake();
    } catch (Mt5Unknown e) {
      // 握手都没成功：还没发出业务命令，算确定没执行（资金类可以安全让 crm-app 报失败）
      return new Result(Outcomes.Outcome.REFUSED, null, null, false, false);
    }
    try {
      return send(command, params, Outcomes.readTimeout(command, limits), origin);
    } catch (SessionLost e) {
      sessionReady = false;
      if (fund) {
        // 资金类不重放：会话失效前那个请求可能已经在 MT5 执行了
        return Result.unknown("session lost");
      }
      try {
        handshake();
        return send(command, params, Outcomes.readTimeout(command, limits), origin);
      } catch (SessionLost again) {
        sessionReady = false;
        return new Result(Outcomes.Outcome.FAILED, "8 Session expired", null, false, false);
      } catch (Mt5Unknown transport) {
        return new Result(Outcomes.judge(command, null, true, Outcomes.connectFailed(transport)), null, null, false, false);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        return Result.unknown("interrupted");
      }
    } catch (Mt5Unknown transport) {
      return new Result(Outcomes.judge(command, null, true, Outcomes.connectFailed(transport)), null, null, false, false);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Result.unknown("interrupted");
    }
  }

  /** 老接口：不做结果判定，HTTP 出错直接抛 {@link Mt5Unknown}（第 0 批测试用） */
  public Result call(String command, Map<String, ?> params) throws Mt5Unknown {
    if (!props.commands().contains(command)) throw new IllegalArgumentException("命令不在白名单里：" + command);
    try {
      limiter.acquire(Outcomes.kind(command));
      try {
        Result raw = sendRaw(command, params, Outcomes.readTimeout(command, limits), null);
        return new Result(Outcomes.judge(command, raw.retcode(), false, false), raw.retcode(), raw.answer(),
            raw.simulator(), raw.inferred());
      } finally {
        limiter.release();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Mt5Unknown(command + " 被中断", e);
    }
  }

  /** 带限速的一次调用；retcode 是"会话失效"时抛 SessionLost，让上层决定重握手/不重放。 */
  private Result send(String command, Map<String, ?> params, Duration readTimeout, String origin) throws Mt5Unknown, SessionLost, InterruptedException {
    boolean fund = Outcomes.FUND.contains(command);
    try {
      limiter.acquire(Outcomes.kind(command));
    } catch (InterruptedException e) {
      throw e;
    }
    Result r;
    try {
      r = sendRaw(command, params, readTimeout, origin);
    } finally {
      limiter.release();
    }
    if (Outcomes.sessionLost(r.retcode())) throw new SessionLost(r.retcode());
    Outcomes.Outcome outcome = Outcomes.judge(command, r.retcode(), false, false);
    return new Result(outcome, r.retcode(), r.answer(), r.simulator(), r.inferred());
  }

  /** 真正发 HTTP；不判结果，只把传输层错误包成 Mt5Unknown */
  private Result sendRaw(String command, Map<String, ?> params, Duration readTimeout, String origin) throws Mt5Unknown {
    StringJoiner q = new StringJoiner("&", "?", "");
    q.setEmptyValue("");
    params.forEach((k, v) -> q.add(k + "=" + URLEncoder.encode(String.valueOf(v), StandardCharsets.UTF_8)));
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(props.mt5Url() + "/api/" + command + q)).timeout(readTimeout).GET();
    if (JOB_ORIGIN.equals(origin)) b.header(ORIGIN_HEADER, JOB_ORIGIN);
    HttpRequest req = b.build();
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
    return new Result(null, body.path("retcode").asString(null), body.path("answer"), sim,
        res.headers().firstValue(INFERRED_HEADER).isPresent());
  }

  /** 用例用：当前正在跑的调用数 */
  int activeCalls() {
    return limiter.active();
  }
}
