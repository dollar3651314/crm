package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 提醒邮箱的安全提醒和改动同一个事务（外包第 1 轮审查 🟡2）：排"提醒收件人被改"那封信失败时，添加 / 删除整个回滚——
 * 表、高危审计、测试邮件都不留下（以前在事务提交之后才排信，排失败就"改了却没有安全提醒"）。
 */
// @MockitoSpyBean 让它另起一套 Spring 上下文：服务器命令令牌文件另用一个（同 NoticeWriteFailsTest）
@TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-alert-fails")
@app.crm.arch.RestoresSharedRows("alert_recipient")
class AlertMailFailsTest extends ApprovalTestSupport {
  @MockitoSpyBean
  TemplateMailer mailer;

  @Test
  @DisplayName("🟡2：排安全提醒失败 → 添加回 500，没有新行、没有审计、没有测试邮件；删除回 500，那一行还在、没有审计")
  void 安全提醒排不进去整个回滚() throws Exception {
    jdbc.update("DELETE FROM alert_recipient");
    String role = "alert_fail_" + app.crm.testsupport.TestNames.suffix();
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?,?, 'ALL', 0, 'ACTIVE', UTC_TIMESTAMP(3))", role, role);
    jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?, 'XT-04')", roleId(role));
    Who can = who(role, "排信失败");
    postJson("/api/admin/alert-recipients", OFFICE_IP, Map.of("category", "MT5", "email", "a@example.test"), can.c()).andExpect(status().isOk());
    postJson("/api/admin/alert-recipients", OFFICE_IP, Map.of("category", "MT5", "email", "b@example.test"), can.c()).andExpect(status().isOk());
    long id = count("SELECT MAX(id) FROM alert_recipient");

    doThrow(new DataAccessResourceFailureException("发件箱写失败（测试注入）")).when(mailer).alertAlso(eq(TemplateKey.ALERT_CHANGED), any(), any());
    long rows = count("SELECT COUNT(*) FROM alert_recipient");
    long audits = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'alert_recipient'");
    long tests = count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'ALERT_TEST'");
    postJson("/api/admin/alert-recipients", OFFICE_IP, Map.of("category", "MT5", "email", "c@example.test"), can.c()).andExpect(status().is5xxServerError());
    assertThat(count("SELECT COUNT(*) FROM alert_recipient")).isEqualTo(rows);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'alert_recipient'")).isEqualTo(audits);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'ALERT_TEST'")).as("测试邮件和添加同一事务，也回滚").isEqualTo(tests);

    mvc.perform(delete("/api/admin/alert-recipients/" + id).cookie(can.c()).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    })).andExpect(status().is5xxServerError());
    assertThat(count("SELECT COUNT(*) FROM alert_recipient")).isEqualTo(rows);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM alert_recipient WHERE id = ?", Long.class, id)).isOne();
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'alert_recipient'")).isEqualTo(audits);
  }
}
