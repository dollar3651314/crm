package app.crm.mt5sim;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 在 /api/ 请求上执行登记的异常（见 Faults）。/sim/ 控制接口不受影响。 */
@Component
public class FaultFilter extends OncePerRequestFilter {
  private final Faults faults;

  public FaultFilter(Faults faults) {
    this.faults = faults;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !request.getRequestURI().startsWith("/api/");
  }

  @Override
  protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws ServletException, IOException {
    Faults.Fault f = faults.take(req.getRequestURI());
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

  private static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
