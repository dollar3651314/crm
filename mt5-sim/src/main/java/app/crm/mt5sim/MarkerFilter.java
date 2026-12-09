package app.crm.mt5sim;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 给 /api/ 响应加两个标记头：
 * <ul>
 *   <li>{@code X-Mt5-Sim: 1}：每个响应都带，表明对面是模拟器。生产的 mt-gateway 看到它就拒绝工作（生产防误用，技术方案 1.3）。</li>
 *   <li>{@code X-Mt5-Sim-Inferred: 1}：技术方案 4.4 第 14～21 项的批量接口。官方文档或真实测试服核对之前，这些接口的参数和返回形状
 *       都是"推断实现"；依赖它们的测试要在报告里单列，不算验收通过。</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class MarkerFilter extends OncePerRequestFilter {
  private final Mt5Sim sim;

  public MarkerFilter(Mt5Sim sim) {
    this.sim = sim;
  }

  public static final String SIM_HEADER = "X-Mt5-Sim";
  public static final String INFERRED_HEADER = "X-Mt5-Sim-Inferred";
  /** 推断实现的接口（技术方案 4.4 第 14、16～21 项）。另外 {@code group/get} 带 {@code group} 参数时回的组详情（第 15 项）也是推断。 */
  public static final Set<String> INFERRED = Set.of("/api/group/total", "/api/group/next", "/api/symbol/total", "/api/symbol/next",
      "/api/symbol/get_group", "/api/user/logins", "/api/user/get_batch", "/api/deal/get_batch", "/api/user/account/get_batch");

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !request.getRequestURI().startsWith("/api/");
  }

  @Override
  protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws ServletException, IOException {
    res.setHeader(SIM_HEADER, "1");
    if (isInferred(req)) res.setHeader(INFERRED_HEADER, "1");
    sim.flushDueEvents();
    chain.doFilter(req, res);
  }

  static boolean isInferred(HttpServletRequest req) {
    String uri = req.getRequestURI();
    if (INFERRED.contains(uri)) return true;
    if (!"/api/group/get".equals(uri)) return false;
    // 参数名不分大小写（和 WebApiController 一样）
    for (String name : req.getParameterMap().keySet()) if ("group".equalsIgnoreCase(name)) return true;
    return false;
  }
}
