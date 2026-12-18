package app.crm.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;

/** 统一错误处理：数据库死锁、等锁超时回 409"状态刚被改过，请刷新"，不回 500（PR #12 测试审查 🟡1）。真死锁走接口的情况见 StaffConcurrencyTest。 */
class ApiExceptionHandlerTest {
  @Test
  @DisplayName("死锁（PessimisticLockingFailureException）、等锁超时（CannotAcquireLockException）→ 409 STATE_CHANGED，不带异常信息")
  void 死锁和等锁超时回409() {
    ApiExceptionHandler h = new ApiExceptionHandler();
    for (PessimisticLockingFailureException e : new PessimisticLockingFailureException[] {
        new PessimisticLockingFailureException("Deadlock found when trying to get lock; SQL [UPDATE staff SET secret = 'x']"),
        new CannotAcquireLockException("Lock wait timeout exceeded")}) {
      ResponseEntity<Map<String, Object>> r = h.lockFailed(e);
      assertThat(r.getStatusCode().value()).isEqualTo(409);
      assertThat(r.getBody()).containsEntry("code", "STATE_CHANGED").containsEntry("message", "状态刚被改过，请刷新");
      assertThat(String.valueOf(r.getBody())).doesNotContain("SQL").doesNotContain("Deadlock");
    }
  }

  @Test
  @DisplayName("锁失败的处理方法确实挂在 PessimisticLockingFailureException 上（Spring 按最具体的异常类型选处理方法，排在兜底的 Exception 之前）")
  void 挂对了异常类型() throws Exception {
    ExceptionHandler a = ApiExceptionHandler.class.getMethod("lockFailed", PessimisticLockingFailureException.class).getAnnotation(ExceptionHandler.class);
    assertThat(a).isNotNull();
    assertThat(a.value()).containsExactly(PessimisticLockingFailureException.class);
  }
}
