package app.crm.common.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** 审计只增（技术方案 8.6；说明书 33 的 SJ-6）：没有改删入口；直接改、删表被触发器拦；敏感字段只写"已改"。 */
@SpringBootTest
@ActiveProfiles("test")
class AuditAppendOnlyTest {
  @Autowired
  Audit audit;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
  RequestMappingHandlerMapping mappings;

  @Test
  @DisplayName("AC-33-02 审计没有修改、删除入口；用应用连库的账号直接 UPDATE、DELETE audit_log 都失败（触发器拦，迁移账号有权限也拦）")
  void AC_33_02_只增不改不删() {
    audit.write(new Entry(Actor.system(), "系统", "x", "1", "测试", null, Map.of("a", 1), null, null, null, false));
    long id = jdbc.queryForObject("SELECT MAX(id) FROM audit_log", Long.class);
    assertThatThrownBy(() -> jdbc.update("UPDATE audit_log SET action = 'changed' WHERE id = ?", id)).hasStackTraceContaining("append-only");
    assertThatThrownBy(() -> jdbc.update("DELETE FROM audit_log WHERE id = ?", id)).hasStackTraceContaining("append-only");
    assertThat(jdbc.queryForObject("SELECT action FROM audit_log WHERE id = ?", String.class, id)).isEqualTo("测试");
    // 没有任何改、删审计的接口（列表 L12 在第 1 批 C 做，只有查询）
    mappings.getHandlerMethods().forEach((info, hm) -> {
      boolean auditPath = info.getPatternValues().stream().anyMatch(p -> p.toLowerCase().contains("audit"));
      if (auditPath) assertThat(info.getMethodsCondition().getMethods()).doesNotContain(RequestMethod.PUT, RequestMethod.DELETE, RequestMethod.PATCH);
    });
  }

  @Test
  @DisplayName("敏感字段（密码、2FA、令牌、验证码、证件号）的改前改后只写\"已改\"（SJ-3）")
  void 敏感字段只写已改() {
    audit.write(new Entry(Actor.system(), "账号与权限", "staff", "s-mask", "测试脱敏", Map.of("password", "old-secret", "name", "甲"),
        Map.of("totp", "JBSWY3DPEHPK3PXP", "code", "123456", "name", "乙"), null, null, null, false));
    var row = jdbc.queryForMap("SELECT before_json, after_json FROM audit_log WHERE object_id = 's-mask' ORDER BY id DESC LIMIT 1");
    String all = row.values().toString();
    assertThat(all).doesNotContain("old-secret").doesNotContain("JBSWY3DPEHPK3PXP").doesNotContain("123456").contains("已改").contains("乙");
  }
}
