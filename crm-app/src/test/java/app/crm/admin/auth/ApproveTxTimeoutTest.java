package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.time.EffectiveTime;
import app.crm.notify.internal.NoticeRepo;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * B145：审批"通过"的事务超时 30 秒（技术方案 10.5 第 4 条前半句"事务超时设 30 秒"）。
 * 不是只看注解：走真的 HTTP 通过接口，在通过的事务<b>里面</b>（写站内信那一下，和审批同一个事务，K6）看 Spring 真的给当前连接定了期限——
 * {@link ConnectionHolder#hasTimeout()} 为真、剩余秒数在 1～30 之间。JdbcTemplate 执行每条语句时就是拿这个剩余秒数设语句超时
 * （{@code DataSourceUtils.applyTimeout}），所以它在，超时就生效；注解上的 timeout 没被读到时这里 {@code hasTimeout()} 为假、用例红。
 * 提交前的 30 秒显式检查（{@code EffectiveTime} 登记的提交前回调，10.5 第 4 条后半句）由 {@code EffectiveTimeDbTest} 管，这里不重复。
 */
// @MockitoSpyBean 让它另起一套 Spring 上下文：服务器命令令牌文件另用一个（同 NoticeWriteFailsTest）
@TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-approve-timeout")
class ApproveTxTimeoutTest extends ApprovalTestSupport {
  @MockitoSpyBean
  NoticeRepo notices;

  @Test
  @DisplayName("B145：通过的事务里，当前连接带 30 秒期限（10.5 第 4 条前半句），通过照常成功")
  void 通过的事务超时30秒() throws Exception {
    Who i = who("cs", "发起人T1");
    Who k = who("cs", "审核人T1");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", k).andExpect(status().isOk());

    List<Object> seen = new CopyOnWriteArrayList<>();
    doAnswer(inv -> {
      if (TransactionSynchronizationManager.isActualTransactionActive()) {
        ConnectionHolder h = (ConnectionHolder) TransactionSynchronizationManager.getResource(jdbc.getDataSource());
        seen.add(h == null ? "没有连接" : h.hasTimeout() ? h.getTimeToLiveInSeconds() : "没有期限");
      } else {
        seen.add("不在事务里");
      }
      return inv.callRealMethod();
    }).when(notices).insert(anyLong(), any(), any(), any(), any(), any(), any(), any());

    post("/api/admin/approvals/" + id + "/approve", k).andExpect(status().isOk());

    assertThat(statusOf(id)).isEqualTo("APPROVED");
    assertThat(seen).as("通过时写了站内信（在通过的事务里），才看得到事务期限").isNotEmpty();
    assertThat(seen).as("每次都在事务里、连接带期限、剩余 1～30 秒").allSatisfy(x -> assertThat(x).asInstanceOf(InstanceOfAssertFactories.INTEGER)
        .isBetween(1, ApprovalAdminService.APPROVE_TX_TIMEOUT_SECONDS));
    assertThat(ApprovalAdminService.APPROVE_TX_TIMEOUT_SECONDS).as("10.5 第 4 条：30 秒，和提交前检查同一个数").isEqualTo(30)
        .isEqualTo((int) EffectiveTime.MAX_HOLD.toSeconds());
  }
}
