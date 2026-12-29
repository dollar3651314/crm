package app.crm.admin.auth;

import app.crm.common.guard.NonProductionOnly;
import app.crm.common.guard.ProductionGuard;
import app.crm.common.outbound.OutboundGate;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 读 mt5-sim 假邮箱的信（crm-sim-mailbox#1，后台"模拟邮箱（仅测试环境）"页）：只调 {@code GET /sim/mails?to=}，只读，不删信、不发信。
 * 地址 {@code crm.sim-mailbox.url}（application.yml 非生产段写死 {@code http://mt5-sim:8095}，走 compose 内网，mt5-sim 不对外开端口）。
 * <p>连不上、超时、回的不是 200 或格式不对 → {@link Result#unavailable}（页面提示"模拟邮箱不可用"，不报 500）。
 * <b>日志只写失败的种类（异常类名 / HTTP 状态码），不写收件人、正文、验证码、链接。</b>
 * 生产两道：类上的非生产 profile；{@link NonProductionOnly}（万一注册进生产，ProductionGuard 拒绝启动）。
 */
@Component
@Profile(ProductionGuard.NON_PROD)
@NonProductionOnly
class SimMailboxClient {
  private static final Logger log = LoggerFactory.getLogger(SimMailboxClient.class);
  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
  static final Duration TIMEOUT = Duration.ofSeconds(5);

  /** 假邮箱里的一封信（原文不要） */
  record Mail(long id, List<String> to, String subject, String text, String receivedAt) {}

  /** available = false 时 mails 为空 */
  record Result(boolean available, List<Mail> mails) {
    static Result unavailable() {
      return new Result(false, List.of());
    }
  }

  private final JsonMapper json = JsonMapper.builder().build();
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
  private String url;
  /** 演练模式（verify profile）不往外发：当"不可用" */
  private OutboundGate gate = OutboundGate.SEND;

  SimMailboxClient(@Value("${crm.sim-mailbox.url:http://mt5-sim:8095}") String url) {
    this.url = url == null ? "" : url.strip();
  }

  @Autowired(required = false)
  void setOutboundGate(OutboundGate gate) {
    if (gate != null) this.gate = gate;
  }

  /** 只给用例：指到本机起的假 mt5-sim（端口每次不同） */
  void urlForTests(String url) {
    this.url = url;
  }

  /** to 为空 = 所有收件人；信按 mt5-sim 给的顺序（旧的在前） */
  Result fetch(String to) {
    // 演练模式不连任何外部（mt5-sim 也不起）：直接当不可用，不记"没发出的请求"（只读查看，不是业务请求）
    if (gate.recordOnly()) return Result.unavailable();
    if (url.isEmpty()) return Result.unavailable();
    String q = to == null || to.isBlank() ? "" : "?to=" + URLEncoder.encode(to, StandardCharsets.UTF_8);
    try {
      HttpRequest req = HttpRequest.newBuilder(URI.create(url + "/sim/mails" + q)).timeout(TIMEOUT).GET().build();
      HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      if (res.statusCode() != 200) {
        log.warn("模拟邮箱：mt5-sim 回了 HTTP {}", res.statusCode());
        return Result.unavailable();
      }
      JsonNode mails = json.readTree(res.body()).path("answer").path("mails");
      if (!mails.isArray()) {
        log.warn("模拟邮箱：mt5-sim 回的格式不对（没有 answer.mails）");
        return Result.unavailable();
      }
      List<Mail> out = new ArrayList<>();
      for (JsonNode m : mails) {
        List<String> rcpt = new ArrayList<>();
        for (JsonNode t : m.path("to")) rcpt.add(t.asString(""));
        out.add(new Mail(m.path("id").asLong(), List.copyOf(rcpt), m.path("subject").asString(""), m.path("text").asString(""),
            m.path("receivedAt").isString() ? m.path("receivedAt").asString() : null));
      }
      return new Result(true, out);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Result.unavailable();
    } catch (RuntimeException | java.io.IOException e) {
      // 只写异常类名：消息里可能带地址或响应片段
      log.warn("模拟邮箱：读不到 mt5-sim 的假邮箱（{}）", e.getClass().getSimpleName());
      return Result.unavailable();
    }
  }
}
