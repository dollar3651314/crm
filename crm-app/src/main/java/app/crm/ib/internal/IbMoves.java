package app.crm.ib.internal;

import app.crm.common.error.BizException;
import app.crm.ib.api.IbTrees;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 换上级的结构计算（第 5 批 B5-7；说明书 R-10-06、R-10-07；技术方案 6.6）：只用一份"IB → 上级"（发起前普通读的，或审批事务里加锁读到的
 * {@link IbTrees#lockedParents()}），不读库。发起、审批时各算一遍，两次一样才过（6.6a 兜底）。
 *
 * <ul>
 *   <li>连同下线（默认）：被搬 IB 改挂到新上级，整棵子树跟着走；</li>
 *   <li>不连同下线：被搬 IB 的直属下级改挂到它原来的上级（被搬的原本是顶级时，下级变成顶级）；被搬 IB 自己的客户和账号跟它走。</li>
 * </ul>
 * 两种情况下被搬 IB 原来子树里每个 IB 的链（顶级 → 它）都变了，每条重填一张额度表（R-10-08）。
 */
final class IbMoves {
  private IbMoves() {}

  /** 最多几层（同 IB 申请，R-10-06） */
  static final int MAX_LEVEL = 5;

  /**
   * 算出来的结果。parents：新结构里上级变了的 IB → 新上级；chains：受影响的链底 → 新人员（顶级 → 链底）；levels：受影响的 IB → (原层级, 新层级)；
   * scopeIbs / scopeChains：契约 H 登记的范围（被搬 IB 及其子树 + 原上级、新上级所在链的成员；链 = 受影响的链 + 原上级、新上级的链）；
   * tops：涉及的顶级（原来的树、新的树）；moved：连同下线时整棵子树，否则只有被搬 IB（跨树时切方案的就是它们，R-10-10a）。
   */
  record Result(long ib, Long oldParent, long newParent, boolean withSubtree, Map<Long, Long> parents, Map<Long, List<Long>> chains,
      Map<Long, int[]> levels, Set<Long> scopeIbs, Set<Long> scopeChains, Set<Long> tops, List<Long> moved, List<Long> children) {}

  static Result compute(Map<Long, Long> now, long ib, long newParent, boolean withSubtree) {
    if (!now.containsKey(ib)) throw new BizException(404, "IB_NOT_FOUND", "没有这个 IB");
    if (!now.containsKey(newParent)) throw new BizException(400, "IB_NOT_FOUND", "没有这个新上级");
    if (newParent == ib) throw new BizException(400, "MOVE_CYCLE", "不能挂到自己下面");
    Long oldParent = now.get(ib);
    if (oldParent != null && oldParent == newParent) throw new BizException(400, "SAME_PARENT", "新上级和现在的上级一样");
    List<Long> sub = IbTrees.subtreeIn(now, ib);
    if (sub.contains(newParent)) throw new BizException(400, "MOVE_CYCLE", "不能挂到自己的下级下面（会成环）");
    List<Long> children = new ArrayList<>();
    for (Map.Entry<Long, Long> e : now.entrySet()) if (e.getValue() != null && e.getValue() == ib) children.add(e.getKey());
    children.sort(null);
    Map<Long, Long> next = new HashMap<>(now);
    Map<Long, Long> changed = new LinkedHashMap<>();
    next.put(ib, newParent);
    changed.put(ib, newParent);
    if (!withSubtree) {
      for (Long c : children) {
        next.put(c, oldParent);
        changed.put(c, oldParent);
      }
    }
    Map<Long, List<Long>> chains = new LinkedHashMap<>();
    Map<Long, int[]> levels = new LinkedHashMap<>();
    for (Long b : sub) {
      List<Long> before = IbTrees.chainIn(now, b);
      List<Long> after = IbTrees.chainIn(next, b);
      if (after.isEmpty()) throw new BizException(409, "STRUCTURE_CHANGED", "结构已变化，请刷新");
      if (after.size() > MAX_LEVEL) throw new BizException(400, "TOO_DEEP", "超过 5 级", Map.of("level", after.size()));
      chains.put(b, after);
      levels.put(b, new int[] {before.size(), after.size()});
    }
    Set<Long> scopeIbs = new TreeSet<>(sub);
    Set<Long> scopeChains = new TreeSet<>(sub);
    List<Long> newChain = IbTrees.chainIn(now, newParent);
    scopeIbs.addAll(newChain);
    scopeChains.add(newParent);
    if (oldParent != null) {
      scopeIbs.addAll(IbTrees.chainIn(now, oldParent));
      scopeChains.add(oldParent);
    }
    Set<Long> tops = new TreeSet<>();
    tops.add(IbTrees.chainIn(now, ib).get(0));
    tops.add(newChain.get(0));
    return new Result(ib, oldParent, newParent, withSubtree, changed, chains, levels, scopeIbs, scopeChains, tops, withSubtree ? sub : List.of(ib),
        children);
  }
}
