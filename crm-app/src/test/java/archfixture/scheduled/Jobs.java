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

  /** S1：@Schedules 容器里第一个是 1 小时、第二个没写首轮（立刻） */
  @Scheduled(fixedDelay = 3600000, initialDelay = 3600000)
  @Scheduled(fixedDelay = 60000)
  public void repeated() {}

  /** S2：元注解（自定义注解上标了 @Scheduled） */
  @EveryMinute
  public void meta() {}

  /** S3：数字按 timeUnit（30 秒） */
  @Scheduled(fixedDelay = 1, initialDelay = 30, timeUnit = java.util.concurrent.TimeUnit.SECONDS)
  public void seconds() {}

  /** S3：字符串按 timeUnit（30 秒） */
  @Scheduled(fixedDelay = 1, initialDelayString = "${archfixture.never-set-s:30}", timeUnit = java.util.concurrent.TimeUnit.SECONDS)
  public void secondsString() {}

  /** S3：ISO-8601 */
  @Scheduled(fixedDelay = 60000, initialDelayString = "PT30S")
  public void isoString() {}

  /** S3：简写 */
  @Scheduled(fixedDelay = 60000, initialDelayString = "30s")
  public void simpleString() {}

  /** 正例：2 小时（timeUnit = HOURS）不红 */
  @Scheduled(fixedDelay = 2, initialDelay = 2, timeUnit = java.util.concurrent.TimeUnit.HOURS)
  public void hours() {}

  /** ScheduledProdFirstRunTest 的反例（crm-sync-stale#1）：占位符默认值写成测试用的 1 小时，生产也跟着等 1 小时（MtSyncJob 原来就是这样） */
  @Scheduled(fixedDelayString = "${archfixture.never-set-ms:900000}", initialDelayString = "${archfixture.never-set-prod-ms:3600000}")
  public void testValueAsDefault() {}
}
