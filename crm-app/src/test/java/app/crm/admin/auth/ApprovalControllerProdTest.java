package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import java.util.List;
import java.util.Set;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * 审批中心控制器的生产防护（PR #17 测试审查 🟡2 X16）：生产里测试单的三个接口（新建、模拟挂起、解除挂起）直接 404，服务一次都不调。
 * 不起 Spring（集成测试都跑在测试 profile 下，碰不到这一道）。
 */
class ApprovalControllerProdTest {
  final ApprovalAdminService svc = mock(ApprovalAdminService.class);
  final MockHttpServletRequest req = new MockHttpServletRequest();

  ApprovalController controller(String... profiles) {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles(profiles);
    return new ApprovalController(svc, env);
  }

  @Test
  @DisplayName("生产：新建测试单、模拟挂起、解除挂起都 404 HTTP_404（不是 403，控制器先拦），ApprovalAdminService 一次都没被调用")
  void 生产里测试接口都是404() {
    ApprovalController c = controller("prod");
    List<ThrowingCallable> calls = List.of(() -> c.createTest(new ApprovalController.TestCreateReq("测试", false, null), req),
        () -> c.suspend(1, new ApprovalController.SuspendReq("风控"), req), () -> c.unsuspend(1, 2, req));
    for (ThrowingCallable call : calls) {
      assertThatThrownBy(call).isInstanceOfSatisfying(BizException.class, e -> {
        assertThat(e.status()).isEqualTo(404);
        assertThat(e.code()).isEqualTo("HTTP_404");
      });
    }
    verifyNoInteractions(svc);
  }

  @Test
  @DisplayName("对照（非生产）：三个测试接口都调到服务，参数原样传下去")
  void 非生产会调服务() {
    when(svc.createTest(any(), anyString(), anyBoolean(), any())).thenReturn(9L);
    when(svc.suspendTest(any(), anyLong(), anyString())).thenReturn(3L);
    when(svc.unsuspendTest(any(), anyLong(), anyLong())).thenReturn(0);
    AdminContext ctx = new AdminContext(7, "客服K", "k@example.test", "cs", Set.of("SP-01"), "203.0.113.8", "h", false);
    req.setAttribute(AdminContext.ATTR, ctx);
    ApprovalController c = controller("test");
    assertThat(c.createTest(new ApprovalController.TestCreateReq("测试", false, null), req)).containsEntry("id", 9L);
    assertThat(c.suspend(1, new ApprovalController.SuspendReq("风控"), req)).containsEntry("suspendId", 3L);
    assertThat(c.unsuspend(1, 2, req)).containsEntry("left", 0);
    verify(svc).createTest(ctx, "测试", false, null);
    verify(svc).suspendTest(ctx, 1, "风控");
    verify(svc).unsuspendTest(ctx, 1, 2);
  }
}
