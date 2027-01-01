package app.crm.arch;

import app.crm.common.dispatch.AfterCommitDispatcher;
import java.time.Duration;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * 机器检查（crm-flaky-audit#2，#321 审查 crm-review#41 🟡3）：每个测试类跑完，提交后发送线程（{@link AfterCommitDispatcher}，出金发 TopUP、改杠杆发 MT5）
 * 要把交进来的任务做完；20 秒做不完让这个类红。
 *
 * <p>为什么：发送线程在后台写库（改杠杆结果、出金状态都带审计）。一个类交了任务没等完就结束，任务会落进下一个类"数整张表前后比"的窗口里，
 * 下一个类按跑的先后时红时绿（CI aaa17fbf 的 {@code ExternalIdLeakContractTest}"被拒的撤回不记审计"多 1 是同一个用例里没等；
 * 跨类的同样可能）。在这里统一等，比逐个改 36 个数整张 audit_log 的用例便宜，也管得到以后新加的。
 *
 * <p>怎么做：测试里给 Spring 容器加一个 BeanPostProcessor（{@code META-INF/spring/…AutoConfiguration.imports} 注册，所有起 Spring 的测试生效），
 * 记下每个容器里的 {@link AfterCommitDispatcher}（弱引用，容器关掉、对象回收后自动去掉）；{@code META-INF/services} 自动注册的 {@link AfterAllCallback}
 * 在每个测试类结束时对记下的每一个 {@link AfterCommitDispatcher#awaitIdle}。空闲的立即返回，不拖慢。
 * 只等 Spring 容器里的那个 bean：用例自己 new 的（{@code AfterCommitDispatcherTest}）不在这里管（{@code AsyncDispatchPoolDbTest} 用的是容器里的 bean，照样管）。
 *
 * <p>管不到（靠用例自己 {@code DispatchIdle.await}）：同一个类里、一个用例交的任务落进后面用例的窗口；类里用例之间的先后。
 */
@AutoConfiguration
public class DispatchIdleGuard implements AfterAllCallback {
  /** 等多久：和 {@code testsupport.DispatchIdle} 一样 20 秒，不放宽 */
  static final Duration TIMEOUT = Duration.ofSeconds(20);

  private static final Set<AfterCommitDispatcher> DISPATCHERS = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

  /** 记下一个发送线程池（BeanPostProcessor 调；守卫自己的用例也直接调） */
  static void watch(AfterCommitDispatcher d) {
    DISPATCHERS.add(d);
  }

  static void unwatch(AfterCommitDispatcher d) {
    DISPATCHERS.remove(d);
  }

  /** 等记下的每一个做完；返回没在时限内做完的个数 */
  static int awaitAll(Duration timeout) {
    AfterCommitDispatcher[] all;
    synchronized (DISPATCHERS) {
      all = DISPATCHERS.toArray(new AfterCommitDispatcher[0]);
    }
    int stuck = 0;
    for (AfterCommitDispatcher d : all) {
      try {
        if (!d.awaitIdle(timeout)) stuck++;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
    return stuck;
  }

  @Override
  public void afterAll(ExtensionContext context) {
    long t0 = System.nanoTime();
    int stuck = awaitAll(TIMEOUT);
    long ms = (System.nanoTime() - t0) / 1_000_000;
    if (ms >= 1000) System.out.println("DispatchIdleGuard：" + (context == null ? "?" : context.getDisplayName()) + " 结束时等发送线程 " + ms + " 毫秒");
    if (stuck > 0) {
      throw new AssertionError("测试类结束时提交后发送线程 " + TIMEOUT.toSeconds() + " 秒内没做完交进来的任务（" + stuck + " 个发送线程池）：会落进下一个类的窗口。"
          + "用例里交了发送（改杠杆档位内 / 审批通过、出金审批通过）要 DispatchIdle.await 等完；发送卡住要查为什么");
    }
  }

  @Bean
  static BeanPostProcessor dispatchIdleGuardPostProcessor() {
    return new BeanPostProcessor() {
      @Override
      public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof AfterCommitDispatcher d) watch(d);
        return bean;
      }
    };
  }

  /** 给守卫自己的用例看：现在记着几个 */
  static int watched() {
    synchronized (DISPATCHERS) {
      return DISPATCHERS.size();
    }
  }
}
