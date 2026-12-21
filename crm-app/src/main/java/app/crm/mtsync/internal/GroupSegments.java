package app.crm.mtsync.internal;

import app.crm.common.time.EffectiveTime;
import app.crm.mtsync.api.GroupCoverage;
import app.crm.mtsync.api.MtAlerts;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 组变更段的唯一写入口（第 5 批 B5-5，B183；技术方案 3.11、4.5，说明书 38 的 F12、34 的 T-5 / T-13）。
 *
 * <p>口径：<b>所有账号都按成交时刻所在的组变更段算</b>（算佣不再看 {@code mt_account.group_name} 快照）。所以每个账号都要有段：
 * <ul>
 *   <li>第一段不设起点（开户、第一次同步建档、V41 回填）：{@link #ensure}；</li>
 *   <li>同步发现改组：关旧段、开新段，生效时刻 = 发现时刻（{@link EffectiveTime#forGroupChange()}，落在夏令时结束那一小时推到 09:00:00）：{@link #reconcileAll}。</li>
 * </ul>
 * 每轮同步提交以后比一遍"快照里的组"和"还没结束的那一段的组"，不一样就写段（每个账号一个短事务：生效时刻从取到提交不超过 30 秒）。
 * 这样同步事务里比对出的改组、本方操作认掉的改组、上一轮写段失败的，下一轮都补得上。
 *
 * <p>"只一段"：一个账号同时只许有一段没结束的段（{@code account_group_log.open_login} 唯一键）。关旧段是按主键的条件更新
 * （{@code … WHERE id = ? AND effective_to_mt5_utc IS NULL}），两个事务同时关同一段，后到的等先到的提交后改 0 行、什么都不写；
 * 开第一段撞唯一键 = 别人已经开了。不用"按登录号的空结果加锁"（会加间隙锁、两边再插入互等死锁）。
 *
 * <p>本类用到 {@link EffectiveTime}，不自己取时间（同 B152 {@code EffectiveTimeOnlyTest} 的规矩）。
 */
@Component
public class GroupSegments {
  private static final Logger log = LoggerFactory.getLogger(GroupSegments.class);

  private final JdbcTemplate jdbc;
  private final EffectiveTime effective;
  private final MtAlerts alerts;
  private final GroupCoverage coverage;
  private final TransactionTemplate tx;

  GroupSegments(JdbcTemplate jdbc, EffectiveTime effective, MtAlerts alerts, GroupCoverage coverage, PlatformTransactionManager txm) {
    this.jdbc = jdbc;
    this.effective = effective;
    this.alerts = alerts;
    this.coverage = coverage;
    this.tx = new TransactionTemplate(txm);
    this.tx.setTimeout((int) EffectiveTime.MAX_HOLD.toSeconds());
  }

  /** 一次写段的结果 */
  enum Outcome { NONE, FIRST, REGROUPED }

  /**
   * 比一遍全部账号：快照里的组 ≠ 还没结束那一段的组（或者一段都没有）→ 写段。每个账号一个事务；一个账号失败不影响别的，下一轮再补。
   * 返回改了组的账号数。
   */
  int reconcileAll() {
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT a.login, a.group_name FROM mt_account a LEFT JOIN account_group_log g ON g.open_login = a.login"
        + " WHERE a.group_name IS NOT NULL AND a.group_name <> '' AND (g.id IS NULL OR g.new_group <> a.group_name) ORDER BY a.login");
    int regrouped = 0;
    for (Map<String, Object> r : rows) {
      long login = ((Number) r.get("login")).longValue();
      String group = (String) r.get("group_name");
      try {
        Outcome o = tx.execute(s -> ensure(login, group));
        if (o == Outcome.REGROUPED) regrouped++;
      } catch (RuntimeException e) {
        log.warn("账号 {} 写组变更段失败（下一轮同步再补）：{}", login, e.getMessage());
      }
    }
    return regrouped;
  }

  /**
   * 在调用方的事务里让账号 login 现在这一段的组 = group：一段都没有 → 开第一段（不设起点）；还没结束那一段的组不一样 → 关旧段、开新段（发现时刻起）。
   * 新组没配返佣 → 提醒"客户被移进没配返佣的组"（AC-08-52、AC-15-08）。
   */
  Outcome ensure(long login, String group) {
    if (group == null || group.isBlank()) return Outcome.NONE;
    // 普通读：只用来决定走哪条路；真正改动靠下面按主键的条件更新、唯一键兜底，读到旧的也不会写错
    List<Map<String, Object>> open = jdbc.queryForList("SELECT id, new_group FROM account_group_log WHERE open_login = ?", login);
    if (open.isEmpty()) {
      Integer any = jdbc.queryForObject("SELECT COUNT(*) FROM account_group_log WHERE login = ?", Integer.class, login);
      if (any != null && any > 0) {
        // 有段、但都结束了（正常不会出现）：不猜从哪儿接上，记一条错误，算佣这个账号会按"跳过·数据不完整"提醒
        log.error("账号 {} 的组变更段都已结束、没有当前段，不自动补", login);
        return Outcome.NONE;
      }
      try {
        jdbc.update("INSERT INTO account_group_log (login, old_group, new_group, effective_from_mt5_utc, effective_to_mt5_utc) VALUES (?, NULL, ?, NULL, NULL)", login, group);
        return Outcome.FIRST;
      } catch (DuplicateKeyException e) {
        return Outcome.NONE; // 别人刚开了（只一段）
      }
    }
    long id = ((Number) open.get(0).get("id")).longValue();
    String old = (String) open.get(0).get("new_group");
    if (group.equals(old)) return Outcome.NONE;
    EffectiveTime.Stamp e = effective.forGroupChange();
    if (jdbc.update("UPDATE account_group_log SET effective_to_mt5_utc = ? WHERE id = ? AND effective_to_mt5_utc IS NULL", e.mt5Utc(), id) == 0) {
      return Outcome.NONE; // 别人先关了这一段、也开了新段（只一段）
    }
    jdbc.update("INSERT INTO account_group_log (login, old_group, new_group, effective_from_mt5_utc, effective_to_mt5_utc, discovered_at_utc) VALUES (?, ?, ?, ?, NULL, ?)",
        login, old, group, e.mt5Utc(), e.crmAtUtc());
    log.info("账号 {} 改组：{} → {}，新段自 {}（UTC）起", login, old, group, e.mt5Utc());
    if (!coverage.configured(group)) {
      alerts.raise(new MtAlerts.Alert(MtAlerts.Level.MEDIUM, "NORULE", "MOVED:" + login + ":" + group, "客户被移进没配返佣的组：" + group,
          "Account moved into a group without rebate rules: " + group,
          "账号 " + login + " 从 " + old + " 改到 " + group + "（自 " + e.server() + " 服务器时间起，GMT+" + e.offset() + "）。方案里没有这个组，之后的成交链上每人写 0.00"
              + "「未配返佣」明细；请到返佣方案配好这个组。",
          "Account " + login + " moved from " + old + " to " + group + " (from " + e.server() + " server time, GMT+" + e.offset()
              + "). No plan has this group, so later trades get 0.00 \"no rebate rule\" items for everyone on the chain. Configure the group in the rebate plans."));
    }
    return Outcome.REGROUPED;
  }
}
