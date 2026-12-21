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

  /**
   * 回过推断标记的次数（只增不减，/sim/reset 也不清）。测试框架在每个用例前后各读一次，差值 > 0 就说明这个用例运行时碰到了推断实现的接口
   * （第 1 批：验收对照检查按它核对 dependsOnInferred，替代"在用例文件里搜命令名"的静态扫）。同一 JVM 里的测试直接读 {@link #inferredHits()}，
   * 容器里的用 GET /sim/inferred-hits。
   */
  private static final java.util.concurrent.atomic.AtomicLong HITS = new java.util.concurrent.atomic.AtomicLong();

  public static long inferredHits() {
    return HITS.get();
  }

  /** 调用来源头（crm-app CallOrigin → mt-gateway 原样转）：值是 {@link #JOB_ORIGIN} 的是 crm-app 定时任务发起的 */
  public static final String ORIGIN_HEADER = "X-Crm-Origin";
  public static final String JOB_ORIGIN = "job";

  /**
   * 后台任务（带 {@code X-Crm-Origin: job}）碰到推断实现的次数，按接口分（只增不减，/sim/reset 也不清；#94 审查第 1 条）。
   * 这些不计进 {@link #inferredHits()}：后台任务什么时候跑和正在跑哪个用例无关，不能算到用例头上；e2e 收尾把它写进报告，覆盖检查单列一栏照样显示。
   * 响应头照样带 {@code X-Mt5-Sim-Inferred}。
   */
  private static final java.util.concurrent.ConcurrentSkipListMap<String, java.util.concurrent.atomic.AtomicLong> JOB_HITS =
      new java.util.concurrent.ConcurrentSkipListMap<>();

  public static java.util.Map<String, Long> jobInferredHits() {
    java.util.Map<String, Long> out = new java.util.TreeMap<>();
    JOB_HITS.forEach((k, v) -> out.put(k, v.get()));
    return out;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !request.getRequestURI().startsWith("/api/");
  }

  @Override
  protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws ServletException, IOException {
    res.setHeader(SIM_HEADER, "1");
    if (isInferred(req)) {
      res.setHeader(INFERRED_HEADER, "1");
      if (JOB_ORIGIN.equals(req.getHeader(ORIGIN_HEADER))) {
        JOB_HITS.computeIfAbsent(req.getRequestURI().substring("/api/".length()), k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
      } else {
        HITS.incrementAndGet();
      }
    }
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
