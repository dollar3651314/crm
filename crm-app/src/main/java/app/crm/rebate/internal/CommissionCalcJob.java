package app.crm.rebate.internal;

import app.crm.common.monitor.JobRuns;
import app.crm.rebate.api.CommissionCalcOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每 5 分钟一轮拉成交、算佣（任务书 -3 B5-2 主路径、技术方案 4.10）。时钟告警暂停（B147）时这一轮什么都不做、不算跑成（crm-ops#2），告警解除后下一轮从游标接着算
 * （Amos 12-21 定：自动恢复）；出错只记日志，游标不动，下一轮重拉重算。测试 profile 把首次延迟调到 1 小时，用例直接调 {@link CommissionCalcOps}。
 */
@Component
class CommissionCalcJob {
  private static final Logger log = LoggerFactory.getLogger(CommissionCalcJob.class);
  /** 运行监控"定时任务太久没跑成"里的名字（crm-batch-b#1） */
  static final String JOB = "COMMISSION_CALC";
  /** 被时钟挡住时"太久没跑成"提醒里的原因 */
  static final String PAUSED_ZH = "MT5 时钟告警暂停了算佣（最后两条时钟样本偏差超过 60 秒或相差超过 30 秒），不拉成交、不算、游标不动；"
      + "请看后台 MT5 › 提醒里的时钟提醒。时钟恢复后自动从游标接着补算，漏掉的成交不会丢、也不会重复";
  static final String PAUSED_EN = "an MT5 clock alert has paused commission calculation (the last two clock samples show a skew over 60 s or differ by over 30 s): "
      + "no trades are pulled or calculated and the cursor stays; see the clock alerts under MT5 > Alerts. Once the clock recovers it catches up from the cursor, "
      + "with no trade lost or counted twice";
  private final CommissionCalcOps calc;
  private final JobRuns runs;

  CommissionCalcJob(CommissionCalcOps calc, JobRuns runs, @Value("${crm.rebate.calc-ms:300000}") long everyMs,
      @Value("${crm.rebate.calc-initial-delay-ms:60000}") long firstMs) {
    this.calc = calc;
    this.runs = runs;
    runs.register(JOB, "拉成交、算佣", "Pull trades and calculate commission", everyMs, firstMs);
  }

  @Scheduled(fixedDelayString = "${crm.rebate.calc-ms:300000}", initialDelayString = "${crm.rebate.calc-initial-delay-ms:60000}")
  void run() {
    runs.begin(JOB);
    try {
      CommissionCalcOps.Round r = calc.runRound();
      switch (r.outcome()) {
        case DONE -> log.info("拉成交、算佣一轮：新入库 {} 笔，处理掉 {} 笔（含开仓、入金等不算佣的）", r.pulled(), r.calculated());
        case PAUSED_CLOCK -> log.warn("时钟告警，暂停算佣：这一轮不拉不算、游标不动，恢复后自动接着算");
        case BUSY -> log.info("拉成交、算佣：别的实例在跑，这一轮跳过");
      }
      // 别的实例在跑算跑成（由那个实例跑）；时钟告警暂停不算（crm-ops#2：原来也记成跑成，停多久都不报"太久没跑成"），记下原因进那条提醒；抛异常的不算
      if (r.outcome() == CommissionCalcOps.Outcome.PAUSED_CLOCK) runs.blocked(JOB, PAUSED_ZH, PAUSED_EN);
      else runs.ok(JOB);
    } catch (RuntimeException e) {
      log.error("拉成交、算佣这一轮失败（游标不动，下一轮重拉重算）：{}", e.toString(), e);
    }
  }
}
