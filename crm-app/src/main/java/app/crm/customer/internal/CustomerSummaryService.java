package app.crm.customer.internal;

import app.crm.admin.api.AdminContext;
import app.crm.common.metrics.DisplayMetrics;
import app.crm.common.time.ServerTime;
import app.crm.risk.api.Restrictions;
import app.crm.tradeacct.api.LiveFunds;
import java.math.BigDecimal;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 客户档案的三项新展示（界面改版 PR2，《改版需求说明-后端展示项》第 2 节）：累计出金、MT5 净值、风险与限制。
 * 单独一个接口（{@code GET /api/admin/customers/{id}/summary}），MT5 慢或取不到不拖累档案本身，卡片各自显示"—"。
 * 权限和范围同档案：KH-01、只看得到自己数据范围里的客户（别人的 404，记越权审计），调用方先核 {@link CustomerProfileService#checkVisible}。
 *
 * <ul>
 *   <li>累计出金：这个客户从注册起所有 {@code WITHDRAW + DONE} 的金额合计（同日报出金口径，不含待审批、驳回、撤回、退回），
 *       走索引 {@code idx_fund_tx_customer_type_status (customer_id, type, status, id)}；</li>
 *   <li>MT5 净值（要 KH-15，同档案"交易账号"块；没有就不回这一项）：正常状态的账号打开页面时从 MT5 取（{@link LiveFunds}，10 秒缓存），
 *       取到的相加；{@code missing} = 没取到的个数；一个都没取到 {@code equity} 为 null；没有账号 {@code count = 0}、equity "0.00"；</li>
 *   <li>风险与限制：生效中的限制（{@link Restrictions#activeOf}）+ 风险标记：欠款（钱包 debt 合计 &gt; 0）、出金审批中（WITHDRAW + PENDING 的张数和金额）。</li>
 * </ul>
 */
@Service
public class CustomerSummaryService {
  private static final DateTimeFormatter WALL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private final JdbcTemplate jdbc;
  private final LiveFunds live;
  private final Restrictions restrictions;

  public CustomerSummaryService(JdbcTemplate jdbc, LiveFunds live, Restrictions restrictions) {
    this.jdbc = jdbc;
    this.live = live;
    this.restrictions = restrictions;
  }

  public Map<String, Object> summary(AdminContext ctx, long customerId) {
    Map<String, Object> m = new LinkedHashMap<>();
    BigDecimal wd = jdbc.queryForObject("SELECT COALESCE(SUM(f.amount), 0) FROM fund_tx f FORCE INDEX (idx_fund_tx_customer_type_status)"
        + " WHERE f.customer_id = ? AND f.type = 'WITHDRAW' AND f.status = 'DONE'", BigDecimal.class, customerId);
    m.put("withdrawTotal", DisplayMetrics.money(wd));
    if (ctx.has("KH-15")) m.put("mt5", mt5(customerId));
    List<Map<String, Object>> risks = new ArrayList<>();
    for (Restrictions.Active a : restrictions.activeOf(customerId)) {
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("kind", "RESTRICTION");
      r.put("type", a.type());
      r.put("reason", a.reason());
      r.put("since", ServerTime.toWall(a.addedAtUtc().toInstant(ZoneOffset.UTC)).format(WALL));
      risks.add(r);
    }
    BigDecimal debt = jdbc.queryForObject("SELECT COALESCE(SUM(w.debt), 0) FROM wallet w WHERE w.customer_id = ?", BigDecimal.class, customerId);
    if (debt != null && debt.signum() > 0) {
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("kind", "DEBT");
      r.put("amount", DisplayMetrics.money(debt));
      risks.add(r);
    }
    Map<String, Object> pend = jdbc.queryForMap("SELECT COUNT(*) AS n, COALESCE(SUM(f.amount), 0) AS amt FROM fund_tx f FORCE INDEX (idx_fund_tx_customer_type_status)"
        + " WHERE f.customer_id = ? AND f.type = 'WITHDRAW' AND f.status = 'PENDING'", customerId);
    long n = ((Number) pend.get("n")).longValue();
    if (n > 0) {
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("kind", "WITHDRAW_PENDING");
      r.put("count", n);
      r.put("amount", DisplayMetrics.money(new BigDecimal(String.valueOf(pend.get("amt")))));
      risks.add(r);
    }
    m.put("risks", risks);
    return m;
  }

  private Map<String, Object> mt5(long customerId) {
    List<Long> logins = jdbc.queryForList("SELECT login FROM mt_account WHERE customer_id = ? AND status = 'ACTIVE' ORDER BY login", Long.class, customerId);
    List<LiveFunds.Funds> got = new ArrayList<>();
    for (long login : logins) got.add(live.funds(login));
    return equityOf(got);
  }

  /** 每个账号取到的实时资金（取不到是 null）→ 账号数、没取到几个、取到的净值合计（一个都没取到 null；没有账号 "0.00"） */
  static Map<String, Object> equityOf(List<LiveFunds.Funds> got) {
    BigDecimal sum = BigDecimal.ZERO;
    int missing = 0;
    for (LiveFunds.Funds f : got) {
      if (f == null || f.equity() == null) missing++;
      else sum = sum.add(f.equity());
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("count", got.size());
    m.put("missing", missing);
    m.put("equity", !got.isEmpty() && missing == got.size() ? null : DisplayMetrics.money(sum));
    return m;
  }
}
