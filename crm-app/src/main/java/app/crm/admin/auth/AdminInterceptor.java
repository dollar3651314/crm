package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.common.web.ClientIp;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 后台接口（{@code /api/admin/**}，登录那几个 {@code /api/admin/auth/**} 除外）的前两道关（技术方案 8.1 一图看懂）：
 * ① IP 白名单（只认 {@link ClientIp}，为空不限制）；② 会话（Cookie 里的令牌查会话表，每次都查、不缓存，作废下一次请求就生效）。
 * 带了 {@link TestAdmin#HEADER} 的请求不看 Cookie：令牌对、这个环境开着、接口在允许列表里才放行。
 * 第 ③ 道（权限点，没声明一律 403）在第 1 批 C 接上。
 */
@Component
class AdminInterceptor implements HandlerInterceptor {
  private static final Logger log = LoggerFactory.getLogger(AdminInterceptor.class);
  static final String COOKIE = "crm_admin";

  private final AdminAuthService auth;
  private final TestAdmin testAdmin;

  AdminInterceptor(AdminAuthService auth, TestAdmin testAdmin) {
    this.auth = auth;
    this.testAdmin = testAdmin;
  }

  @Override
  public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
    String ip = ClientIp.of(req);
    if (!auth.ipAllowed(ip)) {
      log.warn("后台请求的 IP 不在白名单（{}）", req.getRequestURI());
      throw new BizException(403, "IP_DENIED", "登录被拒：你的 IP " + ip + " 不在白名单。请联系管理员。已记日志。", java.util.Map.<String, Object>of("ip", ip));
    }
    String test = req.getHeader(TestAdmin.HEADER);
    if (test != null) {
      if (!testAdmin.matches(test)) throw new BizException(401, "UNAUTHORIZED", "请重新登录");
      if (!(handler instanceof HandlerMethod hm) || !TestAdmin.ALLOWED.contains(hm.getBeanType().getSimpleName() + "#" + hm.getMethod().getName())) {
        throw new BizException(403, "TEST_ADMIN_FORBIDDEN", "测试管理员不能调用这个接口");
      }
      req.setAttribute(AdminContext.ATTR, new AdminContext(TestAdmin.STAFF_ID, TestAdmin.NAME, "", null, ip, null, true));
      return true;
    }
    req.setAttribute(AdminContext.ATTR, auth.authenticate(token(req), ip));
    return true;
  }

  static String token(HttpServletRequest req) {
    if (req.getCookies() == null) return null;
    for (Cookie c : req.getCookies()) if (COOKIE.equals(c.getName())) return c.getValue();
    return null;
  }
}
