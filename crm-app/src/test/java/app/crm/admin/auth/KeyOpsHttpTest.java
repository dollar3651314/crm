package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.crypto.DocCrypto;
import tools.jackson.databind.json.JsonMapper;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * 第 7 批 B7-6 第二次交付 / 第 8 批 B8-8：{@code crm verify-keys} 的 crm-app 一半（{@code /internal/ops/verify-keys}）。
 * 输入的密钥只在内存里核对 {@code doc_key_check}：不补样本、不发提醒；审计一条「核对证件密钥」只有结论；响应、审计里都搜不到输入的值。
 * <p>仅测试：对的那组是测试配置里的假密钥（{@link DocCrypto#TEST_KEY_V1} 等），错的那组运行时随机生成。
 */
class KeyOpsHttpTest extends AdminTestSupport {
  static final SecureRandom RANDOM = new SecureRandom();
  static final String GOOD_KEYS = "v1:" + DocCrypto.TEST_KEY_V1 + ",v2:" + DocCrypto.TEST_KEY_V2;
  static final Map<String, String> IDENTITY = Map.of("path", "ssh-key", "loginUser", "amos", "loginUid", "1000", "sudoUser", "amos", "tty", "pts/0",
      "sshKeyFingerprint", "SHA256:x", "loginuidLocked", "yes");
  static final String VERIFIED = "SELECT COUNT(*) FROM audit_log WHERE action = '核对证件密钥'";
  static final String REFUSED = "SELECT COUNT(*) FROM audit_log WHERE action = '拒绝·服务器命令' AND extra_json LIKE '%verify-keys%'";
  static final String ALERTS = "SELECT COUNT(*) FROM mt_alert WHERE category = 'MON_DOC_KEY'";

  @Autowired OpsController ops;

  /** 仅测试：现生成的 32 字节随机密钥（Base64） */
  static String randomKey() {
    byte[] k = new byte[32];
    RANDOM.nextBytes(k);
    return Base64.getEncoder().encodeToString(k);
  }

  ResultActions call(String operator, String keys, String hmac, boolean token) throws Exception {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("operator", operator);
    body.put("identity", IDENTITY);
    body.put("docKeys", keys);
    body.put("hmacKey", hmac);
    var b = MockMvcRequestBuilders.post("/internal/ops/verify-keys").contentType("application/json").content(JsonMapper.builder().build().writeValueAsString(body));
    if (token) b = b.header("X-Crm-Ops", ops.tokenForTests());
    return mvc.perform(b);
  }

  long count(String sql) {
    return jdbc.queryForObject(sql, Long.class);
  }

  List<Map<String, Object>> samples() {
    return jdbc.queryForList("SELECT key_version, HEX(sample_enc) e, sample_hmac, created_at_utc FROM doc_key_check ORDER BY key_version");
  }

  /** 最近一条某动作的审计（after + extra，转成字符串好搜） */
  String lastAudit(String action) {
    return jdbc.queryForObject("SELECT CONCAT(actor_type, '|', actor_name, '|', high_risk, '|', CAST(extra_json AS CHAR)) FROM audit_log WHERE action = ? ORDER BY id DESC LIMIT 1",
        String.class, action);
  }

  @Test
  @DisplayName("B8-8 verify-keys 主流程：输入对的全部版本 + HMAC → 每个版本通过；审计一条「核对证件密钥」（高危、经办人服务器命令·Amos、只有结论）；不补样本、不发提醒；响应和审计里没有输入的值")
  void allPass() throws Exception {
    var before = samples();
    long alerts = count(ALERTS);
    long verified = count(VERIFIED);
    String res = call("Amos", GOOD_KEYS, DocCrypto.TEST_HMAC_KEY, true).andExpect(status().isOk())
        .andExpect(jsonPath("$.passed").value(2)).andExpect(jsonPath("$.failed").value(0))
        .andExpect(jsonPath("$.results[0].version").value(1)).andExpect(jsonPath("$.results[0].verdict").value("通过"))
        .andExpect(jsonPath("$.results[1].version").value(2)).andExpect(jsonPath("$.results[1].pass").value(true))
        .andReturn().getResponse().getContentAsString();
    assertThat(count(VERIFIED)).isEqualTo(verified + 1);
    String a = lastAudit("核对证件密钥");
    assertThat(a).startsWith("SERVER_CMD|服务器命令·Amos|1|").contains("v1 通过；v2 通过").contains("\"failed\": 0");
    for (String v : List.of(DocCrypto.TEST_KEY_V1, DocCrypto.TEST_KEY_V2, DocCrypto.TEST_HMAC_KEY)) {
      assertThat(res).doesNotContain(v);
      assertThat(a).doesNotContain(v);
    }
    assertThat(samples()).as("不补、不改样本").isEqualTo(before);
    assertThat(count(ALERTS)).as("不发提醒").isEqualTo(alerts);
  }

  @Test
  @DisplayName("B8-8 verify-keys：v2 输错 → 只有 v2 失败（解不开）；HMAC 输错 → 两个版本都 HMAC 对不上；少输一个版本 → 那个版本失败（没有这个版本）；多输一个库里没样本的版本 → 那个版本失败（没有样本）、不补；都不发提醒、不动样本")
  void failures() throws Exception {
    var before = samples();
    long alerts = count(ALERTS);
    call("Amos", "v1:" + DocCrypto.TEST_KEY_V1 + ",v2:" + randomKey(), DocCrypto.TEST_HMAC_KEY, true).andExpect(status().isOk())
        .andExpect(jsonPath("$.passed").value(1)).andExpect(jsonPath("$.failed").value(1))
        .andExpect(jsonPath("$.results[0].pass").value(true))
        .andExpect(jsonPath("$.results[1].verdict").value("失败（解不开校验样本：这个版本的密钥不对）"));
    call("Amos", GOOD_KEYS, randomKey(), true).andExpect(status().isOk()).andExpect(jsonPath("$.failed").value(2))
        .andExpect(jsonPath("$.results[0].verdict").value("失败（HMAC 对不上：CRM_DOC_HMAC_KEY 不对）"));
    call("Amos", "v1:" + DocCrypto.TEST_KEY_V1, DocCrypto.TEST_HMAC_KEY, true).andExpect(status().isOk()).andExpect(jsonPath("$.failed").value(1))
        .andExpect(jsonPath("$.results[1].verdict").value("失败（CRM_DOC_KEYS 里没有这个版本）"));
    assertThat(lastAudit("核对证件密钥")).contains("v2 失败（CRM_DOC_KEYS 里没有这个版本）").contains("\"failed\": 1");
    // 输入里多一个库里没有样本的版本（v3）→ 那个版本失败（没有样本），且不给它补样本（启动自检才补）
    call("Amos", GOOD_KEYS + ",v3:" + randomKey(), DocCrypto.TEST_HMAC_KEY, true).andExpect(status().isOk()).andExpect(jsonPath("$.passed").value(2))
        .andExpect(jsonPath("$.failed").value(1)).andExpect(jsonPath("$.results[2].version").value(3))
        .andExpect(jsonPath("$.results[2].verdict").value("失败（库里没有这个版本的校验样本）"));
    assertThat(samples()).as("不补样本").isEqualTo(before);
    assertThat(count(ALERTS)).isEqualTo(alerts);
  }

  @Test
  @DisplayName("B8-8 verify-keys 拒绝：格式不对 → 400 KEYS_FORMAT 固定说明（不回原文）、记「拒绝·服务器命令」不带值、没有「核对证件密钥」；--operator 不合格 → 拒绝记一条；没令牌 → 404、什么都不记")
  void refusals() throws Exception {
    long verified = count(VERIFIED);
    long refused = count(REFUSED);
    String raw = randomKey(); // 忘了写 v1: 前缀，直接粘了 Base64（DocCrypto 的解析报错会带原文，不能回出去）
    String res = call("Amos", raw, DocCrypto.TEST_HMAC_KEY, true).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("KEYS_FORMAT"))
        .andReturn().getResponse().getContentAsString();
    assertThat(res).doesNotContain(raw).contains("值不显示");
    assertThat(count(REFUSED)).isEqualTo(refused + 1);
    assertThat(lastAudit("拒绝·服务器命令")).doesNotContain(raw).doesNotContain(DocCrypto.TEST_HMAC_KEY);
    call("Amos", GOOD_KEYS, "", true).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("KEYS_FORMAT"));
    assertThat(count(REFUSED)).isEqualTo(refused + 2);
    call("", GOOD_KEYS, DocCrypto.TEST_HMAC_KEY, true).andExpect(status().is4xxClientError());
    assertThat(count(REFUSED)).isEqualTo(refused + 3);
    long audits = count("SELECT COUNT(*) FROM audit_log");
    call("Amos", GOOD_KEYS, DocCrypto.TEST_HMAC_KEY, false).andExpect(status().isNotFound());
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("没令牌什么都不记").isEqualTo(audits);
    assertThat(count(VERIFIED)).as("被拒的都没核对").isEqualTo(verified);
  }
}
