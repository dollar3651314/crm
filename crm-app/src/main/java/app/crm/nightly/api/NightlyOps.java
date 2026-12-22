package app.crm.nightly.api;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 夜间任务链（第 6 批 B6-1；技术方案 7.2、13.9）：每个服务器日 D 一条链，按顺序 ① 整天补拉、算完 → ② 日结 → ③ 对账 → ④ 业绩日快照 → ⑤ 核对。
 *
 * <p>规矩（{@code NightlyChainTest} 逐条测）：
 * <ol>
 *   <li><b>按依赖接力</b>：后一步只在前面每一步都"完成 / 跳过"之后才开始；一步"等前提"（时钟暂停、还有待算、拉成交的任务在跑）就停在这一步，下一分钟接着做；
 *       一步抛出异常 = 失败，停在那一步、发一封高级提醒（E-40），不自动重试，修好后 {@link #rerun} 从那一步重跑。</li>
 *   <li><b>谁来启动</b>（任务书 Q2 按默认 A）：crm-app 自己每分钟一轮（{@link #tick}）和服务器定时器 00:20 的 {@code crm nightly --from-timer}（{@link #kick}）都能启动，
 *       服务器 00:20 起谁先到谁做；同一个服务器日一把锁（{@code nightly_day} 的租约，一条自动提交的条件更新），两个同时启动只跑一条。</li>
 *   <li><b>已做完的不重做</b>：完成的步骤再跑一轮直接跳过；{@link #rerun} 只把第 from 步及以后改回"等着跑"，前面的不动。每一步本身也能重跑（日结撞唯一键跳过已结的 IB、业绩按事件从头合计再覆盖）。</li>
 *   <li><b>提醒</b>：某一步失败、服务器 01:00 前一天第 ④ 步还没完成，各发一封高级提醒；按（服务器日、类型、第几步）去重，重跑、下一轮都不重发。</li>
 * </ol>
 * 第 ③ 步（对账）B6-2 起调 {@code ReconOps}（B6-4 TopUP 入金 → B6-5 TopUP 出金 → MT5，MT5 前先判 B6-6 划转）；第 ⑤ 步（核对）B6-7 起调 {@code Monitor.nightlyChecks}（钱包核对 + 佣金重算对比，只比不改）；第 ④ 步做完报一次外部心跳（失败不挡链）。
 */
public interface NightlyOps {
  /** 第 1～5 步的名字 */
  List<String> STEP_NAMES = List.of("整天补拉、算完", "日结", "对账", "业绩日快照", "核对");

  int STEPS = 5;

  /** 步骤状态 */
  String RUNNING = "RUNNING";
  String DONE = "DONE";
  String FAILED = "FAILED";
  String SKIPPED = "SKIPPED";
  String PENDING = "PENDING";

  /** 一步的状态；没开始过的步骤 status 为 null */
  record StepState(int step, String name, String status, int attempt, LocalDateTime startedUtc, LocalDateTime endedUtc, String detail, String error, String operator) {}

  /** 一天的链：running = 这会儿有一轮拿着这一天的锁 */
  record Status(LocalDate serverDay, boolean running, List<StepState> steps) {}

  /** 每分钟一轮（{@code NightlyChainJob}）：到点的前一天、更早没结完的天、正在跑 / 等重跑的天，各推进一次；返回这一轮碰过的天 */
  List<LocalDate> tick();

  /** 推进这一天的链一次（拿不到这一天的锁返回 false，什么都不做） */
  boolean runDay(LocalDate serverDay);

  /** 服务器定时器（{@code crm nightly --from-timer}）、重跑之后：在调度线程上马上跑一轮 {@link #tick}（异步，带后台任务来源），返回前不等它做完（返回值给测试等它做完） */
  java.util.concurrent.Future<?> kick();

  Status status(LocalDate serverDay);

  /**
   * {@code crm nightly rerun <D> --from <step> --operator <姓名>}：第 from 步及以后改回"等着跑"（调用方随后 {@link #kick}；不 kick，下一分钟的 {@link #tick} 也会接着跑）。
   * 链正在跑 → 409 {@code NIGHTLY_RUNNING}；D 日没过完 → 409 {@code NIGHTLY_NOT_DUE}；前面的步骤没完成 → 409 {@code NIGHTLY_EARLIER_NOT_DONE}；
   * from 不在 1～5 → 400 {@code NIGHTLY_BAD_STEP}。actorName 是审计经办人（"服务器命令·姓名"），identity 是宿主机报来的登录身份。
   */
  Status rerun(LocalDate serverDay, int fromStep, String actorName, Map<String, String> identity);

  /** 测试钩子：每一步真去做之前调一次（生产里没有这个 bean；测试用它让某一步失败、或数某一步做了几次） */
  interface StepHook {
    void beforeStep(LocalDate serverDay, int step);
  }
}
