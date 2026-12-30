package app.crm.ib.internal;

import app.crm.ib.api.IbTrees;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/** {@link IbTrees} 的实现：普通读 ib_node（名字取客户姓名）、本事务加锁读的结果、改当前方案冗余列 */
@Component
public class IbTreesImpl implements IbTrees {
  /** 名字：客户姓名，空（自己注册的客户不填姓名）时用客户号——返佣审批摘要、链路名、页面搜索都拿它拼，不能是 null（crm-sysparam-fix#1 第 3 项） */
  private static final String COLS = "SELECT n.id, n.parent_ib_id, n.customer_id, COALESCE(NULLIF(TRIM(c.name), ''), c.customer_no), n.plan_id"
      + " FROM ib_node n JOIN customer c ON c.id = n.customer_id";
  private static final RowMapper<Node> MAP = (rs, i) -> new Node(rs.getLong(1), rs.getObject(2, Long.class), rs.getLong(3), rs.getString(4),
      rs.getObject(5, Long.class));

  private final JdbcTemplate jdbc;
  private final IbTreeRepo repo;

  public IbTreesImpl(JdbcTemplate jdbc, IbTreeRepo repo) {
    this.jdbc = jdbc;
    this.repo = repo;
  }

  @Override
  public Node node(long ibId) {
    List<Node> l = jdbc.query(COLS + " WHERE n.id = ?", MAP, ibId);
    return l.isEmpty() ? null : l.get(0);
  }

  @Override
  public Map<Long, Node> nodes(Collection<Long> ibIds) {
    Map<Long, Node> out = new LinkedHashMap<>();
    if (ibIds.isEmpty()) return out;
    for (Node n : jdbc.query(COLS + " WHERE n.id IN (" + IbTreeRepo.marks(ibIds.size()) + ") ORDER BY n.id", MAP, ibIds.toArray())) out.put(n.id(), n);
    return out;
  }

  @Override
  public List<Node> subtree(long ibId) {
    List<Node> out = new ArrayList<>();
    List<Long> level = List.of(ibId);
    Node self = node(ibId);
    if (self == null) return out;
    out.add(self);
    for (int depth = 0; !level.isEmpty() && depth < 20; depth++) {
      List<Node> kids = jdbc.query(COLS + " WHERE n.parent_ib_id IN (" + IbTreeRepo.marks(level.size()) + ") ORDER BY n.id", MAP, level.toArray());
      out.addAll(kids);
      level = kids.stream().map(Node::id).toList();
    }
    return out;
  }

  @Override
  public List<Node> tops() {
    return jdbc.query(COLS + " WHERE n.parent_ib_id IS NULL ORDER BY n.id", MAP);
  }

  @Override
  public List<Long> chainOf(long bottomIbId) {
    java.util.LinkedList<Long> out = new java.util.LinkedList<>();
    Long cur = bottomIbId;
    for (int i = 0; cur != null && i < 20; i++) {
      List<Long> p = jdbc.query("SELECT parent_ib_id FROM ib_node WHERE id = ?", (rs, k) -> rs.getObject(1, Long.class), cur);
      if (p.isEmpty()) return List.of();
      out.addFirst(cur);
      cur = p.get(0);
    }
    return out;
  }

  @Override
  public boolean lockTop(long topIbId) {
    return repo.lockTop(topIbId);
  }

  @Override
  public boolean lockTop(Collection<Long> topIbIds) {
    return repo.lockTop(topIbIds);
  }

  @Override
  public Map<Long, Long> lockedParents() {
    return IbTreeRepo.lockedParents();
  }

  @Override
  public void setPlan(Collection<Long> ibIds, long planId) {
    for (Long id : ibIds) jdbc.update("UPDATE ib_node SET plan_id = ? WHERE id = ?", planId, id);
  }
}
