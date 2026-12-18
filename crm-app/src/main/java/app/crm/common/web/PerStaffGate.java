package app.crm.common.web;

import app.crm.common.error.BizException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 每位员工同一种重查询同时只跑一个（PR #18 运维安全审查 🟢6：审计查询最慢几秒，连接池默认 10 个，后台、门户、登录共用；
 * 一个人连点几次"全部"加关键字就能占满）。按"员工 + 哪种查询"排队：同一个人第二个请求等前一个跑完（最多 {@link #wait} 秒，
 * 比查询超时 5 秒长一点），等不到回 429 BUSY。不同的人、不同种的查询（列表和筛选项）互不影响——页面打开时列表和筛选项一起取，不会自己挡自己。
 *
 * <p>只在这一个进程里算（现在 crm-app 是单实例）；以后多实例要换成 Redis 计数，写在项目地图第 3 节。
 */
public class PerStaffGate {
  private final Map<String, Semaphore> gates = new ConcurrentHashMap<>();
  private volatile Duration wait;

  public PerStaffGate(Duration wait) {
    this.wait = wait;
  }

  /** 测试用：把排队等待时间调短 */
  public void waitFor(Duration d) {
    this.wait = d;
  }

  public <T> T run(long staffId, String kind, Supplier<T> f) {
    Semaphore s = gates.computeIfAbsent(staffId + ":" + kind, k -> new Semaphore(1, true));
    boolean got;
    try {
      got = s.tryAcquire(wait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      got = false;
    }
    if (!got) throw new BizException(429, "BUSY", "上一个查询还没结束，请稍后再试", Map.of("retryAfterSeconds", 2));
    try {
      return f.get();
    } finally {
      s.release();
    }
  }
}
