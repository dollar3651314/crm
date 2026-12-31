package app.crm.customer.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.time.EffectiveTime;
import app.crm.common.web.DataScope;
import app.crm.sales.api.SalesRules;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 改销售、离职交接（XS-04、XS-07）：写销售分配段（{@code sales_assignment_log}，经 {@link SalesRules#newSegmentIf}）。
 * 从 {@link CustomerProfileService} 拆出来（crm-effective-time-scope，主会话 12-31）：写段的类不许自己取时间（{@code arch/EffectiveTimeOnlyTest}，
 * 10.3 末尾、10.5），这里所有时间都从 {@link EffectiveTime} 拿——段起止 {@code forReview().mt5Utc()}、记录时刻 {@code crmAtUtc()}、
 * 夏令时结束那一小时用 {@link EffectiveTime#inDstEndHourNow()}（以前按 crm 时钟判；没有时钟样本时两者一样），在事务外判（见 {@link #dstFreeze}）。
 */
@Service
class SalesAssignService {
  private final JdbcTemplate jdbc;
  private final Audit audit;
  private final SalesRules sales;
  private final EffectiveTime effective;
  private final app.crm.ib.api.IbLiaisons liaisons;
  private final app.crm.notify.api.Notices notices;

  SalesAssignService(JdbcTemplate jdbc, Audit audit, SalesRules sales, EffectiveTime effective, app.crm.ib.api.IbLiaisons liaisons,
      app.crm.notify.api.Notices notices) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.sales = sales;
    this.effective = effective;
    this.liaisons = liaisons;
    this.notices = notices;
  }

  /**
   * 现在是不是夏令时结束那一小时（34 的 T-11，S-Q32，AC-12-51～54）：前端把确认按钮置灰；分配、批量改销售、离职交接在开事务<b>之前</b>由
   * {@link CustomerProfileService} 先判、拒 409 DST_SWITCHING（读时钟样本是普通读，放进事务里会在锁客户行之前定下快照，规则 15）。
   * 事务里 {@code forReview()} 按取到的生效时刻再判一次（409 DST_END_HOUR）。写跟进等不产生生效时刻的照常（AC-12-55）
   */
  boolean dstFreeze() {
    return effective.inDstEndHourNow();
  }

  /** 同 {@code CustomerProfileService#checkScope}：不在数据范围按不存在 404 */
  private void checkScope(AdminContext ctx, long customerId) {
    DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new ArrayList<>(scope.args());
    args.add(customerId);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM customer c WHERE " + scope.sql() + " AND c.id = ?", Integer.class, args.toArray());
    if (n == null || n == 0) throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
  }

  /**
   * 分配销售 / 批量改销售（XS-04）：先锁客户行，按数据范围校验，再让 sales 模块补段（🔴D、🟡11）。
   * <ul>
   *   <li>AC-12-56：整批只取一次当前时间，所有新段同一个生效时刻；</li>
   *   <li>AC-12-60：{@code expectedSales}（客户 id → 页面打开时看到的销售，null = 待分配池）里有的客户，现在的销售不是它就整批 409 SALES_CHANGED
   *       "客户销售已变，请刷新"，一个都不改；sales 模块那边再按条件更新（sales_id <=> 改前）；</li>
   *   <li>AC-12-51、52：夏令时结束那一小时整批 409 DST_SWITCHING。</li>
   * </ul>
   */
  @Transactional
  public Map<String, Object> assign(AdminContext ctx, List<Long> customerIds, Long salesId, String reason, Map<Long, Long> expectedSales) {
    if (customerIds == null || customerIds.isEmpty()) throw new BizException(400, "CUSTOMER_IDS_EMPTY", "要选客户");
    if (customerIds.size() > 200) throw new BizException(400, "TOO_MANY_CUSTOMERS", "一次最多 200 个客户");
    List<Long> ids = customerIds.stream().distinct().sorted().toList();
    // 规则 15 #22（crm-rule15-legacy#1）：事务第一句起先按 id 升序锁完整批客户、加锁读出现在的销售，之后才做普通读（查销售在职、数据范围）。
    // 以前先普通读销售在职定了快照，锁上后读客户的销售是排队前的旧值：等锁期间别人刚改过销售，按旧值条件更新改不到，整批回 409
    Map<Long, Long> current = new LinkedHashMap<>();
    for (Long cid : ids) {
      List<Object[]> row = jdbc.query("SELECT c.id, c.sales_id, c.status FROM customer c WHERE c.id = ? FOR UPDATE OF c",
          (rs, i) -> new Object[] {rs.getLong(1), rs.getObject(2, Long.class), rs.getString(3)}, cid);
      if (row.isEmpty()) throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
      app.crm.customer.api.CustomerLocks.registerHeld(cid, (String) row.get(0)[2]);
      current.put(cid, (Long) row.get(0)[1]);
    }
    if (salesId != null) {
      Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM staff WHERE id = ? AND status = 'ACTIVE'", Integer.class, salesId);
      if (n == null || n == 0) throw new BizException(400, "SALES_NOT_FOUND", "销售不存在或已停用");
    }
    // 生效时刻（10.5）：所有检查做完、就要写段前整批取一次；落进夏令时结束那一小时 409（开事务前 CustomerProfileService 先判过一次"现在"，这里按取到的生效时刻再判）
    EffectiveTime.Stamp stamp = effective.forReview();
    LocalDateTime at = stamp.crmAtUtc();
    int changed = 0;
    for (Long cid : ids) {
      checkScope(ctx, cid);
      Long before = current.get(cid);
      boolean check = expectedSales != null && expectedSales.containsKey(cid);
      Long expected = check ? expectedSales.get(cid) : before;
      if (check && !java.util.Objects.equals(before, expected) || !sales.newSegmentIf(cid, expected, salesId, "ADMIN", stamp)) {
        throw new BizException(409, "SALES_CHANGED", "客户销售已变，请刷新", Map.<String, Object>of("customerId", cid));
      }
      audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "销售", "customer", String.valueOf(cid), "改销售",
          Map.of("salesId", before == null ? "" : before), Map.of("salesId", salesId == null ? "" : salesId), Map.of(), ctx.ip(), reason, true));
      // B6-10（说明书 32 的 E-33、流程 ⑫-2：运营分配 / 批量改销售 → 新销售站内信）。同一事务；改回原销售、放回待分配池不发；
      // 新销售已禁用不写（TZ-7）。团队内转移"两位销售都收到"（⑫-4）随团队功能做（团队未上线，TEAM 按 OWN）
      if (salesId != null && !salesId.equals(before)) {
        String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, cid);
        notices.add(salesId, "CUSTOMER", "E-33", Map.of("customerNo", app.crm.customer.api.CustomerNo.display(no)), "customer", String.valueOf(cid),
            "E-33:customer:" + cid + ":at:" + at.toInstant(java.time.ZoneOffset.UTC).toEpochMilli() + ":sales:" + salesId);
      }
      changed++;
    }
    return Map.of("changed", changed);
  }

  /** 离职交接（XS-07）：校验接手人在职，按 id 升序锁客户行，再让 sales 模块补段（🔴D、🟡11） */
  @Transactional
  public Map<String, Object> handover(AdminContext ctx, long fromStaff, long toStaff, String reason) {
    if (fromStaff == toStaff) throw new BizException(400, "SAME_STAFF", "交接双方不能是同一个人");
    if (reason == null || reason.strip().isEmpty()) throw new BizException(400, "REASON_REQUIRED", "交接要写原因");
    // 规则 15 #23（crm-rule15-legacy#1）：事务第一句就按销售加锁读出他名下的客户（当前读，按 id 升序锁），之后才做普通读。
    // 以前先普通读接手人在职、再普通读名下客户列表，再逐个锁：等锁期间刚分给他的客户不在列表里，交接后还挂在离职的人名下。
    // 走 idx_customer_sales（FORCE INDEX：只锁他名下的客户和这段索引间隙，不让优化器改成全表扫描、把别人的客户也锁上）
    Map<Long, String> lockedStatus = new LinkedHashMap<>();
    jdbc.query("SELECT c.id, c.status FROM customer c FORCE INDEX (idx_customer_sales) WHERE c.sales_id = ? ORDER BY c.id FOR UPDATE OF c",
        (org.springframework.jdbc.core.RowCallbackHandler) rs -> lockedStatus.put(rs.getLong(1), rs.getString(2)), fromStaff);
    List<Long> ids = List.copyOf(lockedStatus.keySet());
    lockedStatus.forEach(app.crm.customer.api.CustomerLocks::registerHeld);
    Integer active = jdbc.queryForObject("SELECT COUNT(*) FROM staff WHERE id=? AND status='ACTIVE'", Integer.class, toStaff);
    if (active == null || active == 0) throw new BizException(400, "STAFF_NOT_ACTIVE", "接手人不存在或已离职");
    // 整次交接同一个生效时刻（和批量改销售同一口径，AC-12-56）；客户行都锁着，条件更新兜底
    EffectiveTime.Stamp stamp = effective.forReview(); // 生效时刻（10.5），同批量改销售
    LocalDateTime now = stamp.crmAtUtc();
    int moved = 0;
    for (Long cid : ids) {
      if (sales.newSegmentIf(cid, fromStaff, toStaff, "HANDOVER", stamp)) moved++;
    }
    // B5-9（R-12-11、AC-12-03）：IB 的对接销售一起换成接手人；之前的业绩留在原销售（业绩事件按事件时刻的段记，交接不改已写的事件）
    int ibs = liaisons.handover(fromStaff, toStaff);
    jdbc.update("INSERT INTO customer_handover (from_staff, to_staff, customer_cnt, reason, created_by, created_at) VALUES (?,?,?,?,?,?)",
        fromStaff, toStaff, moved, reason.strip(), ctx.staffId(), now);
    // B6-10（说明书 32 的 E-34、流程 ⑫-7：离职交接 → 接手人站内信，一次交接一条，写交过来几个客户、几个 IB）。什么都没交过来不发
    if (moved > 0 || ibs > 0) {
      String fromName = jdbc.queryForObject("SELECT name FROM staff WHERE id = ?", String.class, fromStaff);
      notices.add(toStaff, "CUSTOMER", "E-34", Map.of("from", fromName == null ? "" : fromName, "customers", String.valueOf(moved), "ibs", String.valueOf(ibs)),
          null, null, "E-34:handover:" + fromStaff + ":to:" + toStaff + ":at:" + now.toInstant(java.time.ZoneOffset.UTC).toEpochMilli());
    }
    audit.write(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "销售", "customer_handover", String.valueOf(toStaff), "离职交接",
        Map.of("fromStaff", fromStaff), Map.of("toStaff", toStaff, "customers", moved, "ibs", ibs), Map.of(), ctx.ip(), reason.strip(), true));
    return Map.of("customers", moved, "ibs", ibs, "fromStaff", fromStaff, "toStaff", toStaff);
  }
}
