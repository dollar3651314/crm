package app.crm.mt5sim;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 测试环境的假邮箱（SMTP 模拟，技术方案 9.5、12.4）：crm-app 在测试环境把信发到这里，只收不发、不连任何真实邮件服务。
 * 收到的信放在内存里（最多 {@link #MAX} 封，重启就没），用 GET /sim/mails 看、DELETE /sim/mails 清空（见 SimControlController）。
 * 只在控制接口打开（dev、test profile）且 mt5-sim.smtp-port 不是 0 时启动（-1 = 随便挑个空端口，测试用）；监听地址和 HTTP 一样用 server.address。
 * 生产不会连到这里：crm-app 的 ProductionGuard 拒绝生产邮件服务器指向 mt5-sim。
 * 支持 HELO / EHLO、MAIL FROM、RCPT TO、DATA、RSET、NOOP、QUIT；不支持认证和 TLS。
 */
@Component
@ConditionalOnProperty(prefix = "mt5-sim", name = "control-enabled", havingValue = "true")
public class SmtpMock {
  static final int MAX = 200;

  /** 一封信：序号、发件人、收件人、解码后的标题和正文（正文只解 UTF-8 的 base64 / quoted-printable）、原文。 */
  /** receivedAt：假邮箱收到这封信的时刻（真实时钟，不跟 /sim/clock 拨；crm 后台"模拟邮箱"页显示用） */
  public record Mail(long id, String from, List<String> to, String subject, String text, String raw, java.time.Instant receivedAt) {}

  private final int port;
  private final String address;
  private final Deque<Mail> mails = new ArrayDeque<>();
  private final AtomicLong seq = new AtomicLong();
  private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
  private ServerSocket server;

  public SmtpMock(@Value("${mt5-sim.smtp-port:0}") int port, @Value("${server.address:127.0.0.1}") String address) {
    this.port = port;
    this.address = address;
  }

  @PostConstruct
  void start() throws IOException {
    if (port == 0) return;
    server = new ServerSocket(port < 0 ? 0 : port, 50, InetAddress.getByName(address));
    pool.submit(this::acceptLoop);
  }

  /** 实际监听的端口（没启动时 0）。 */
  public int port() {
    return server == null ? 0 : server.getLocalPort();
  }

  @PreDestroy
  void stop() {
    try {
      if (server != null) server.close();
    } catch (IOException ignored) {
      // 关闭时出错不影响
    }
    pool.shutdownNow();
  }

  /** 收到的信（新的在后）；to 不空时只给发到这个地址的（不分大小写）。 */
  public synchronized List<Mail> list(String to) {
    List<Mail> out = new ArrayList<>();
    for (Mail m : mails) {
      if (to == null || to.isBlank() || m.to().stream().anyMatch(t -> t.equalsIgnoreCase(to.trim()))) out.add(m);
    }
    return out;
  }

  public synchronized void clear() {
    mails.clear();
    mod++;
  }

  // 落盘（crm-demo-env#5，SimStore）：测试服换版本重启后假邮箱里的信还在
  record State(long seq, List<Mail> mails) {}

  private long mod;

  synchronized long mod() {
    return mod;
  }

  synchronized State snapshot() {
    return new State(seq.get(), new ArrayList<>(mails));
  }

  synchronized void restore(State s) {
    if (s.mails() == null) throw new IllegalStateException("假邮箱缺少 mails");
    mails.clear();
    mails.addAll(s.mails());
    seq.set(s.seq());
  }

  private synchronized void add(String from, List<String> to, String raw) {
    String[] parts = raw.split("\r\n\r\n", 2);
    Map<String, String> headers = headers(parts[0]);
    String body = parts.length > 1 ? parts[1] : "";
    String cte = headers.getOrDefault("content-transfer-encoding", "").trim().toLowerCase(Locale.ROOT);
    String text = switch (cte) {
      case "base64" -> new String(Base64.getMimeDecoder().decode(body.trim()), StandardCharsets.UTF_8);
      case "quoted-printable" -> qp(body, false);
      default -> body;
    };
    mails.addLast(new Mail(seq.incrementAndGet(), from, List.copyOf(to), word(headers.getOrDefault("subject", "")), text, raw, java.time.Instant.now()));
    while (mails.size() > MAX) mails.removeFirst();
    mod++;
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
      s.setSoTimeout(30_000);
      reply(out, "220 mt5-sim smtp mock ready");
      String from = null;
      List<String> to = new ArrayList<>();
      String line;
      while ((line = in.readLine()) != null) {
        String cmd = (line.length() >= 4 ? line.substring(0, 4) : line).toUpperCase(Locale.ROOT);
        switch (cmd) {
          case "HELO", "EHLO" -> reply(out, "250 mt5-sim");
          case "MAIL" -> {
            from = addr(line);
            to = new ArrayList<>();
            reply(out, "250 OK");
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
            while ((d = in.readLine()) != null && !d.equals(".")) {
              data.append(d.startsWith("..") ? d.substring(1) : d).append("\r\n");
              if (data.length() > 1_000_000) throw new IOException("too large");
            }
            add(from, to, data.toString());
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
      // 客户端断开或超时
    }
  }

  private static Map<String, String> headers(String head) {
    Map<String, String> h = new LinkedHashMap<>();
    String last = null;
    for (String l : head.split("\r\n")) {
      if ((l.startsWith(" ") || l.startsWith("\t")) && last != null) {
        h.put(last, h.get(last) + l.trim());
        continue;
      }
      int i = l.indexOf(':');
      if (i <= 0) continue;
      last = l.substring(0, i).trim().toLowerCase(Locale.ROOT);
      h.put(last, l.substring(i + 1).trim());
    }
    return h;
  }

  private static final Pattern WORD = Pattern.compile("=\\?([^?]+)\\?([BbQq])\\?([^?]*)\\?=");

  /** 解标题里的 =?UTF-8?B?...?= / =?UTF-8?Q?...?=（相邻两段之间的空白去掉）。 */
  static String word(String s) {
    Matcher m = WORD.matcher(s.replaceAll("\\?=\\s+=\\?", "?==?"));
    StringBuilder out = new StringBuilder();
    while (m.find()) {
      String v = m.group(2).equalsIgnoreCase("B")
          ? new String(Base64.getDecoder().decode(m.group(3)), StandardCharsets.UTF_8)
          : qp(m.group(3), true);
      m.appendReplacement(out, Matcher.quoteReplacement(v));
    }
    m.appendTail(out);
    return out.toString();
  }

  static String qp(String s, boolean header) {
    java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
    String in = s.replace("=\r\n", "");
    for (int i = 0; i < in.length(); i++) {
      char c = in.charAt(i);
      if (c == '=' && i + 2 < in.length()) {
        try {
          b.write(Integer.parseInt(in.substring(i + 1, i + 3), 16));
          i += 2;
          continue;
        } catch (RuntimeException e) {
          // 不是合法转义，原样留下
        }
      }
      if (header && c == '_') c = ' ';
      byte[] bs = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
      b.write(bs, 0, bs.length);
    }
    return b.toString(StandardCharsets.UTF_8);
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
