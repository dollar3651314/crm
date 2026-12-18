package app.crm.admin.auth;

import com.eatthepath.otp.TimeBasedOneTimePasswordGenerator;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import javax.crypto.spec.SecretKeySpec;

/**
 * 员工 2FA 动态码（技术方案 8.1）：TOTP（RFC 6238），30 秒一档、6 位、HmacSHA1（Authenticator 类应用的默认），允许前后各 1 档；
 * 同一个时间步的码只能用一次（调用方记下最后用过的时间步，比它小或相等的都不认，防重放）。密钥 20 字节随机数。
 */
public final class Totp {
  public static final int STEP_SECONDS = 30;
  private static final TimeBasedOneTimePasswordGenerator GEN = new TimeBasedOneTimePasswordGenerator(Duration.ofSeconds(STEP_SECONDS), 6);
  private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

  private Totp() {}

  public static byte[] newSecret() {
    return Tokens.randomBytes(20);
  }

  public static long step(Instant t) {
    return t.getEpochSecond() / STEP_SECONDS;
  }

  /** 某个时间步的 6 位码 */
  public static String codeAt(byte[] secret, long step) {
    try {
      int c = GEN.generateOneTimePassword(new SecretKeySpec(secret, GEN.getAlgorithm()), Instant.ofEpochSecond(step * STEP_SECONDS));
      return String.format("%06d", c);
    } catch (InvalidKeyException e) {
      throw new IllegalStateException(e);
    }
  }

  /** 核对：对上了返回用掉的时间步；不对、格式错、是已经用过的时间步，返回 -1 */
  public static long verify(byte[] secret, String code, Instant now, Long lastUsedStep) {
    if (secret == null || code == null || !code.strip().matches("\\d{6}")) return -1;
    byte[] given = code.strip().getBytes(StandardCharsets.US_ASCII);
    long cur = step(now);
    for (long s = cur - 1; s <= cur + 1; s++) {
      if (lastUsedStep != null && s <= lastUsedStep) continue;
      if (MessageDigest.isEqual(codeAt(secret, s).getBytes(StandardCharsets.US_ASCII), given)) return s;
    }
    return -1;
  }

  /** Base32（RFC 4648，不带 =），Authenticator 手动输入用 */
  public static String base32(byte[] b) {
    StringBuilder sb = new StringBuilder();
    int buf = 0;
    int bits = 0;
    for (byte x : b) {
      buf = (buf << 8) | (x & 0xff);
      bits += 8;
      while (bits >= 5) {
        sb.append(ALPHABET.charAt((buf >> (bits - 5)) & 31));
        bits -= 5;
      }
    }
    if (bits > 0) sb.append(ALPHABET.charAt((buf << (5 - bits)) & 31));
    return sb.toString();
  }

  /** 扫码用的 otpauth 地址 */
  public static String otpauthUri(String issuer, String account, byte[] secret) {
    String label = URLEncoder.encode(issuer + ":" + account, StandardCharsets.UTF_8).replace("+", "%20");
    return "otpauth://totp/" + label + "?secret=" + base32(secret) + "&issuer=" + URLEncoder.encode(issuer, StandardCharsets.UTF_8).replace("+", "%20")
        + "&algorithm=SHA1&digits=6&period=" + STEP_SECONDS;
  }
}
