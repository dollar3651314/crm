package archfixture.scheduled;

import org.springframework.scheduling.annotation.Scheduled;

/** ScheduledQuietInTestsTest 的反例（不是 Bean，只给检查读注解） */
public class Jobs {
  @Scheduled(fixedDelayString = "${archfixture.never-set-ms:60000}", initialDelayString = "${archfixture.never-set-initial-ms:60000}")
  public void sixtySeconds() {}

  @Scheduled(fixedDelayString = "${archfixture.never-set-ms:60000}", initialDelayString = "${archfixture.never-set-zero-ms:0}")
  public void zero() {}

  @Scheduled(fixedDelay = 60000)
  public void noInitial() {}

  @Scheduled(cron = "0 * * * * *")
  public void byCron() {}

  /** 占位符在 application-test.yml 里被覆盖成 1 小时（借用划转任务的键） */
  @Scheduled(fixedDelayString = "${crm.transfer.stale-scan-ms:60000}", initialDelayString = "${crm.transfer.stale-scan-initial-delay-ms:0}")
  public void overridden() {}
}
