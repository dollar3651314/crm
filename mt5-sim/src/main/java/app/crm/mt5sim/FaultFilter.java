package app.crm.mt5sim;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

/** 在 /api/ 请求上执行登记的异常（见 Faults）。/sim/ 控制接口不受影响。 */
@Component
public class FaultFilter extends OncePerRequestFilter {
  private final Faults faults;
  private final Session session;

  public FaultFilter(Faults faults, Session session) {
    this.faults = faults;
    this.session = session;
  }

  static boolean isHandshake(String uri) {
    return "/api/auth/start".equals(uri) || "/api/auth/answer".equals(uri);
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !request.getRequestURI().startsWith("/api/");
  }

  @Override
  protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws ServletException, IOException {
    String uri = req.getRequestURI();
    String rejected = isHandshake(uri) ? null : session.rejectRetcode();
    if (rejected != null) { // 会话作废后一直拒，直到重新握手
      writeRetcode(res, 200, rejected);
      return;
    }
    Faults.Fault f = faults.take(uri);
    if (f == null) {
      chain.doFilter(req, res);
      return;
    }
    switch (f.mode()) {
      case "error" -> {
        res.setStatus(f.status());
        res.setContentType("application/json");
        res.getOutputStream().write("{\"retcode\":\"sim fault\"}".getBytes(StandardCharsets.UTF_8));
      }
      case "retcode" -> writeRetcode(res, f);
      case "unauthorized", "session_expired" -> {
        session.invalidate(f.retcode());
        writeRetcode(res, f);
      }
      case "retcode_after" -> {
        ContentCachingResponseWrapper w = new ContentCachingResponseWrapper(res);
        chain.doFilter(req, w); // 真的执行了，但丢掉正常的响应
        w.resetBuffer();
        writeRetcode(res, f);
      }
      case "drop_after" -> {
        ContentCachingResponseWrapper w = new ContentCachingResponseWrapper(res);
        chain.doFilter(req, w);
        byte[] body = w.getContentAsByteArray();
        w.resetBuffer();
        // 声明的长度比实际发出的多：调用方读到一半连接就断了（模拟"执行后断连接"）
        res.setStatus(200);
        res.setContentType("application/json");
        res.setContentLength(body.length + 64);
        res.setHeader("Connection", "close");
        res.getOutputStream().write(body, 0, body.length / 2);
        res.flushBuffer();
        // 正常返回：Tomcat 发现实际长度不够声明的长度，就关掉连接，调用方读响应时报"连接提前结束"

      }
      case "delay_before" -> {
        sleep(f.delayMs());
        chain.doFilter(req, res);
      }
      default -> { // delay_after：先处理，响应留在缓冲区里，等够了才发出去
        chain.doFilter(req, res);
        sleep(f.delayMs());
      }
    }
  }

  private static void writeRetcode(HttpServletResponse res, Faults.Fault f) throws IOException {
    writeRetcode(res, f.status(), f.retcode());
  }

  private static void writeRetcode(HttpServletResponse res, int status, String retcode) throws IOException {
    res.setStatus(status);
    res.setContentType("application/json");
    String rc = retcode.replace("\\", "\\\\").replace("\"", "\\\"");
    res.getOutputStream().write(("{\"retcode\":\"" + rc + "\"}").getBytes(StandardCharsets.UTF_8));
  }

  private static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
