package app.crm.kyc.web;

import app.crm.common.trace.TraceIdFilter;
import app.crm.identity.api.PortalAuth;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 证件上传（{@code POST /api/portal/kyc}）在<b>读请求体之前</b>的两道关（PR #29 第 2 轮 🟡2）：
 * <ol>
 *   <li>没登录：立刻 401。以前登录检查在 {@code PortalAuthInterceptor}（Spring MVC 拦截器），那时 multipart 已经被 Tomcat 整个读完了
 *       （{@code DispatcherServlet.checkMultipart} 在拦截器之前），没登录的人也能让 crm-app 收完 45 MB、占一个线程。</li>
 *   <li>同一个客户同时只能有 1 个上传：第二个立刻 409 {@code UPLOAD_IN_PROGRESS}。全站同时最多 2 个的闸在控制器里（{@link PortalKycController}），
 *       Web 的 Nginx 还有"同一 IP 2 个、全站 4 个"。</li>
 * </ol>
 * 被拒的请求体不读：{@link SlowUploadValve} 在请求结束时告诉 Tomcat 不要把剩下的读完扔掉，直接关连接。
 * 只看 Cookie（不调 {@code getParameter}，那会读请求体）。正常经 Nginx 时没登录的已在 Nginx 的 {@code auth_request} 挡掉，这里是直连 crm-app 时的同一道关。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class KycUploadGuard extends OncePerRequestFilter {
  /** 请求属性：这一关拒掉了（{@link SlowUploadValve} 看到就让 Tomcat 不读剩下的请求体、直接关连接） */
  static final String REJECTED = KycUploadGuard.class.getName() + ".rejected";
  private final PortalAuth auth;
  private final Set<Long> uploading = ConcurrentHashMap.newKeySet();

  public KycUploadGuard(PortalAuth auth) {
    this.auth = auth;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest req) {
    // 用解码、规范化后的路径（去掉 ;参数、合并 //），和 Spring 找控制器用的一样；getRequestURI() 是原样的，/api/portal/kyc;x 会被漏掉
    String path = req.getServletPath() + (req.getPathInfo() == null ? "" : req.getPathInfo());
    return !SlowUploadValve.applies(req.getMethod(), path);
  }

  @Override
  protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
    String token = null;
    if (req.getCookies() != null) {
      for (Cookie c : req.getCookies()) if ("crm_portal".equals(c.getName())) token = c.getValue();
    }
    Long id = auth.customerOf(token).orElse(null);
    if (id == null) {
      reject(req, res, 401, "NOT_SIGNED_IN", "请先登录");
      return;
    }
    if (!uploading.add(id)) {
      reject(req, res, 409, "UPLOAD_IN_PROGRESS", "上一次提交还没传完，请等它结束再提交");
      return;
    }
    try {
      chain.doFilter(req, res);
    } finally {
      uploading.remove(id);
    }
  }

  /** 只给用例用：这个客户是不是正在传 */
  public boolean uploadingForTests(long customerId) {
    return uploading.contains(customerId);
  }

  private static void reject(HttpServletRequest req, HttpServletResponse res, int status, String code, String message) throws IOException {
    res.setStatus(status);
    res.setContentType("application/json;charset=UTF-8");
    // 请求体不读了：告诉客户端（和 Nginx）这条连接用完就关
    res.setHeader("Connection", "close");
    String trace = MDC.get(TraceIdFilter.MDC_KEY);
    res.getOutputStream().write(("{\"code\":\"" + code + "\",\"message\":\"" + message + "\",\"traceId\":\"" + (trace == null ? "" : trace) + "\"}")
        .getBytes(StandardCharsets.UTF_8));
    // 马上发出去（不等请求结束）：后面 Tomcat 关连接时回应已经在路上，也不会被换成错误页
    res.flushBuffer();
    req.setAttribute(REJECTED, Boolean.TRUE);
  }
}
