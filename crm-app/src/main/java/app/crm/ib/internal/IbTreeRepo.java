package app.crm.ib.internal;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 契约 H 证明分支（不合并）：锁顶级 IB 行、加锁读重查上级链 */
@Component
public class IbTreeRepo {
  private final JdbcTemplate jdbc;

  public IbTreeRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  static String marks(int n) {
    return String.join(", ", java.util.Collections.nCopies(n, "?"));
  }

  /** 这些 IB 现在所在树的顶级 IB 行，按 id 从小到大 FOR UPDATE */
  public List<Long> lockTops(Collection<Long> ibIds) {
    return jdbc.queryForList("WITH RECURSIVE up (id, parent_ib_id) AS (SELECT s.id, s.parent_ib_id FROM ib_node s WHERE s.id IN (" + marks(ibIds.size())
        + ") UNION ALL SELECT p.id, p.parent_ib_id FROM ib_node p JOIN up ON p.id = up.parent_ib_id)"
        + " SELECT t.id FROM ib_node t WHERE t.id IN (SELECT u.id FROM up u WHERE u.parent_ib_id IS NULL) ORDER BY t.id FOR UPDATE OF t", Long.class,
        ibIds.toArray());
  }

  /** 这些 IB 和它们往上的每一级，FOR SHARE，返回 id → 最新的上级（顶级为 null） */
  public Map<Long, Long> lockNodes(Collection<Long> ibIds) {
    Map<Long, Long> out = new HashMap<>();
    jdbc.query("WITH RECURSIVE up (id, parent_ib_id) AS (SELECT s.id, s.parent_ib_id FROM ib_node s WHERE s.id IN (" + marks(ibIds.size())
        + ") UNION ALL SELECT p.id, p.parent_ib_id FROM ib_node p JOIN up ON p.id = up.parent_ib_id)"
        + " SELECT n.id, n.parent_ib_id FROM ib_node n WHERE n.id IN (SELECT u.id FROM up u) ORDER BY n.id FOR SHARE OF n", rs -> {
          out.put(rs.getLong(1), rs.getObject(2, Long.class));
        }, ibIds.toArray());
    return out;
  }

  private static final String OF_ORDER = "SELECT r.ref_id FROM review_scope r WHERE r.dim = 'IB' AND r.order_type = ? AND r.order_no = ? AND r.status = 'ACTIVE'";

  /** 同上，IB 取这张单在审登记的 IB（登记的 IB 编号登记后不变） */
  public List<Long> lockTops(String orderType, String orderNo) {
    return jdbc.queryForList("WITH RECURSIVE up (id, parent_ib_id) AS (SELECT s.id, s.parent_ib_id FROM ib_node s WHERE s.id IN (" + OF_ORDER
        + ") UNION ALL SELECT p.id, p.parent_ib_id FROM ib_node p JOIN up ON p.id = up.parent_ib_id)"
        + " SELECT t.id FROM ib_node t WHERE t.id IN (SELECT u.id FROM up u WHERE u.parent_ib_id IS NULL) ORDER BY t.id FOR UPDATE OF t", Long.class,
        orderType, orderNo);
  }

  /** 同上，IB 取这张单在审登记的 IB */
  public Map<Long, Long> lockNodes(String orderType, String orderNo) {
    Map<Long, Long> out = new HashMap<>();
    jdbc.query("WITH RECURSIVE up (id, parent_ib_id) AS (SELECT s.id, s.parent_ib_id FROM ib_node s WHERE s.id IN (" + OF_ORDER
        + ") UNION ALL SELECT p.id, p.parent_ib_id FROM ib_node p JOIN up ON p.id = up.parent_ib_id)"
        + " SELECT n.id, n.parent_ib_id FROM ib_node n WHERE n.id IN (SELECT u.id FROM up u) ORDER BY n.id FOR SHARE OF n", rs -> {
          out.put(rs.getLong(1), rs.getObject(2, Long.class));
        }, orderType, orderNo);
    return out;
  }
}
