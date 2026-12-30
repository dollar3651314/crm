package app.crm.approval.api;

import app.crm.common.time.ServerTime;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 单人审批的补偿提醒（第 6 批 B6-10；技术方案 98 的 N13，说明书 32 的 E-46、E-47，AC-32-09）。只提醒、不拦；收件人只来自
 * {@code SECURITY_ALERT_EMAILS}（{@link TemplateMailer#alert}，后台改不了）。和审批同一个事务（普通 {@code @EventListener}，同 E-39 的理由）：
 * 审批回滚，提醒跟着回滚；提交了，提醒一定在发件箱里。
 * <ul>
 *   <li>E-46：出金、调账、提佣通过，单笔金额 ≥ 单笔门槛（默认 5,000.00：4,999.99 不发、5,000.00 发；后台系统参数可改）；TG-1 上线前人工核对后退回的出金也算（{@link #refunded}）。</li>
 *   <li>E-47：同一审批人一个服务器日里通过的这三类金额累计，跨过 20,000、40,000……每档一次（每档默认 20,000，后台系统参数可改；当天中途改了每档，已提醒到第几档按新的每档重算，见项目索引第 9 节）。累计在 {@code approval_day_total}：
 *       {@code INSERT … ON DUPLICATE KEY UPDATE} 先拿这一行的锁再累加，同一审批人同时通过的两张一个接一个算；已提醒到第几档用条件更新只往上走，
 *       同一档不会发两次。一张单一次跨过两档（例如 0 → 45,000）只发一封、写跨过的最高档。</li>
 * </ul>
 */
@Component
public class LargeAmountAlerts {
  private final JdbcTemplate jdbc;
  private final TemplateMailer mailer;
  private final Clock clock;
  /** E-46 单笔门槛、E-47 每档：crm-proto-gap#1 第 4 项起在后台"系统参数"改（默认 5,000.00 / 20,000，每次取当次值） */
  private final app.crm.common.param.SystemParams params;

  public LargeAmountAlerts(JdbcTemplate jdbc, TemplateMailer mailer, Clock clock, app.crm.common.param.SystemParams params) {
    this.jdbc = jdbc;
    this.mailer = mailer;
    this.clock = clock;
    this.params = params;
  }

  @EventListener
  void on(ApprovalFinished e) {
    if (!Approval.APPROVED.equals(e.result()) || e.amount() == null || e.reviewerId() == null) return;
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("ApprovalFinished 要在审批的事务里发出（提醒和审批结果同一个事务）");
    }
    BigDecimal amount = e.amount().abs().setScale(2, RoundingMode.HALF_UP);
    String who = e.reviewerName() == null || e.reviewerName().isBlank() ? "?" : e.reviewerName();
    String money = amount.toPlainString();
    if (amount.compareTo(params.largeAmount()) >= 0) {
      mailer.alert(TemplateKey.N13_ALERT, MailVars.of()
          .put("what", "大额审批通过：" + e.typeNameZh() + " " + e.no() + " " + money + " USDT", "Large approval: " + e.typeNameEn() + " " + e.no() + " " + money + " USDT")
          .put("detail", "审批单 " + e.no() + "（" + e.typeNameZh() + "），金额 " + money + " USDT，审批人 " + who + "（员工号 " + e.reviewerId() + "）。",
              "Approval " + e.no() + " (" + e.typeNameEn() + "), amount " + money + " USDT, approved by " + who + " (staff ID " + e.reviewerId() + ")."));
    }
    dayTotal(e.reviewerId(), who, amount, e.no());
  }

  /**
   * E-46 的另一种：TG-1 上线前，财务人工核对 TopUP 后台后把付款状态不明的出金退回钱包（说明书 05 的 R-05-14、技术方案 98"退回时立即提醒"）。
   * 金额 ≥ 单笔门槛才发（说明书 32 的 E-46 写"单笔 ≥ 5,000 的……TG-1 前退回"）；不算进审批人的当天累计（不是审批）。调用方在退回的事务里调。
   */
  public void refunded(String txNo, BigDecimal amount, long staffId, String staffName) {
    BigDecimal a = amount.abs().setScale(2, RoundingMode.HALF_UP);
    if (a.compareTo(params.largeAmount()) < 0) return;
    String money = a.toPlainString();
    mailer.alert(TemplateKey.N13_ALERT, MailVars.of()
        .put("what", "付款状态不明、人工核对 TopUP 后退回出金：" + txNo + " " + money + " USDT", "Withdrawal with unknown payout status refunded after a manual TopUP check: " + txNo + " " + money + " USDT")
        .put("detail", "出金单 " + txNo + "，金额 " + money + " USDT 已退回客户钱包，操作人 " + staffName + "（员工号 " + staffId + "）。",
            "Withdrawal " + txNo + ", " + money + " USDT returned to the customer's wallet by " + staffName + " (staff ID " + staffId + ")."));
  }

  private void dayTotal(long reviewerId, String who, BigDecimal amount, String no) {
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    LocalDate day = ServerTime.serverDay(clock.instant());
    jdbc.update("INSERT INTO approval_day_total (reviewer_id, server_day, total, alerted_tier, updated_at) VALUES (?,?,?,0,?)"
        + " ON DUPLICATE KEY UPDATE total = total + VALUES(total), updated_at = VALUES(updated_at)", reviewerId, day, amount, now);
    BigDecimal total = jdbc.queryForObject("SELECT total FROM approval_day_total WHERE reviewer_id = ? AND server_day = ?", BigDecimal.class, reviewerId, day);
    BigDecimal tierSize = params.largeTier();
    int tier = total.divideToIntegralValue(tierSize).intValueExact();
    if (tier < 1) return;
    // 只往上走：已经提醒过这一档（或更高）就是 0 行
    if (jdbc.update("UPDATE approval_day_total SET alerted_tier = ? WHERE reviewer_id = ? AND server_day = ? AND alerted_tier < ?", tier, reviewerId, day, tier) != 1) {
      return;
    }
    // 金额带千分位（20,000、20,100.00），合计固定两位小数（说明书 32 的 TZ-4）
    String line = String.format(java.util.Locale.ROOT, "%,d", tierSize.multiply(BigDecimal.valueOf(tier)).setScale(0, RoundingMode.UNNECESSARY).longValueExact());
    String sum = String.format(java.util.Locale.ROOT, "%,.2f", total.setScale(2, RoundingMode.HALF_UP));
    mailer.alert(TemplateKey.N13_ALERT, MailVars.of()
        .put("what", "审批人当天累计通过金额跨过 " + line + " USDT：" + who + "（员工号 " + reviewerId + "）", "Approver's total for the day passed " + line + " USDT: " + who + " (staff ID " + reviewerId + ")")
        .put("detail", "审批人 " + who + "（员工号 " + reviewerId + "）服务器日 " + day + " 通过的出金、调账、提佣合计 " + sum + " USDT（最近一张 " + no + "）。",
            "Approver " + who + " (staff ID " + reviewerId + ") approved withdrawals, adjustments and commission withdrawals totalling " + sum + " USDT on server day "
                + day + " (latest: " + no + ")."));
  }

}
