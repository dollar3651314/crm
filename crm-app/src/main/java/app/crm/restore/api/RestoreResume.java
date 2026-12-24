package app.crm.restore.api;

import java.math.BigDecimal;
import java.util.List;

/**
 * 恢复数据确认后要执行的一组单（第 7 批 B7-4；说明书 R-43-04、R-43-05，技术方案 8.7 续"确认前的清单""确认后怎么发"）。
 * 各模块实现，restore 模块按 {@link #order} 排：预览（{@code crm restore-confirm} 打印的清单）、确认时比的总笔数、确认后执行任务的顺序都用同一套。
 * <ol>
 *   <li>{@value #ORPHAN_ADJUST}：了结孤儿差异的调账（B7-5 填，本块先返回空）；</li>
 *   <li>{@value #ADJUST}：其他"已通过·等执行"的调账，按审批通过时间；</li>
 *   <li>{@value #TRANSFER}：待发的划转（两个方向），发前先按 {@code CRM#单号} 查 MT5；</li>
 *   <li>{@value #COMMISSION}：提佣转入（已通过·等执行的提佣单）；</li>
 *   <li>{@value #PAYOUT}：核对后标了"再发"的出金（原单号、发前查欠款）。</li>
 * </ol>
 * {@link #order} 小于 {@link #BARRIER} 的组（调账）这一轮没做完，后面的组这一轮不做（R-43-05"调账都执行完，再发……"）。
 */
public interface RestoreResume {
  String ORPHAN_ADJUST = "ORPHAN_ADJUST";
  String ADJUST = "ADJUST";
  String TRANSFER = "TRANSFER";
  String COMMISSION = "COMMISSION";
  String PAYOUT = "PAYOUT";
  /** 这个序号之前的组没做完，后面的组不做 */
  int BARRIER = 30;

  /** 执行顺序（小的先做） */
  int order();

  /** 组的键（{@link #ORPHAN_ADJUST} 等） */
  String group();

  /** 清单上的组名（中文） */
  String label();

  /** 确认后要执行的单，按执行顺序；只读 */
  List<Item> waiting();

  /**
   * 执行一张（自己开事务；要发 HTTP 的在事务外发）。锁住后再判状态，已经不是等执行的回 {@link Result#SKIPPED}。
   *
   * @param id 资金单 id（{@link Item#id}）
   */
  Result run(long id);

  /**
   * 这一组里暂时不执行、但要让确认的人看得见的单（#159 审查 🟡3：标了再发、还在挂起中的出金，挂起解除后由执行任务发）。
   * 预览清单里单列，<b>不计入</b>要输入的合计；只读。
   */
  default List<Item> held() {
    return List.of();
  }

  /** 挡确认的单号 / 差异号（还没核完、不支持自动发的）；空 = 不挡 */
  default List<String> blockers() {
    return List.of();
  }

  /** 清单上的一张单 */
  record Item(long id, String no, BigDecimal amount) {}

  /** 执行一张的结果 */
  enum Result {
    /** 做完了（调账、提佣已动钱；划转在 MT5 查到、按已完成） */
    DONE,
    /** 已发出（划转发 MT5、出金发 TopUP；结果按原来的流程走） */
    SENT,
    /** 执行失败、不再自动做（调账可用不足、划转查 MT5 连续 3 次失败转人工） */
    FAILED,
    /** 已不是等执行（别人先处理了、挂起中） */
    SKIPPED,
    /** 这一轮没做成，下一轮再来（查 MT5 失败、锁冲突） */
    RETRY
  }
}
