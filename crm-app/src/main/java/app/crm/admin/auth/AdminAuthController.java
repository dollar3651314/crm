package app.crm.admin.auth;

import app.crm.common.web.ClientIp;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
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
  record PasswordReq(String email, String password) {}

  record TicketReq(String ticket, String code) {}

  record InviteReq(String token, String password, String code) {}

  private final AdminAuthService auth;
  private final InviteService invites;
  private final boolean secure;

  AdminAuthController(AdminAuthService auth, InviteService invites, @Value("${crm.admin.cookie-secure:true}") boolean secure) {
    this.auth = auth;
    this.invites = invites;
    this.secure = secure;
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
