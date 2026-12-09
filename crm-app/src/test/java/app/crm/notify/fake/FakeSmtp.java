package app.crm.notify.fake;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * SMTP 模拟（技术方案 9.5、12.4）：<b>放在测试代码里，不进 crm-app 的生产 jar</b>（运维安全审查 🟡6）；第 3 批要在测试环境里跑时，拆成和 mt5-sim 一样的独立替身服务。本机起一个最小的 SMTP 服务，只收不发，收到的信放在 {@link #messages} 里给测试和页面看。
 * {@link #failFirst}：接下来 N 封信在 MAIL FROM 时回临时失败（451），用来测"邮件 1 + 3 次后标失败"（AC-32-03）这类重试。
 * 只听 127.0.0.1，不连任何真实邮件服务；生产不能用（ProductionGuard 拒绝 crm.mail.mode=fake）。
 * 支持的命令：HELO / EHLO、MAIL FROM、RCPT TO、DATA、RSET、NOOP、QUIT；不支持认证和 TLS（测试里不需要）。
 */
public final class FakeSmtp implements AutoCloseable {

  /** 收到的一封信：发件人、收件人、原文（头 + 正文）。 */
  public record Message(String from, List<String> to, String data) {}

  public final List<Message> messages = new CopyOnWriteArrayList<>();
  /** 接下来几封信临时失败 */
  public final AtomicInteger failFirst = new AtomicInteger();
  /** 一共拒了几次 */
  public final AtomicInteger rejected = new AtomicInteger();
  private ServerSocket server;
  private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

  public FakeSmtp start() {
    try {
      server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    pool.submit(this::acceptLoop);
    return this;
  }

  public int port() {
    return server.getLocalPort();
  }

  public void reset() {
    messages.clear();
    failFirst.set(0);
    rejected.set(0);
  }

  @Override
  public void close() {
    try {
      if (server != null) server.close();
    } catch (IOException ignored) {
      // 关闭时出错不影响测试
    }
    pool.shutdownNow();
  }

  private void acceptLoop() {
    while (!server.isClosed()) {
      try {
        Socket s = server.accept();
        pool.submit(() -> session(s));
      } catch (IOException e) {
        return;
      }
    }
  }

  private void session(Socket s) {
    try (s; BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        OutputStream out = s.getOutputStream()) {
      reply(out, "220 fake-smtp ready");
      String from = null;
      List<String> to = new ArrayList<>();
      String line;
      while ((line = in.readLine()) != null) {
        String cmd = line.length() >= 4 ? line.substring(0, 4).toUpperCase() : line.toUpperCase();
        switch (cmd) {
          case "HELO", "EHLO" -> reply(out, "250 fake-smtp");
          case "MAIL" -> {
            if (failFirst.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
              rejected.incrementAndGet();
              reply(out, "451 4.3.0 temporary failure (fake-smtp failFirst)");
            } else {
              from = addr(line);
              to = new ArrayList<>();
              reply(out, "250 OK");
            }
          }
          case "RCPT" -> {
            if (from == null) reply(out, "503 need MAIL first");
            else {
              to.add(addr(line));
              reply(out, "250 OK");
            }
          }
          case "DATA" -> {
            if (from == null || to.isEmpty()) {
              reply(out, "503 need RCPT first");
              continue;
            }
            reply(out, "354 end with <CRLF>.<CRLF>");
            StringBuilder data = new StringBuilder();
            String d;
            while ((d = in.readLine()) != null && !d.equals(".")) data.append(d.startsWith("..") ? d.substring(1) : d).append("\r\n");
            messages.add(new Message(from, List.copyOf(to), data.toString()));
            from = null;
            to = new ArrayList<>();
            reply(out, "250 OK queued");
          }
          case "RSET" -> {
            from = null;
            to = new ArrayList<>();
            reply(out, "250 OK");
          }
          case "NOOP" -> reply(out, "250 OK");
          case "QUIT" -> {
            reply(out, "221 bye");
            return;
          }
          default -> reply(out, "502 not implemented");
        }
      }
    } catch (IOException ignored) {
      // 客户端断开
    }
  }

  private static String addr(String line) {
    int a = line.indexOf('<');
    int b = line.indexOf('>');
    return a >= 0 && b > a ? line.substring(a + 1, b) : line.substring(line.indexOf(':') + 1).trim();
  }

  private static void reply(OutputStream out, String text) throws IOException {
    out.write((text + "\r\n").getBytes(StandardCharsets.UTF_8));
    out.flush();
  }
}
