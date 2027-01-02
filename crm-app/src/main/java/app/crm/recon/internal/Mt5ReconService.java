package app.crm.recon.internal;

import app.crm.alert.api.AlertCategory;
import app.crm.alert.api.AlertRecipients;
import app.crm.common.docno.DocNo;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import app.crm.recon.api.ReconDiffs;
import app.crm.recon.api.ReconDiffs.NewDiff;
import app.crm.recon.api.ReconOps;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link ReconOps} 的实现：crm ↔ MT5 逐笔对 D 日（技术方案 7.3）。
 *
 * <ol>
 *   <li><b>闸</b>：{@code settle_run} 的整天补拉完成标记在、最后一页不满（= 拉完了）、{@code refill_seen} 都是 V47 之后记的（带类型、金额、备注）——
 *       不满足就批次记失败、抛出（链停在 ③、发高级提醒），不拿半截数据比（不出假差异）。</li>
 *   <li><b>余额类成交</b>（{@code refill_seen} D 日 action ≥ 2，crm 有这个账号的）：备注认 CRM#单号 → 对 {@code fund_tx}
 *       （不受日期限制）：不是 CRM# / 单号不是 crm 划转类 / 账号对不上 → {@code MT5_NON_CRM_BALANCE}；单不是完成 → {@code CRM_NOT_DONE}；
 *       金额按到分比不一致（同一单号这一天几笔合计）→ {@code AMOUNT_MISMATCH}；同一单号所有日子合起来多于 1 笔（这一天 2 笔，或别的日子的成交副本里还有）
 *       也记 {@code AMOUNT_MISMATCH}，说明里写每一笔的成交号和跨日合计（crm-fund-dup-detect#1）；否则一致。</li>
 *   <li><b>crm 完成的划转类单</b>（D 日 UTC 区间里变成完成的：{@code updated_at} 落在 D 日，任务书"只判 D 日有成交或 D 日变终态的单"）：
 *       上一步见过的跳过；D 日补拉里没有 → 到别的日子的成交副本按"同账号、余额类、备注 CRM#单号"找（建单前 1 小时到完成后 1 天，跨日成交）：
 *       找到算一致，找不到 → {@code MT5_MISSING}。</li>
 *   <li><b>交易成交</b>（{@code deal_copy} D 日 action 0 / 1）：补拉里没有 → {@code DEAL_MISSING}（MT5 删了，F17）；成交量不一样 →
 *       {@code VOLUME_MISMATCH}（副本不改）。有佣金明细的按拿过钱的 IB 拆（Q3 默认 A：{@code ref_no = deal:IB}、客户 = 这个 IB），没有的整笔一条。</li>
 *   <li><b>crm 没有的账号</b>（{@code refill_seen} D 日登录号不在 {@code mt_account}）→ 每个账号一条 {@code UNKNOWN_LOGIN}（F19、R-08-07；
 *       没处理完之前跨日也只一条，靠 {@code open_login} 唯一键）。</li>
 * </ol>
 * 差异全部经 {@link ReconDiffs#record}（upsert）；批次 {@code recon_batch} 记一致数、差异数；有差异且这个批次还没发过 → 提醒邮箱"对账差异"类发一封
 * （条件更新 {@code mailed_utc IS NULL} 更新到 1 行才发，和发件箱同一事务）。首页待办由 {@link ReconTodoSource} 数没处理的差异。
 */
@Service
class Mt5ReconService implements ReconOps {
  private static final Logger log = LoggerFactory.getLogger(Mt5ReconService.class);
  private static final String PARTY = ReconDiffs.PARTY_MT5;
  /** 改 MT5 余额的 crm 资金单类型（钱包→MT5 +、MT5→钱包 −、互转子单第 1 段 −、第 2 段 +），备注都是 CRM#单号 */
  private static final Set<String> MT5_TYPES = Set.of("WALLET_TO_MT5", "MT5_TO_WALLET", "TRANSFER_CHILD");
  /** 邮件里最多列几条（其余到差异页看） */
  private static final int MAIL_LINES = 20;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final ReconDiffs diffs;
  private final TemplateMailer mailer;
  private final AlertRecipients recipients;
  private final app.crm.payment.api.TopUpArrivals topup;
  private final app.crm.funds.api.WithdrawalPayoutRecon payouts;
  private final app.crm.funds.api.TransferRecon transfers;

  Mt5ReconService(JdbcTemplate jdbc, PlatformTransactionManager txm, Clock clock, ReconDiffs diffs, TemplateMailer mailer, AlertRecipients recipients,
      app.crm.payment.api.TopUpArrivals topup, app.crm.funds.api.WithdrawalPayoutRecon payouts, app.crm.funds.api.TransferRecon transfers) {
    this.transfers = transfers;
    this.payouts = payouts;
    this.topup = topup;
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txm);
    this.clock = clock;
    this.diffs = diffs;
    this.mailer = mailer;
    this.recipients = recipients;
  }

  @Override
  public Batch runMt5(LocalDate day) {
    app.crm.funds.api.TransferRecon.Day[] t = {null};
    String[] gateFailed = {null};
    Batch b;
    try {
      b = runBatch(day, PARTY, () -> {
        try {
          gate(day);
        } catch (IllegalStateException e) {
          gateFailed[0] = e.getMessage();
          throw e;
        }
        // B6-6：闸过了（条件 ①）才判标失败的钱包 → MT5 单；放在逐笔比之前——当天查到改判完成的单，下面比的时候就是完成单，不出假的"crm 没完成"
        t[0] = transfers.reconcile(day);
        Run run = compare(day);
        run.total = run.covered;
        return run;
      });
    } catch (RuntimeException e) {
      if (gateFailed[0] != null) gateAlert(day, gateFailed[0]);
      throw e;
    }
    if (t[0] != null && t[0].kept() > 0) transferAlert(day, t[0]);
    return b;
  }

  /** B6-6 条件 ① 没满足（闸没过）：还有标失败的划转单在等判 → 高级提醒"这些单继续冻结"（收件人同 {@link #transferAlert}）；没有在等的不发 */
  private void gateAlert(LocalDate day, String why) {
    try {
      int n = transfers.waiting(day);
      if (n == 0) return;
      List<String> to = new ArrayList<>(recipients.emailsOf(AlertCategory.MT5));
      to.addAll(mailer.securityAlertEmails());
      tx.executeWithoutResult(s -> mailer.alertList(TemplateKey.NIGHTLY_ALERT, to, MailVars.of()
          .put("what", "MT5 对账的闸没过，标失败的划转单 " + n + " 张继续冻结", "MT5 reconciliation gate not passed; " + n + " failed transfer(s) stay frozen")
          .put("detail", "闸没过，标失败的划转单 " + n + " 张继续冻结，下一天再判：" + why, "Gate not passed; " + n + " failed transfer(s) stay frozen until the next run: " + why)
          .put("day", day.toString()).put("step", "3")));
    } catch (RuntimeException e) {
      log.error("划转对账（闸没过）提醒没发出去：{} {}", day, e.toString(), e);
    }
  }

  /** B6-6：标失败的划转单这次没判成（查 MT5 出错、金额对不上）→ 继续冻结、高级提醒（"MT5 异常"类 + 安全提醒邮箱，同夜间链提醒），下一天再判 */
  private void transferAlert(LocalDate day, app.crm.funds.api.TransferRecon.Day t) {
    StringBuilder zh = new StringBuilder();
    StringBuilder en = new StringBuilder();
    for (app.crm.funds.api.TransferRecon.Judged j : t.judged()) {
      if (!"KEPT".equals(j.outcome())) continue;
      zh.append("- ").append(j.txNo()).append("：").append(j.why()).append('\n');
      en.append("- ").append(j.txNo()).append(": ").append(j.why()).append('\n');
    }
    try {
      List<String> to = new ArrayList<>(recipients.emailsOf(AlertCategory.MT5));
      to.addAll(mailer.securityAlertEmails());
      tx.executeWithoutResult(s -> mailer.alertList(TemplateKey.NIGHTLY_ALERT, to, MailVars.of()
          .put("what", "标失败的划转单 " + t.kept() + " 张这次没判成，继续冻结", t.kept() + " failed transfer(s) could not be judged and stay frozen")
          .put("detail", zh.toString().strip(), en.toString().strip()).put("day", day.toString()).put("step", "3")));
    } catch (RuntimeException e) {
      log.error("划转对账提醒没发出去：{} {}", day, e.toString(), e);
    }
  }

  /**
   * 第 6 批 B6-4 crm ↔ TopUP 入金对 D 日（R-13-03、13.7、AC-13-03、AC-13-57）：TopUP 那边 D 日到了什么由 {@link app.crm.payment.api.TopUpArrivals} 逐客户查
   * （查失败的客户不判，覆盖 = 查成功 / 全部）；crm 没入账 → {@link ReconDiffs#TOPUP_MISSING}（和补漏扫描同一个唯一键：到账日、到账编号，两边不重复）；
   * 入了但取到分不等 → {@link ReconDiffs#TOPUP_AMOUNT_MISMATCH}；实付按 HALF_UP 取到分再比（入账就是这么取的），不比原文。
   */
  @Override
  public Batch runTopUpDeposits(LocalDate day) {
    return runBatch(day, ReconDiffs.PARTY_TOPUP, () -> {
      app.crm.payment.api.TopUpArrivals.Day got = topup.arrivals(day);
      Run run = new Run();
      run.covered = got.customersOk();
      run.total = got.customersTotal();
      for (app.crm.payment.api.TopUpArrivals.Arrival a : got.arrivals()) {
        BigDecimal party;
        try {
          party = new BigDecimal(a.amountRaw()).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
          party = null;
        }
        if (a.fundTxId() == null) {
          run.found.add(new NewDiff(day, ReconDiffs.PARTY_TOPUP, ReconDiffs.TOPUP_MISSING, a.depositId(), a.customerId(), null, null, party,
              a.amountRaw(), "TopUP 有到账、crm 没有入金单（入金对账；链 " + a.chain() + "，交易 " + a.txid() + "）"));
        } else if (party == null || a.bookedAmount() == null || party.compareTo(a.bookedAmount()) != 0) {
          run.found.add(new NewDiff(day, ReconDiffs.PARTY_TOPUP, ReconDiffs.TOPUP_AMOUNT_MISMATCH, a.depositId(), a.customerId(), a.fundTxId(),
              a.bookedAmount(), party, a.amountRaw(), "TopUP 实付 " + a.amountRaw() + "，crm 入账 " + a.bookedAmount()));
        } else {
          run.matched++;
        }
      }
      if (!got.failedCustomers().isEmpty()) {
        log.warn("TopUP 入金对账 {}：{} 个客户查失败没判（覆盖 {} / {}）", day, got.failedCustomers().size(), run.covered, run.total);
      }
      return run;
    });
  }

  /**
   * 第 6 批 B6-5 出金付款状态对 D 日（R-13-03、R-13-07、AC-13-55）：逐笔查和记差异都在 funds（先锁出金单再记，和退回钱包串行），这里只汇总成批次
   * {@code (D, TOPUP_PAYOUT)}；覆盖 = 查成功判过的单 / 应判的单（TG-1 没上线、没有付款编号的不判，任务书 -6 Q6 A）。
   */
  @Override
  public Batch runTopUpPayouts(LocalDate day) {
    return runBatch(day, ReconOps.PARTY_TOPUP_PAYOUT, () -> {
      app.crm.funds.api.WithdrawalPayoutRecon.Day got = payouts.reconcile(day);
      Run run = new Run();
      run.recorded = true;
      run.covered = got.checked();
      run.total = got.candidates();
      run.matched = got.matched();
      for (app.crm.funds.api.WithdrawalPayoutRecon.Found f : got.found()) {
        run.found.add(new NewDiff(day, ReconDiffs.PARTY_TOPUP, f.type(), f.txNo(), f.customerId(), null, null, null, null, null));
        if (f.fresh()) run.fresh++;
      }
      return run;
    });
  }

  /** 一个批次：upsert 成对账中 → 比 → 记差异 → 批次完成（一致、差异、覆盖）→ 有差异且没发过发一封；出错批次记失败再抛出 */
  private Batch runBatch(LocalDate day, String party, java.util.function.Supplier<Run> compare) {
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("INSERT INTO recon_batch (server_day, party, status, started_utc) VALUES (?, ?, 'RUNNING', ?) AS n"
        + " ON DUPLICATE KEY UPDATE status = 'RUNNING', attempt = recon_batch.attempt + 1, started_utc = n.started_utc, ended_utc = NULL, error = NULL",
        Date.valueOf(day), party, now);
    try {
      Run run = compare.get();
      int fresh = run.fresh;
      if (!run.recorded) for (NewDiff d : run.found) if (diffs.record(d)) fresh++;
      jdbc.update("UPDATE recon_batch SET status = 'DONE', match_count = ?, diff_count = ?, coverage_done = ?, coverage_total = ?, ended_utc = ?"
          + " WHERE server_day = ? AND party = ?", run.matched, run.found.size(), run.covered, run.total, ClockConfig.utc(clock), Date.valueOf(day), party);
      boolean mailed = !run.found.isEmpty() && mail(day, party, run);
      return new Batch(day, party, run.matched, run.found.size(), fresh, run.covered, run.total, mailed);
    } catch (RuntimeException e) {
      String why = String.valueOf(e.getMessage());
      jdbc.update("UPDATE recon_batch SET status = 'FAILED', error = ?, ended_utc = ? WHERE server_day = ? AND party = ?",
          why.length() > 500 ? why.substring(0, 500) : why, ClockConfig.utc(clock), Date.valueOf(day), party);
      throw e;
    }
  }

  /** 整天补拉的完成标记对得上才比（任务书"只在补拉完成标记对得上之后比"） */
  private void gate(LocalDate day) {
    List<Map<String, Object>> run = jdbc.queryForList("SELECT refill_done_utc, refill_last_partial FROM settle_run WHERE server_day = ?", Date.valueOf(day));
    if (run.isEmpty() || run.get(0).get("refill_done_utc") == null) {
      throw new IllegalStateException(day + " 整天补拉还没完成（没有完成标记），不对账");
    }
    Object partial = run.get(0).get("refill_last_partial");
    if (partial == null || !(Boolean.TRUE.equals(partial) || (partial instanceof Number n && n.intValue() == 1))) {
      throw new IllegalStateException(day + " 整天补拉的最后一页不是不满（没拉完），不对账");
    }
    Integer legacy = jdbc.queryForObject("SELECT COUNT(*) FROM refill_seen WHERE server_day = ? AND action IS NULL", Integer.class, Date.valueOf(day));
    if (legacy != null && legacy > 0) {
      throw new IllegalStateException(day + " 的整天补拉记录是 V47 之前记的（没有类型、金额、备注 " + legacy + " 笔），这一天不对 MT5"
          + "（还没日结的，第 1 步会重拉；已经日结的进待统一修复清单）");
    }
  }

  private static final class Run {
    final List<NewDiff> found = new ArrayList<>();
    int matched;
    int covered;
    int total;
    /** 差异已经由调用方记好（B6-5 出金：锁出金单后记），这里只汇总，不再 record */
    boolean recorded;
    int fresh;
  }

  private Run compare(LocalDate day) {
    Run run = new Run();
    Date d = Date.valueOf(day);
    Integer covered = jdbc.queryForObject("SELECT COUNT(*) FROM refill_seen WHERE server_day = ?", Integer.class, d);
    run.covered = covered == null ? 0 : covered;
    Set<String> seenTx = balance(day, run);
    crmSide(day, run, seenTx);
    trades(day, run);
    unknownLogins(day, run);
    return run;
  }

  // ------------------------------------------------------------------ 余额类成交 → crm 单

  private record BalanceDeal(long deal, long login, String profitRaw, String comment) {}

  /** 返回这一天在 MT5 见到的 crm 单号（下一步跳过） */
  private Set<String> balance(LocalDate day, Run run) {
    List<BalanceDeal> deals = jdbc.query("SELECT s.deal, s.login, s.profit_raw, s.comment FROM refill_seen s WHERE s.server_day = ? AND s.action >= 2"
        + " AND EXISTS (SELECT 1 FROM mt_account a WHERE a.login = s.login) ORDER BY s.deal",
        (rs, i) -> new BalanceDeal(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4)), Date.valueOf(day));
    Map<String, List<BalanceDeal>> byTx = new TreeMap<>();
    for (BalanceDeal b : deals) {
      String no = DocNo.fromMt5Comment(b.comment());
      if (no == null) {
        run.found.add(diff(day, ReconDiffs.MT5_NON_CRM_BALANCE, String.valueOf(b.deal()), customerOf(b.login()), null, null, amount(b.profitRaw()), b.profitRaw(),
            "MT5 余额类成交 " + b.deal() + "（账号 " + b.login() + "）备注不是 CRM#单号：" + b.comment(), b.login()));
        continue;
      }
      byTx.computeIfAbsent(no, k -> new ArrayList<>()).add(b);
    }
    for (Map.Entry<String, List<BalanceDeal>> e : byTx.entrySet()) {
      String no = e.getKey();
      List<BalanceDeal> list = e.getValue();
      BalanceDeal first = list.get(0);
      List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, type, status, customer_id, login, amount, leg FROM fund_tx WHERE tx_no = ?", no);
      Map<String, Object> f = rows.isEmpty() ? null : rows.get(0);
      if (f == null || !MT5_TYPES.contains((String) f.get("type")) || f.get("login") == null || ((Number) f.get("login")).longValue() != first.login()) {
        String why = f == null ? "crm 没有这张单" : !MT5_TYPES.contains((String) f.get("type")) ? "这张单不是钱包↔MT5 / 互转（" + f.get("type") + "）"
            : "这张单的账号是 " + f.get("login") + "，成交的账号是 " + first.login();
        for (BalanceDeal b : list) {
          // B7-5 ②：恢复后比对已经把这笔记成孤儿成交（RESTORE_ORPHAN_DEAL，扣回 / 补加在那边走）的不再记一条，免得两边各处理一次
          if (f == null && orphanDealRecorded(day, b.deal())) continue;
          run.found.add(diff(day, ReconDiffs.MT5_NON_CRM_BALANCE, String.valueOf(b.deal()), customerOf(b.login()), f == null ? null : id(f), null, amount(b.profitRaw()),
              b.profitRaw(), "MT5 余额类成交 " + b.deal() + "（账号 " + b.login() + "）备注 CRM#" + no + "，但" + why, b.login()));
        }
        continue;
      }
      long txId = id(f);
      Long customer = f.get("customer_id") == null ? null : ((Number) f.get("customer_id")).longValue();
      BigDecimal crm = (BigDecimal) f.get("amount");
      int sign = sign((String) f.get("type"), f.get("leg") == null ? null : ((Number) f.get("leg")).intValue());
      BigDecimal party = BigDecimal.ZERO;
      StringBuilder raws = new StringBuilder();
      boolean parsable = true;
      for (BalanceDeal b : list) {
        BigDecimal p = exact(b.profitRaw());
        if (p == null) parsable = false;
        else party = party.add(p);
        if (!raws.isEmpty()) raws.append(" + ");
        raws.append(b.profitRaw());
      }
      // 对方金额按 crm 的方向换成正数（MT5→钱包、互转第 1 段在 MT5 是负的），按到分比（R-13-03）
      BigDecimal partyCrmSign = parsable ? party.multiply(BigDecimal.valueOf(sign)).setScale(2, RoundingMode.HALF_UP) : null;
      String rawText = raws.length() > 64 ? raws.substring(0, 64) : raws.toString();
      String status = (String) f.get("status");
      // #114 审查 🔴2：同一张单在 MT5 别的服务器日也有成交（执行了两次、各落一天）→ 每天单看都对得上，要到成交副本里查同账号同备注的别的成交。
      // crm-fund-dup-detect#1 口径：一张 crm 单在 MT5 只该有 1 笔余额类成交——所有日子合起来（这一天 refill_seen + 别的日子 deal_copy）多于 1 笔就记差异，
      // 不管合计等不等于 crm 金额；差异的说明里写出每一笔的成交号（这一天的和别的日子的）和跨日合计。不是完成的单（"MT5 有、crm 没完成"）也写出别的日子那几笔
      List<Map<String, Object>> others = jdbc.queryForList("SELECT deal, server_day, raw_json->>'$.Profit' AS profit FROM deal_copy WHERE login = ? AND action >= 2"
          + " AND server_day <> ? AND raw_json->>'$.Comment' = ? ORDER BY deal LIMIT 5", first.login(), Date.valueOf(day), DocNo.mt5Comment(no));
      String elsewhere = others.isEmpty() ? "" : "（MT5 别的日子还有同一单号的成交：" + others.stream().map(o -> o.get("deal") + "@" + o.get("server_day"))
          .collect(java.util.stream.Collectors.joining("、")) + "）" + crossDayTotal(parsable ? party : null, others, sign);
      if (!"DONE".equals(status)) {
        run.found.add(diff(day, ReconDiffs.CRM_NOT_DONE, no, customer, txId, crm, partyCrmSign, rawText,
            "MT5 有 CRM#" + no + " 的成交（" + deals(list) + "），crm 这张单是 " + status + "，不是完成" + elsewhere, first.login()));
        continue;
      }
      if (partyCrmSign == null || crm == null || crm.setScale(2, RoundingMode.HALF_UP).compareTo(partyCrmSign) != 0 || list.size() > 1 || !others.isEmpty()) {
        String today = list.size() > 1 ? "（MT5 这一天有 " + list.size() + " 笔：" + deals(list) + "）"
            : !others.isEmpty() ? "（MT5 这一天 1 笔：" + deals(list) + "）" : "";
        run.found.add(diff(day, ReconDiffs.AMOUNT_MISMATCH, no, customer, txId, crm, partyCrmSign, rawText,
            "CRM#" + no + " crm " + (crm == null ? "没有金额" : crm.setScale(2, RoundingMode.HALF_UP).toPlainString()) + "，MT5 "
                + (partyCrmSign == null ? rawText : partyCrmSign.toPlainString()) + today + elsewhere,
            first.login()));
        continue;
      }
      run.matched++;
    }
    return byTx.keySet();
  }

  /** crm 单在 MT5 的方向：钱包→MT5、互转第 2 段加钱（+），MT5→钱包、互转第 1 段扣钱（−） */
  private static int sign(String type, Integer leg) {
    switch (type) {
      case "WALLET_TO_MT5":
        return 1;
      case "MT5_TO_WALLET":
        return -1;
      case "TRANSFER_CHILD":
        if (leg != null && leg == 1) return -1;
        if (leg != null && leg == 2) return 1;
        throw new IllegalStateException("互转子单段号不是 1 / 2：" + leg);
      default:
        throw new IllegalStateException("不是改 MT5 余额的资金单类型：" + type);
    }
  }

  // ------------------------------------------------------------------ crm 完成的单 → MT5

  private void crmSide(LocalDate day, Run run, Set<String> seenTx) {
    List<Map<String, Object>> done = jdbc.queryForList("SELECT id, tx_no, customer_id, login, amount, created_at, updated_at FROM fund_tx"
        + " WHERE type IN ('WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_CHILD') AND status = 'DONE' AND updated_at >= ? AND updated_at < ? ORDER BY tx_no",
        utc(ServerTime.dayStartUtc(day)), utc(ServerTime.dayEndUtc(day)));
    for (Map<String, Object> f : done) {
      String no = (String) f.get("tx_no");
      if (seenTx.contains(no)) continue;
      Long login = f.get("login") == null ? null : ((Number) f.get("login")).longValue();
      // 跨日：建单在前一天、MT5 成交落在前一天 / 后一天（成交副本里有）算一致
      Integer elsewhere = login == null ? 0 : jdbc.queryForObject("SELECT COUNT(*) FROM deal_copy WHERE login = ? AND action >= 2 AND server_day <> ?"
          + " AND time_utc >= ? AND time_utc <= ? AND raw_json->>'$.Comment' = ?", Integer.class, login, Date.valueOf(day),
          ((LocalDateTime) f.get("created_at")).minusHours(1), ((LocalDateTime) f.get("updated_at")).plusDays(1), DocNo.mt5Comment(no));
      if (elsewhere != null && elsewhere > 0) {
        run.matched++;
        continue;
      }
      BigDecimal crm = (BigDecimal) f.get("amount");
      run.found.add(diff(day, ReconDiffs.MT5_MISSING, no, f.get("customer_id") == null ? null : ((Number) f.get("customer_id")).longValue(), id(f), crm, null, null,
          "crm 单 " + no + " 已完成（" + (crm == null ? "-" : crm.toPlainString()) + "），MT5 没有 CRM#" + no + " 的成交；钱包不自动变", login));
    }
  }

  // ------------------------------------------------------------------ 交易成交

  private void trades(LocalDate day, Run run) {
    Date d = Date.valueOf(day);
    List<Map<String, Object>> missing = jdbc.queryForList("SELECT c.deal, c.login, c.volume_raw FROM deal_copy c WHERE c.server_day = ? AND c.action IN (0, 1)"
        + " AND NOT EXISTS (SELECT 1 FROM refill_seen s WHERE s.server_day = c.server_day AND s.deal = c.deal) ORDER BY c.deal", d);
    for (Map<String, Object> m : missing) {
      long deal = ((Number) m.get("deal")).longValue();
      long login = ((Number) m.get("login")).longValue();
      perIb(day, run, ReconDiffs.DEAL_MISSING, deal, login, ((Number) m.get("volume_raw")).longValue(), null,
          "成交 " + deal + "（账号 " + login + "）crm 有，整天补拉没有（MT5 删了）");
    }
    List<Map<String, Object>> changed = jdbc.queryForList("SELECT c.deal, c.login, c.volume_raw, s.volume_raw AS party_volume FROM deal_copy c"
        + " JOIN refill_seen s ON s.server_day = c.server_day AND s.deal = c.deal WHERE c.server_day = ? AND c.action IN (0, 1) AND s.volume_raw <> c.volume_raw ORDER BY c.deal", d);
    for (Map<String, Object> m : changed) {
      long deal = ((Number) m.get("deal")).longValue();
      long login = ((Number) m.get("login")).longValue();
      long crmVol = ((Number) m.get("volume_raw")).longValue();
      long partyVol = ((Number) m.get("party_volume")).longValue();
      perIb(day, run, ReconDiffs.VOLUME_MISMATCH, deal, login, crmVol, partyVol,
          "成交 " + deal + "（账号 " + login + "）成交量 crm " + crmVol + "，MT5 " + partyVol + "（副本不改）");
    }
    Integer same = jdbc.queryForObject("SELECT COUNT(*) FROM deal_copy c JOIN refill_seen s ON s.server_day = c.server_day AND s.deal = c.deal"
        + " WHERE c.server_day = ? AND c.action IN (0, 1) AND s.volume_raw = c.volume_raw", Integer.class, d);
    run.matched += same == null ? 0 : same;
  }

  /** Q3 默认 A：有佣金明细的每个拿过钱的 IB 一条（ref = deal:IB，客户 = 这个 IB，crm 金额 = 这个 IB 在这笔的佣金合计），没有的整笔一条 */
  private void perIb(LocalDate day, Run run, String type, long deal, long login, long crmVol, Long partyVol, String detail) {
    Map<Long, Object[]> ibs = new LinkedHashMap<>();
    jdbc.query("SELECT i.ib_id, n.customer_id, SUM(i.amount) FROM commission_item i JOIN ib_node n ON n.id = i.ib_id WHERE i.deal = ?"
        + " GROUP BY i.ib_id, n.customer_id HAVING SUM(i.amount) <> 0 ORDER BY i.ib_id",
        rs -> {
          ibs.put(rs.getLong(1), new Object[] {rs.getLong(2), rs.getBigDecimal(3)});
        }, deal);
    if (ibs.isEmpty()) {
      run.found.add(new NewDiff(day, PARTY, type, String.valueOf(deal), customerOf(login), null, null, null, null, detail, login, crmVol, partyVol));
      return;
    }
    for (Map.Entry<Long, Object[]> e : ibs.entrySet()) {
      BigDecimal paid = (BigDecimal) e.getValue()[1];
      run.found.add(new NewDiff(day, PARTY, type, deal + ":" + e.getKey(), (Long) e.getValue()[0], null, paid, null, null,
          detail + "；IB " + e.getKey() + " 这笔拿了 " + paid.toPlainString(), login, crmVol, partyVol, e.getKey()));
    }
  }

  // ------------------------------------------------------------------ crm 没有的账号

  private void unknownLogins(LocalDate day, Run run) {
    // #114 审查 🔴1：补拉的组掩码默认 *，不受管的组（demo\x 之类）的成交也在 refill_seen 里。只算账号同步在受管组里见过的号
    // （MtSyncService 只对"我方账号类型的组"里 crm 没有的号写 mt_change 的 RECON 行），不受管组的号不出差异（AC-08-60、任务书反例）
    List<Long> logins = jdbc.queryForList("SELECT DISTINCT s.login FROM refill_seen s WHERE s.server_day = ?"
        + " AND NOT EXISTS (SELECT 1 FROM mt_account a WHERE a.login = s.login)"
        + " AND EXISTS (SELECT 1 FROM mt_change m WHERE m.kind = 'ACCOUNT' AND m.source = 'RECON' AND m.login = s.login) ORDER BY s.login", Long.class, Date.valueOf(day));
    for (long login : logins) {
      run.found.add(diff(day, ReconDiffs.UNKNOWN_LOGIN, String.valueOf(login), null, null, null, null, null,
          "MT5 账号 " + login + " 在 crm 管的组里有成交，crm 没有这个账号（不出佣金明细、不自动建档）", login));
    }
  }

  // ------------------------------------------------------------------ 邮件

  /** 这个批次还没发过才发（重跑不重复发）；条件更新和发件箱同一事务，排不进发件箱就回滚、下次重跑再发 */
  private boolean mail(LocalDate day, String party, Run run) {
    // crm-a-batch#2（遗留资金 A 第 3 条 ②）："对账差异"一个收件人都没有时不标已发（以前照样写 mailed_utc，配上收件人后重跑也不再发）；
    // 页面保证每类至少 1 个，这里是兜底：记日志，配好收件人后重跑这一天再发
    List<String> to = recipients.emailsOf(AlertCategory.RECON);
    if (to.isEmpty()) {
      log.warn("对账差异邮件没发：提醒邮箱\"对账差异\"类没有收件人（{} {}，配好后重跑再发）", day, party);
      return false;
    }
    try {
      Boolean sent = tx.execute(s -> {
        if (jdbc.update("UPDATE recon_batch SET mailed_utc = ? WHERE server_day = ? AND party = ? AND mailed_utc IS NULL",
            ClockConfig.utc(clock), Date.valueOf(day), party) != 1) {
          return false;
        }
        Map<String, Integer> byType = new TreeMap<>();
        for (NewDiff d : run.found) byType.merge(d.type(), 1, Integer::sum);
        StringBuilder zh = new StringBuilder();
        StringBuilder en = new StringBuilder();
        byType.forEach((k, v) -> {
          zh.append(k).append("：").append(v).append(" 条\n");
          en.append(k).append(": ").append(v).append('\n');
        });
        int n = 0;
        for (NewDiff d : run.found) {
          if (n++ >= MAIL_LINES) {
            zh.append("……其余 ").append(run.found.size() - MAIL_LINES).append(" 条到差异页看\n");
            en.append("... ").append(run.found.size() - MAIL_LINES).append(" more on the differences page\n");
            break;
          }
          zh.append("- ").append(d.type()).append(" ").append(d.refNo()).append('\n');
          en.append("- ").append(d.type()).append(" ").append(d.refNo()).append('\n');
        }
        mailer.alertList(TemplateKey.RECON_DIFF, to, MailVars.of().put("day", day.toString()).put("party", party)
            .put("match", String.valueOf(run.matched)).put("diff", String.valueOf(run.found.size())).put("detail", zh.toString().strip(), en.toString().strip()));
        return true;
      });
      return Boolean.TRUE.equals(sent);
    } catch (RuntimeException e) {
      log.error("对账差异邮件没排进发件箱（下次重跑再发）：{} {}", day, e.toString(), e);
      return false;
    }
  }

  // ------------------------------------------------------------------ 小工具

  private NewDiff diff(LocalDate day, String type, String ref, Long customer, Long txId, BigDecimal crm, BigDecimal party, String raw, String detail, Long login) {
    return new NewDiff(day, PARTY, type, ref, customer, txId, crm, party, raw, detail, login, null, null);
  }

  /** 这一天这笔成交已经记成恢复后孤儿成交（按唯一键 uk_recon_diff 查，同一个 server_day） */
  private boolean orphanDealRecorded(LocalDate day, long deal) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE server_day = ? AND party = ? AND diff_type = ? AND ref_no = ?", Integer.class,
        Date.valueOf(day), PARTY, ReconDiffs.RESTORE_ORPHAN_DEAL, String.valueOf(deal));
    return n != null && n > 0;
  }

  private Long customerOf(long login) {
    List<Long> c = jdbc.queryForList("SELECT customer_id FROM mt_account WHERE login = ?", Long.class, login);
    return c.isEmpty() ? null : c.get(0);
  }

  private static long id(Map<String, Object> f) {
    return ((Number) f.get("id")).longValue();
  }

  /** MT5 金额原文 → 到分（R-13-03，四舍五入；记差异时用）；不是数返回 null */
  static BigDecimal amount(String raw) {
    BigDecimal v = exact(raw);
    return v == null ? null : v.setScale(2, RoundingMode.HALF_UP);
  }

  /** MT5 金额原文原样（比对时先合计、换方向，最后只取一次到分）；不是数返回 null */
  static BigDecimal exact(String raw) {
    if (raw == null || raw.isBlank()) return null;
    try {
      return new BigDecimal(raw.strip());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** 跨日合计（按 crm 的方向、到分）："，跨日合计 60.00"；有一笔不是数就不写 */
  private static String crossDayTotal(BigDecimal today, List<Map<String, Object>> others, int sign) {
    BigDecimal total = today;
    for (Map<String, Object> o : others) {
      BigDecimal p = exact(o.get("profit") == null ? null : String.valueOf(o.get("profit")));
      if (p == null || total == null) return "";
      total = total.add(p);
    }
    return total == null ? "" : "，跨日合计 " + total.multiply(BigDecimal.valueOf(sign)).setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private static String deals(List<BalanceDeal> list) {
    StringBuilder sb = new StringBuilder();
    for (BalanceDeal b : list) {
      if (!sb.isEmpty()) sb.append("、");
      sb.append(b.deal()).append(" ").append(b.profitRaw());
    }
    return sb.toString();
  }

  private static LocalDateTime utc(java.time.Instant t) {
    return LocalDateTime.ofInstant(t, java.time.ZoneOffset.UTC);
  }
}
