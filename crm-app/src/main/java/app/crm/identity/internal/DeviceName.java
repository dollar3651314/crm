package app.crm.identity.internal;

import java.util.Locale;

/**
 * 登录记录的"设备"（crm-batch-b#1，遗留客户与门户 3；原型客户档案"登录记录"的"设备"列）：从 User-Agent 认出"浏览器 / 系统"，例如 {@code Chrome / Windows}、
 * {@code Safari / iPhone}。只存这一小段、不存原文（原文能拼出指纹，也可能很长）；认不出的那一半写 {@code Other}，没有 User-Agent 回 null（页面显示"—"）。
 * 只用来给员工看个大概，不做风控判断：User-Agent 是客户端自己报的，能随便改。
 */
final class DeviceName {
  /** 存进库的最大长度（customer_login_log.device 是 VARCHAR(64)） */
  static final int MAX = 64;

  private DeviceName() {}

  static String of(String userAgent) {
    if (userAgent == null || userAgent.isBlank()) return null;
    String ua = userAgent.toLowerCase(Locale.ROOT);
    String s = browser(ua) + " / " + os(ua);
    return s.length() > MAX ? s.substring(0, MAX) : s;
  }

  /** 顺序有讲究：Edge、Opera、微信、三星的 UA 里也有 Chrome；Chrome 的 UA 里也有 Safari */
  static String browser(String ua) {
    if (ua.contains("micromessenger/")) return "WeChat";
    if (ua.contains("edg/") || ua.contains("edga/") || ua.contains("edgios/")) return "Edge";
    if (ua.contains("opr/") || ua.contains("opera")) return "Opera";
    if (ua.contains("samsungbrowser/")) return "Samsung Internet";
    if (ua.contains("firefox/") || ua.contains("fxios/")) return "Firefox";
    if (ua.contains("chrome/") || ua.contains("crios/")) return "Chrome";
    if (ua.contains("safari/") && ua.contains("version/")) return "Safari";
    return "Other";
  }

  /** iPad 上的 Safari 默认报桌面版（Macintosh），认成 macOS，不另猜 */
  static String os(String ua) {
    if (ua.contains("iphone")) return "iPhone";
    if (ua.contains("ipad")) return "iPad";
    if (ua.contains("android")) return "Android";
    if (ua.contains("windows")) return "Windows";
    if (ua.contains("mac os x") || ua.contains("macintosh")) return "macOS";
    if (ua.contains("cros")) return "ChromeOS";
    if (ua.contains("linux")) return "Linux";
    return "Other";
  }
}
