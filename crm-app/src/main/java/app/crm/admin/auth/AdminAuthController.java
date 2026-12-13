package app.crm.admin.auth;

import app.crm.common.web.ClientIp;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台登录接口（原型 v6 登录页：邮箱 + 密码 → 2FA 6 位码；2FA 被重置过的 → 先验邮箱验证码、再绑新的 2FA → 回到输 2FA）。
 * 会话令牌只放 Cookie（HttpOnly、SameSite=Lax、生产 Secure，路径 /api/），不放网址、不回给页面（11.9）。
 */
@RestController
@RequestMapping("/api/admin/auth")
class AdminAuthController {
  private static final Logger log = LoggerFactory.getLogger(AdminAuthController.class);
  /** 会话查询回 401 / 403 时用这个响应头带错误码，Web 的 Nginx 用 auth_request_set 取出来写进它回给浏览器的 JSON */
  static final String CODE_HEADER = "X-Crm-Code";

  record PasswordReq(String email, String password) {}

  record TicketReq(String ticket, String code) {}

  record InviteReq(String token, String password, String code) {}

  private final AdminAuthService auth;
  private final InviteService invites;
  private final TestAdmin testAdmin;
  private final boolean secure;

  AdminAuthController(AdminAuthService auth, InviteService invites, TestAdmin testAdmin, @Value("${crm.admin.cookie-secure:true}") boolean secure) {
    this.auth = auth;
    this.invites = invites;
    this.testAdmin = testAdmin;
    this.secure = secure;
  }

  /**
   * 只答"这个请求能不能进后台"（PR #29 第 3 轮 🟡1）：Web 的 Nginx 对带请求体的后台请求在读请求体之前用 {@code auth_request} 问这里，
   * 没登录的人就不能挂着请求体占后台的名额。顺序和 {@link AdminInterceptor} 一样：先 IP 白名单（不在 → 403 IP_DENIED），再测试管理员请求头，
   * 再会话（无效 → 401 + 和拦截器一样的错误码）；都过了 204。没有响应体，错误码放在 {@value #CODE_HEADER} 头里。
   * 只读：不作废空闲的会话、不刷新活跃时间、不消费"权限已变更"。取不到真实 IP（生产入口代理没配好）时放行，让随后的请求照原样回 503。
   */
  @GetMapping("/session")
  ResponseEntity<Void> session(HttpServletRequest req) {
    String ip = ClientIp.of(req);
    try {
      if (!auth.ipAllowed(ip)) {
        log.warn("后台请求的 IP 不在白名单（会话查询，{}）", req.getHeader("X-Original-URI"));
        return ResponseEntity.status(403).header(CODE_HEADER, "IP_DENIED").build();
      }
    } catch (app.crm.common.error.BizException e) {
      return ResponseEntity.noContent().build();
    }
    String test = req.getHeader(TestAdmin.HEADER);
    String problem = test != null ? (testAdmin.matches(test) ? null : "UNAUTHORIZED") : auth.sessionProblem(AdminInterceptor.token(req));
    return problem == null ? ResponseEntity.noContent().build() : ResponseEntity.status(401).header(CODE_HEADER, problem).build();
  }

  // 接受邀请（R-14-06）：令牌放在请求体里，不放网址
  @PostMapping("/invite/check")
  InviteService.Info inviteCheck(@RequestBody InviteReq r, HttpServletRequest req) {
    return invites.check(r.token(), ClientIp.of(req));
  }

  @PostMapping("/invite/password")
  AdminAuthService.NewSecret invitePassword(@RequestBody InviteReq r, HttpServletRequest req) {
    return invites.setPassword(r.token(), r.password(), ClientIp.of(req));
  }

  @PostMapping("/invite/confirm")
  Map<String, Object> inviteConfirm(@RequestBody InviteReq r, HttpServletRequest req) {
    invites.confirm(r.token(), r.code(), ClientIp.of(req));
    return Map.of("activated", true);
  }

  @PostMapping("/login")
  AdminAuthService.Step login(@RequestBody PasswordReq r, HttpServletRequest req) {
    return auth.password(r.email(), r.password(), ClientIp.of(req));
  }

  @PostMapping("/totp")
  Map<String, Object> totp(@RequestBody TicketReq r, HttpServletRequest req, HttpServletResponse res) {
    AdminAuthService.Login l = auth.totp(r.ticket(), r.code(), ClientIp.of(req));
    res.addHeader("Set-Cookie", cookie(l.token(), AdminAuthService.SESSION_TTL).toString());
    return Map.of("staffId", l.staffId(), "name", l.name());
  }

  @PostMapping("/rebind/send-code")
  Map<String, Object> sendCode(@RequestBody TicketReq r, HttpServletRequest req) {
    auth.sendRebindCode(r.ticket(), ClientIp.of(req));
    return Map.of("sent", true);
  }

  @PostMapping("/rebind/verify-code")
  AdminAuthService.NewSecret verifyCode(@RequestBody TicketReq r, HttpServletRequest req) {
    return auth.verifyRebindCode(r.ticket(), r.code(), ClientIp.of(req));
  }

  @PostMapping("/rebind/confirm")
  AdminAuthService.Step confirm(@RequestBody TicketReq r, HttpServletRequest req) {
    return auth.confirmRebind(r.ticket(), r.code(), ClientIp.of(req));
  }

  @PostMapping("/logout")
  Map<String, Object> logout(HttpServletRequest req, HttpServletResponse res) {
    auth.logout(AdminInterceptor.token(req));
    res.addHeader("Set-Cookie", cookie("", Duration.ZERO).toString());
    return Map.of("ok", true);
  }

  private ResponseCookie cookie(String value, Duration maxAge) {
    return ResponseCookie.from(AdminInterceptor.COOKIE, value).httpOnly(true).secure(secure).sameSite("Lax").path("/api/").maxAge(maxAge).build();
  }
}
