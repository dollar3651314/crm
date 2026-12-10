package app.crm.approval.internal;

import app.crm.approval.api.ApprovalCenter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 每分钟放回领取满 30 分钟的审批单（R-16-02，技术方案 8.4）。测试里不自己跑（application-test.yml 设成 1 小时），用例手动调 */
@Component
class ApprovalReleaseJob {
  private static final Logger log = LoggerFactory.getLogger(ApprovalReleaseJob.class);
  private final ApprovalCenter center;

  ApprovalReleaseJob(ApprovalCenter center) {
    this.center = center;
  }

  @Scheduled(fixedDelayString = "${crm.approval.release-poll-ms:60000}", initialDelayString = "${crm.approval.release-initial-delay-ms:60000}")
  void run() {
    try {
      center.releaseExpired();
    } catch (RuntimeException e) {
      log.warn("审批单定时释放这一轮出错：{}", ApprovalCenter.errorText(e));
    }
  }
}
