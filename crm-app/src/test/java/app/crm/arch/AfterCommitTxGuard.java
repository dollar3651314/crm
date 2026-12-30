package app.crm.arch;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

/**
 * 机器检查：提交后回调（{@code TransactionSynchronization.afterCommit / afterCompletion}、{@code @TransactionalEventListener(AFTER_COMMIT)}）
 * 里开事务必须 {@code REQUIRES_NEW}（问题索引《资金》"提交后回调用默认传播"第 2 次：第 1 次 B7-5 撤限制卡锁 50 秒；
 * 第 2 次 #269 审查 🟡1 改杠杆 send / finish 加入刚提交完的事务，MT5 已改好、这边还没落库的几秒里同步会误报"外部改动"。C165 ③ 改成机器检查）。
 *
 * <p>为什么：Spring 在提交之后、清理之前调这些回调，线程上还挂着刚提交的那个事务的连接；默认传播（REQUIRED / SUPPORTS / MANDATORY / NESTED）
 * 会"加入"它，写的东西要等回调全部跑完、清理时才落库（甚至一直不提交、锁不放）。
 *
 * <p>怎么查：测试里给 {@link PlatformTransactionManager} 套一层（{@code META-INF/spring/…AutoConfiguration.imports} 注册，所有起 Spring 的测试生效），
 * 每个线程记一叠"事务层"：开出新事务压一层，这一层提交 / 回滚时标成"提交中"、完成后弹出。在"提交中"那一层上用会加入的传播再开事务就记一条违规；
 * {@code REQUIRES_NEW} / {@code NOT_SUPPORTED} / {@code NEVER} 自己压一层（不是"提交中"），里面再用默认传播加入新事务不算。
 * 测试类跑完（{@code META-INF/services} 自动注册的 {@link AfterAllCallback}）有违规就让这个类红，报出调用位置。
 *
 * <p>拦不了（靠审查）：回调里不经事务管理器、直接用 {@code JdbcTemplate} 写（同样写进那条已提交的连接）；没有测试走到的回调。
 */
@AutoConfiguration
public class AfterCommitTxGuard implements AfterAllCallback {
  private static final List<String> VIOLATIONS = Collections.synchronizedList(new ArrayList<>());
  private static final ThreadLocal<Deque<boolean[]>> LEVELS = ThreadLocal.withInitial(ArrayDeque::new);
  private static final ThreadLocal<Map<TransactionStatus, Boolean>> PUSHED = ThreadLocal.withInitial(IdentityHashMap::new);

  /** 取走目前记下的违规（守卫自己的用例用：取走后类结束时不再报） */
  static List<String> drain() {
    synchronized (VIOLATIONS) {
      List<String> out = new ArrayList<>(VIOLATIONS);
      VIOLATIONS.clear();
      return out;
    }
  }

  @Override
  public void afterAll(ExtensionContext context) {
    List<String> bad = drain();
    if (!bad.isEmpty()) {
      throw new AssertionError("提交后回调里开事务要用 REQUIRES_NEW（默认传播会加入刚提交完的事务，写的东西晚落库）：\n" + String.join("\n", bad));
    }
  }

  @Bean
  static BeanPostProcessor afterCommitTxGuardPostProcessor() {
    return new BeanPostProcessor() {
      @Override
      public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (!(bean instanceof PlatformTransactionManager)) return bean;
        ProxyFactory pf = new ProxyFactory(bean);
        pf.addAdvice((MethodInterceptor) inv -> {
          String m = inv.getMethod().getName();
          Object[] a = inv.getArguments();
          if ("getTransaction".equals(m)) {
            TransactionDefinition def = a[0] == null ? TransactionDefinition.withDefaults() : (TransactionDefinition) a[0];
            int p = def.getPropagationBehavior();
            boolean joins = p == TransactionDefinition.PROPAGATION_REQUIRED || p == TransactionDefinition.PROPAGATION_SUPPORTS
                || p == TransactionDefinition.PROPAGATION_MANDATORY || p == TransactionDefinition.PROPAGATION_NESTED;
            Deque<boolean[]> levels = LEVELS.get();
            if (joins && !levels.isEmpty() && levels.peek()[0]) VIOLATIONS.add(where());
            TransactionStatus st = (TransactionStatus) inv.proceed();
            boolean own = st.isNewTransaction() || p == TransactionDefinition.PROPAGATION_REQUIRES_NEW
                || p == TransactionDefinition.PROPAGATION_NOT_SUPPORTED || p == TransactionDefinition.PROPAGATION_NEVER;
            if (own) {
              levels.push(new boolean[] {false});
              PUSHED.get().put(st, Boolean.TRUE);
            }
            return st;
          }
          if (("commit".equals(m) || "rollback".equals(m)) && a.length == 1 && a[0] instanceof TransactionStatus st
              && PUSHED.get().remove(st) != null) {
            Deque<boolean[]> levels = LEVELS.get();
            if (st.isNewTransaction()) levels.peek()[0] = true;
            try {
              return inv.proceed();
            } finally {
              levels.pop();
            }
          }
          return inv.proceed();
        });
        return pf.getProxy(bean.getClass().getClassLoader());
      }
    };
  }

  /** 违规的调用位置：本项目代码里离得最近的几帧（跳过守卫自己、Spring 和测试框架） */
  private static String where() {
    StringBuilder sb = new StringBuilder(Thread.currentThread().getName()).append("：");
    int n = 0;
    for (StackTraceElement e : new Throwable().getStackTrace()) {
      String c = e.getClassName();
      if (!c.startsWith("app.crm.") || c.equals(AfterCommitTxGuard.class.getName()) || c.startsWith(AfterCommitTxGuard.class.getName() + "$") || c.contains("$$")) continue;
      sb.append(n == 0 ? "" : " ← ").append(c.substring(c.lastIndexOf('.') + 1)).append('.').append(e.getMethodName()).append(':').append(e.getLineNumber());
      if (++n == 4) break;
    }
    return sb.toString();
  }
}
