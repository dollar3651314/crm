package app.crm.common.crypto;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.crypto.DocKeyCheck.Result;
import app.crm.testsupport.TestClockConfig;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 第 7 批 B7-6 证件密钥自检（技术方案 13.6"已知答案"校验，doc_key_check）：补样本、逐版本"通过 / 失败"、输错一个密钥只有那个版本失败，
 * 日志和返回里搜不到任何密钥、样本明文。
 * <p>测试用的密钥全部运行时随机生成（仅测试，《测试用的假密钥被当成泄露》经验）；用例前把表里现有的样本（上下文启动时用测试配置补的）取出来，用例后原样放回。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b76-doc-key-check")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class DocKeyCheckTest {
  static final SecureRandom RANDOM = new SecureRandom();

  @Autowired DocKeyCheck check;
  @Autowired JdbcTemplate jdbc;
  List<Map<String, Object>> saved;

  /** 仅测试：现生成的 32 字节随机密钥 */
  static byte[] key() {
    byte[] k = new byte[32];
    RANDOM.nextBytes(k);
    return k;
  }

  static final String ALERTS = "SELECT COUNT(*) FROM mt_alert WHERE category = 'MON_DOC_KEY'";

  void clearAlerts() {
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND body LIKE '%证件密钥%'");
    jdbc.update("DELETE FROM mt_alert WHERE category = 'MON_DOC_KEY'");
    jdbc.update("DELETE FROM monitor_count WHERE kind LIKE '%MON_DOC_KEY%'");
  }

  @BeforeEach
  void save() {
    clearAlerts();
    saved = jdbc.queryForList("SELECT key_version, sample_enc, sample_hmac, created_at_utc FROM doc_key_check");
    jdbc.update("DELETE FROM doc_key_check");
  }

  @AfterEach
  void restore() {
    clearAlerts();
    jdbc.update("DELETE FROM doc_key_check");
    for (Map<String, Object> r : saved) {
      jdbc.update("INSERT INTO doc_key_check (key_version, sample_enc, sample_hmac, created_at_utc) VALUES (?, ?, ?, ?)",
          r.get("key_version"), r.get("sample_enc"), r.get("sample_hmac"), r.get("created_at_utc"));
    }
  }

  static String verdicts(List<Result> rs) {
    return rs.stream().map(r -> "v" + r.version() + "=" + r.verdict()).toList().toString();
  }

  @Test
  @DisplayName("B7-6 上下文启动时已按配置给每个版本补了样本，并且自己校验通过")
  void seededOnStartup() {
    assertThat(saved).extracting(r -> ((Number) r.get("key_version")).intValue()).contains(1, 2);
  }

  @Test
  @DisplayName("B7-6 输错一个密钥 → 那个版本失败、其余通过；日志和输出里搜不到密钥、样本明文")
  void wrongKeyFailsOnlyThatVersion(CapturedOutput out) {
    byte[] k1 = key(), k2 = key(), k3 = key(), hmac = key(), wrong = key();
    DocCrypto real = new DocCrypto(Map.of(1, k1, 2, k2, 3, k3), 3, hmac);
    List<Result> seeded = check.check(real, true);
    assertThat(seeded).extracting(Result::version).containsExactly(1, 2, 3);
    assertThat(seeded).allMatch(Result::pass, "补完样本后自己校验全部通过");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM doc_key_check", Integer.class)).isEqualTo(3);

    // 演练时 Amos 填的密钥里 v2 输错了
    DocCrypto typo = new DocCrypto(Map.of(1, k1, 2, wrong, 3, k3), 3, hmac);
    List<Result> rs = check.check(typo, false);
    assertThat(verdicts(rs)).isEqualTo("[v1=通过, v2=失败（解不开校验样本：这个版本的密钥不对）, v3=通过]");
    assertThat(out.getAll()).contains("证件密钥自检 v2：失败（解不开校验样本：这个版本的密钥不对）").contains("证件密钥自检：共 3 个版本，通过 2、失败 1");

    // 日志和返回里没有任何密钥（Base64 / 十六进制两种写法）、样本明文、样本密文
    String all = out.getAll() + verdicts(rs);
    for (byte[] k : List.of(k1, k2, k3, hmac, wrong)) {
      assertThat(all).doesNotContain(Base64.getEncoder().encodeToString(k)).doesNotContain(HexFormat.of().formatHex(k));
    }
    assertThat(all).doesNotContain("crm-doc-key-check");
    byte[] enc = jdbc.queryForObject("SELECT sample_enc FROM doc_key_check WHERE key_version = 2", byte[].class);
    assertThat(all).doesNotContain(Base64.getEncoder().encodeToString(enc)).doesNotContain(HexFormat.of().formatHex(enc));
  }

  @Test
  @DisplayName("B7-6 HMAC 密钥输错 → 每个版本都失败并写明是 HMAC；少填一个版本 → 那个版本失败；演练模式不补样本")
  void hmacWrongAndMissingVersion() {
    byte[] k1 = key(), k2 = key(), hmac = key();
    check.check(new DocCrypto(Map.of(1, k1, 2, k2), 2, hmac), true);
    assertThat(verdicts(check.check(new DocCrypto(Map.of(1, k1, 2, k2), 2, key()), false)))
        .isEqualTo("[v1=失败（HMAC 对不上：CRM_DOC_HMAC_KEY 不对）, v2=失败（HMAC 对不上：CRM_DOC_HMAC_KEY 不对）]");
    assertThat(verdicts(check.check(new DocCrypto(Map.of(1, k1), 1, hmac), false))).isEqualTo("[v1=通过, v2=失败（CRM_DOC_KEYS 里没有这个版本）]");
    // 配置里多一个库里没有样本的版本：演练模式（不补）报失败、表里不多行；平时（补）补上并通过
    byte[] k3 = key();
    DocCrypto more = new DocCrypto(Map.of(1, k1, 2, k2, 3, k3), 3, hmac);
    assertThat(verdicts(check.check(more, false))).isEqualTo("[v1=通过, v2=通过, v3=失败（库里没有这个版本的校验样本）]");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM doc_key_check", Integer.class)).isEqualTo(2);
    assertThat(check.check(more, true)).allMatch(Result::pass);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM doc_key_check", Integer.class)).isEqualTo(3);
  }

  @Test
  @DisplayName("B7-6 样本挪到别的版本名下 → 失败（不会把别的版本的样本当成通过）")
  void movedSample() {
    byte[] k1 = key(), k2 = key(), hmac = key();
    DocCrypto c = new DocCrypto(Map.of(1, k1, 2, k2), 2, hmac);
    check.check(c, true);
    byte[] v1 = jdbc.queryForObject("SELECT sample_enc FROM doc_key_check WHERE key_version = 1", byte[].class);
    jdbc.update("UPDATE doc_key_check SET sample_enc = ? WHERE key_version = 2", (Object) v1);
    assertThat(verdicts(check.check(c, false))).isEqualTo("[v1=通过, v2=失败（解不开校验样本：这个版本的密钥不对）]");
  }

  /** 证件密钥自检那一类提醒邮件的正文（MONITOR_ALERT，正文含"证件密钥"） */
  List<String> alertMails() {
    return jdbc.queryForList("SELECT CONCAT(subject, '\n', COALESCE(body, '')) FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND body LIKE '%证件密钥%'", String.class);
  }

  @Test
  @DisplayName("B7-6 自检失败发提醒（Amos 12-23 定）：一个版本失败 → 提醒 1 条、级别 HIGH、邮件正文只有版本号 / 结论 / 变量名、不含密钥；再跑一次（重启）不重复；全通过 → 0 条")
  void failureRaisesOneHighAlert() {
    byte[] k1 = key(), k2 = key(), hmac = key(), wrong = key();
    DocCrypto real = new DocCrypto(Map.of(1, k1, 2, k2), 2, hmac);
    check.check(real, true);
    check.check(real, false);
    assertThat(jdbc.queryForObject(ALERTS, Long.class)).as("全通过 → 0 条").isZero();
    assertThat(alertMails()).isEmpty();

    DocCrypto typo = new DocCrypto(Map.of(1, k1, 2, wrong), 2, hmac);
    check.check(typo, false);
    check.check(typo, false); // 再启动一次：同一版本同一原因还待处理，不再加
    assertThat(jdbc.queryForList("SELECT level, open_key FROM mt_alert WHERE category = 'MON_DOC_KEY'"))
        .singleElement().satisfies(r -> {
          assertThat(r.get("level")).isEqualTo("HIGH");
          assertThat(r.get("open_key")).isEqualTo("MON:MON_DOC_KEY:v2:DECRYPT_FAILED");
        });
    assertThat(jdbc.queryForObject("SELECT body_zh FROM mt_alert WHERE category = 'MON_DOC_KEY'", String.class))
        .contains("v2").contains("解不开校验样本").contains("CRM_DOC_KEYS");
    List<String> mails = alertMails();
    assertThat(mails).isNotEmpty().allSatisfy(m -> assertThat(m).contains("v2"));
    String all = String.join("\n", mails) + jdbc.queryForList("SELECT CONCAT(title_zh, body_zh, title_en, body_en) FROM mt_alert WHERE category = 'MON_DOC_KEY'", String.class);
    for (byte[] k : List.of(k1, k2, hmac, wrong)) {
      assertThat(all).doesNotContain(Base64.getEncoder().encodeToString(k)).doesNotContain(HexFormat.of().formatHex(k));
    }
    assertThat(all).doesNotContain("crm-doc-key-check");
    int addressed = mails.size();
    check.check(typo, false);
    assertThat(alertMails()).as("重启不重复发信").hasSize(addressed);
  }
}
