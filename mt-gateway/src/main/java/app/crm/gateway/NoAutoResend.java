package app.crm.gateway;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 网关对 MT5 的每个请求最多发一次，JDK HttpClient 不许自己重发（crm-gateway-fund-replay#1）。
 *
 * <p>为什么（JDK 25 源码，证实）：{@code Http1Exchange.sendHeadersAsync} 每次都 {@code setRetryOnError(true)}；
 * 连接上一个字节都没收到就读到 EOF / 被重置时，{@code Http1AsyncReceiver} 把异常包成 {@code ConnectionExpiredException}；
 * {@code MultiExchange.getExceptionalCF} 见到它，且请求是 GET / HEAD（{@code isIdempotentRequest}），就把同一个请求<b>再发一次</b>。
 * MT5 Web API 的资金命令（{@code trade/balance}、{@code user/add}、{@code user/update}）都是 GET，MT5 执行完、回包前断开
 * （重启、闪断）就会被执行两次。JDK 没有"只关 GET 重发"的开关；能关的是总次数：
 * {@code jdk.httpclient.redirects.retrylimit}（module-info 写明"任何原因"的发送次数上限，默认 5）设成 1 = 每个请求只发一次。
 * 顺带把 {@code jdk.httpclient.disableRetryConnect} 设成 true：连不上时直接抛 {@code ConnectException}（连接没建立、请求没发出），
 * 不再包成 "Too many retries"，{@link Outcomes#connectFailed} 照旧判 REFUSED。
 *
 * <p>两个属性在 JDK 里是 {@code static final}，<b>本 JVM 第一次用 HttpClient 发请求之前</b>设才算数，所以
 * {@link GatewayApplication#main} 第一行调 {@link #apply()}；测试 JVM 由 surefire 的 systemPropertyVariables 一开始就设好。
 * {@link Mt5Client} 构造时调 {@link #verifyOnce()} 真的试一次（本机回环、收到请求就断开、数收到几次），
 * 还会重发就拒绝构造（网关起不来），免得哪天有人先用了 HttpClient 或 JDK 换了实现而悄悄失效。
 *
 * <p>对查询类的影响：JDK 不再替查询悄悄重试一次；{@link Mt5Client} 自己对查询类连接层出错退避重试（crm-gateway-reconnect#1），资金类不重试。
 */
public final class NoAutoResend {
  public static final String RETRY_LIMIT = "jdk.httpclient.redirects.retrylimit";
  public static final String DISABLE_RETRY_CONNECT = "jdk.httpclient.disableRetryConnect";

  private static volatile Boolean verified;

  private NoAutoResend() {}

  public static void apply() {
    System.setProperty(RETRY_LIMIT, "1");
    System.setProperty(DISABLE_RETRY_CONNECT, "true");
  }

  /** 本 JVM 里 JDK HttpClient 还会不会自己重发：只试一次，结果记下来 */
  public static void verifyOnce() {
    Boolean v = verified;
    if (v == null) {
      synchronized (NoAutoResend.class) {
        v = verified;
        if (v == null) verified = v = requestsSeenOnBrokenGet() == 1;
      }
    }
    if (!v) {
      throw new IllegalStateException("JDK HttpClient 会自己重发 GET（资金命令可能被 MT5 执行两次）：" + RETRY_LIMIT
          + " 没在第一次用 HttpClient 之前设成 1（见 NoAutoResend）");
    }
  }

  /** 本机回环起一个"收到请求就断开、一个字节不回"的口子，发一次 GET，返回它收到几次请求 */
  static int requestsSeenOnBrokenGet() {
    AtomicInteger seen = new AtomicInteger();
    try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
      server.setSoTimeout(5_000);
      Thread acceptor = Thread.ofVirtual().start(() -> {
        while (!server.isClosed()) {
          try (Socket s = server.accept()) {
            var in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            if (in.readLine() != null) seen.incrementAndGet();
          } catch (IOException e) {
            return;
          }
        }
      });
      HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build();
      try {
        http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/self-check"))
            .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.discarding());
      } catch (IOException e) {
        // 预期：对方一个字节没回就断开
      } finally {
        http.shutdownNow();
      }
      server.close();
      acceptor.join(2_000);
      return seen.get();
    } catch (IOException e) {
      throw new IllegalStateException("自检起不来本机回环端口", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("自检被中断", e);
    }
  }
}
