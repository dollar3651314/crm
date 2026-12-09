package app.crm.common.trace;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 追踪号：每个请求一个，放进日志 MDC（{@code traceId}）和响应头 {@code X-Trace-Id}；请求头带了合法的就沿用（Nginx、mt-gateway 之间串起来）。
 * 只接受 8～64 位字母数字和横线，防止日志注入。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {
  public static final String HEADER = "X-Trace-Id";
  public static final String MDC_KEY = "traceId";

  @Override
  protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws ServletException, IOException {
    String id = accept(req.getHeader(HEADER));
    MDC.put(MDC_KEY, id);
    res.setHeader(HEADER, id);
    try {
      chain.doFilter(req, res);
    } finally {
      MDC.remove(MDC_KEY);
    }
  }

  static String accept(String incoming) {
    if (incoming != null && incoming.matches("[A-Za-z0-9-]{8,64}")) return incoming;
    return UUID.randomUUID().toString().replace("-", "");
  }
}
