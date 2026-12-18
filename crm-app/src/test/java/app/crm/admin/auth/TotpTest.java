package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TotpTest {
  @Test
  @DisplayName("RFC 6238 附录 B 的 SHA1 测试向量（截成 6 位）")
  void rfc6238() {
    byte[] k = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
    assertThat(Totp.codeAt(k, Totp.step(Instant.ofEpochSecond(59)))).isEqualTo("287082");
    assertThat(Totp.codeAt(k, Totp.step(Instant.ofEpochSecond(1111111109)))).isEqualTo("081804");
    assertThat(Totp.codeAt(k, Totp.step(Instant.ofEpochSecond(2000000000)))).isEqualTo("279037");
  }

  @Test
  @DisplayName("允许前后各 1 档；用过的时间步（含更早的）不认；格式不对不认")
  void 核对() {
    byte[] k = Totp.newSecret();
    Instant now = Instant.parse("2026-12-09T08:00:10Z");
    long s = Totp.step(now);
    assertThat(Totp.verify(k, Totp.codeAt(k, s - 1), now, null)).isEqualTo(s - 1);
    assertThat(Totp.verify(k, Totp.codeAt(k, s + 1), now, null)).isEqualTo(s + 1);
    assertThat(Totp.verify(k, Totp.codeAt(k, s), now, s)).isEqualTo(-1);
    assertThat(Totp.verify(k, Totp.codeAt(k, s - 1), now, s)).isEqualTo(-1);
    assertThat(Totp.verify(k, "12345", now, null)).isEqualTo(-1);
    assertThat(Totp.verify(k, null, now, null)).isEqualTo(-1);
  }

  @Test
  @DisplayName("Base32、otpauth 地址")
  void base32() {
    assertThat(Totp.base32("foobar".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MZXW6YTBOI");
    assertThat(Totp.otpauthUri("crm 内部后台", "f9@example.test", "foobar".getBytes(StandardCharsets.US_ASCII)))
        .startsWith("otpauth://totp/crm%20").contains("secret=MZXW6YTBOI").contains("period=30");
  }

  @Test
  @DisplayName("2FA 密钥加密：换一个员工号解不开（密文互换无效）；密钥长度不对拒绝；生产没填拒绝；非生产没填用随机临时密钥（每次不同，仓库里没有固定值）")
  void 加密() {
    var prod = new org.springframework.mock.env.MockEnvironment();
    var test = new org.springframework.mock.env.MockEnvironment();
    test.setActiveProfiles("test");
    TotpCipher c = new TotpCipher(Base64.getEncoder().encodeToString(new byte[32]), prod);
    byte[] secret = Totp.newSecret();
    byte[] enc = c.encrypt(7, secret);
    assertThat(c.decrypt(7, enc)).isEqualTo(secret);
    assertThatThrownBy(() -> c.decrypt(8, enc)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new TotpCipher("", prod)).hasMessageContaining("CRM_TOTP_KEY");
    assertThatThrownBy(() -> new TotpCipher(Base64.getEncoder().encodeToString(new byte[16]), test)).hasMessageContaining("32 字节");
    TotpCipher t1 = new TotpCipher("", test);
    TotpCipher t2 = new TotpCipher("", test);
    byte[] e1 = t1.encrypt(7, secret);
    assertThat(t1.decrypt(7, e1)).isEqualTo(secret);
    assertThatThrownBy(() -> t2.decrypt(7, e1)).isInstanceOf(IllegalStateException.class);
  }
}
