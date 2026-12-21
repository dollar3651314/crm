package app.crm.rebate.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 契约 E（第 5 批 B5-2 拉成交、算佣）：每一轮从 MT5 拉成交入库、按成交时刻生效的方案 / 链路额度给链上每个 IB 写佣金明细、推游标；
 * 另可对一笔成交单独计算（并发用例和 B5-5 的"重新计算"用）。
 * 依据：技术方案 {@code 06-返佣引擎-2.md} 6.1（输入输出、计不计佣）、6.4（版本查找、金额）、6.5（幂等和原子、测试）；
 * {@code 10-时间与夏令时-1.md} 10.5 末段（时钟告警暂停算佣，B147）、10.6（2 分钟余量）；说明书 38 的 F1、F2、F9、F15、F16；
 * 第 5 批任务书 {@code -2} 第一节第 4 项、{@code -3} B5-2。
 * 外包实现（B5-2），我方写契约测试 {@code app.crm.rebate.contract.CommissionCalc*}；本文件原样放进仓库，一个字都不能改（改了整块退回）。
 *
 * <p>共同规矩（契约测试逐条测）：
 * <ol>
 *   <li><b>时间</b>：比较一律用 UTC；成交时刻 = MT5 返回的 {@code Time}（墙上时间秒数）经 {@code common.time.ServerTime} 换成 UTC，不自己换算；
 *       "MT5 现在"用 {@code common.time.EffectiveTime#mt5Now()}（crm 时钟 + 最近一次偏差）。段 / 版本左闭右开（from ≤ t &lt; to），同一秒算新。</li>
 *   <li><b>一轮</b>（{@link #runRound}）：
 *     <ol type="a">
 *       <li>先判时钟（B147）：{@code common.time.ClockHealth#check()} 的 {@code calcPaused()} 为真 → 返回 {@link Outcome#PAUSED_CLOCK}，这一轮不拉不算、游标不动；</li>
 *       <li>拿任务租约（和手动补拉 {@link #pull} 同一个；4.5、6.5"只有一个算佣任务在跑"）：别人拿着 → 返回 {@link Outcome#BUSY}，什么都不做；</li>
 *       <li>窗口 [游标 − 10 分钟, MT5 现在 − 2 分钟]，经网关 {@code deal/get_batch}（参数 {@code group}、{@code from}、{@code to}，后两个是 MT5 服务器时间秒数、两头都含；
 *           一次最多回 1,000 笔、按成交时间（同一秒按 deal 号）排，不认 offset，满 1,000 笔要挪时间起点接着拉，mt5-sim {@code WebApiController#dealGetBatch}）拉成交，
 *           按 deal 号去重入库（同一笔拉到两次只入一次，F15）；</li>
 *       <li>算所有"待算"且成交时刻 ≤ MT5 现在 − 2 分钟的成交（F16：差 1 分 30 秒的这一轮不算），每批最多 {@link #BATCH} 笔一个事务；</li>
 *       <li>全部成功才把游标推到窗口终点；中途出错（含 {@link AfterDealHook} 抛的异常）这一批全部回滚、游标不动、<b>异常原样往外抛</b>（调度器那层记日志），
 *           之前已提交的批不动；下一轮重拉、重算，结果和没中断一样。</li>
 *     </ol></li>
 *   <li><b>算不算</b>（6.1、F1、F14）：只算 {@code Entry} ∈ {OUT 1, INOUT 2, OUT_BY 3} 且 {@code Action} ∈ {买 0, 卖 1}；IN 和余额类 → {@link DealState#NOT_COUNTED}，不写明细。
 *       计佣量原值：OUT、OUT_BY 取 {@code Volume}，INOUT 取 {@code VolumeClosed}。</li>
 *   <li><b>找版本</b>（6.4）：账号归属段 → 上级 IB C（没有或为空 → 不返佣：{@link DealState#CALCULATED}、没有明细，F8；IB 本人的账号段里记的是他的上级，F9）；
 *       组段 → 用户组；{@code chain_quota_version} 链底 = C 的版本 → 人员快照（只从快照取，不读当前树）；{@code ib_plan_binding} C 的段 → 方案 → {@code plan_version}；
 *       格子先找单个产品、再找产品组（入库时按 {@code mt_symbol.path} 记下的产品组）；这一格这条链每人的 {@code chain_quota}。</li>
 *   <li><b>金额</b>（6.4 第 8 步、F2）：每人 = 计佣量原值 × 每手额度 ÷ 10,000，{@link BigDecimal} 精确乘除、最后一步 HALF_UP 到分；链上每人一条明细
 *       （额度 0 的也写一条 0.00），状态 {@link #ITEM_PENDING}，{@code serverDay} = 成交时刻的服务器日。</li>
 *   <li><b>只能一个</b>（6.5、F15）：明细唯一 {@code (deal, ib_id)}；同一笔成交两个线程同时 {@link #calcDeal} → 只有一组明细、只有一个返回 true，
 *       另一个返回 false，任何一边都不许把撞唯一键、死锁、锁超时漏成异常；{@link #runRound} 和 {@link #pull} 同时 → 租约只给一个，另一个 {@link Outcome#BUSY}。
 *       一笔成交的整条链在同一事务里写，不会只写一半的人（R-11-02）。</li>
 *   <li><b>测试钩子</b>（{@link AfterDealHook}）：生产里没有这个 bean；契约测试注册一个，用来在算到一半时中断、在锁 / 租约还拿着时插进第二个线程。</li>
 * </ol>
 * 本契约不管：夏令时重复区"分遍"、组变更段的新写入、未配返佣待办和邮件、"跳过·数据不完整"的重新计算（B5-5）；业绩事件、统计、日闸（B5-2 照任务书做，不在契约里测）。
 */
public interface CommissionCalcOps {
  /** 一个事务最多算多少笔（6.5） */
  int BATCH = 500;
  /** 明细状态：待结算 */
  String ITEM_PENDING = "PENDING";

  /** 一轮 / 一次补拉的结果 */
  enum Outcome {
    /** 做完了（拉了、算了、推了游标） */
    DONE,
    /** 时钟告警暂停算佣（B147），什么都没做 */
    PAUSED_CLOCK,
    /** 租约在别人手里，什么都没做 */
    BUSY
  }

  /** pulled = 这次新入库的成交笔数（已入过库的不算）；calculated = 这次算掉的成交笔数（含不计佣、不返佣） */
  record Round(Outcome outcome, int pulled, int calculated) {}

  /** 成交在 crm 里的状态 */
  enum DealState {
    /** 待算 */
    PENDING,
    /** 算过了（含不返佣、未配返佣写 0.00） */
    CALCULATED,
    /** 不计佣：IN、余额类 */
    NOT_COUNTED,
    /** 跳过·账号不在 crm（F19） */
    SKIPPED_NO_ACCOUNT,
    /** 跳过·数据不完整（6.4 末段，B5-5 重新计算） */
    SKIPPED_INCOMPLETE
  }

  /** 一条佣金明细：chainVersionId = 用的链路额度版本（{@code chain_quota_version.id}，没有链路额度版本时为 null） */
  record Item(long deal, long login, long ibId, Long chainVersionId, BigDecimal amount, String status, LocalDate serverDay) {}

  /** 测试钩子：每一笔成交的明细和状态写进当前事务之后、提交之前调一次（生产里没有这个 bean，实现用 {@code ObjectProvider} 取，取不到不调） */
  interface AfterDealHook {
    void afterDeal(long deal);
  }

  /** 跑一轮（规矩第 2 条）；中途出错异常原样往外抛 */
  Round runRound();

  /** 手动补拉：按 [fromUtc, toUtc]（UTC，两头都含）拉成交入库，只入库不算、不动游标；和 {@link #runRound} 共用租约 */
  Round pull(Instant fromUtc, Instant toUtc);

  /** 对一笔已入库的"待算"成交单独算（不判时钟、不拿租约）；这次写了明细返回 true，已经算过 / 不是待算 / 不用写明细返回 false；没入库抛 {@link IllegalArgumentException} */
  boolean calcDeal(long deal);

  /** 这笔成交在 crm 里的状态；没入库返回空 */
  Optional<DealState> stateOf(long deal);

  /** 这笔成交的全部明细，按 IB 编号从小到大 */
  List<Item> itemsOf(long deal);
}
