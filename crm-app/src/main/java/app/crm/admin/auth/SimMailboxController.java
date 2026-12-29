package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.LoginOnly;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.common.guard.NonProductionOnly;
import app.crm.common.guard.ProductionGuard;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台"模拟邮箱（仅测试环境）"页的接口（crm-sim-mailbox#1，Amos"做模拟邮箱页面"）：测试服的信都进 mt5-sim 的假邮箱，
 * 以前要 Amos 在服务器上 {@code crm sim-mails <邮箱>} 再转给测试经理，验证码 5 分钟内常常转不完；现在超管在后台直接看。
 * <ul>
 *   <li>生产三道（同 {@link DemoOpsController}）：① 类上的非生产 profile，生产配置根本不注册（请求 404）；② {@link NonProductionOnly}：万一注册了，
 *       ProductionGuard 拒绝启动；③ 方法里再按 {@link ProductionGuard#isProduction} 判一次，生产一律 404。</li>
 *   <li>只有超管（角色 sa）能看：非超管哪怕有全部权限点也 403，并记一条"越权访问"（同后台拦截器的写法）。测试管理员不在允许列表，拦截器先 403。</li>
 *   <li>每次查看记一条审计"查看模拟邮箱"（谁、几点、查的哪个邮箱、几封、可不可用；不记正文和验证码）。</li>
 *   <li>只读：只有这一个 GET，不删信、不发信。mt5-sim 不在 → {@code available=false}（页面提示"模拟邮箱不可用"，不报 500）。</li>
 *   <li>日志里不打印正文、验证码、链接（这个类不写日志；读信失败的日志在 {@link SimMailboxClient}，只写失败种类）。</li>
 * </ul>
 */
@RestController
@Profile(ProductionGuard.NON_PROD)
@NonProductionOnly
class SimMailboxController {
  /** 最多给几封（新的在前） */
  static final int LIMIT = 20;
  static final int EMAIL_MAX = 254;
  static final String ACTION = "查看模拟邮箱";
  private static final Pattern EMAIL = Pattern.compile("[^@\\s/?#&]+@[A-Za-z0-9.-]+");
  /** 链接：http(s):// 到空白、引号、尖括号或中文标点为止；末尾的英文标点不算 */
  private static final Pattern LINK = Pattern.compile("https?://[^\\s<>\"'，。；）】、]+");
  /**
   * 验证码：单独的 6 位数字——前后不能紧挨英文字母、数字、连字符、下划线（APR-261229 这类单号里的 6 位不算，测试经理 2026-12 发现）；
   * 链接里的数字先去掉再找。中文紧挨着算（"验证码123456"）。
   */
  private static final Pattern CODE = Pattern.compile("(?<![A-Za-z0-9_-])(\\d{6})(?![A-Za-z0-9_-])");

  private final SimMailboxClient client;
  private final Audit audit;
  private final boolean production;

  SimMailboxController(SimMailboxClient client, Audit audit, Environment env) {
    this.client = client;
    this.audit = audit;
    this.production = ProductionGuard.isProduction(env);
  }

  /** 这个环境有没有模拟邮箱页（"我是谁"给前端决定显不显示菜单）：只在非生产 */
  boolean enabled() {
    return !production;
  }

  @LoginOnly
  @GetMapping("/api/admin/sim-mailbox")
  Map<String, Object> list(@RequestParam(required = false) String to, HttpServletRequest req) {
    if (production) throw new BizException(404, "HTTP_404", "没有这个接口");
    AdminContext ctx = AdminContext.of(req);
    if (!ctx.superAdmin()) {
      audit.writeAlone(new Entry(Actor.staff(ctx.staffId(), ctx.name()), AdminAuthService.CATEGORY, null, null, "越权访问", null, null,
          Map.of("api", "GET /api/admin/sim-mailbox", "perm", "超管"), ctx.ip(), null, false));
      throw new BizException(403, "FORBIDDEN", "没有权限：模拟邮箱只给超管看");
    }
    String addr = to == null ? "" : to.strip();
    if (addr.length() > EMAIL_MAX || (!addr.isEmpty() && !EMAIL.matcher(addr).matches())) {
      throw new BizException(400, "BAD_EMAIL", "邮箱格式不对");
    }
    SimMailboxClient.Result r = client.fetch(addr);
    List<Map<String, Object>> mails = new ArrayList<>();
    List<SimMailboxClient.Mail> all = r.mails();
    for (int i = all.size() - 1; i >= 0 && mails.size() < LIMIT; i--) mails.add(view(all.get(i)));
    Map<String, Object> extra = new LinkedHashMap<>();
    extra.put("simRecipient", addr.isEmpty() ? "（全部收件人）" : addr);
    extra.put("simMails", mails.size());
    extra.put("simAvailable", r.available());
    audit.writeAlone(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "系统", "sim_mailbox", null, ACTION, null, null, extra, ctx.ip(), null, false));
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("available", r.available());
    out.put("limit", LIMIT);
    out.put("mails", mails);
    return out;
  }

  private static Map<String, Object> view(SimMailboxClient.Mail m) {
    Map<String, Object> v = new LinkedHashMap<>();
    v.put("id", m.id());
    v.put("to", m.to());
    v.put("subject", m.subject());
    v.put("receivedAt", m.receivedAt());
    v.put("text", m.text());
    v.put("codes", codes(m.text()));
    v.put("links", links(m.text()));
    return v;
  }

  /** 正文里的链接（按出现顺序、去重；末尾的英文标点去掉） */
  static List<String> links(String text) {
    LinkedHashSet<String> out = new LinkedHashSet<>();
    if (text == null) return List.of();
    Matcher m = LINK.matcher(text);
    while (m.find()) out.add(m.group().replaceAll("[.,;:!?)\\]}]+$", ""));
    return List.copyOf(out);
  }

  /** 正文里的 6 位验证码（去掉链接后找；按出现顺序、去重） */
  static List<String> codes(String text) {
    LinkedHashSet<String> out = new LinkedHashSet<>();
    if (text == null) return List.of();
    Matcher m = CODE.matcher(LINK.matcher(text).replaceAll(" "));
    while (m.find()) out.add(m.group(1));
    return List.copyOf(out);
  }
}
