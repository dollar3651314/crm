package app.crm.customer.api;

import app.crm.common.error.BizException;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 本事务锁过哪些客户行（#177 方向 B，Amos 2026-12-23 定：凡写带客户外键的行、改对账差异的事务，第一步先锁客户行）。
 * <p>LockOrder 规则 17 只能静态查"锁过「客户行」这一层"，查不出锁的是不是那位客户；这里在运行时补上：{@link Customers#lockForUpdate}、
 * {@link Customers#lockAndRead}、{@link Customers#create} 登记，写入口（站内信、业绩事件、换上级、记差异……）调 {@link #requireHeld}。
 * 断言只在测试配置打开（{@code crm.lock-asserts=true}），生产只登记、不抛。
 * <p>按事务隔离：{@code REQUIRES_NEW} 挂起外层时这里的登记跟着挂起（内层看不到外层锁过的客户），内层结束后恢复。
 */
public final class CustomerLocks {
  private static final Object KEY = new Object();
  private static volatile boolean asserting;

  private CustomerLocks() {}

  /** 测试配置打开断言（{@code crm.lock-asserts}） */
  public static void enableAssertions(boolean on) {
    asserting = on;
  }

  /**
   * 锁住客户行之后登记，连同<b>加锁读读到的</b> {@code customer.status}（客户模块内部调；规则 15 #11，crm-rule15-legacy#1 PR②）。
   * {@link Customers#addNotice} 用这里存的状态判断"已停用不发"，事务里不再普通读客户行（普通读会定下快照，之后常还要锁钱包 / 挂起）。
   * 客户行锁到事务结束，别的事务改不了状态；本事务自己改状态的写入点调 {@link #noteStatus} 同步。
   */
  public static void registerHeld(long customerId, String status) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) return;
    Held h = heldMutable();
    h.add(customerId);
    h.status.put(customerId, java.util.Objects.requireNonNull(status, "客户行加锁要连 status 一起读出"));
  }

  /** 本事务改了客户状态（UPDATE customer SET status）之后调：本事务锁着这位客户就更新存的状态 */
  public static void noteStatus(long customerId, String status) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) return;
    Held h = current();
    if (h != null && h.contains(customerId)) h.status.put(customerId, status);
  }

  /**
   * 本事务锁住这位客户时读到的状态（含本事务之后自己改的）。没在事务里、或本事务没锁这位客户 → 抛 {@link IllegalStateException}
   * （生产也抛：站内信必须在锁住客户行的事务里写，#177 方向 B）。
   */
  public static String heldStatus(long customerId, String what) {
    Held h = TransactionSynchronizationManager.isActualTransactionActive() ? current() : null;
    String st = h == null || !h.contains(customerId) ? null : h.status.get(customerId);
    if (st == null) throw new IllegalStateException("锁顺序（#177 方向 B）：" + what + " 之前本事务没先锁客户 " + customerId + " 的客户行");
    return st;
  }

  private static Held current() {
    return (Held) TransactionSynchronizationManager.getResource(KEY);
  }

  /** 本事务锁过的客户（升序）+ 锁住时读到的状态 */
  private static final class Held extends TreeSet<Long> {
    private static final long serialVersionUID = 1L;
    final java.util.Map<Long, String> status = new java.util.HashMap<>();

    @Override
    public void clear() {
      super.clear();
      status.clear();
    }
  }

  /** 本事务已锁过的客户里最大的 id；没锁过返回 0 */
  public static long maxHeld() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) return 0;
    @SuppressWarnings("unchecked")
    TreeSet<Long> s = (TreeSet<Long>) TransactionSynchronizationManager.getResource(KEY);
    return s == null || s.isEmpty() ? 0 : s.last();
  }

  /** 本事务锁过的客户（只读） */
  public static Set<Long> held() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) return Set.of();
    @SuppressWarnings("unchecked")
    Set<Long> s = (Set<Long>) TransactionSynchronizationManager.getResource(KEY);
    return s == null ? Set.of() : Collections.unmodifiableSet(s);
  }

  /**
   * 客户行加锁顺序乱了（要锁的客户比本事务已锁的小）：在内层抛出，整个事务回滚，由 {@link #retrying} 在最外层事务边界重试。
   * 不在内层 REQUIRED 事务里接住重试（那样外层只会拿到 UnexpectedRollbackException）。
   * @param parentIbId 锁住时读到的上级（重试时当新的猜测）；不是上级引起的为 null
   */
  public static final class OrderRetry extends RuntimeException {
    private final Long parentIbId;

    public OrderRetry(String message, Long parentIbId) {
      super(message, null, false, false);
      this.parentIbId = parentIbId;
    }

    public Long parentIbId() {
      return parentIbId;
    }
  }

  /** 重试满 3 次还乱：409，什么都没做（整个事务已回滚），回调 / 定时任务下一轮再来 */
  public static final int MAX_ATTEMPTS = 3;

  /**
   * 在<b>最外层事务边界</b>跑 {@code attempt}（它自己开事务；参数是上一次锁住时读到的上级，第一次为 {@code guess}），遇 {@link OrderRetry} 整体重试，
   * 最多 {@link #MAX_ATTEMPTS} 次，还不行回 409 {@code CUSTOMER_LOCK_RETRY}。在事务里调抛 {@link IllegalStateException}（内层重试没用，见上）。
   * 重试之前不能有事务外的副作用（调 MT5、发 HTTP 之类放在这之后，或者每次进来先重新核对）。
   */
  public static <T> T retrying(Long guess, Function<Long, T> attempt) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("客户行加锁重试只能在最外层事务边界（调用方不能已在事务里）");
    }
    Long g = guess;
    for (int i = 1;; i++) {
      try {
        return attempt.apply(g);
      } catch (OrderRetry e) {
        if (i >= MAX_ATTEMPTS) throw new BizException(409, "CUSTOMER_LOCK_RETRY", "客户的上级刚刚变了，请稍后重试");
        g = e.parentIbId();
      }
    }
  }

  /** 本事务锁过这位客户没有 */
  public static boolean isHeld(long customerId) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) return false;
    @SuppressWarnings("unchecked")
    Set<Long> s = (Set<Long>) TransactionSynchronizationManager.getResource(KEY);
    return s != null && s.contains(customerId);
  }

  /**
   * 写带客户外键的行 / 改对账差异之前调：测试配置下，本事务第一步没锁过这位客户的客户行就抛 {@link IllegalStateException}。
   * @param what 写的是什么（报错用）
   */
  public static void requireHeld(long customerId, String what) {
    if (!asserting) return;
    if (!TransactionSynchronizationManager.isActualTransactionActive()) return; // 事务外单句：语句结束锁就放
    if (!isHeld(customerId)) {
      throw new IllegalStateException("锁顺序（#177 方向 B）：" + what + " 之前本事务没先锁客户 " + customerId + " 的客户行");
    }
  }

  private static Held heldMutable() {
    Held s = current();
    if (s != null) return s;
    Held fresh = new Held();
    TransactionSynchronizationManager.bindResource(KEY, fresh);
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      private Set<Long> suspended;

      @Override
      public void suspend() {
        @SuppressWarnings("unchecked")
        Set<Long> cur = (Set<Long>) TransactionSynchronizationManager.unbindResourceIfPossible(KEY);
        suspended = cur;
      }

      @Override
      public void resume() {
        if (suspended != null) TransactionSynchronizationManager.bindResource(KEY, suspended);
        suspended = null;
      }

      // 提交 / 回滚之前清空：提交后的监听器（AFTER_COMMIT）还在同一个同步范围里，但那时锁已经放了，不能再算"锁过"
      @Override
      public void beforeCompletion() {
        fresh.clear();
      }

      @Override
      public void afterCompletion(int status) {
        TransactionSynchronizationManager.unbindResourceIfPossible(KEY);
      }
    });
    return fresh;
  }
}
