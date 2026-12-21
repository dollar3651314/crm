package app.crm.funds.transfer;

import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.docno.DocNo;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.TransferRecon;
import app.crm.funds.api.WalletOps;
import app.crm.mtsync.api.MtGatewayClient;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** {@link TransferRecon} 的实现（规矩见接口）。 */
@Service
class TransferReconService implements TransferRecon {
  private static final Logger log = LoggerFactory.getLogger(TransferReconService.class);
  /** 实时查 MT5 的时间段从建单前 1 小时起（任务书 -4 B6-6 条件 ②） */
  static final long LOOKBACK_SECONDS = 3600;
  static final String UNFROZEN = "UNFROZEN";
  static final String DONE = "DONE";
  static final String KEPT = "KEPT";
  /** E-44（32 章）：标失败的钱包 → MT5 单日对账后解冻 */
  static final String E44 = "E-44";

  private final JdbcTemplate jdbc;
  private final TransferService transfers;
  private final FundTxService funds;
  private final WalletOps wallets;
  private final MtGatewayClient gateway;
  private final Customers customers;
  private final Audit audit;
  private final Clock clock;
  private final TransactionTemplate tx;

  TransferReconService(JdbcTemplate jdbc, TransferService transfers, FundTxService funds, WalletOps wallets, MtGatewayClient gateway, Customers customers,
      Audit audit, Clock clock, PlatformTransactionManager txm) {
    this.jdbc = jdbc;
    this.transfers = transfers;
    this.funds = funds;
    this.wallets = wallets;
    this.gateway = gateway;
    this.customers = customers;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  @Override
  public Day reconcile(LocalDate day) {
    LocalDateTime dayEnd = LocalDateTime.ofInstant(ServerTime.dayEndUtc(day), ZoneOffset.UTC);
    List<Long> ids = jdbc.queryForList("SELECT id FROM fund_tx WHERE type = 'WALLET_TO_MT5' AND status = 'FAILED' AND unfrozen_at_utc IS NULL"
        + " AND created_at < ? ORDER BY id", Long.class, Timestamp.valueOf(dayEnd));
    int unfrozen = 0;
    int done = 0;
    int kept = 0;
    List<Judged> judged = new ArrayList<>();
    for (long id : ids) {
      Judged j = judge(id);
      if (j == null) continue;
      judged.add(j);
      switch (j.outcome()) {
        case UNFROZEN -> unfrozen++;
        case DONE -> done++;
        case KEPT -> kept++;
        default -> throw new IllegalStateException("没有这种结果：" + j.outcome());
      }
    }
    return new Day(ids.size(), unfrozen, done, kept, judged);
  }

  /** 一张单：事务外查 MT5，事务里先锁单、锁后重读再动；别人已处理过（锁后看到不是还冻着的失败单）返回 null */
  private Judged judge(long id) {
    FundTx f = funds.byId(id);
    if (f == null || f.status() != FundTxStatus.FAILED) return null;
    List<Map<String, Object>> deals;
    try {
      deals = gateway.findBalanceDeals(f.login(), DocNo.mt5Comment(f.txNo()), f.createdAt().toInstant(ZoneOffset.UTC).minusSeconds(LOOKBACK_SECONDS),
          clock.instant());
    } catch (RuntimeException e) {
      log.warn("划转对账：{} 查 MT5 出错，继续冻结，下一天再判：{}", f.txNo(), e.toString());
      return new Judged(f.txNo(), f.customerId(), KEPT, "查 MT5 出错：" + e.getMessage());
    }
    Map<String, Object> match = null;
    for (Map<String, Object> d : deals) {
      if (TransferService.matches(f, d)) {
        match = d;
        break;
      }
    }
    if (match == null && !deals.isEmpty()) {
      log.warn("划转对账：{} 在 MT5 查到 {} 笔同单号成交但金额对不上，继续冻结", f.txNo(), deals.size());
      return new Judged(f.txNo(), f.customerId(), KEPT, "MT5 有同单号成交但金额对不上（" + deals.size() + " 笔）");
    }
    Object ticket = match == null ? null : match.get("ticket");
    return tx.execute(s -> {
      // 第一句：锁这张资金单（"资金单"层，不带 JOIN / 子查询）
      FundTx locked = transfers.lock(id);
      if (locked == null || locked.status() != FundTxStatus.FAILED) return null;
      if (transfers.unfrozenAtLocked(id) != null) return null;
      LocalDateTime now = ClockConfig.utc(clock);
      Audit.Actor system = Audit.Actor.system();
      Map<String, Object> before = Map.of("status", locked.status().name(), "frozen", money(locked.amount()));
      if (ticket == null) {
        wallets.unfreeze(locked.customerId(), "MAIN", locked.amount(), locked.id());
        jdbc.update("UPDATE fund_tx SET unfrozen_at_utc = ?, updated_at = ? WHERE id = ? AND unfrozen_at_utc IS NULL", now, now, id);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", locked.status().name());
        after.put("unfrozen", money(locked.amount()));
        audit.write(new Audit.Entry(system, AuditQuery.FUNDS, "fund_tx", String.valueOf(id), "划转标失败日对账后解冻", before, after,
            Map.of("txNo", locked.txNo()), null, null, false));
        customers.addNotice(locked.customerId(), E44, "划转金额已退回可用", "Transfer amount returned",
            "划转到交易账号 " + locked.login() + " 的 " + money(locked.amount()) + " 经对账确认没有到账，已退回钱包可用余额。",
            money(locked.amount()) + " for trading account " + locked.login() + " was not received by MT5 (confirmed by reconciliation) and is available in your wallet again.");
        return new Judged(locked.txNo(), locked.customerId(), UNFROZEN, "MT5 查不到");
      }
      wallets.settleFrozen(locked.customerId(), "MAIN", locked.amount(), locked.id());
      funds.rejudgeTransferDone(id, system, "日对账在 MT5 查到这笔（成交 " + ticket + "），改判完成");
      jdbc.update("UPDATE fund_tx SET mt5_deal = ?, updated_at = ? WHERE id = ?", String.valueOf(ticket), now, id);
      customers.addNotice(locked.customerId(), "E-06", "划转完成", "Transfer completed",
          "已从钱包划转 " + money(locked.amount()) + " 到交易账号 " + locked.login() + "（对账确认 MT5 已到账）。",
          "Transferred " + money(locked.amount()) + " from your wallet to trading account " + locked.login() + " (confirmed by reconciliation).");
      return new Judged(locked.txNo(), locked.customerId(), DONE, "MT5 成交 " + ticket);
    });
  }

  private static String money(BigDecimal v) {
    return v == null ? "0.00" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }
}
