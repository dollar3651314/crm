package app.crm.identity.web;

import app.crm.common.error.BizException;
import app.crm.common.web.ClientIp;
import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.identity.api.PortalAuth;
import app.crm.identity.internal.PortalSessions;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 门户身份接口（说明书 01）。路径前缀 {@code /api/portal}，和后台 {@code /api/admin} 分开：
 * 会话 Cookie 不同、拦截器不同、限流口径不同，前台拿到的令牌打不开后台。
 * <p>返回里不放邮箱之外的个人信息；错误文案都是固定的（不回显输入，11.9）。
 */
@RestController
@RequestMapping("/api/portal/auth")
public class PortalAuthController {
  private final PortalAuth auth;
  private final PortalSessions sessions;
  private final Customers customers;
  private final Wallets wallets;

  private final app.crm.ib.api.IbInvites ibs;

  public PortalAuthController(PortalAuth auth, PortalSessions sessions, Customers customers, Wallets wallets, app.crm.ib.api.IbInvites ibs) {
    this.ibs = ibs;
    this.auth = auth;
    this.sessions = sessions;
    this.customers = customers;
    this.wallets = wallets;
  }

  /** country 只在注册发码时看（G3）：在不接受名单里 400、不发码 */
  public record CodeRequest(String email, String purpose, String country) {}

  /** promoVia 只认 LINK（前端 /promo 失败时带上，B1 来源三种）；lang 只认 zh / en（G6） */
  public record RegisterRequest(String email, String code, String password, String country, String name, String promoCode, String promoVia,
      String lang) {}

  public record LangRequest(String lang) {}

  public record LoginRequest(String email, String password) {}

  public record ResetRequest(String email, String code, String password) {}

  @PostMapping("/code")
  public Map<String, Object> code(@RequestBody CodeRequest r,
      @CookieValue(name = PortalSessions.COOKIE, required = false) String token, HttpServletRequest req) {
    String purpose = r.purpose() == null ? "register" : r.purpose();
    if ("reset".equals(purpose)) auth.sendResetCode(r.email(), ip(req));
    else if ("register".equals(purpose)) auth.sendRegisterCode(r.email(), r.country(), ip(req));
    else if ("withdraw".equalsIgnoreCase(purpose)) auth.sendWithdrawCode(signedIn(token), ip(req));
    else throw new BizException(400, "BAD_PURPOSE", "没有这种验证码");
    return Map.of("sent", true);
  }

  @PostMapping("/register")
  public ResponseEntity<Map<String, Object>> register(@RequestBody RegisterRequest r, HttpServletRequest req, HttpServletResponse res) {
    PortalAuth.SignedIn in = auth.register(new PortalAuth.Registration(r.email(), r.code(), r.password(), r.country(), r.name(), r.promoCode(),
        cookie(req, "crm_promo"), r.promoVia(), r.lang()), ip(req));
    res.addHeader(HttpHeaders.SET_COOKIE, sessionCookie(in.token()).toString());
    res.addHeader(HttpHeaders.SET_COOKIE, clearCookie("crm_promo").toString());
    return ResponseEntity.ok(body(in));
  }

  @PostMapping("/login")
  public ResponseEntity<Map<String, Object>> login(@RequestBody LoginRequest r, HttpServletRequest req, HttpServletResponse res) {
    PortalAuth.SignedIn in = auth.login(r.email(), r.password(), ip(req), req.getHeader(HttpHeaders.USER_AGENT));
    res.addHeader(HttpHeaders.SET_COOKIE, sessionCookie(in.token()).toString());
    return ResponseEntity.ok(body(in));
  }

  /**
   * 推广链接落地（AC-01-51、52）：?code=IB… 记一次点击（30 天），写 {@code crm_promo} Cookie（HttpOnly，SameSite=Lax）。
   * 码无效（格式不对、不存在、IB 停用）不落库、不动 Cookie，回 {@code {ok:false}}：之前点过的有效链接照旧算"最后一次"（第 2 轮 🟡7）。
   * 按 IP 限次，超了 429。
   */
  @GetMapping("/promo")
  public Map<String, Object> promo(@org.springframework.web.bind.annotation.RequestParam(required = false) String code,
      @org.springframework.web.bind.annotation.RequestParam(required = false) String invite, HttpServletRequest req, HttpServletResponse res) {
    // invite = "邀请下级 IB"链接的邀请码（第 5 批 B5-6）；带了就按邀请链接记，不看 code
    java.util.Optional<String> remembered = invite != null ? auth.rememberInvite(invite, ip(req)) : auth.rememberPromo(code, ip(req));
    if (remembered.isEmpty()) return Map.of("ok", false);
    String token = remembered.get();
    res.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from("crm_promo", token).httpOnly(true).secure(sessions.secure()).sameSite("Lax").path("/")
        .maxAge(app.crm.ib.api.PromoCodes.REMEMBER).build().toString());
    return Map.of("ok", true);
  }

  /**
   * 注册页显示"推荐人：R**"（G1、AC-01-01）：按 {@code crm_promo} Cookie 回当前推荐人的打码名和推广码（注册页自动填码）。
   * 只回打码名，不回邮箱、客户号（C162）；没有 Cookie 或已失效回 {@code {referrer:null}}。带 Cookie 时按 IP 限次（429 / 503）。
   */
  @GetMapping("/referrer")
  public Map<String, Object> referrer(HttpServletRequest req) {
    Map<String, Object> m = new LinkedHashMap<>();
    auth.referrer(cookie(req, "crm_promo"), ip(req)).ifPresentOrElse(r -> {
      m.put("referrer", r.maskedName());
      m.put("promoCode", r.promoCode());
    }, () -> {
      m.put("referrer", null);
      m.put("promoCode", null);
    });
    return m;
  }

  /**
   * 注册页要的常量（G3、D5）：不接受的国家、验证码有效分钟数、重发间隔秒数；注册关着时的原因（AC-01-06，开着是空串，读一次系统参数）。不用登录
   */
  @GetMapping("/config")
  public Map<String, Object> config() {
    PortalAuth.Config c = auth.config();
    return Map.of("excludedCountries", c.excludedCountries(), "codeExpireMinutes", c.codeExpireMinutes(), "resendSeconds", c.resendSeconds(),
        "registerPausedReason", c.registerPausedReason());
  }

  /** 登录后切换语言（G6）：记进 customer.portal_lang，以后发信按它。要登录 */
  @PostMapping("/lang")
  public Map<String, Object> lang(@CookieValue(name = PortalSessions.COOKIE, required = false) String token, @RequestBody LangRequest r) {
    long id = signedIn(token);
    auth.setLang(id, r.lang());
    return Map.of("ok", true);
  }

  @PostMapping("/logout")
  public ResponseEntity<Map<String, Object>> logout(@CookieValue(name = PortalSessions.COOKIE, required = false) String token, HttpServletResponse res) {
    auth.logout(token);
    res.addHeader(HttpHeaders.SET_COOKIE, clearCookie(PortalSessions.COOKIE).toString());
    return ResponseEntity.ok(Map.of("ok", true));
  }

  @PostMapping("/reset-password")
  public Map<String, Object> reset(@RequestBody ResetRequest r, HttpServletRequest req) {
    auth.resetPassword(r.email(), r.code(), r.password(), ip(req));
    return Map.of("ok", true);
  }

  /**
   * 只答"登录了没有"（PR #29 第 2 轮 🟡2）：登录了 204，没有 401，没有响应体。Web 的 Nginx 在证件上传读请求体之前用 {@code auth_request} 问这里，
   * 没登录的上传不占 Nginx 的上传名额、不进 crm-app。比 {@code /me} 轻：不查客户和钱包。PR #29 第 3 轮起门户所有带请求体的请求都先问这里；
   * 401 带 {@code X-Crm-Code: NOT_SIGNED_IN}，Nginx 照抄进它回的 JSON。
   */
  @GetMapping("/session")
  public ResponseEntity<Void> session(@CookieValue(name = PortalSessions.COOKIE, required = false) String token) {
    return auth.customerOf(token).isPresent() ? ResponseEntity.noContent().build() : ResponseEntity.status(401).header("X-Crm-Code", "NOT_SIGNED_IN").build();
  }

  @GetMapping("/me")
  public Map<String, Object> me(@CookieValue(name = PortalSessions.COOKIE, required = false) String token) {
    long id = signedIn(token);
    Customers.Customer c = customers.get(id);
    PortalAuth.Profile p = auth.profile(id);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("customerNo", c.no());
    m.put("email", c.email());
    m.put("country", c.countryCode());
    m.put("status", c.status());
    m.put("kycLocked", c.kycLocked());
    m.put("mainBalance", wallets.balance(id, Wallets.MAIN));
    m.put("commissionBalance", wallets.balance(id, Wallets.COMMISSION));
    // G6：姓名、推荐人打码名（自然流量为空）、客户经理（待分配为空）、门户语言（没记过为空）
    m.put("name", p.name());
    m.put("referrer", p.referrerMaskedName());
    m.put("accountManager", p.managerName() == null ? null : Map.of("name", p.managerName(), "email", p.managerEmail()));
    m.put("lang", p.lang());
    // 第 5 批 B5-6：是不是 IB（门户只给 IB 显示"邀请下级 IB"，R-07-01）
    m.put("isIb", ibs.isIb(id));
    return m;
  }

  private long signedIn(String token) {
    return auth.customerOf(token).orElseThrow(() -> new BizException(401, "NOT_SIGNED_IN", "请先登录"));
  }

  private Map<String, Object> body(PortalAuth.SignedIn in) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("customerNo", in.customerNo());
    m.put("next", "kyc");
    return m;
  }

  private ResponseCookie sessionCookie(String token) {
    return ResponseCookie.from(PortalSessions.COOKIE, token).httpOnly(true).secure(sessions.secure()).sameSite("Lax").path("/")
        .maxAge(Duration.ofDays(7)).build();
  }

  private ResponseCookie clearCookie(String name) {
    return ResponseCookie.from(name, "").httpOnly(true).secure(sessions.secure()).sameSite("Lax").path("/").maxAge(Duration.ZERO).build();
  }

  private static String cookie(HttpServletRequest req, String name) {
    if (req.getCookies() == null) return null;
    for (Cookie c : req.getCookies()) if (name.equals(c.getName())) return c.getValue();
    return null;
  }

  private static String ip(HttpServletRequest req) {
    return ClientIp.of(req);
  }
}
