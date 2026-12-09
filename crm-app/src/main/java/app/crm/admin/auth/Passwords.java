package app.crm.admin.auth;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/** 员工密码（照 Trading Passwords）：BCrypt。邮箱不存在时也比一次，耗时一样，不能靠响应时间猜邮箱。设密码的规则（S-Q42）在邀请激活时做（第 1 批 C）。 */
public final class Passwords {
  private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder(10);
  static final String DUMMY_HASH = ENCODER.encode("dummy-password-for-timing");

  private Passwords() {}

  public static String hash(String p) {
    return ENCODER.encode(p);
  }

  public static boolean matches(String raw, String hash) {
    return raw != null && hash != null && ENCODER.matches(raw, hash);
  }
}
