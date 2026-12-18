package app.crm.admin.auth;

import app.crm.common.audit.AuditQuery;
import app.crm.common.web.PerStaffGate;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 审计查询的每人排队（PR #18 运维安全审查 🟢6，见 {@link PerStaffGate}）：最多等查询超时再加 1 秒 */
@Configuration
class AuditGateConfig {
  @Bean
  PerStaffGate auditGate() {
    return new PerStaffGate(Duration.ofSeconds(AuditQuery.TIMEOUT_SECONDS + 1));
  }
}
