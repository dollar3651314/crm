package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.notify.internal.NoticeRepo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 站内信写失败 → 整个审批回滚（PR #18 测试审查 🟡1 的反方向：原来只证明了"审批回滚 → 站内信回滚"）。站内信和审批同一个事务（K6），
 * 写站内信出了错（不是"已经发过"那种），审批单状态、审批步骤、审计、站内信四样都不能留下。
 */
// @MockitoSpyBean 让它另起一套 Spring 上下文：服务器命令令牌文件另用一个（同 RedisDownTest）
@TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-notice-fails")
class NoticeWriteFailsTest extends ApprovalTestSupport {
  @MockitoSpyBean
  NoticeRepo notices;

  @Test
  @DisplayName("站内信写失败：通过回 500，审批单还是\"审核中\"、没有审批步骤、没有\"通过\"的审计、没有站内信（拒绝类核副作用）")
  void 站内信写失败审批整个回滚() throws Exception {
    Who i = who("cs", "发起人W1");
    Who k = who("cs", "审核人W1");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", k).andExpect(status().isOk());
    long audit0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ?", String.valueOf(id));
    doThrow(new DataAccessResourceFailureException("站内信写失败（测试注入）")).when(notices)
        .insert(anyLong(), any(), any(), any(), any(), any(), any(), any());
    post("/api/admin/approvals/" + id + "/approve", k).andExpect(status().is5xxServerError());
    assertThat(statusOf(id)).isEqualTo("CLAIMED");
    assertThat(count("SELECT COUNT(*) FROM approval_step WHERE approval_id = ?", id)).isZero();
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ?", String.valueOf(id))).isEqualTo(audit0);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = '通过'", String.valueOf(id))).isZero();
    assertThat(count("SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id = ?", i.id())).isZero();
  }
}
