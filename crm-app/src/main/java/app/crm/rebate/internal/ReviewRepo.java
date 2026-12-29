package app.crm.rebate.internal;

import app.crm.common.time.EffectiveTime.Stamp;
import app.crm.rebate.internal.Cells.Cap;
import app.crm.rebate.internal.Cells.Rate;
import app.crm.rebate.internal.PlanRepo.ChainVersion;
import app.crm.rebate.internal.PlanRepo.Version;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 复核一侧：「版本」层的加锁读（审批处理器 lockSubject 里调，只用加锁读，LockOrder 规则 10）和复核通过时写版本、段。
 * 生效时刻只从 {@link Stamp}（{@code EffectiveTime.forReview()}）拿，本类不取时间（EffectiveTimeOnlyTest）。
 * 层内顺序（和 {@link RebateReview#lock} 一致，也和发起路径"方案行 → 版本表"一致）：rebate_plan（方案行）→ plan_version → ib_plan_binding → chain_quota_version，
 * 每张表内按 id 从小到大。方案行必须最先锁：复核通过要 UPDATE rebate_plan、插 ib_plan_binding / 改 chain_quota_version.plan_id（外键对 rebate_plan 加共享锁），
 * 发起路径（存草稿、提交、应用到 IB）是先 {@link PlanRepo#lockPlan} 再写 plan_version；复核先锁版本再碰方案行就和它互等死锁（PR #90 审查 🔴）。
 */
@Component
public class ReviewRepo {
  private final JdbcTemplate jdbc;

  public ReviewRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  // ------------------------------------------------------------------ 加锁读

  /** 和 {@link PlanRepo#V_COLS}、{@link PlanRepo#C_COLS} 同样的列；抄在本文件里，机器检查（LockingReadTest）才拼得出整句加锁读 */
  static final String V_COLS = "SELECT v.id, v.plan_id, v.version_no, v.status, v.content_json, v.reason, v.approval_type, v.approval_no,"
      + " v.effective_from_server, v.created_at FROM plan_version v";
  static final String C_COLS = "SELECT v.id, v.bottom_ib_id, v.version_no, v.status, v.origin, v.plan_id, v.content_json, v.reason, v.approval_type,"
      + " v.approval_no, v.effective_from_server, v.created_at FROM chain_quota_version v";
  /** 按方案 / 按链锁版本：钉死 (方案, 版本号) / (链, 版本号) 唯一键（crm-lock-index-check#1：表上有两个以上能用的二级索引，不指定时优化器随统计信息换索引，并发的两个事务锁的顺序不同会死锁，同 #223；scripts/check-lock-index.mjs 检查）；按单号那句走 approval_no 的索引，不能共用 */
  static final String V_COLS_BY_PLAN = V_COLS + " FORCE INDEX (uk_plan_version_no)";
  static final String C_COLS_BY_BOTTOM = C_COLS + " FORCE INDEX (uk_chain_quota_version_no)";
  static final String BY_NO = " WHERE v.approval_no = ?";
  static final String BY_PLAN = " WHERE v.plan_id IN (";
  static final String BY_BOTTOM = " WHERE v.bottom_ib_id IN (";
  static final String ACTIVE = ") AND v.status = 'ACTIVE'";
  static final String LOCK = " ORDER BY v.id FOR UPDATE OF v";

  private static final String PLAN_ROW = "SELECT p.id FROM rebate_plan p WHERE p.id = ? FOR UPDATE OF p";

  /** 方案行（版本层第一个）：按 id 从小到大 FOR UPDATE；返回锁到的 */
  public List<Long> lockPlans(Collection<Long> planIds) {
    List<Long> out = new ArrayList<>();
    for (Long id : new java.util.TreeSet<>(planIds)) out.addAll(jdbc.queryForList(PLAN_ROW, Long.class, id));
    return out;
  }

  /** 这张单里的方案版本 + 这些方案生效中的版本：FOR UPDATE，按 id */
  public List<Version> lockPlanVersions(String approvalNo, Collection<Long> planIds) {
    // 两句各走自己的索引（写成一句 OR 时可能整表扫、把别的方案的版本也锁上）：先这些方案生效中的，再这张单自己的（只有这张单会锁它）
    List<Version> out = new ArrayList<>();
    if (!planIds.isEmpty()) {
      out.addAll(jdbc.query(V_COLS_BY_PLAN + BY_PLAN + PlanRepo.marks(planIds.size()) + ACTIVE + LOCK, (rs, i) -> PlanRepo.version(rs), planIds.toArray()));
    }
    for (Version v : jdbc.query(V_COLS + BY_NO + LOCK, (rs, i) -> PlanRepo.version(rs), approvalNo)) {
      if (out.stream().noneMatch(x -> x.id() == v.id())) out.add(v);
    }
    return out;
  }

  /** 这张单里的链路额度版本 + 这些链生效中的版本：FOR UPDATE，按 id */
  public List<ChainVersion> lockChainVersions(String approvalNo, Collection<Long> bottoms) {
    List<ChainVersion> out = new ArrayList<>();
    if (!bottoms.isEmpty()) {
      out.addAll(jdbc.query(C_COLS_BY_BOTTOM + BY_BOTTOM + PlanRepo.marks(bottoms.size()) + ACTIVE + LOCK, (rs, i) -> PlanRepo.chainVersion(rs),
          bottoms.toArray()));
    }
    for (ChainVersion v : jdbc.query(C_COLS + BY_NO + LOCK, (rs, i) -> PlanRepo.chainVersion(rs), approvalNo)) {
      if (out.stream().noneMatch(x -> x.id() == v.id())) out.add(v);
    }
    return out;
  }

  /** 这些链的全部版本（草稿、待复核、生效中、已取代）：FOR UPDATE，按 id（换上级通过时：取代生效中的、新版本号 = 最大的 + 1，B5-7） */
  public List<ChainVersion> lockAllChainVersions(Collection<Long> bottoms) {
    if (bottoms.isEmpty()) return List.of();
    return jdbc.query(C_COLS_BY_BOTTOM + BY_BOTTOM + PlanRepo.marks(bottoms.size()) + ")" + LOCK, (rs, i) -> PlanRepo.chainVersion(rs), bottoms.toArray());
  }

  /** 一段方案绑定：IB、方案 */
  public record Binding(long id, long ib, long planId) {}

  /** 这些 IB 生效中的方案绑定段（FOR UPDATE，按 id） */
  public List<Binding> lockOpenBindings(Collection<Long> ibIds) {
    if (ibIds.isEmpty()) return List.of();
    return jdbc.query("SELECT b.id, b.ib_id, b.plan_id FROM ib_plan_binding b WHERE b.ib_id IN (" + PlanRepo.marks(ibIds.size())
        + ") AND b.effective_to_mt5_utc IS NULL ORDER BY b.id FOR UPDATE OF b", (rs, i) -> new Binding(rs.getLong(1), rs.getLong(2), rs.getLong(3)),
        ibIds.toArray());
  }

  /** 用这个方案的 IB（生效中的绑定段，FOR SHARE，按 id） */
  public List<Binding> lockBindingsOfPlan(long planId) {
    return jdbc.query("SELECT b.id, b.ib_id, b.plan_id FROM ib_plan_binding b WHERE b.plan_id = ? AND b.effective_to_mt5_utc IS NULL ORDER BY b.id FOR SHARE OF b",
        (rs, i) -> new Binding(rs.getLong(1), rs.getLong(2), rs.getLong(3)), planId);
  }

  // ------------------------------------------------------------------ 复核通过的写

  /** 方案版本生效：待复核 → 生效中，写生效时刻，格子写进 plan_rule；原来生效中的 → 已取代 */
  public void activatePlanVersion(Version v, Version previous, String approvalNo, Stamp e) {
    if (previous != null) {
      jdbc.update("UPDATE plan_version SET status = 'SUPERSEDED', effective_to_mt5_utc = ?, updated_at = ? WHERE id = ? AND status = 'ACTIVE'", e.mt5Utc(),
          e.crmAtUtc(), previous.id());
    }
    int n = jdbc.update("UPDATE plan_version SET status = 'ACTIVE', approval_no = ?, effective_from_mt5_utc = ?, effective_from_server = ?, effective_from_offset = ?,"
        + " updated_at = ? WHERE id = ? AND status = 'PENDING'", approvalNo, e.mt5Utc(), e.server(), e.offset(), e.crmAtUtc(), v.id());
    if (n != 1) throw new IllegalStateException("方案版本 " + v.id() + " 不在待复核");
    for (Cap c : v.caps()) {
      jdbc.update("INSERT INTO plan_rule (plan_version_id, group_name, symbol_group, symbol, cap_per_lot) VALUES (?, ?, ?, ?, ?)", v.id(), c.cell().group(),
          c.cell().symbolGroup(), c.cell().symbol(), c.cap());
    }
    jdbc.update("UPDATE rebate_plan SET status = 'ACTIVE', updated_at = ? WHERE id = ?", e.crmAtUtc(), v.planId());
  }

  /** 链路额度版本生效：人员快照（members 顶级 → 链底）和每格每人额度写进只增表；原来生效中的 → 已取代 */
  public void activateChainVersion(ChainVersion v, ChainVersion previous, List<Long> members, long planId, Stamp e) {
    if (previous != null) {
      jdbc.update("UPDATE chain_quota_version SET status = 'SUPERSEDED', effective_to_mt5_utc = ?, updated_at = ? WHERE id = ? AND status = 'ACTIVE'",
          e.mt5Utc(), e.crmAtUtc(), previous.id());
    }
    int n = jdbc.update("UPDATE chain_quota_version SET status = 'ACTIVE', plan_id = ?, effective_from_mt5_utc = ?, effective_from_server = ?,"
        + " effective_from_offset = ?, updated_at = ? WHERE id = ? AND status = 'PENDING'", planId, e.mt5Utc(), e.server(), e.offset(), e.crmAtUtc(), v.id());
    if (n != 1) throw new IllegalStateException("链路额度版本 " + v.id() + " 不在待复核");
    for (int i = 0; i < members.size(); i++) {
      jdbc.update("INSERT INTO chain_quota_member (chain_version_id, ib_id, layer) VALUES (?, ?, ?)", v.id(), members.get(i), i + 1);
    }
    for (Rate r : v.quota().rates()) {
      jdbc.update("INSERT INTO chain_quota (chain_version_id, group_name, symbol_group, symbol, ib_id, rate_per_lot) VALUES (?, ?, ?, ?, ?, ?)", v.id(),
          r.cell().group(), r.cell().symbolGroup(), r.cell().symbol(), r.ib(), r.rate());
    }
  }

  /** 方案绑定段切换：关掉这些 IB 生效中的段、开新段（同一个生效时刻，R-09-11） */
  public void switchBindings(List<Binding> open, Collection<Long> ibIds, long planId, String source, Stamp e) {
    for (Binding b : open) {
      jdbc.update("UPDATE ib_plan_binding SET effective_to_mt5_utc = ? WHERE id = ? AND effective_to_mt5_utc IS NULL", e.mt5Utc(), b.id());
    }
    for (Long ib : ibIds) {
      jdbc.update("INSERT INTO ib_plan_binding (ib_id, plan_id, effective_from_mt5_utc, effective_from_server, effective_from_offset, source, created_at)"
          + " VALUES (?, ?, ?, ?, ?, ?, ?)", ib, planId, e.mt5Utc(), e.server(), e.offset(), source, e.crmAtUtc());
    }
  }

  /** 退回 / 驳回 / 撤回：这张单里的版本回草稿（R-09-05） */
  public void backToDraft(String approvalNo) {
    jdbc.update("UPDATE plan_version SET status = 'DRAFT', approval_type = NULL, approval_no = NULL WHERE approval_no = ? AND status = 'PENDING'", approvalNo);
    jdbc.update("UPDATE chain_quota_version SET status = 'DRAFT', approval_type = NULL, approval_no = NULL WHERE approval_no = ? AND status = 'PENDING'",
        approvalNo);
  }

  static Map<Long, ChainVersion> byBottom(List<ChainVersion> l, String status) {
    Map<Long, ChainVersion> out = new LinkedHashMap<>();
    for (ChainVersion c : l) if (c.status().equals(status)) out.put(c.bottom(), c);
    return out;
  }
}
