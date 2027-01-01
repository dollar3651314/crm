package app.crm.rebate.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 契约 F（第 5 批 B5-3 日结与佣金入账；Amos 12-20 定第 5 批由我方做，接口和契约测试都是我方写）。
 * 依据：技术方案 {@code 07-日结与对账-1.md} 7.1 第 1～9 步；说明书 R-11-04～R-11-06、38 的 F13、34 的 T-8 / T-10、41 的 S-Q36 / S-Q39；通知 E-28、E-45。
 *
 * <p>共同规矩（契约测试 {@code app.crm.rebate.contract.Settlement*} 逐条测）：
 * <ol>
 *   <li><b>一天分两步</b>（7.2 夜间任务链第 1、2 步；第 6 批 B6-1 起由夜间任务链按天调）：{@link #refill} 整天补拉 D、等 D 日"待算"清零；
 *       {@link #closeAndSettle} 关闸（{@code day_gate} 开放 → 结算中）、每个 IB 一张日结单、全部结完关闸"已结"。{@link #settle} = 两步连着做。</li>
 *   <li><b>关闸</b>：算佣写明细的事务对成交日的 {@code day_gate} 行 {@code FOR SHARE}（B5-2）；关闸是一条条件更新，要等手上正在写 D 日明细的算佣事务提交。
 *       关闸之后再算到的 D 日成交进"发现那天"（{@code settle_day} = 写明细那一刻的服务器日），日结时数进那天的迟到成交、给运营 E-45。
 *       <b>只能一个</b>：关闸和算佣同时 → 这笔只进一张日结单、不会卡在"待结算"。</li>
 *   <li><b>每个 IB 一个事务</b>：锁 IB 本人的客户行 → 插 {@code settlement}（唯一 (ib_id, server_day)）→ 这个 IB {@code settle_day = D} 且"待结算"的明细改"已结算"、
 *       记 {@code settlement_id} → 看<b>这一刻</b>冻没冻（{@code risk} 的 {@code COMMISSION_FREEZE}）：冻了 → {@link #FROZEN}、不动钱、不发通知；
 *       没冻且金额 &gt; 0 → 一张"佣金入账"资金单（{@code COMMISSION_IN}，建单即完成）+ {@code WalletOps.credit(客户, COMMISSION, …)}（有欠款先还）→ {@link #CREDITED}、
 *       同一事务里写 E-28 站内信和邮件（写失败这个 IB 这一天整个回滚，资金 1 / 通知 1 第二步）；金额 0.00 → {@link #CREDITED}、不建资金单、不写流水、不发通知（S-Q36）。</li>
 *   <li><b>重跑</b>：撞唯一键 = 这个 IB 这天已结过，跳过（不报错）；定时和手动重跑同时 → 每人一张、只入账一次（R-11-06）。</li>
 *   <li><b>时间</b>：服务器日按墙上日期（{@code ServerTime}），夏令时开始那天 23 小时、结束那天 25 小时；"现在"只用 {@code EffectiveTime#mt5Now()}。
 *       定时：服务器 00:20 起结前一天（更早没结完的天随时补结）；D 日没过完不结（{@link Outcome#NOT_DUE}）。</li>
 *   <li><b>测试钩子</b>（{@link AfterIbHook}）：生产里没有这个 bean；契约测试用它在一个 IB 的事务提交前插进第二个线程。</li>
 * </ol>
 * 本契约不管：冻结 / 解冻入口和解冻入账（B5-8）、夜间任务链和 01:00 提醒（第 6 批 7.2）、对账（7.3）。
 */
public interface SettlementOps {
  /** 日结单状态：已入账（含 0.00） */
  String CREDITED = "CREDITED";
  /** 日结单状态：已冻结（不动钱，B5-8 解冻后入账） */
  String FROZEN = "FROZEN";
  /** 明细状态：已结算 */
  String ITEM_SETTLED = "SETTLED";

  enum Outcome {
    /** 做完了 */
    DONE,
    /** D 日还没过完（或定时还没到 00:20） */
    NOT_DUE,
    /** 时钟告警暂停算佣（B147），这一步不做、恢复后自动接着做 */
    PAUSED_CLOCK,
    /** 拉成交的租约在别人手里，下一分钟再来 */
    BUSY,
    /** D 日还有"待算"的成交，等算完 */
    WAITING_CALC,
    /** 结完一遍 D 日还有待结算的明细（IB 不在树里、入账出错等）：闸不关（停在"关闸中"），给有 FY-05 的员工发高级提醒，下一分钟重试 */
    UNSETTLED
  }

  /** 一天的结果：settled = 这次新出的日结单张数（已结过跳过的不算）；late = 这天的迟到成交笔数 */
  record Run(Outcome outcome, LocalDate serverDay, int settled, int late) {}

  /** 一张日结单 */
  record Settlement(long id, long ibId, long customerId, LocalDate serverDay, String status, int itemCount, int dealCount, long volumeRaw, BigDecimal amount,
      int lateDeals, Long fundTxId) {}

  /** 测试钩子：每个 IB 的日结单写完、钱动完之后、事务提交之前调一次 */
  interface AfterIbHook {
    void afterIb(long ibId);
  }

  /** 定时一轮（每分钟）：预建今天、明天的日闸；结所有到点、还没结完的天（每天各自做，一天等着不挡别的天）。第 6 批 B6-1 起生产不调它（改由夜间任务链按天调 {@link #refill}、{@link #closeAndSettle}），留给测试、手动 */
  List<Run> runDue();

  /** 预建今天、明天的日闸（"开放"），算佣写明细时总有行可锁（7.1 第 4 步；B6-1 起 {@code SettlementJob} 每分钟只做这个） */
  void prepareGates();

  /** 早于 before、日闸还没关的服务器日（夜间任务链补结更早没结完的天：手动补拉很久以前的成交会建一个很早的开放日闸，不设回看窗口） */
  List<LocalDate> openDaysBefore(LocalDate before);

  /** 结这一天（手动重跑也调它）：{@link #refill} 做完再 {@link #closeAndSettle}；闸已经不是"开放"时直接 {@link #closeAndSettle} */
  Run settle(LocalDate serverDay);

  /** 第 1 步：整天补拉（记 {@code refill_seen}、完成标记），再跑一轮算佣，D 日待算清零才返回 {@link Outcome#DONE} */
  Run refill(LocalDate serverDay);

  /** 第 2 步：关闸、逐个 IB 结、关成"已结" */
  Run closeAndSettle(LocalDate serverDay);

  /** 这个 IB 这天的日结单 */
  Optional<Settlement> of(long ibId, LocalDate serverDay);
}
