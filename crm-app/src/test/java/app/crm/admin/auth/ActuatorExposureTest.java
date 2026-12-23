package app.crm.admin.auth;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 第 8 批 B8-5（13.8 第 5 条"公网访问 /actuator/env → 404"）：crm-app 自己只放出 health，env、配置、堆转储这些一律 404。
 * Nginx 那一层（/actuator 不转给 crm-app、直接 404）由 scripts/web-tls-check.sh 用真 Nginx 核。
 */
class ActuatorExposureTest extends ApprovalTestSupport {

  @Test
  @DisplayName("B8-5 /actuator 下只放出 health：env、configprops、heapdump、beans、mappings、loggers、threaddump 都是 404（看得到配置和内存的那些进不来）")
  void onlyHealthExposed() throws Exception {
    mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    for (String p : new String[] {"env", "env/CRM_DB_PASSWORD", "configprops", "heapdump", "beans", "mappings", "loggers", "threaddump"}) {
      mvc.perform(get("/actuator/" + p)).andExpect(status().isNotFound());
    }
  }
}
