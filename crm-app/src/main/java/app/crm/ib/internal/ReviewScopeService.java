package app.crm.ib.internal;

import app.crm.common.error.BizException;
import app.crm.ib.api.ReviewScopeOps;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 契约 H 证明分支（不合并）：最小实现，只为让契约测试在 CI 上真跑一遍 */
@Component
public class ReviewScopeService implements ReviewScopeOps {
  private final JdbcTemplate jdbc;
  private final IbTreeRepo tree;
  private final Clock clock;

  public ReviewScopeService(JdbcTemplate jdbc, IbTreeRepo tree, Clock clock) {
    this.jdbc = jdbc;
    this.tree = tree;
    this.clock = clock;
  }

  private static void requireTx() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalTransactionStateException("在审登记必须在调用方事务里调用");
    }
  }

  private static <T> T busyOnLock(Supplier<T> body) {
    try {
      return body.get();
    } catch (PessimisticLockingFailureException e) {
      throw busy();
    }
  }

  private static BizException busy() {
    return new BizException(409, STRUCTURE_BUSY, "结构正在变化，请稍后再试");
  }

  /** 冲突表的列 */
  private static char column(Kind k) {
    return switch (k) {
      case CHAIN_QUOTA, PLAN_LOWER_CAP -> 'Q';
      case PLAN_CHANGE -> 'P';
      case IB_MOVE, IB_APPLY_CLAIMED -> 'M';
      case IB_APPLY_APPROVE -> throw new IllegalArgumentException("IB 申请通过不登记");
    };
  }

  /** 新发起 kind 对某列要看的维度 */
  private static Set<String> need(Kind k, char col) {
    return switch (k) {
      case CHAIN_QUOTA, IB_APPLY_APPROVE -> col == 'P' ? Set.of("IB") : Set.of("CHAIN");
      case PLAN_CHANGE -> Set.of("IB");
      case IB_MOVE -> col == 'Q' ? Set.of("CHAIN") : col == 'P' ? Set.of("IB") : Set.of("CHAIN", "IB");
      case PLAN_LOWER_CAP -> col == 'P' ? Set.of("PLAN") : Set.of("CHAIN");
      case IB_APPLY_CLAIMED -> Set.of();
    };
  }

  private static void validate(Scope s) {
    if (s == null || s.ibIds() == null || s.chainIds() == null || s.planIds() == null) throw new IllegalArgumentException("范围不能为 null");
    if (s.ibIds().isEmpty()) throw new IllegalArgumentException("ibIds 不能为空");
  }

  /** 锁住后重查：每个 IB 按最新的上级往上走，要走到锁住的顶级之一 */
  private static void checkTree(Collection<Long> ibIds, List<Long> tops, Map<Long, Long> parents) {
    Set<Long> top = new HashSet<>(tops);
    for (Long ib : ibIds) {
      Long cur = ib;
      for (int i = 0; ; i++) {
        if (i > 10_000 || !parents.containsKey(cur)) throw busy();
        Long p = parents.get(cur);
        if (p == null) {
          if (!top.contains(cur)) throw busy();
          break;
        }
        cur = p;
      }
    }
  }

  private void lockTree(Collection<Long> ibIds) {
    List<Long> tops = tree.lockTops(ibIds);
    checkTree(ibIds, tops, tree.lockNodes(ibIds));
  }

  private record Row(String type, String no, Kind kind, String dim) {}

  private List<Row> overlapping(String dim, Set<Long> ids) {
    if (ids.isEmpty()) return List.of();
    return jdbc.query("SELECT r.order_type, r.order_no, r.kind, r.dim FROM review_scope r WHERE r.dim = ? AND r.ref_id IN (" + IbTreeRepo.marks(ids.size())
        + ") AND r.status = 'ACTIVE' ORDER BY r.id FOR SHARE OF r", (rs, i) -> new Row(rs.getString(1), rs.getString(2), Kind.valueOf(rs.getString(3)),
        rs.getString(4)), params(dim, ids));
  }

  private static Object[] params(String dim, Set<Long> ids) {
    List<Object> l = new ArrayList<>();
    l.add(dim);
    l.addAll(ids);
    return l.toArray();
  }

  private Optional<Conflict> firstConflict(Kind kind, Scope s) {
    if (kind == Kind.IB_APPLY_CLAIMED) return Optional.empty();
    TreeMap<String, Conflict> hits = new TreeMap<>();
    List<Row> rows = new ArrayList<>();
    rows.addAll(overlapping("IB", s.ibIds()));
    rows.addAll(overlapping("CHAIN", s.chainIds()));
    rows.addAll(overlapping("PLAN", s.planIds()));
    for (Row r : rows) {
      if (need(kind, column(r.kind())).contains(r.dim())) hits.putIfAbsent(r.no(), new Conflict(new Order(r.type(), r.no()), r.kind()));
    }
    return hits.isEmpty() ? Optional.empty() : Optional.of(hits.firstEntry().getValue());
  }

  @Override
  public void register(Order order, Kind kind, Scope scope) {
    requireTx();
    if (kind == Kind.IB_APPLY_APPROVE) throw new IllegalArgumentException("IB 申请通过只能 probe");
    validate(scope);
    busyOnLock(() -> {
      lockTree(scope.ibIds());
      Optional<Conflict> c = firstConflict(kind, scope);
      if (c.isPresent()) {
        throw new BizException(409, CONFLICT, "有在审的单，先等它处理完", Map.of("orderType", c.get().order().type(), "orderNo", c.get().order().no()));
      }
      LocalDateTime now = LocalDateTime.now(clock);
      insert(order, kind, "IB", scope.ibIds(), now);
      insert(order, kind, "CHAIN", scope.chainIds(), now);
      insert(order, kind, "PLAN", scope.planIds(), now);
      return null;
    });
  }

  private void insert(Order o, Kind k, String dim, Set<Long> ids, LocalDateTime now) {
    for (Long id : ids) {
      jdbc.update("INSERT INTO review_scope (order_type, order_no, kind, dim, ref_id, status, created_at) VALUES (?, ?, ?, ?, ?, 'ACTIVE', ?)", o.type(), o.no(),
          k.name(), dim, id, now);
    }
  }

  @Override
  public Optional<Conflict> probe(Kind kind, Scope scope) {
    requireTx();
    validate(scope);
    return busyOnLock(() -> {
      lockTree(scope.ibIds());
      return firstConflict(kind, scope);
    });
  }

  @Override
  public Held lock(Order order) {
    requireTx();
    return busyOnLock(() -> {
      List<Long> tops = tree.lockTops(order.type(), order.no());
      Map<Long, Long> parents = tree.lockNodes(order.type(), order.no());
      Kind[] kind = {null};
      Set<Long> ib = new LinkedHashSet<>();
      Set<Long> chain = new LinkedHashSet<>();
      Set<Long> plan = new LinkedHashSet<>();
      jdbc.query("SELECT r.kind, r.dim, r.ref_id FROM review_scope r WHERE r.order_type = ? AND r.order_no = ? AND r.status = 'ACTIVE' ORDER BY r.id FOR UPDATE OF r",
          rs -> {
            kind[0] = Kind.valueOf(rs.getString(1));
            long id = rs.getLong(3);
            switch (rs.getString(2)) {
              case "IB" -> ib.add(id);
              case "CHAIN" -> chain.add(id);
              default -> plan.add(id);
            }
          }, order.type(), order.no());
      if (kind[0] == null) return new Held(order, null, null);
      checkTree(ib, tops, parents);
      return new Held(order, kind[0], new Scope(ib, chain, plan));
    });
  }

  @Override
  public void recheck(Held held, Scope now) {
    validate(now);
    Scope s = held.scope();
    if (s == null || !s.ibIds().equals(Set.copyOf(now.ibIds())) || !s.chainIds().equals(Set.copyOf(now.chainIds()))
        || !s.planIds().equals(Set.copyOf(now.planIds()))) {
      throw new BizException(409, STRUCTURE_CHANGED, "结构已变化，请驳回后重新发起");
    }
  }

  @Override
  public int release(Order order) {
    requireTx();
    return jdbc.update("UPDATE review_scope SET status = 'RELEASED', released_at = ? WHERE order_type = ? AND order_no = ? AND status = 'ACTIVE'",
        LocalDateTime.now(clock), order.type(), order.no());
  }

  @Override
  public List<Conflict> activeOn(Collection<Long> ibIds) {
    if (ibIds.isEmpty()) return List.of();
    Set<Long> ids = new LinkedHashSet<>(ibIds);
    return jdbc.query("SELECT DISTINCT order_type, order_no, kind FROM review_scope WHERE dim = 'IB' AND ref_id IN (" + IbTreeRepo.marks(ids.size())
        + ") AND status = 'ACTIVE' ORDER BY order_no", (rs, i) -> new Conflict(new Order(rs.getString(1), rs.getString(2)), Kind.valueOf(rs.getString(3))),
        ids.toArray());
  }
}
