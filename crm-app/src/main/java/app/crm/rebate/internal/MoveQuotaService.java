package app.crm.rebate.internal;

import app.crm.common.error.BizException;
import app.crm.common.time.EffectiveTime.Stamp;
import app.crm.rebate.api.MoveQuota;
import app.crm.rebate.api.NewIbQuota;
import app.crm.rebate.internal.Cells.Cap;
import app.crm.rebate.internal.Cells.Quota;
import app.crm.rebate.internal.Cells.Rate;
import app.crm.rebate.internal.PlanRepo.ChainVersion;
import app.crm.rebate.internal.PlanRepo.Version;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * {@link MoveQuota} 的实现（第 5 批 B5-7）：读新顶级的方案上限、各链的现值；换上级通过时写各链新版本、跨树时的方案绑定段。
 * 生效时刻只从调用方传进来的 {@link Stamp} 拿，本类不取时间（EffectiveTimeOnlyTest）。
 */
@Component
class MoveQuotaService implements MoveQuota {
  private final JdbcTemplate jdbc;
  private final PlanRepo plans;
  private final ReviewRepo review;
  private final NewIbQuota newIb;

  MoveQuotaService(JdbcTemplate jdbc, PlanRepo plans, ReviewRepo review, NewIbQuota newIb) {
    this.jdbc = jdbc;
    this.plans = plans;
    this.review = review;
    this.newIb = newIb;
  }

  private static Cells.Cell in(NewIbQuota.Cell c) {
    return new Cells.Cell(c.group(), c.symbolGroup(), c.symbol());
  }

  private static NewIbQuota.Cell out(Cells.Cell c) {
    return new NewIbQuota.Cell(c.group(), c.symbolGroup(), c.symbol());
  }

  @Override
  public Prefill prefill(long newParentIbId, Map<Long, List<Long>> members) {
    Long plan = newIb.planOf(newParentIbId);
    if (plan == null) throw new BizException(400, "PARENT_NO_PLAN", "新上级还没有返佣方案，先给它的顶级 IB 应用方案");
    Version v = plans.activeVersion(plan);
    if (v == null) throw new BizException(400, "PLAN_NOT_ACTIVE", "新上级的方案还没有生效的版本");
    // 现值：新上级那条链（上面的人）+ 各链现在的版本（本人和下线原来的值）
    Set<Long> bottoms = new TreeSet<>(members.keySet());
    bottoms.add(newParentIbId);
    Map<Long, ChainVersion> now = plans.activeChains(bottoms);
    Map<Cells.Cell, Map<Long, BigDecimal>> upper = now.containsKey(newParentIbId) ? now.get(newParentIbId).quota().byCell() : Map.of();
    List<Chain> chains = new ArrayList<>();
    for (Map.Entry<Long, List<Long>> m : members.entrySet()) {
      ChainVersion cur = now.get(m.getKey());
      Map<Cells.Cell, Map<Long, BigDecimal>> own = cur == null ? Map.of() : cur.quota().byCell();
      List<NewIbQuota.Row> rows = new ArrayList<>();
      for (Cap c : v.caps()) {
        List<BigDecimal> values = new ArrayList<>();
        boolean full = true;
        for (Long ib : m.getValue()) {
          // 新上级那条链上的人取那条链的现值，其余（本人和下线）取这条链原来的值
          BigDecimal x = upper.getOrDefault(c.cell(), Map.of()).get(ib);
          if (x == null) x = own.getOrDefault(c.cell(), Map.of()).get(ib);
          if (x == null) full = false;
          values.add(x);
        }
        if (!full) values.replaceAll(x -> null);
        rows.add(new NewIbQuota.Row(out(c.cell()), c.cap(), values));
      }
      chains.add(new Chain(m.getKey(), List.copyOf(m.getValue()), rows));
    }
    PlanRepo.Plan p = plans.plan(plan);
    return new Prefill(plan, p == null ? "" : p.name(), chains);
  }

  @Override
  public List<Chain> check(long planId, List<Chain> chains) {
    Version v = plans.activeVersion(planId);
    if (v == null) throw new BizException(400, "PLAN_NOT_ACTIVE", "这个方案还没有生效的版本");
    return normalize(Cells.capMap(v.caps()), chains, 400);
  }

  private static List<Chain> normalize(Map<Cells.Cell, BigDecimal> caps, List<Chain> chains, int status) {
    List<Chain> out = new ArrayList<>();
    for (Chain c : chains) {
      try {
        out.add(new Chain(c.bottom(), c.members(), NewIbQuotaService.normalize(caps, c.members().size(), c.rows(), status)));
      } catch (BizException e) {
        if (status == 409) throw new BizException(409, "CAP_CHANGED", "上限已变，请驳回后重新发起");
        throw e;
      }
    }
    return out;
  }

  @Override
  public Locked lock(long planId, Collection<Long> ibIds, Collection<Long> bottoms) {
    review.lockPlans(Set.of(planId));
    Version active = review.lockPlanVersions("", Set.of(planId)).stream().filter(v -> "ACTIVE".equals(v.status()) && v.planId() == planId).findFirst()
        .orElse(null);
    Map<Long, Long> planOf = new HashMap<>();
    List<long[]> bindings = new ArrayList<>();
    for (ReviewRepo.Binding b : review.lockOpenBindings(new TreeSet<>(ibIds))) {
      planOf.put(b.ib(), b.planId());
      bindings.add(new long[] {b.id(), b.ib()});
    }
    Map<Long, Long> activeChain = new HashMap<>();
    Map<Long, Integer> maxNo = new HashMap<>();
    for (ChainVersion v : review.lockAllChainVersions(new TreeSet<>(bottoms))) {
      maxNo.merge(v.bottom(), v.no(), Math::max);
      if ("ACTIVE".equals(v.status())) activeChain.put(v.bottom(), v.id());
    }
    Map<NewIbQuota.Cell, BigDecimal> caps = new LinkedHashMap<>();
    if (active != null) for (Cap c : active.caps()) caps.put(out(c.cell()), c.cap());
    return new Locked(planId, caps, planOf, bindings, activeChain, maxNo);
  }

  @Override
  public void activate(Locked l, List<Chain> chains, Set<Long> rebind, String source, long by, Stamp e) {
    if (l.caps().isEmpty()) throw new BizException(409, "CAP_CHANGED", "上限已变，请驳回后重新发起");
    Map<Cells.Cell, BigDecimal> caps = new LinkedHashMap<>();
    l.caps().forEach((c, v) -> caps.put(in(c), v));
    for (Chain c : normalize(caps, chains, 409)) {
      List<Rate> rates = new ArrayList<>();
      for (NewIbQuota.Row r : c.rows()) {
        if (r.values().stream().allMatch(x -> x == null)) continue;
        for (int i = 0; i < c.members().size(); i++) rates.add(new Rate(in(r.cell()), c.members().get(i), r.values().get(i)));
      }
      Long prev = l.activeChain().get(c.bottom());
      if (prev != null) {
        jdbc.update("UPDATE chain_quota_version SET status = 'SUPERSEDED', effective_to_mt5_utc = ?, updated_at = ? WHERE id = ? AND status = 'ACTIVE'",
            e.mt5Utc(), e.crmAtUtc(), prev);
      }
      int no = l.maxNo().getOrDefault(c.bottom(), 0) + 1;
      jdbc.update("INSERT INTO chain_quota_version (bottom_ib_id, version_no, status, origin, plan_id, content_json, reason, approval_type, approval_no,"
          + " effective_from_mt5_utc, effective_from_server, effective_from_offset, created_by, created_at, updated_at)"
          + " VALUES (?, ?, 'ACTIVE', ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?)", c.bottom(), no, ORIGIN, l.planId(),
          Cells.quotaJson(new Quota(List.copyOf(c.members()), rates)), ORIGIN, source, e.mt5Utc(), e.server(), e.offset(), by, e.crmAtUtc(), e.crmAtUtc());
      long v = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
      for (int i = 0; i < c.members().size(); i++) {
        jdbc.update("INSERT INTO chain_quota_member (chain_version_id, ib_id, layer) VALUES (?, ?, ?)", v, c.members().get(i), i + 1);
      }
      for (Rate r : rates) {
        jdbc.update("INSERT INTO chain_quota (chain_version_id, group_name, symbol_group, symbol, ib_id, rate_per_lot) VALUES (?, ?, ?, ?, ?, ?)", v,
            r.cell().group(), r.cell().symbolGroup(), r.cell().symbol(), r.ib(), r.rate());
      }
    }
    if (!rebind.isEmpty()) {
      List<ReviewRepo.Binding> open = new ArrayList<>();
      for (long[] b : l.bindings()) if (rebind.contains(b[1])) open.add(new ReviewRepo.Binding(b[0], b[1], l.planOf().get(b[1])));
      review.switchBindings(open, rebind, l.planId(), source, e);
    }
  }
}
