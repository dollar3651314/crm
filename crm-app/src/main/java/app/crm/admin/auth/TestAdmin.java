package app.crm.admin.auth;

import app.crm.common.guard.ProductionGuard;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 测试管理员（开发计划 07 第 2 节；照 Trading {@code admin/security/TestAdmin}）：只在测试环境，给 GitHub 上的 staging-e2e 调后台接口，不用登录。
 * <ul>
 *   <li>凭据：请求头 {@value #HEADER}。令牌由 Amos 用密码管理器生成，填进 GitHub {@code staging} 环境的密钥；服务器只存 SHA-256
 *       （{@code CRM_TEST_ADMIN_TOKEN_SHA256} → {@code crm.e2e.admin-token-sha256}），定长比较。仓库、日志里都没有原文。</li>
 *   <li>只在非生产 profile 下认；生产配置里出现这个哈希就拒绝启动（{@link ProductionGuard}）。</li>
 *   <li>IP 白名单照样检查。接口用"允许列表"（{@link #ALLOWED}，类名#方法名），没列的一律 403；重置 2FA、员工与角色、白名单等一律不在里面。
 *       审计里经办人记"测试管理员"。</li>
 * </ul>
 */
@Component
public class TestAdmin {
  public static final String HEADER = "X-Crm-Test-Admin";
  public static final long STAFF_ID = 0L;
  public static final String NAME = "测试管理员";
  /** 测试管理员能调的后台接口：第 1 批 B 只有"我是谁"（staging-e2e 冒烟用），以后按运维安全出的 staging-e2e 用例逐个加 */
  static final Set<String> ALLOWED = Set.of("AdminMeController#me");

  private static final Logger log = LoggerFactory.getLogger(TestAdmin.class);
  private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");
  private final byte[] hash;

  public TestAdmin(@Value("${crm.e2e.admin-token-sha256:}") String sha256, Environment env) {
    String h = sha256 == null ? "" : sha256.strip().toLowerCase(Locale.ROOT);
    if (!h.isEmpty() && !HEX64.matcher(h).matches()) {
      log.error("CRM_TEST_ADMIN_TOKEN_SHA256 格式不对（要 64 位十六进制），测试管理员不开");
      h = "";
    }
    boolean on = !h.isEmpty() && !ProductionGuard.isProduction(env);
    this.hash = on ? HexFormat.of().parseHex(h) : null;
    if (on) log.warn("测试管理员已开（非生产）");
  }

  public boolean enabled() {
    return hash != null;
  }

  boolean matches(String token) {
    if (token == null || token.isBlank() || hash == null) return false;
    try {
      return MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(token.strip().getBytes(StandardCharsets.UTF_8)), hash);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
