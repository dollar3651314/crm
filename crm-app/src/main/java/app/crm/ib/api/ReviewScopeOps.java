package app.crm.ib.api;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 契约 H（第 5 批 B5-1、B5-6、B5-7 在审互斥）：会改链结构或额度的单子，发起时把涉及的 IB / 链 / 方案登记进 {@code review_scope}，
 * 按冲突表互斥；批准 / 复核时按当前结构兜底重查；单子到终态时释放。
 * 依据：技术方案 {@code 06-返佣引擎-1.md} 6.6 第 31～32 行（锁顶级 IB 行、锁住后再确认顶级）、6.6a 第 36～60 行（登记、发起时互斥、冲突表、批准时兜底、测试）；
 * 说明书 R-07-17、R-09-16、R-10-15；第 5 批任务书 {@code -2} 第一节第 3 项、{@code -3} B5-1；Amos 2026-12-20 定 Q1 A（锁顺序：客户行 → IB 节点 → 在审登记 → 版本 → …）。
 * 外包实现（B5-1 做"链路额度""更换方案""方案调低上限"三种单的调用，接口全部实现）、我方写契约测试 {@code app.crm.ib.contract.ReviewScope*}；
 * 本文件原样放进仓库，一个字都不能改（改了整块退回）。
 *
 * <p>共同规矩（契约测试逐条测）：
 * <ol>
 *   <li><b>事务</b>：{@link #register}、{@link #probe}、{@link #lock}、{@link #release} 必须在调用方的事务里调：没有事务抛
 *       {@link org.springframework.transaction.IllegalTransactionStateException}，什么都不写；调用方回滚，登记、释放一起回滚。
 *       {@link #recheck} 只比较、不读库；{@link #activeOn} 是普通读（页面提示用），事务内外都能调。</li>
 *   <li><b>范围</b>（{@link Scope}，调用方按当前结构算好传进来；"链"的编号是 B5-1 链路额度表里的链 id，这里只当不透明的数）：
 *     <ul>
 *       <li>{@link Kind#CHAIN_QUOTA} 链路额度复核：{@code chainIds} = 这条链；{@code ibIds} = 这条链人员快照里的每个 IB；</li>
 *       <li>{@link Kind#PLAN_CHANGE} 更换方案 / 应用到 IB：{@code ibIds} = 所选顶级 IB 的整棵子树；{@code planIds} = 新方案和子树现在用的方案；</li>
 *       <li>{@link Kind#PLAN_LOWER_CAP} 方案调低上限：{@code chainIds} = 要一起改的超额链；{@code ibIds} = 这些链的成员；{@code planIds} = 这个方案；</li>
 *       <li>{@link Kind#IB_MOVE} 换上级 / 改上级：{@code ibIds} = 被搬 IB 及其子树 + 原上级、新上级所在链的成员；{@code chainIds} = 原上级、新上级所在的链；</li>
 *       <li>{@link Kind#IB_APPLY_CLAIMED} 已被领取的 IB 申请、{@link Kind#IB_APPLY_APPROVE} IB 申请"通过"：{@code chainIds} = 所选上级那条链；
 *           {@code ibIds} = 这条链的成员（含所选上级）。</li>
 *     </ul>
 *     {@code ibIds} 不能为空（否则 {@link IllegalArgumentException}）；没有的维度传空集合。</li>
 *   <li><b>冲突表</b>（6.6a 第 46～54 行）。已在审的单按列归类：链路额度、方案调低上限 → "链路额度"列；更换方案 → "更换方案"列；
 *       换上级 / 改上级、已被领取的 IB 申请 → "换上级 / 改上级"列。判法："链"= 两边 {@code chainIds} 有交集；"子树"= 两边 {@code ibIds} 有交集；
 *       "方案"= 两边 {@code planIds} 有交集；"任一"= 链或子树有交集：
 *       <pre>
 *       新发起 ↓ / 已在审 →     链路额度   更换方案   换上级 / 改上级
 *       链路额度                链         子树       链
 *       更换方案                子树       子树       子树
 *       换上级 / 改上级         链         子树       任一
 *       IB 申请"通过"           链         子树       链
 *       方案调低上限            链         方案       链
 *       </pre>
 *       {@link Kind#IB_APPLY_CLAIMED} 领取时只登记、不判冲突（6.6a 第 56 行"领取时登记"，
 *       领取时冲突怎么办 B5-6 开工前定，本契约不测）。</li>
 *   <li><b>发起时</b>（{@link #register}）：在发起事务里，先按 6.6 锁顶级 IB 行（{@link #lock} 同一种锁法，见规矩第 7 条），
 *       再用<b>加锁读</b>查在审登记（读最新提交的，不读快照），按冲突表判：冲突 → 409 {@link #CONFLICT}"有在审的单（单号），先等它处理完"，
 *       extra 带 {@code orderType}、{@code orderNo}，什么都不写；不冲突 → 每个 IB / 链 / 方案登记一行"在审"。
 *       {@link #probe}：同样的锁和判法，不登记，返回第一张冲突的单（IB 申请"通过"按钮灰不灰）。</li>
 *   <li><b>审批时</b>：处理器的 {@code lockSubject} 里调 {@link #lock}（层序在审批单之前）：锁这张单登记的 IB 现在的顶级 IB 行，再锁这张单的登记行，
 *       返回发起时登记的范围（{@link Held}；没有在审登记的 {@code scope} 为空）。通过时（{@code onApproved}）按<b>当前结构</b>重算范围，调 {@link #recheck}：
 *       和登记的三组编号逐个相同才过，不同或没有登记 → 409 {@link #STRUCTURE_CHANGED}"结构已变化，请驳回后重新发起"（6.6a 第 58 行；格子合计 ≤ 上限由调用方另查）。
 *       驳回、撤回、退回不调 {@link #recheck}。</li>
 *   <li><b>释放</b>（{@link #release}）：单子到终态（通过、驳回、撤回、退回）的同一事务里调：这张单的"在审"登记改成"已释放"（只改状态，不删行，3.1a），
 *       返回改了几行；已经释放过的再调返回 0。释放后同一范围可以再发起。</li>
 *   <li><b>锁</b>（6.6 第 31～32 行，Q1 A）：按 id 从小到大 {@code FOR UPDATE} 锁这些 IB 现在所在树的顶级 IB 行；锁住后用加锁读重查——
 *       顶级的上级仍为空、每个 IB 往上仍走到锁住的顶级之一；不一致（读和锁之间结构被别的事务改了）→ 409 {@link #STRUCTURE_BUSY}
 *       "结构正在变化，请稍后再试"，什么都不写（调用方事务回滚后整个重来；MySQL 不能只放一把锁，所以不在同一事务里重来）。
 *       全局层序：客户行 → IB 节点（顶级）→ IB 节点（其余）→ 在审登记 → 版本 → … → 审批单；加锁方法名按我方登记分支的 {@code LockOrder.SITES} 写
 *       （{@code app.crm.ib.internal.IbTreeRepo#lockTops}、{@code #lockNodes}），名单外的加锁读先报我方登记。</li>
 *   <li><b>只能一个</b>：同一棵树上同时发起互相冲突的单（例如 8 个线程同时对同一子树发起更换方案 / 链路额度），只有一个登记成功，其余 409 {@link #CONFLICT}；
 *       任何一边都不许把死锁、锁超时漏成 500（转 409 {@link #STRUCTURE_BUSY}）。</li>
 * </ol>
 */
public interface ReviewScopeOps {
  /** 有在审的单冲突 */
  String CONFLICT = "REVIEW_CONFLICT";
  /** 锁顶级时结构正在变（读和锁之间被改）、死锁、锁超时 */
  String STRUCTURE_BUSY = "STRUCTURE_BUSY";
  /** 批准时按当前结构重算和登记的不一致（或没有登记） */
  String STRUCTURE_CHANGED = "STRUCTURE_CHANGED";

  /** 单子种类（冲突表的行和列） */
  enum Kind {
    /** 链路额度复核（B5-1） */
    CHAIN_QUOTA,
    /** 更换方案 / 应用到 IB（B5-1） */
    PLAN_CHANGE,
    /** 方案调低上限（B5-1） */
    PLAN_LOWER_CAP,
    /** 换上级 / 改上级（B5-7） */
    IB_MOVE,
    /** 已被领取的 IB 申请（B5-6）：领取时登记、不判冲突 */
    IB_APPLY_CLAIMED,
    /** IB 申请"通过"（B5-6）：只能 {@link #probe}，不登记（{@link #register} 抛 {@link IllegalArgumentException}） */
    IB_APPLY_APPROVE
  }

  /** 一张单：单类型（例如审批类型码或业务单类型）+ 单号；在审登记按它认 */
  record Order(String type, String no) {}

  /** 涉及的范围（规矩第 2 条）；集合不许为 null，没有就传空集合 */
  record Scope(Set<Long> ibIds, Set<Long> chainIds, Set<Long> planIds) {}

  /** 冲突的那张在审单和它的种类 */
  record Conflict(Order order, Kind kind) {}

  /** {@link #lock} 锁住时读到的：这张单、种类、发起时登记的范围（没有在审登记时 kind、scope 为 null） */
  record Held(Order order, Kind kind, Scope scope) {}

  /** 发起时登记（规矩第 4 条）。冲突 → 409 {@link #CONFLICT}；结构正在变 → 409 {@link #STRUCTURE_BUSY}；都什么都不写 */
  void register(Order order, Kind kind, Scope scope);

  /** 只判不登记（IB 申请"通过"按钮灰不灰，规矩第 4 条）：冲突返回第一张冲突的单，不冲突返回空 */
  Optional<Conflict> probe(Kind kind, Scope scope);

  /** 审批时在 lockSubject 里锁：顶级 IB 行 → 这张单的登记行（规矩第 5 条） */
  Held lock(Order order);

  /** 批准时兜底：当前结构重算的范围和登记的逐个相同才过，否则 409 {@link #STRUCTURE_CHANGED}（规矩第 5 条） */
  void recheck(Held held, Scope now);

  /** 终态时释放（规矩第 6 条），返回改了几行 */
  int release(Order order);

  /** 这些 IB 上压着的在审单（去重，按单号从小到大；页面提示"有在审的单（单号）"用） */
  List<Conflict> activeOn(Collection<Long> ibIds);
}
