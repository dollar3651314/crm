package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** {@link AfterCommitTxGuard} 自己的用例：正反例都在这里（只读 SELECT 1，不写任何表） */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-aftercommit-guard")
@ActiveProfiles("test")
class AfterCommitTxGuardTest {
  @Autowired PlatformTransactionManager txm;

  @AfterEach
  void clean() {
    AfterCommitTxGuard.drain();
  }

  private TransactionTemplate tpl(int propagation) {
    TransactionTemplate t = new TransactionTemplate(txm);
    t.setPropagationBehavior(propagation);
    return t;
  }

  private void inAfterCommit(boolean completion, Runnable r) {
    tpl(TransactionDefinition.PROPAGATION_REQUIRED).executeWithoutResult(s -> TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override
      public void afterCommit() {
        if (!completion) r.run();
      }

      @Override
      public void afterCompletion(int status) {
        if (completion) r.run();
      }
    }));
  }

  @Test
  @DisplayName("反例：afterCommit / afterCompletion 里用默认传播（REQUIRED、SUPPORTS、MANDATORY）开事务 → 记违规，写明调用位置")
  void defaultPropagationInCallbackIsCaught() {
    for (int p : List.of(TransactionDefinition.PROPAGATION_REQUIRED, TransactionDefinition.PROPAGATION_SUPPORTS, TransactionDefinition.PROPAGATION_MANDATORY)) {
      inAfterCommit(false, () -> tpl(p).executeWithoutResult(s -> { }));
      inAfterCommit(true, () -> tpl(p).executeWithoutResult(s -> { }));
    }
    List<String> v = AfterCommitTxGuard.drain();
    assertThat(v).hasSize(6).allMatch(x -> x.contains("AfterCommitTxGuardTest"));
  }

  @Test
  @DisplayName("正例：回调里 REQUIRES_NEW（里面再用默认传播加入新事务）、NOT_SUPPORTED 不算；普通嵌套 REQUIRED、回调外的事务不算")
  void requiresNewIsFine() {
    inAfterCommit(false, () -> tpl(TransactionDefinition.PROPAGATION_REQUIRES_NEW)
        .executeWithoutResult(s -> tpl(TransactionDefinition.PROPAGATION_REQUIRED).executeWithoutResult(s2 -> { })));
    inAfterCommit(true, () -> tpl(TransactionDefinition.PROPAGATION_NOT_SUPPORTED).executeWithoutResult(s -> { }));
    tpl(TransactionDefinition.PROPAGATION_REQUIRED).executeWithoutResult(s -> tpl(TransactionDefinition.PROPAGATION_REQUIRED).executeWithoutResult(s2 -> { }));
    // REQUIRES_NEW 那层自己提交时，它的回调里再用默认传播一样要报（层层都管）
    inAfterCommit(false, () -> tpl(TransactionDefinition.PROPAGATION_REQUIRES_NEW).executeWithoutResult(s -> { }));
    assertThat(AfterCommitTxGuard.drain()).isEmpty();
    inAfterCommit(false, () -> tpl(TransactionDefinition.PROPAGATION_REQUIRES_NEW).executeWithoutResult(s ->
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            tpl(TransactionDefinition.PROPAGATION_REQUIRED).executeWithoutResult(s2 -> { });
          }
        })));
    assertThat(AfterCommitTxGuard.drain()).hasSize(1);
  }

  @Test
  @DisplayName("守卫真的套上了：注入的事务管理器是代理")
  void guardInstalled() {
    assertThat(org.springframework.aop.support.AopUtils.isAopProxy(txm)).isTrue();
  }
}
