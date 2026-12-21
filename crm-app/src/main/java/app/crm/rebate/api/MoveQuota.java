package app.crm.rebate.api;

import app.crm.common.time.EffectiveTime.Stamp;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 换上级的方案和链路额度（第 5 批 B5-7；说明书 R-10-08、R-10-10、R-10-10a；技术方案 6.6）。
 * ib 模块的换上级只经这里读新顶级 IB 的方案上限、各链的现值，和在"通过"的同一事务、同一生效时刻写受影响各链的新版本、跨树时的方案绑定段。
 *
 * <p>额度形状同 {@link NewIbQuota}：一行一个格子，{@code values} 按这条链的新人员（顶级 → 链底）每人一个；整行 null = 没填。
 *
 * <p>锁：{@link #lock} 是「版本」层的加锁读（方案行 → 方案生效版本 → 这些 IB 生效中的方案绑定段 → 这些链的全部版本），在审批处理器的 lockSubject 里、
 * 锁过客户行和 IB 节点之后调；{@link #activate} 只写、不再加锁读，只用 {@link Locked} 里的东西（LockOrder 规则 8、14）。
 */
public interface MoveQuota {
  /** 版本来源（chain_quota_version.origin、ib_plan_binding.source 的前缀） */
  String ORIGIN = "IB_MOVE";

  /** 一条受影响的链：链底、新人员（顶级 → 链底）、每格一行 */
  record Chain(long bottom, List<Long> members, List<NewIbQuota.Row> rows) {}

  /** 预填：新顶级 IB 的方案、每条链一张表（上限按方案；值 = 新上级那条链的现值 + 原来本人和下线的值） */
  record Prefill(long planId, String planName, List<Chain> chains) {}

  /**
   * 预填（普通读）。newParentIbId = 新上级（它生效中的方案 = 新顶级的方案；没有 → 400 PARENT_NO_PLAN）；members = 每条受影响链的新人员。
   * 某一格有人取不到现值 → 这一格整行留空（让人填）。
   */
  Prefill prefill(long newParentIbId, Map<Long, List<Long>> members);

  /** 校验每条链（发起时，普通读上限）：同 {@link NewIbQuota#check}；不过 → 400（超额 OVER_CAP 带 chain、cell、sum、cap） */
  List<Chain> check(long planId, List<Chain> chains);

  /** 锁住时读到的：方案、上限（没有生效版本为空）、这些 IB 生效中的方案（IB → 方案）、绑定段行、每条链生效中的版本号和最大版本号 */
  record Locked(long planId, Map<NewIbQuota.Cell, BigDecimal> caps, Map<Long, Long> planOf, List<long[]> bindings, Map<Long, Long> activeChain,
      Map<Long, Integer> maxNo) {}

  /** 「版本」层加锁读：方案行 → 方案生效版本 → 这些 IB 生效中的方案绑定段 → 这些链的全部版本 */
  Locked lock(long planId, Collection<Long> ibIds, Collection<Long> bottoms);

  /**
   * 通过时（同一事务、同一生效时刻 e）：按锁住时的上限再校验（超了 / 格子不在方案里 → 409 CAP_CHANGED"上限已变，请驳回后重新发起"）；
   * 每条链：生效中的版本 → 已取代（to = e）、新版本自 e 起生效（人员快照 + 额度）；rebind 里的 IB（跨树）：关旧的方案绑定段、开新段（方案 = planId）。
   */
  void activate(Locked l, List<Chain> chains, Set<Long> rebind, String source, long by, Stamp e);
}
