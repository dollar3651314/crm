package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.LoginOnly;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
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
import org.springframework.web.servlet.HandlerMapping;

/**
 * 后台接口（{@code /api/admin/**}，登录那几个 {@code /api/admin/auth/**} 除外）的前两道关（技术方案 8.1 一图看懂）：
 * ① IP 白名单（只认 {@link ClientIp}，为空不限制）；② 会话（Cookie 里的令牌查会话表，每次都查、不缓存，作废下一次请求就生效）。
 * 带了 {@link TestAdmin#HEADER} 的请求不看 Cookie：令牌对、这个环境开着、接口在允许列表里才放行。
 * ③ 权限点（第 1 批 C，技术方案 8.2）：接口方法（或所在类）上要有 {@link RequiresPermission} 或 {@link LoginOnly}，两个都没有的一律 403（默认拒绝，
 * 漏写注解的接口谁都调不了）；要权限点而员工没有 → 403，并单独记一条审计"越权访问"（R-31-01，AC-14-64），这条审计不随业务回滚。
 */
@Component
class AdminInterceptor implements HandlerInterceptor {
  private static final Logger log = LoggerFactory.getLogger(AdminInterceptor.class);
  static final String COOKIE = "crm_admin";
  static final String PERM_CHANGED_HEADER = "X-Perm-Changed";

  private final AdminAuthService auth;
  private final TestAdmin testAdmin;
  private final Audit audit;

  AdminInterceptor(AdminAuthService auth, TestAdmin testAdmin, Audit audit) {
    this.auth = auth;
    this.testAdmin = testAdmin;
    this.audit = audit;
  }

  /**
   * 接口声明的权限点：方法上的优先，其次类上的；{@link LoginOnly} 返回空列表；什么都没声明（或注解里一个权限点都没写）返回 null。
   * 列表里多个 = 有其中任一即可（只用于读接口，见 {@link RequiresPermission}）。
   */
  static java.util.List<String> declared(Object handler) {
    if (!(handler instanceof HandlerMethod hm)) return null;
    RequiresPermission rp = hm.getMethodAnnotation(RequiresPermission.class);
    if (rp != null) return perms(rp);
    if (hm.hasMethodAnnotation(LoginOnly.class)) return java.util.List.of();
    rp = hm.getBeanType().getAnnotation(RequiresPermission.class);
    if (rp != null) return perms(rp);
    return hm.getBeanType().isAnnotationPresent(LoginOnly.class) ? java.util.List.of() : null;
  }

  private static java.util.List<String> perms(RequiresPermission rp) {
    java.util.List<String> l = java.util.List.of(rp.value());
    return l.isEmpty() || l.stream().anyMatch(p -> p == null || p.isBlank()) ? null : l;
  }

  static String api(HttpServletRequest req) {
    Object pattern = req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
    return req.getMethod() + " " + (pattern != null ? pattern : req.getRequestURI());
  }

  @Override
  public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
    String ip = ClientIp.of(req);
    if (!auth.ipAllowed(ip)) {
      log.warn("后台请求的 IP 不在白名单（{}）", req.getRequestURI());
      throw new BizException(403, "IP_DENIED", "登录被拒：你的 IP " + ip + " 不在白名单。请联系管理员。已记日志。", java.util.Map.<String, Object>of("ip", ip));
    }
    java.util.List<String> perms = declared(handler);
    if (perms == null) {
      log.error("后台接口没声明权限点（@RequiresPermission / @LoginOnly），一律拒绝：{}", api(req));
      throw new BizException(403, "FORBIDDEN", "没有权限");
    }
    String test = req.getHeader(TestAdmin.HEADER);
    if (test != null) {
      if (!testAdmin.matches(test)) throw new BizException(401, "UNAUTHORIZED", "请重新登录");
      if (!(handler instanceof HandlerMethod hm) || !TestAdmin.ALLOWED.contains(hm.getBeanType().getSimpleName() + "#" + hm.getMethod().getName())) {
        throw new BizException(403, "TEST_ADMIN_FORBIDDEN", "测试管理员不能调用这个接口");
      }
      req.setAttribute(AdminContext.ATTR, new AdminContext(TestAdmin.STAFF_ID, TestAdmin.NAME, "", null, java.util.Set.of(), ip, null, true));
      return true;
    }
    AdminContext ctx = auth.authenticate(token(req), ip);
    req.setAttribute(AdminContext.ATTR, ctx);
    // 权限已变更（技术方案 8.2，AC-14-01）：改了角色或角色的权限点后的第一次请求照常按新权限处理，响应头带 X-Perm-Changed: 1，
    // 前端看到就提示"权限已变更"、重新拉菜单；这次请求因新权限被拒时错误码是 PERM_CHANGED。只提示一次
    boolean permChanged = auth.takePermChanged(ctx.sessionHash());
    if (permChanged) res.setHeader(PERM_CHANGED_HEADER, "1");
    String perm = String.join("/", perms);
    if (!perms.isEmpty() && perms.stream().noneMatch(ctx::has)) {
      Object vars = req.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
      String objectId = vars instanceof java.util.Map<?, ?> m && m.get("id") != null ? String.valueOf(m.get("id")) : null;
      audit.writeAlone(new Entry(Actor.staff(ctx.staffId(), ctx.name()), AdminAuthService.CATEGORY, null, objectId, "越权访问", null, null,
          java.util.Map.of("api", api(req), "perm", perm), ip, null, false));
      if (permChanged) throw new BizException(403, "PERM_CHANGED", "权限已变更", java.util.Map.<String, Object>of("perm", perm));
      throw new BizException(403, "FORBIDDEN", "没有权限", java.util.Map.<String, Object>of("perm", perm));
    }
    return true;
  }

  static String token(HttpServletRequest req) {
    if (req.getCookies() == null) return null;
    for (Cookie c : req.getCookies()) if (COOKIE.equals(c.getName())) return c.getValue();
    return null;
  }
}
