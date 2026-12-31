package app.crm.recon.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.recon.internal.RestoreOrphanService;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** crm-a-batch#1#6：后台"恢复后孤儿差异"导入，同一个员工同时只能导入一份；别的员工不受影响；导完（成功或出错）都放开 */
class OrphanImportGuardUnitTest {
  static MockHttpServletRequest as(long staffId) {
    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/admin/funds/restore-check/orphans/import");
    req.setAttribute(AdminContext.ATTR, new AdminContext(staffId, "财务" + staffId, "f" + staffId + "@example.test", "fin", Set.of("ZJ-06"), "203.0.113.8", "h", false));
    return req;
  }

  @Test
  @DisplayName("同一个员工第二个导入立刻 409 UPLOAD_IN_PROGRESS；别的员工照常；第一个导完后能再导；出错也放开")
  void 每人同时一个() throws Exception {
    RestoreOrphanService svc = mock(RestoreOrphanService.class);
    CountDownLatch inside = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    when(svc.importPayouts(any(), anyString(), anyString())).thenAnswer(inv -> {
      AdminContext ctx = inv.getArgument(0);
      if (ctx.staffId() == 1 && "first.csv".equals(inv.getArgument(1))) {
        inside.countDown();
        release.await(10, TimeUnit.SECONDS);
      }
      if ("bad.csv".equals(inv.getArgument(1))) throw new BizException(400, "BAD_FILE", "x");
      return Map.of("ok", true);
    });
    AdminRestoreOrphanController c = new AdminRestoreOrphanController(svc);
    var body = new AdminRestoreOrphanController.ImportReq("first.csv", "a");
    CompletableFuture<Map<String, Object>> first = CompletableFuture.supplyAsync(() -> c.importPayouts(body, as(1)));
    assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();

    assertThatThrownBy(() -> c.importPayouts(new AdminRestoreOrphanController.ImportReq("second.csv", "b"), as(1)))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo("UPLOAD_IN_PROGRESS");
        });
    assertThat(c.importPayouts(new AdminRestoreOrphanController.ImportReq("other.csv", "c"), as(2))).containsEntry("ok", true);

    release.countDown();
    assertThat(first.get(10, TimeUnit.SECONDS)).containsEntry("ok", true);
    assertThat(c.importPayouts(new AdminRestoreOrphanController.ImportReq("again.csv", "d"), as(1))).containsEntry("ok", true);
    assertThatThrownBy(() -> c.importPayouts(new AdminRestoreOrphanController.ImportReq("bad.csv", "e"), as(1)))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("BAD_FILE"));
    assertThat(c.importPayouts(new AdminRestoreOrphanController.ImportReq("after-error.csv", "f"), as(1))).as("出错也放开").containsEntry("ok", true);
  }
}
