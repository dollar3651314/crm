package app.crm.restore.internal;

import app.crm.restore.api.RestoreResume;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 恢复数据确认后的执行任务（第 7 批 B7-4；R-43-05、R-43-06、R-43-07，技术方案 8.7 续"确认后怎么发"）：每分钟一轮，经办人"系统"。
 * <ol>
 *   <li>拿租约（restore_state 这一行的条件更新，只有已确认才拿得到：pending 为真时一张都不碰）；</li>
 *   <li>按 {@link RestoreResume#order} 一组一组做：每组先列等执行的单，再一张张 {@link RestoreResume#run}（各组自己锁住、判状态、开事务）；</li>
 *   <li>调账组（order &lt; {@link RestoreResume#BARRIER}）这一轮还有没做成的（{@link RestoreResume.Result#RETRY}），后面的划转、提佣、出金这一轮都不做。</li>
 * </ol>
 * 确认之后才审批通过、核对后标再发的旧单（AC-43-12），也是之后的某一轮捡到直接发，不用再执行确认命令。
 * 测试 profile 把间隔调到 1 小时，用例直接调 {@link #runOnce}。
 */
@Component
class RestoreResumeJob {
  private static final Logger log = LoggerFactory.getLogger(RestoreResumeJob.class);
  static final int LEASE_MINUTES = 10;
  private final RestoreStateRepo repo;
  private final List<RestoreResume> groups;
  private final ObjectProvider<TaskScheduler> scheduler;
  private final boolean kickAfterConfirm;

  RestoreResumeJob(RestoreStateRepo repo, List<RestoreResume> groups, ObjectProvider<TaskScheduler> scheduler,
      @org.springframework.beans.factory.annotation.Value("${crm.restore.kick-after-confirm:true}") boolean kickAfterConfirm) {
    this.kickAfterConfirm = kickAfterConfirm;
    this.repo = repo;
    this.groups = groups.stream().sorted(Comparator.comparingInt(RestoreResume::order)).toList();
    this.scheduler = scheduler;
  }

  @Scheduled(fixedDelayString = "${crm.restore.resume-ms:60000}", initialDelayString = "${crm.restore.resume-initial-delay-ms:60000}")
  void run() {
    try {
      Map<String, Map<RestoreResume.Result, Integer>> r = runOnce();
      if (!r.isEmpty()) log.info("恢复确认后执行：{}", r);
    } catch (RuntimeException e) {
      log.error("恢复确认后执行这一轮失败（下一分钟再来）：{}", e.toString(), e);
    }
  }

  /** 确认之后马上交给调度线程跑一轮（不在请求线程上发 HTTP）；没有调度器就等每分钟那一轮 */
  void kick() {
    if (!kickAfterConfirm) return; // 测试 profile 关掉：用例自己调 runOnce，结果确定
    TaskScheduler s = scheduler.getIfAvailable();
    if (s != null) s.schedule(this::run, java.time.Instant.now());
  }

  /**
   * 跑一轮；返回每组每种结果的张数（没拿到租约 = 空）。
   */
  Map<String, Map<RestoreResume.Result, Integer>> runOnce() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("恢复确认后执行不能在事务里调（要发 HTTP）");
    Map<String, Map<RestoreResume.Result, Integer>> out = new LinkedHashMap<>();
    String owner = UUID.randomUUID().toString();
    if (!repo.acquireResume(owner, LEASE_MINUTES)) return out;
    try {
      boolean held = false;
      for (RestoreResume g : groups) {
        if (held && g.order() >= RestoreResume.BARRIER) break;
        Map<RestoreResume.Result, Integer> counts = new LinkedHashMap<>();
        boolean left = false;
        for (RestoreResume.Item item : g.waiting()) {
          RestoreResume.Result r;
          try {
            r = g.run(item.id());
          } catch (RuntimeException e) {
            log.warn("恢复确认后执行 {} {} 出错，下一轮再来：{}", g.group(), item.no(), e.toString());
            r = RestoreResume.Result.RETRY;
          }
          counts.merge(r, 1, Integer::sum);
          if (r == RestoreResume.Result.RETRY) left = true;
        }
        if (!counts.isEmpty()) out.put(g.group(), counts);
        if (left && g.order() < RestoreResume.BARRIER) held = true;
      }
    } finally {
      repo.releaseResume(owner);
    }
    return out;
  }
}
