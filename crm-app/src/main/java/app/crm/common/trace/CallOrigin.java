package app.crm.common.trace;

/**
 * 这次调用是谁发起的（#94 审查第 1 条）：定时任务线程上为 {@link #JOB}，请求线程上为空。
 * crm-app 调 mt-gateway 时带请求头 {@link #HEADER}，网关原样转给 MT5（模拟器按它把"后台任务调到推断接口"和"用例请求调到"分开计数，
 * e2e 只把后者记到正在跑的用例头上，前者在覆盖报告里单列一栏照样显示）。真 MT5 不认这个头，带了也没影响。
 *
 * <p>只由调度器的任务装饰（{@link JobOriginConfig}）设，业务代码不设、不读（只有网关客户端读）。
 */
public final class CallOrigin {
  public static final String HEADER = "X-Crm-Origin";
  public static final String JOB = "job";
  private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

  private CallOrigin() {}

  /** 当前线程的来源：定时任务里是 {@link #JOB}，其余为 null */
  public static String current() {
    return CURRENT.get();
  }

  /** 把一个任务包成"后台任务发起"：跑的期间来源是 {@link #JOB}，跑完恢复原值 */
  public static Runnable asJob(Runnable task) {
    return () -> {
      String before = CURRENT.get();
      CURRENT.set(JOB);
      try {
        task.run();
      } finally {
        if (before == null) CURRENT.remove();
        else CURRENT.set(before);
      }
    };
  }
}
