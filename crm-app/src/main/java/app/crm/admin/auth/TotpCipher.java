package app.crm.admin.auth;

import app.crm.common.guard.ProductionGuard;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 员工 2FA 密钥加密存（技术方案 8.1、11.1 的 {@code CRM_TOTP_KEY}）：AES-256-GCM，每次新的 12 字节随机 nonce，员工号放进附加认证数据
 * （两个员工的密文互换会解密失败）。存的是 nonce + 密文。密钥只从环境变量 {@code CRM_TOTP_KEY} 来，仓库里没有值（PR #8 运维安全 🟡3）：
 * 生产、测试服由 Amos 生成后填进 .env，CI 每次随机生成；生产没填拒绝启动（ProductionGuard）。
 * 只有非生产 profile 又没填时（本机跑单元测试），启动时随机生成一个只在内存里的密钥并记警告——重启后已绑的 2FA 全都解不开，所以测试服必须填。
 */
@Component
public class TotpCipher {
  private static final int NONCE = 12;
  private final SecretKeySpec key;

  public TotpCipher(@Value("${crm.admin.totp-key:}") String base64Key, Environment env) {
    byte[] k;
    if ((base64Key == null || base64Key.isBlank()) && !ProductionGuard.isProduction(env)) {
      k = Tokens.randomBytes(32);
      LoggerFactory.getLogger(TotpCipher.class).warn("没填 CRM_TOTP_KEY：用启动时随机生成的临时密钥（只在内存里，重启后已绑的 2FA 全部解不开；只适合本机测试）");
    } else {
      k = base64Key == null || base64Key.isBlank() ? new byte[0] : Base64.getDecoder().decode(base64Key.strip());
    }
    if (k.length != 32) throw new IllegalStateException("CRM_TOTP_KEY 要是 32 字节的 Base64（AES-256）");
    this.key = new SecretKeySpec(k, "AES");
  }

  public byte[] encrypt(long staffId, byte[] secret) {
    try {
      byte[] nonce = Tokens.randomBytes(NONCE);
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
      c.updateAAD(aad(staffId));
      byte[] ct = c.doFinal(secret);
      return ByteBuffer.allocate(NONCE + ct.length).put(nonce).put(ct).array();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("2FA 密钥加密失败", e);
    }
  }

  public byte[] decrypt(long staffId, byte[] stored) {
    try {
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, stored, 0, NONCE));
      c.updateAAD(aad(staffId));
      return c.doFinal(stored, NONCE, stored.length - NONCE);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("2FA 密钥解不开（密钥不对或密文被换过）", e);
    }
  }

  private static byte[] aad(long staffId) {
    return ("staff:" + staffId).getBytes(StandardCharsets.US_ASCII);
  }
}
