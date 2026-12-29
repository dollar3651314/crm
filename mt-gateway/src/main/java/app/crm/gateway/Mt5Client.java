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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * MT5 Web API 客户端（第 2 批 B2-1）：命令白名单、握手、会话复用、限速、三类超时、结果判定。
 *
 * <p>边界（技术方案 4.1）：只做翻译和保护，业务判断在 crm-app。资金类（{@code trade/balance}、{@code user/add}、
 * {@code user/update}）**不自动重试**：会话失效后不重放，超时一律"不明"；只有"连接还没建立就失败"算确定没发出。
 * 查询类在会话失效后可以重新握手再查一次。
 *
 * <p>连接层出错（crm-gateway-reconnect#1）：连接没建立（拒绝、地址解析不了、连接超时）或已建立的连接被重置 / 读到 EOF 时，
 * 当场作废会话和连接池（换一个新的 HttpClient），下一次一定重新解析、重新连接、重新握手，不等 60 秒探活；记一行 WARN（限流）。
 * 读超时不算连接层出错（MT5 只是慢，不作废会话，免得 /internal/status 误报断开）。查询类遇到连接层出错时在这次调用里退避重试
 * （{@link #RETRY_BACKOFF_MS}，最多 2 次，每次照样走限速），会改数据的（{@link Outcomes#WRITE}：资金类 + 改密码）不重试。有 retcode 的回包（业务拒绝、会话失效）不算连接层出错。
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
    /** 出错时用的是第几代 HttpClient（-1 = 不是连接层出错）：作废连接池时只换掉出错的那一代，并发出错不连换几次 */
    final long clientGen;

    public Mt5Unknown(String msg, Throwable cause) {
      this(msg, cause, -1);
    }

    Mt5Unknown(String msg, Throwable cause, long clientGen) {
      super(msg, cause);
      this.clientGen = clientGen;
    }
  }

  private static final Logger log = LoggerFactory.getLogger(Mt5Client.class);
  /** 查询类连接层出错后的退避（毫秒）：最多再试 2 次，合计约 1.25 秒；再不通就照常回 REFUSED / FAILED，下一次调用再连 */
  static final long[] RETRY_BACKOFF_MS = {250, 1000};
  /**
   * 这次调用已经用掉这么久就不再重试（crm-app 查询类等网关 15 秒，见 MtGatewayClient）：最坏 4 秒 + 退避 1 秒 + 一次连接超时 3 秒，
   * 仍在 15 秒内；已建立的连接读了很久才被重置的，也不会因为重试把 crm-app 那边拖超时。
   */
  static final long RETRY_BUDGET_NANOS = 4_000_000_000L;
  /** 两次换连接池至少隔这么久：MT5 一直连不上时（每次调用都连接层出错）不会每次都新建 HttpClient（及其选择器线程） */
  static final long RECYCLE_EVERY_NANOS = 1_000_000_000L;
  /** 连接层出错的 WARN 最多每 5 秒一行，其余记数、下一行带上 */
  static final long LOG_EVERY_NANOS = 5_000_000_000L;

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
  private final Object httpLock = new Object();
  private volatile HttpClient http;
  private volatile long httpGen;
  private long lastRecycle = System.nanoTime() - RECYCLE_EVERY_NANOS;
  private final AtomicInteger recycles = new AtomicInteger();
  private final AtomicLong lastWarn = new AtomicLong(System.nanoTime() - LOG_EVERY_NANOS);
  private final AtomicInteger quietWarns = new AtomicInteger();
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
    // JDK HttpClient 还会自己重发 GET 就拒绝构造：资金命令不能被 MT5 执行两次（crm-gateway-fund-replay#1）
    NoAutoResend.verifyOnce();
    this.http = newHttp();
  }

  private HttpClient newHttp() {
    return HttpClient.newBuilder().connectTimeout(limits.connectTimeout()).build();
  }

  /**
   * 连接层出错：会话标成失效（下一次先握手），换掉出错那一代 HttpClient（丢掉池里的旧连接）。
   * 同一代只换一次（几个并发请求一起出错时不连换几次），两次之间至少隔 {@link #RECYCLE_EVERY_NANOS}。
   * 旧的那个不主动关：拿着它的在途请求（可能是资金类）照常做完，没人引用后由 JDK 回收；主动 shutdown 会让已拿到它、
   * 还没发出的请求报 IOException，资金类会被误判成"不明"。
   */
  void invalidate(Mt5Unknown e, String phase, String command) {
    sessionReady = false;
    synchronized (httpLock) {
      long now = System.nanoTime();
      if (e.clientGen == httpGen && now - lastRecycle >= RECYCLE_EVERY_NANOS) {
        http = newHttp();
        httpGen++;
        lastRecycle = now;
        recycles.incrementAndGet();
      }
    }
    long now = System.nanoTime();
    long last = lastWarn.get();
    if (now - last >= LOG_EVERY_NANOS && lastWarn.compareAndSet(last, now)) {
      int quiet = quietWarns.getAndSet(0);
      log.warn("MT5 连接层出错（{} {}，连接{}建立）：{}；已作废会话和连接，下一次重新连接、握手{}", phase, command,
          Outcomes.connectFailed(e) ? "没" : "已", causes(e), quiet > 0 ? "（前 5 秒内另有 " + quiet + " 次，没逐条记）" : "");
    } else {
      quietWarns.incrementAndGet();
    }
  }

  /** 异常链的类名和消息（不含请求参数：消息是 "命令 连接出错：…"） */
  static String causes(Throwable e) {
    StringBuilder b = new StringBuilder();
    Throwable t = e;
    for (int i = 0; i < 6 && t != null; i++, t = t.getCause()) {
      if (i > 0) b.append(" ← ");
      b.append(t.getClass().getSimpleName());
      if (i > 0 && t.getMessage() != null) b.append(": ").append(t.getMessage());
    }
    return b.toString();
  }

  /** 作废过几次连接池（测试用） */
  int recycles() {
    return recycles.get();
  }

  /** 握手（顺序和真实一致；挑战应答算法等官方文档）。走限速，失败抛 Mt5Unknown。 */
  public void handshake() throws Mt5Unknown {
    try {
      limiter.acquire(RateLimiter.Kind.SYNC);
      try {
        try {
          sendRaw("auth/start", Map.of("version", "1", "agent", "crm-mt-gateway", "login",
              props.managerLogin() == null ? "" : props.managerLogin()), limits.queryReadTimeout(), null);
          sendRaw("auth/answer", Map.of(), limits.queryReadTimeout(), null);
        } catch (Mt5Unknown e) {
          if (Outcomes.connectionBroken(e)) invalidate(e, "握手", "auth");
          throw e;
        }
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
    long start = System.nanoTime();
    for (int attempt = 0; ; attempt++) {
      Attempt a = once(command, params, origin, fund);
      // 只有只读命令、只有连接层出错才在这次调用里重试；会改数据的（Outcomes.WRITE：资金类 + 改密码）连接层出错照旧直接回
      // （没建立 = REFUSED，已建立 = 资金类不明 / 改密码失败），不重发（crm-gateway-fund-replay#1）
      if (!a.connectionBroken() || Outcomes.WRITE.contains(command) || attempt >= RETRY_BACKOFF_MS.length
          || System.nanoTime() - start >= RETRY_BUDGET_NANOS) return a.result();
      try {
        Thread.sleep(RETRY_BACKOFF_MS[attempt]);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return a.result();
      }
    }
  }

  /** 一次尝试的结果；connectionBroken = 这次是连接层出错（已作废会话和连接），查询类可以退避重试 */
  private record Attempt(Result result, boolean connectionBroken) {}

  private Attempt once(String command, Map<String, ?> params, String origin, boolean fund) {
    try {
      if (!sessionReady) handshake();
    } catch (Mt5Unknown e) {
      // 握手都没成功：还没发出业务命令，算确定没执行（资金类可以安全让 crm-app 报失败）
      return new Attempt(new Result(Outcomes.Outcome.REFUSED, null, null, false, false), Outcomes.connectionBroken(e));
    }
    try {
      return new Attempt(send(command, params, Outcomes.readTimeout(command, limits), origin), false);
    } catch (SessionLost e) {
      sessionReady = false;
      if (fund) {
        // 资金类不重放：会话失效前那个请求可能已经在 MT5 执行了
        return new Attempt(Result.unknown("session lost"), false);
      }
      try {
        handshake();
        return new Attempt(send(command, params, Outcomes.readTimeout(command, limits), origin), false);
      } catch (SessionLost again) {
        sessionReady = false;
        return new Attempt(new Result(Outcomes.Outcome.FAILED, "8 Session expired", null, false, false), false);
      } catch (Mt5Unknown transport) {
        return transportFailed(command, transport);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        return new Attempt(Result.unknown("interrupted"), false);
      }
    } catch (Mt5Unknown transport) {
      return transportFailed(command, transport);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Attempt(Result.unknown("interrupted"), false);
    }
  }

  /** 业务命令 HTTP 层出错：判定照旧；连接层出错另外作废会话和连接 */
  private Attempt transportFailed(String command, Mt5Unknown transport) {
    boolean broken = Outcomes.connectionBroken(transport);
    if (broken) invalidate(transport, "调用", command);
    return new Attempt(new Result(Outcomes.judge(command, null, true, Outcomes.connectFailed(transport)), null, null, false, false), broken);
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
    long gen;
    HttpClient client;
    synchronized (httpLock) {
      gen = httpGen;
      client = http;
    }
    try {
      res = client.send(req, HttpResponse.BodyHandlers.ofString());
    } catch (IOException e) {
      throw new Mt5Unknown(command + " 连接出错：" + e.getMessage(), e, gen);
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

}
