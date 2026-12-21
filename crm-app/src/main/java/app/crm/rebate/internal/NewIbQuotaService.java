package app.crm.rebate.internal;

import app.crm.common.error.BizException;
import app.crm.common.time.EffectiveTime.Stamp;
import app.crm.rebate.api.NewIbQuota;
import app.crm.rebate.internal.Cells.Cap;
import app.crm.rebate.internal.Cells.Quota;
import app.crm.rebate.internal.Cells.Rate;
import app.crm.rebate.internal.PlanRepo.ChainVersion;
import app.crm.rebate.internal.PlanRepo.Version;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * {@link NewIbQuota} 的实现（第 5 批 B5-6）：读方案上限、上级那条链的现值；IB 申请通过时写新 IB 的方案绑定段和链路额度 v1。
 * 生效时刻只从调用方传进来的 {@link Stamp}（{@code EffectiveTime.forReview()}）拿，本类不取时间（EffectiveTimeOnlyTest）。
 */
@Component
class NewIbQuotaService implements NewIbQuota {
  /** 链路额度版本的来源：IB 申请通过（chain_quota_version.origin） */
  static final String ORIGIN = "IB_APPLY";

  private final JdbcTemplate jdbc;
  private final PlanRepo plans;
  private final ReviewRepo review;

  NewIbQuotaService(JdbcTemplate jdbc, PlanRepo plans, ReviewRepo review) {
    this.jdbc = jdbc;
    this.plans = plans;
    this.review = review;
  }

  private static Cells.Cell in(Cell c) {
    return new Cells.Cell(c.group(), c.symbolGroup(), c.symbol());
  }

  private static Cell out(Cells.Cell c) {
    return new Cell(c.group(), c.symbolGroup(), c.symbol());
  }

  @Override
  public Long planOf(long ibId) {
    List<Long> l = jdbc.queryForList("SELECT plan_id FROM ib_plan_binding WHERE ib_id = ? AND effective_to_mt5_utc IS NULL ORDER BY id DESC LIMIT 1", Long.class,
        ibId);
    return l.isEmpty() ? null : l.get(0);
  }

  @Override
  public String planName(long planId) {
    PlanRepo.Plan p = plans.plan(planId);
    return p == null ? null : p.name();
  }

  @Override
  public List<PlanOption> activePlans() {
    return jdbc.query("SELECT p.id, p.name FROM rebate_plan p WHERE EXISTS (SELECT 1 FROM plan_version v WHERE v.plan_id = p.id AND v.status = 'ACTIVE')"
        + " ORDER BY p.name", (rs, i) -> new PlanOption(rs.getLong(1), rs.getString(2)));
  }

  @Override
  public Draft prefill(Long parentIbId, Long planId, List<Long> members) {
    long plan;
    if (parentIbId != null) {
      Long p = planOf(parentIbId);
      if (p == null) throw new BizException(400, "PARENT_NO_PLAN", "所选上级还没有返佣方案，先给它的顶级 IB 应用方案");
      plan = p;
    } else {
      if (planId == null) throw new BizException(400, "PLAN_REQUIRED", "成为顶级 IB 要选一个方案");
      plan = planId;
    }
    Version v = plans.activeVersion(plan);
    if (v == null) throw new BizException(400, "PLAN_NOT_ACTIVE", "这个方案还没有生效的版本");
    Map<Cells.Cell, Map<Long, BigDecimal>> now = Map.of();
    if (parentIbId != null) {
      ChainVersion cv = plans.activeChains(List.of(parentIbId)).get(parentIbId);
      if (cv != null) now = cv.quota().byCell();
    }
    List<Row> rows = new ArrayList<>();
    for (Cap c : v.caps()) {
      Map<Long, BigDecimal> cur = now.get(c.cell());
      List<BigDecimal> values = new ArrayList<>();
      boolean full = members.isEmpty() || (cur != null && members.stream().allMatch(cur::containsKey));
      for (Long m : members) values.add(full ? cur.get(m) : null);
      values.add(full ? new BigDecimal("0.00") : null);
      rows.add(new Row(out(c.cell()), c.cap(), values));
    }
    PlanRepo.Plan p = plans.plan(plan);
    return new Draft(plan, p == null ? "" : p.name(), List.copyOf(members), rows);
  }

  @Override
  public List<Row> check(long planId, int layers, List<Row> rows) {
    Version v = plans.activeVersion(planId);
    if (v == null) throw new BizException(400, "PLAN_NOT_ACTIVE", "这个方案还没有生效的版本");
    return normalize(Cells.capMap(v.caps()), layers, rows, 400);
  }

  /** 规范化 + 校验；status 400（发起 / 保存）或 409（通过时，上限变了） */
  static List<Row> normalize(Map<Cells.Cell, BigDecimal> caps, int layers, List<Row> rows, int status) {
    Map<Cells.Cell, List<BigDecimal>> given = new LinkedHashMap<>();
    for (Row r : rows == null ? List.<Row>of() : rows) {
      if (r == null || r.cell() == null) throw new BizException(400, "RATE_INVALID", "额度不完整");
      Cells.Cell c = in(r.cell());
      if (!caps.containsKey(c)) {
        if (status == 409) throw capChanged();
        throw new BizException(400, "CELL_NOT_IN_PLAN", "方案里没有这个格子：" + c.label());
      }
      List<BigDecimal> vals = r.values() == null ? List.of() : r.values();
      if (vals.stream().allMatch(x -> x == null)) continue;
      if (vals.size() != layers || vals.stream().anyMatch(x -> x == null)) {
        throw new BizException(400, "ROW_PARTIAL", c.label() + " 这一格要么都填、要么都不填", Map.of("cell", c.key()));
      }
      List<BigDecimal> ok = new ArrayList<>();
      for (BigDecimal x : vals) ok.add(Cells.money(x, "额度"));
      if (given.put(c, ok) != null) throw new BizException(400, "RATE_DUPLICATE", "同一格填了两次：" + c.label());
    }
    List<Row> out = new ArrayList<>();
    for (Map.Entry<Cells.Cell, BigDecimal> e : caps.entrySet()) {
      List<BigDecimal> vals = given.get(e.getKey());
      if (vals == null) {
        List<BigDecimal> blank = new ArrayList<>();
        for (int i = 0; i < layers; i++) blank.add(null);
        out.add(new Row(out(e.getKey()), e.getValue(), blank));
        continue;
      }
      BigDecimal sum = vals.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
      if (sum.compareTo(e.getValue()) > 0) {
        if (status == 409) throw capChanged();
        throw new BizException(400, "OVER_CAP", e.getKey().label() + " 合计 " + sum.toPlainString() + " 超过上限 " + e.getValue().toPlainString(),
            Map.of("cell", e.getKey().key(), "sum", sum.toPlainString(), "cap", e.getValue().toPlainString()));
      }
      out.add(new Row(out(e.getKey()), e.getValue(), List.copyOf(vals)));
    }
    return out;
  }

  static BizException capChanged() {
    return new BizException(409, "CAP_CHANGED", "上限已变，请重填");
  }

  @Override
  public Locked lock(long planId, Long parentIbId) {
    review.lockPlans(Set.of(planId));
    Version active = review.lockPlanVersions("", Set.of(planId)).stream().filter(v -> "ACTIVE".equals(v.status()) && v.planId() == planId).findFirst()
        .orElse(null);
    Long parentPlan = null;
    if (parentIbId != null) {
      List<ReviewRepo.Binding> b = review.lockOpenBindings(List.of(parentIbId));
      parentPlan = b.isEmpty() ? null : b.get(b.size() - 1).planId();
    }
    Map<Cell, BigDecimal> caps = new LinkedHashMap<>();
    if (active != null) for (Cap c : active.caps()) caps.put(out(c.cell()), c.cap());
    return new Locked(planId, parentPlan, caps);
  }

  @Override
  public void activate(Locked l, long newIbId, List<Long> members, List<Row> rows, String source, long by, Stamp e) {
    if (l.caps().isEmpty()) throw capChanged();
    Map<Cells.Cell, BigDecimal> caps = new LinkedHashMap<>();
    l.caps().forEach((c, v) -> caps.put(in(c), v));
    List<Row> ok = normalize(caps, members.size(), rows, 409);
    List<Rate> rates = new ArrayList<>();
    for (Row r : ok) {
      if (r.values().stream().allMatch(x -> x == null)) continue;
      for (int i = 0; i < members.size(); i++) rates.add(new Rate(in(r.cell()), members.get(i), r.values().get(i)));
    }
    Quota q = new Quota(List.copyOf(members), rates);
    jdbc.update("INSERT INTO ib_plan_binding (ib_id, plan_id, effective_from_mt5_utc, effective_from_server, effective_from_offset, source, created_at)"
        + " VALUES (?, ?, ?, ?, ?, ?, ?)", newIbId, l.planId(), e.mt5Utc(), e.server(), e.offset(), source, e.crmAtUtc());
    jdbc.update("INSERT INTO chain_quota_version (bottom_ib_id, version_no, status, origin, plan_id, content_json, reason, approval_type, approval_no,"
        + " effective_from_mt5_utc, effective_from_server, effective_from_offset, created_by, created_at, updated_at)"
        + " VALUES (?, 1, 'ACTIVE', ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?)", newIbId, ORIGIN, l.planId(), Cells.quotaJson(q), ORIGIN, source, e.mt5Utc(),
        e.server(), e.offset(), by, e.crmAtUtc(), e.crmAtUtc());
    long v = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    for (int i = 0; i < members.size(); i++) {
      jdbc.update("INSERT INTO chain_quota_member (chain_version_id, ib_id, layer) VALUES (?, ?, ?)", v, members.get(i), i + 1);
    }
    for (Rate r : rates) {
      jdbc.update("INSERT INTO chain_quota (chain_version_id, group_name, symbol_group, symbol, ib_id, rate_per_lot) VALUES (?, ?, ?, ?, ?, ?)", v,
          r.cell().group(), r.cell().symbolGroup(), r.cell().symbol(), r.ib(), r.rate());
    }
  }
}
