package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** {@link AfterCommitTxGuard} 自己的用例：正反例都在这里（写都是 {@code WHERE id=-1}，一行也不改） */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-aftercommit-guard")
@ActiveProfiles("test")
class AfterCommitTxGuardTest {
  @Autowired PlatformTransactionManager txm;
  @Autowired JdbcTemplate jdbc;

  private static final String NOOP = "UPDATE customer SET id=id WHERE id=-1";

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
  @DisplayName("反例（crm-regression-fix-a#3，#273 审查 🟡2 / 🟡4）：afterCommit / afterCompletion 里不开事务直接写（预编译、普通语句、前面带注释和空白）→ 记违规")
  void plainWriteInCallbackIsCaught() {
    inAfterCommit(false, () -> jdbc.update(NOOP));
    inAfterCommit(true, () -> jdbc.update(NOOP));
    inAfterCommit(false, () -> jdbc.execute("  /* 注释 */\n update customer SET id=id WHERE id=-1"));
    List<String> v = AfterCommitTxGuard.drain();
    assertThat(v).hasSize(3).allMatch(x -> x.contains("AfterCommitTxGuardTest") && x.contains("直接写："));
  }

  @Test
  @DisplayName("正例（#273 审查 🟡3 不误报）：beforeCommit 里加入、直接写都还在原事务里，不算；回调里只读、NOT_SUPPORTED / REQUIRES_NEW 里写不算")
  void notFalsePositive() {
    tpl(TransactionDefinition.PROPAGATION_REQUIRED).executeWithoutResult(s -> TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override
      public void beforeCommit(boolean readOnly) {
        tpl(TransactionDefinition.PROPAGATION_REQUIRED).executeWithoutResult(s2 -> jdbc.update(NOOP));
        jdbc.update(NOOP);
      }
    }));
    inAfterCommit(false, () -> jdbc.queryForObject("SELECT 1", Integer.class));
    inAfterCommit(true, () -> tpl(TransactionDefinition.PROPAGATION_NOT_SUPPORTED).executeWithoutResult(s -> jdbc.update(NOOP)));
    inAfterCommit(false, () -> tpl(TransactionDefinition.PROPAGATION_REQUIRES_NEW).executeWithoutResult(s -> jdbc.update(NOOP)));
    tpl(TransactionDefinition.PROPAGATION_REQUIRED).executeWithoutResult(s -> jdbc.update(NOOP));
    assertThat(AfterCommitTxGuard.drain()).isEmpty();
  }

  @Test
  @DisplayName("哪些算写：INSERT / UPDATE / DELETE / REPLACE 开头（大小写、前面的空白和注释不管）；SELECT、SELECT … FOR UPDATE、RELEASE_LOCK 不算")
  void writeVerbs() {
    for (String w : List.of("INSERT INTO t VALUES (1)", "update t set a=1", " /*x*/ DELETE FROM t", "Replace INTO t VALUES (1)")) {
      assertThat(AfterCommitTxGuard.isWrite(w)).as(w).isTrue();
    }
    for (String r : List.of("SELECT 1", "SELECT id FROM t FOR UPDATE", "SELECT RELEASE_LOCK('x')", "select updated_at from t")) {
      assertThat(AfterCommitTxGuard.isWrite(r)).as(r).isFalse();
    }
  }

  @Test
  @DisplayName("守卫真的套上了：注入的事务管理器、数据源都是代理")
  void guardInstalled() {
    assertThat(org.springframework.aop.support.AopUtils.isAopProxy(txm)).isTrue();
    assertThat(org.springframework.aop.support.AopUtils.isAopProxy(jdbc.getDataSource())).isTrue();
  }
}
