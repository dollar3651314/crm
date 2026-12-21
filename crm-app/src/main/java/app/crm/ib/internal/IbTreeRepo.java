package app.crm.ib.internal;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * IB 树的两种加锁读（契约 H 规矩第 7 条；技术方案 6.6 第 31～32 行；锁顺序「IB 节点（顶级）」→「IB 节点（其余）」，Amos 2026-12-20 Q1 A / 第 5 条 A）。
 * 方法名写死在 {@code LockOrder.SITES}：{@link #lockTops} 属「IB 节点（顶级）」，{@link #lockNodes} 属「IB 节点（其余）」。
 *
 * <p>{@link #lockNodes} 读到的"节点 → 最新的上级"同时记在当前事务上（{@link #lockedParents()}）：审批通过时"按当前结构重算范围"只能用加锁读读到的这一份
 * （审批中心锁之前已普通读过审批单、快照早定了，再普通读 ib_node 读到的是旧快照，LockOrder 规则 8）。
 */
@Component
public class IbTreeRepo {
  private static final Object LOCKED_KEY = new Object();
  private final JdbcTemplate jdbc;

  public IbTreeRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  static String marks(int n) {
    return String.join(", ", Collections.nCopies(n, "?"));
  }

  private static final String UP_A = "WITH RECURSIVE up (id, parent_ib_id) AS (SELECT s.id, s.parent_ib_id FROM ib_node s WHERE s.id IN (";
  private static final String UP_B = ") UNION ALL SELECT p.id, p.parent_ib_id FROM ib_node p JOIN up ON p.id = up.parent_ib_id)";
  /** 往下到所有下级（重算"整棵子树"用） */
  private static final String DOWN_A = ", down (id) AS (SELECT d.id FROM ib_node d WHERE d.id IN (";
  private static final String DOWN_B = ") UNION ALL SELECT c.id FROM ib_node c JOIN down ON c.parent_ib_id = down.id)";
  /** 按主键连回 ib_node 再加锁，STRAIGHT_JOIN 定死"先 CTE、再按主键查 ib_node"：只锁读到的这几行（表小时优化器可能先整表扫 ib_node，扫到的行都加锁，把别的树也锁上；契约用例"别的树的顶级不锁"在整类跑时偶发红过） */
  private static final String TOPS = " SELECT DISTINCT t.id FROM up u STRAIGHT_JOIN ib_node t ON t.id = u.id WHERE u.parent_ib_id IS NULL ORDER BY t.id FOR UPDATE OF t";
  private static final String ALL = ", every (id) AS (SELECT u.id FROM up u UNION SELECT w.id FROM down w)";
  private static final String NODES = " SELECT n.id, n.parent_ib_id FROM every e STRAIGHT_JOIN ib_node n ON n.id = e.id ORDER BY n.id FOR SHARE OF n";
  private static final String OF_ORDER = "SELECT r.ib_id FROM review_scope r WHERE r.role = 'IB' AND r.order_type = ? AND r.order_no = ? AND r.status = 'ACTIVE'";

  /** 这些 IB 现在所在树的顶级 IB 行：按 id 从小到大 FOR UPDATE */
  public List<Long> lockTops(Collection<Long> ibIds) {
    return jdbc.queryForList(UP_A + marks(ibIds.size()) + UP_B + TOPS, Long.class, ibIds.toArray());
  }

  /** 只锁一个顶级 IB 行（见 {@link app.crm.ib.api.IbTrees#lockTop}）：按主键 FOR UPDATE，不带 CTE（不定快照）；还是顶级返回 true */
  public boolean lockTop(long topIbId) {
    return lockTop(List.of(topIbId));
  }

  /** 同上，一组顶级 IB：按编号从小到大、按主键 FOR UPDATE，不带 CTE；全部还在、都还是顶级返回 true */
  public boolean lockTop(Collection<Long> topIbIds) {
    List<Long> ids = new java.util.TreeSet<>(topIbIds).stream().toList();
    if (ids.isEmpty()) return true;
    String in = String.join(", ", java.util.Collections.nCopies(ids.size(), "?"));
    List<Boolean> top = jdbc.query("SELECT t.parent_ib_id IS NULL FROM ib_node t WHERE t.id IN (" + in + ") ORDER BY t.id FOR UPDATE OF t",
        (rs, i) -> rs.getBoolean(1), ids.toArray());
    return top.size() == ids.size() && top.stream().allMatch(b -> b);
  }

  /** 同上，IB 取这张单在审登记的 IB（登记的 IB 编号登记后不变） */
  public List<Long> lockTops(String orderType, String orderNo) {
    return jdbc.queryForList(UP_A + OF_ORDER + UP_B + TOPS, Long.class, orderType, orderNo);
  }

  /** 这些 IB、往上每一级、往下每一级：按 id FOR SHARE，返回 id → 最新的上级（顶级为 null），并记到当前事务上 */
  public Map<Long, Long> lockNodes(Collection<Long> ibIds) {
    Object[] args = new Object[ibIds.size() * 2];
    int i = 0;
    for (Long id : ibIds) args[i++] = id;
    for (Long id : ibIds) args[i++] = id;
    Map<Long, Long> out = new LinkedHashMap<>();
    jdbc.query(UP_A + marks(ibIds.size()) + UP_B + DOWN_A + marks(ibIds.size()) + DOWN_B + ALL + NODES, rs -> {
      out.put(rs.getLong(1), rs.getObject(2, Long.class));
    }, args);
    return remember(out);
  }

  /** 同上，IB 取这张单在审登记的 IB */
  public Map<Long, Long> lockNodes(String orderType, String orderNo) {
    Map<Long, Long> out = new LinkedHashMap<>();
    jdbc.query(UP_A + OF_ORDER + UP_B + DOWN_A + OF_ORDER + DOWN_B + ALL + NODES, rs -> {
      out.put(rs.getLong(1), rs.getObject(2, Long.class));
    }, orderType, orderNo, orderType, orderNo);
    return remember(out);
  }

  @SuppressWarnings("unchecked")
  private static Map<Long, Long> remember(Map<Long, Long> read) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      Map<Long, Long> all = (Map<Long, Long>) TransactionSynchronizationManager.getResource(LOCKED_KEY);
      if (all == null) {
        all = new HashMap<>();
        TransactionSynchronizationManager.bindResource(LOCKED_KEY, all);
        TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            TransactionSynchronizationManager.unbindResourceIfPossible(LOCKED_KEY);
          }
        });
      }
      all.putAll(read);
    }
    return read;
  }

  /** 本事务里 {@link #lockNodes} 读到的全部"节点 → 上级"（没锁过返回空） */
  @SuppressWarnings("unchecked")
  public static Map<Long, Long> lockedParents() {
    Map<Long, Long> all = TransactionSynchronizationManager.isSynchronizationActive()
        ? (Map<Long, Long>) TransactionSynchronizationManager.getResource(LOCKED_KEY) : null;
    return all == null ? Map.of() : Collections.unmodifiableMap(all);
  }
}
