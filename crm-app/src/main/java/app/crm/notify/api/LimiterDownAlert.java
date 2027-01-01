package app.crm.notify.api;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 验证码路径的"限流服务不可用"告警（crm-batch-b#1，遗留 资金 B7，AC-01-64 告警那一半）。
 *
 * <ul>
 *   <li>另开事务写发件箱：调用方接着抛 503，外层事务回滚也不会把告警一起回滚。</li>
 *   <li>同一条路径 10 分钟内只发一封（本进程内计时）：限流坏了就没有 Redis 可以拿来计数，不登录的发码接口被刷时不能一请求一封告警。</li>
 *   <li>告警本身失败只记 ERROR，不影响调用方照常回 503。</li>
 * </ul>
 */
@Component
public class LimiterDownAlert {
  private static final Logger log = LoggerFactory.getLogger(LimiterDownAlert.class);
  static final Duration QUIET = Duration.ofMinutes(10);

  private final TemplateMailer mailer;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final ConcurrentHashMap<String, Instant> last = new ConcurrentHashMap<>();

  public LimiterDownAlert(TemplateMailer mailer, PlatformTransactionManager tm, Clock clock) {
    this.mailer = mailer;
    this.tx = new TransactionTemplate(tm);
    this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.clock = clock;
  }

  /** 哪条路径（中英两份写进告警正文），同一条路径 10 分钟内只发一次；返回这次有没有发 */
  public boolean fire(String serviceZh, String serviceEn) {
    String service = serviceZh;
    Instant now = clock.instant();
    boolean[] due = {false};
    last.compute(service, (k, prev) -> {
      // 时钟往回拨（测试里会）也当作该发
      if (prev == null || !now.isBefore(prev.plus(QUIET)) || now.isBefore(prev)) {
        due[0] = true;
        return now;
      }
      return prev;
    });
    if (!due[0]) return false;
    try {
      tx.executeWithoutResult(s -> mailer.alert(TemplateKey.CODE_LIMITER_DOWN, MailVars.of().put("service", serviceZh, serviceEn)));
      return true;
    } catch (RuntimeException e) {
      log.error("验证码限流服务不可用，告警邮件也没写进发件箱（{}）", service, e);
      return false;
    }
  }
}
