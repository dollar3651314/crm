package app.crm.nightly.internal;

import app.crm.nightly.api.NightlyOps;
import java.time.LocalDate;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 夜间任务链每分钟一轮（第 6 批 B6-1；技术方案 7.2）：服务器 00:20 起推进前一天的链，更早没结完的天、正在跑 / 等重跑的天也推进（{@link NightlyOps#tick}）。
 * 和服务器定时器 {@code crm nightly --from-timer} 谁先到谁做，同一天一把锁（任务书 Q2 按默认 A：定时器坏了日结照样跑）。
 * 测试 profile 把首次延迟和间隔调到 1 小时，用例直接调 {@link NightlyOps}；{@code NightlyChainJobRegisteredTest} 核对它登记进了调度器、频率从配置读。
 */
@Component
class NightlyChainJob {
  private static final Logger log = LoggerFactory.getLogger(NightlyChainJob.class);
  private final NightlyOps nightly;

  NightlyChainJob(NightlyOps nightly) {
    this.nightly = nightly;
  }

  @Scheduled(fixedDelayString = "${crm.nightly.tick-ms:60000}", initialDelayString = "${crm.nightly.tick-initial-delay-ms:60000}")
  void run() {
    try {
      List<LocalDate> days = nightly.tick();
      if (!days.isEmpty()) log.debug("夜间任务链这一轮推进了 {}", days);
    } catch (RuntimeException e) {
      log.error("夜间任务链这一轮失败（下一分钟再来）：{}", e.toString(), e);
    }
  }
}
