package app.crm.arch;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 机器检查：提交后回调（{@code TransactionSynchronization.afterCommit / afterCompletion}、{@code @TransactionalEventListener(AFTER_COMMIT)}）
 * 里开事务必须 {@code REQUIRES_NEW}（问题索引《资金》"提交后回调用默认传播"第 2 次：第 1 次 B7-5 撤限制卡锁 50 秒；
 * 第 2 次 #269 审查 🟡1 改杠杆 send / finish 加入刚提交完的事务，MT5 已改好、这边还没落库的几秒里同步会误报"外部改动"。C165 ③ 改成机器检查）。
 *
 * <p>为什么：Spring 在提交之后、清理之前调这些回调，线程上还挂着刚提交的那个事务的连接；默认传播（REQUIRED / SUPPORTS / MANDATORY / NESTED）
 * 会"加入"它，写的东西要等回调全部跑完、清理时才落库（甚至一直不提交、锁不放）。
 *
 * <p>怎么查：测试里给 {@link PlatformTransactionManager} 套一层（{@code META-INF/spring/…AutoConfiguration.imports} 注册，所有起 Spring 的测试生效），
 * 每个线程记一叠"事务层"：开出新事务压一层，并在这个事务上登记一个排最前的同步回调，到 afterCommit / afterCompletion 时把这一层标成"提交后"；
 * 提交 / 回滚做完弹出。两种写法记违规：
 * <ol>
 *   <li>在"提交后"那一层上用会加入的传播（REQUIRED / SUPPORTS / MANDATORY / NESTED）再开事务；</li>
 *   <li>（crm-regression-fix-a#3，#273 审查 🟡2 / 🟡4：RebateNotices 等通知监听直接 {@code notices.add} 没开事务）在"提交后"那一层上不经事务管理器、
 *       直接发 INSERT / UPDATE / DELETE / REPLACE（数据源也套一层，看每条语句开头的动词）。</li>
 * </ol>
 * {@code REQUIRES_NEW} / {@code NOT_SUPPORTED} / {@code NEVER} 自己压一层（不是"提交后"），里面再用默认传播、直接写都不算。
 * 测试类跑完（{@code META-INF/services} 自动注册的 {@link AfterAllCallback}）有违规就让这个类红，报出调用位置。
 *
 * <p>不误报（#273 审查 🟡3）：beforeCommit / beforeCompletion 里还在原事务里，加入、写都正常，不记（以前在调 commit 前就标"提交中"，
 * 这两处会误报，库里目前没有这种写法）；回调里只读（例如 {@code EmailOwners} 放命名锁的 {@code SELECT RELEASE_LOCK}）不记；
 * 回调里交给别的线程做的不记（线程不同，用的是池里另一条连接）。
 *
 * <p>覆盖面（#273 审查 🟡4）：只看得到测试真的走到的回调（没有用例的回调靠审查）；只看经过 Spring 管的数据源、事务管理器的
 * （自己 new 的连接看不到）；直接写只认语句开头的动词（存储过程、{@code SELECT … FOR UPDATE} 拿锁不算写）。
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
      // 同一处在循环里会报很多次：去掉线程名后按调用位置去重，只报一次
      List<String> uniq = new ArrayList<>(new java.util.LinkedHashSet<>(bad.stream().map(x -> x.substring(x.indexOf('：') + 1)).toList()));
      throw new AssertionError("提交后回调里开事务、直接写都要另开事务（REQUIRES_NEW）或先 NOT_SUPPORTED 挂起（默认传播、直接写都会落进刚提交完的那条连接，晚落库）：\n"
          + String.join("\n", uniq));
    }
  }

  @Bean
  static BeanPostProcessor afterCommitTxGuardPostProcessor() {
    return new BeanPostProcessor() {
      @Override
      public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof DataSource) return watchWrites(bean);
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
              boolean[] level = {false};
              levels.push(level);
              PUSHED.get().put(st, Boolean.TRUE);
              if (st.isNewTransaction() && TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new AfterPhase(level));
              }
            }
            return st;
          }
          if (("commit".equals(m) || "rollback".equals(m)) && a.length == 1 && a[0] instanceof TransactionStatus st
              && PUSHED.get().remove(st) != null) {
            Deque<boolean[]> levels = LEVELS.get();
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

  /** 排在最前：这个事务一进 afterCommit / afterCompletion，就把它那一层标成"提交后"（beforeCommit 还不算） */
  private record AfterPhase(boolean[] level) implements TransactionSynchronization {
    @Override
    public int getOrder() {
      return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void afterCommit() {
      level[0] = true;
    }

    @Override
    public void afterCompletion(int status) {
      level[0] = true;
    }
  }

  private static final Pattern WRITE = Pattern.compile("^(?:\\s|/\\*.*?\\*/)*(insert|update|delete|replace)\\b", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

  static boolean isWrite(String sql) {
    return WRITE.matcher(sql).find();
  }

  /** 这条语句是写，而且当前线程在"提交后"那一层上：记一条 */
  static void checkWrite(String sql) {
    Deque<boolean[]> levels = LEVELS.get();
    if (sql == null || levels.isEmpty() || !levels.peek()[0]) return;
    if (isWrite(sql)) VIOLATIONS.add(where() + "（直接写：" + sql.strip().split("\\s+", 3)[0].toUpperCase(Locale.ROOT) + "）");
  }

  /** 数据源套一层（保持原来的类型，Hikari 的指标、按类型找 bean 都照旧）：拿到的连接上 prepareStatement / createStatement 的语句过一遍 {@link #checkWrite} */
  private static Object watchWrites(Object ds) {
    ProxyFactory pf = new ProxyFactory(ds);
    pf.setProxyTargetClass(true);
    pf.addAdvice((MethodInterceptor) inv -> {
      Object r = inv.proceed();
      return "getConnection".equals(inv.getMethod().getName()) && r instanceof Connection c ? wrap(c, Connection.class) : r;
    });
    return pf.getProxy(ds.getClass().getClassLoader());
  }

  @SuppressWarnings("unchecked")
  private static <T> T wrap(T target, Class<T> type) {
    InvocationHandler h = (proxy, m, args) -> {
      String n = m.getName();
      if ("equals".equals(n)) return proxy == args[0];
      if ("hashCode".equals(n)) return System.identityHashCode(proxy);
      if (args != null && args.length > 0 && args[0] instanceof String sql
          && (n.startsWith("prepare") || n.startsWith("execute") || "addBatch".equals(n))) {
        checkWrite(sql);
      }
      Object r = invoke(m, target, args);
      if ("unwrap".equals(n) || "isWrapperFor".equals(n)) return r;
      return r instanceof Statement st && !(r instanceof java.sql.PreparedStatement) ? wrap(st, Statement.class) : r;
    };
    return (T) Proxy.newProxyInstance(AfterCommitTxGuard.class.getClassLoader(), new Class<?>[] {type}, h);
  }

  private static Object invoke(Method m, Object target, Object[] args) throws Throwable {
    try {
      return m.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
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
