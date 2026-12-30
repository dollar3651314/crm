package app.crm.ib.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * IB 树的读和"当前方案"冗余列（第 5 批 B5-1 返佣方案用；表 {@code ib_node} 归 ib 模块）。
 *
 * <p>两种读：
 * <ul>
 *   <li>普通读（{@link #node}、{@link #subtree}、{@link #chainOf}、{@link #nodes}）：页面、发起前算范围用。在事务里调时注意 LockOrder 规则 8 / 9：
 *       发起事务里先经 {@link ReviewScopeOps#register} 锁住顶级再普通读（快照晚于加锁）；不要在加锁读 ib_node 之前普通读它。</li>
 *   <li>{@link #lockedParents()}：本事务里在审互斥加锁读（{@code ReviewScopeOps.register / probe / lock}）读到的"IB → 最新的上级"。
 *       审批通过时"按当前结构重算范围"只用这一份（审批中心锁之前已普通读过审批单，快照早定了）。</li>
 * </ul>
 */
public interface IbTrees {
  /** 一个 IB：编号、上级（空 = 顶级）、本人客户号、名字（客户姓名；姓名空时是客户号，不会是 null）、当前方案（冗余列，可空） */
  record Node(long id, Long parentId, long customerId, String name, Long planId) {}

  /** 一个 IB；没有返回 null（普通读） */
  Node node(long ibId);

  /** 这些 IB（普通读；没有的不返回） */
  Map<Long, Node> nodes(Collection<Long> ibIds);

  /** 这个 IB 和它全部下级，先自己、再按层、同层按编号（普通读） */
  List<Node> subtree(long ibId);

  /** 全部顶级 IB（普通读，按编号；页面选"应用到哪个顶级 IB"用） */
  List<Node> tops();

  /** 从顶级到这个 IB 的一串编号（链：顶级 → 链底；普通读） */
  List<Long> chainOf(long bottomIbId);

  /**
   * 只锁这一个顶级 IB 行（FOR UPDATE，按主键、不带 CTE；「IB 节点（顶级）」层），返回它还是不是有效的顶级。要在事务的<b>第一句</b>调：
   * MySQL 可重复读下，事务里第一次普通读（包括 {@code ReviewScopeOps.register} 锁顶级那句里的递归 CTE）才定快照；带 CTE 的那句在等锁之前就定了快照，
   * 等锁期间别人（IB 申请"通过"，契约 H 只 probe、不登记）提交的新下级之后的普通读都看不到。先用这句不带普通读的锁排队，快照就定在拿到锁之后（第 5 批 B5-6）。
   */
  boolean lockTop(long topIbId);

  /** 同 {@link #lockTop(long)}，一组顶级 IB（按编号从小到大锁）；全部还是顶级返回 true。也要在事务的第一句调（提交方案时多条超额链的顶级） */
  boolean lockTop(java.util.Collection<Long> topIbIds);

  /** 本事务里加锁读读到的"IB → 最新的上级（顶级为 null）"；没锁过返回空 */
  Map<Long, Long> lockedParents();

  /** 用一份"IB → 上级"算从顶级到 bottom 的链；走不到顶级（缺节点）返回空列表 */
  static List<Long> chainIn(Map<Long, Long> parents, long bottom) {
    java.util.LinkedList<Long> out = new java.util.LinkedList<>();
    Long cur = bottom;
    for (int i = 0; cur != null; i++) {
      if (i > 100 || !parents.containsKey(cur)) return List.of();
      out.addFirst(cur);
      cur = parents.get(cur);
    }
    return out;
  }

  /** 用一份"IB → 上级"算 top 的整棵子树（含 top，编号从小到大） */
  static List<Long> subtreeIn(Map<Long, Long> parents, long top) {
    java.util.TreeSet<Long> out = new java.util.TreeSet<>();
    for (Long id : parents.keySet()) {
      Long cur = id;
      for (int i = 0; cur != null && i <= 100; i++) {
        if (cur == top) {
          out.add(id);
          break;
        }
        cur = parents.get(cur);
      }
    }
    return List.copyOf(out);
  }

  /** 复核通过时改这些 IB 的"当前方案"冗余列（调用方事务里，审批事务已锁住这些 IB 所在的顶级） */
  void setPlan(Collection<Long> ibIds, long planId);
}
