package app.crm.restore.internal;

import app.crm.common.time.ClockConfig;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * crm-app 启动时的一次性转换（技术方案 8.7 续第 3、4 条）：{@code crm restore} 之后第一次启动，按 {@code restore_state.converted_at_utc} 判做没做过，幂等。
 * <p><b>B7-1 只放骨架</b>：认领（条件更新）和事务都在，转换内容（出金转"待财务确认"、调账 / 划转子单打 {@code restore_check}）由 B7-2 填进 {@link #convert}。
 * 闸门不靠这一步：pending 为真时各出口自己先停（B7-2），转换晚一点做也不会发出去。
 */
@Component
class RestoreStartup implements ApplicationRunner {
  private static final Logger log = LoggerFactory.getLogger(RestoreStartup.class);
  private final RestoreStateRepo repo;
  private final TransactionTemplate tx;
  private final Clock clock;

  RestoreStartup(RestoreStateRepo repo, TransactionTemplate tx, Clock clock) {
    this.repo = repo;
    this.tx = tx;
    this.clock = clock;
  }

  @Override
  public void run(ApplicationArguments args) {
    runOnce();
  }

  /** 认领到就转换；返回这次有没有做 */
  boolean runOnce() {
    Boolean done = tx.execute(s -> {
      // 事务第一句就是条件更新（不先读，规矩 2）
      if (!repo.claimConversion(ClockConfig.utc(clock))) return false;
      convert();
      return true;
    });
    if (Boolean.TRUE.equals(done)) log.warn("恢复数据：启动后的一次性转换已做完（restore.pending 仍为真，等 crm restore-confirm）");
    return Boolean.TRUE.equals(done);
  }

  /** 转换内容（B7-2 填）：现在什么都不做 */
  void convert() {
    // B7-2：出金 → PENDING_FIN_CONFIRM；审批中的出金、未到终态的划转 / 互转子单、调账单 → restore_check = PENDING_CHECK
  }
}
