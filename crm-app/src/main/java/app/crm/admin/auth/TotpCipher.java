package app.crm.admin.auth;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 员工 2FA 密钥加密存（技术方案 8.1、11.1 的 {@code CRM_TOTP_KEY}）：AES-256-GCM，每次新的 12 字节随机 nonce，员工号放进附加认证数据
 * （两个员工的密文互换会解密失败）。存的是 nonce + 密文。密钥只由 Amos 在服务器上填；开发、CI、测试环境用仓库里的固定假值，
 * 生产认出这个假值就拒绝启动（ProductionGuard）。
 */
@Component
public class TotpCipher {
  private static final int NONCE = 12;
  private final SecretKeySpec key;

  public TotpCipher(@Value("${crm.admin.totp-key:}") String base64Key) {
    byte[] k = base64Key == null || base64Key.isBlank() ? new byte[0] : Base64.getDecoder().decode(base64Key.strip());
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
