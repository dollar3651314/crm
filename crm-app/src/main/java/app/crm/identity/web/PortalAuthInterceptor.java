package app.crm.identity.web;

import app.crm.common.error.BizException;
import app.crm.identity.api.PortalAuth;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 门户会话：除 {@code /api/portal/auth/**} 和推广链接落地页外的 {@code /api/portal/**} 都要登录。
 * 没登录回 401（不是重定向：门户是前端路由，前端看 401 自己跳登录页）。识别到会话把客户号放进 request 属性，
 * 控制器用 {@link app.crm.identity.api.PortalCustomerId} 取，不各自解析 Cookie。
 */
@Component
public class PortalAuthInterceptor implements HandlerInterceptor {
  public static final String ATTR = app.crm.identity.api.PortalCustomerId.ATTR;

  private final PortalAuth auth;

  public PortalAuthInterceptor(PortalAuth auth) {
    this.auth = auth;
  }

  @Override
  public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
    String token = null;
    if (req.getCookies() != null) {
      for (Cookie c : req.getCookies()) if ("crm_portal".equals(c.getName())) token = c.getValue();
    }
    Long id = auth.customerOf(token).orElse(null);
    if (id == null) throw new BizException(401, "NOT_SIGNED_IN", "请先登录");
    req.setAttribute(ATTR, id);
    return true;
  }
}
