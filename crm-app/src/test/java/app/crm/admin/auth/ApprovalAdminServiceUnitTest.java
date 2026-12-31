package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

/**
 * 批量领取每张单单独一个事务（PR #25 联合审查 🟢1）：第 k 张碰上数据库忙（等锁超时、死锁、查询超时）时这一张记 BUSY、接着领下一张，
 * 前面已经领到的照样在结果里；别的数据库错误（不是"忙"）照常报错，不吞。不连库：仓库、审批中心、事务管理器都是替身。
 */
class ApprovalAdminServiceUnitTest {
  final StaffAuthRepo repo = mock(StaffAuthRepo.class);
  final ApprovalCenter center = mock(ApprovalCenter.class);
  final PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
  final AdminContext ctx = new AdminContext(7, "审核人", "r@example.test", "cs", Set.of("SP-01"), "203.0.113.8", "h", false);

  ApprovalAdminService svc() {
    when(txm.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
    StaffAuthRepo.Reviewing me = new StaffAuthRepo.Reviewing(7, "审核人", "r@example.test", "ACTIVE", 3, null);
    when(repo.reviewer(7)).thenReturn(me);
    when(repo.roleForShare(3)).thenReturn(new StaffAuthRepo.RoleRow(3, "cs", "客服", "ACTIVE"));
    when(repo.rolePermsForShare(3)).thenReturn(List.of("SP-01"));
    when(repo.reviewerForShare(7)).thenReturn(me);
    for (long id = 1; id <= 3; id++) when(center.locate(id)).thenReturn(approval(id));
    return new ApprovalAdminService(repo, center, txm, null);
  }

  /** 事务外定位到的审批单（规则 15）：每个单号一个替身，按单号认 */
  final Map<Long, app.crm.approval.api.ApprovalCenter.Located> located = new java.util.HashMap<>();

  app.crm.approval.api.ApprovalCenter.Located approval(long id) {
    return located.computeIfAbsent(id, k -> mock(app.crm.approval.api.ApprovalCenter.Located.class));
  }

  @Test
  @DisplayName("🟢1 第 2 张等锁超时：这一张记 BUSY（事务回滚），第 1、3 张照常领到；结果领到 2 张、跳过 1 张，请求不报错")
  void 某一张数据库忙记BUSY继续() {
    ApprovalAdminService s = svc();
    when(center.claimOne(any(), eq(approval(1L)))).thenReturn("OK");
    when(center.claimOne(any(), eq(approval(2L)))).thenThrow(new CannotAcquireLockException("Lock wait timeout exceeded"));
    when(center.claimOne(any(), eq(approval(3L)))).thenReturn("OK");
    Map<String, Object> r = s.claimBatch(ctx, List.of(3L, 1L, 2L));
    assertThat(r.get("claimed")).isEqualTo(2);
    assertThat(r.get("skipped")).isEqualTo(1);
    assertThat(r.get("items")).asList().containsExactly(Map.of("id", 1L, "code", "OK"), Map.of("id", 2L, "code", ApprovalAdminService.BUSY),
        Map.of("id", 3L, "code", "OK"));
    verify(center, times(3)).claimOne(any(), any(app.crm.approval.api.ApprovalCenter.Located.class));
    verify(txm).rollback(any());
  }

  @Test
  @DisplayName("🟢1 对照：不是\"忙\"的数据库错误（违反约束）照常报错，不当作 BUSY 吞掉")
  void 别的数据库错误照常报错() {
    ApprovalAdminService s = svc();
    when(center.claimOne(any(), eq(approval(1L)))).thenThrow(new DataIntegrityViolationException("dup"));
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> s.claimBatch(ctx, List.of(1L, 2L))).isInstanceOf(DataIntegrityViolationException.class);
  }
}
