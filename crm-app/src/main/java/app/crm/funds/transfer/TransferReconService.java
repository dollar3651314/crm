package app.crm.funds.transfer;

import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.docno.DocNo;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundsHealth;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.TransferRecon;
import app.crm.funds.api.WalletOps;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.Templates;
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
  /**
   * 实时查的时间段终点最晚到建单后 31 天（#120 复审：原来超 31 天就不查、永远继续冻结且没有人工出口）：查 [建单 − 1 小时, min(现在, 建单 + 31 天)]。
   * 回包丢的那笔 MT5 只会在建单后很短时间内执行，不会漏查；时间段有上限，网关翻页翻得完。
   */
  static final long MAX_AFTER_CREATED_SECONDS = 31L * 24 * 3600;
  static final String UNFROZEN = "UNFROZEN";
  static final String DONE = "DONE";
  static final String KEPT = "KEPT";
  /** E-44（32 章）：标失败的钱包 → MT5 单日对账后解冻 */
  static final String E44 = "E-44";
  /** 要判的单：钱包 → MT5 标失败还冻着的，加上互转第二段标失败还冻着的（crm-transfer-child-manual#1；两处定义都在 FundsHealth） */
  static final String FAILED_FROZEN = "((" + FundsHealth.W2M_FAILED_FROZEN + ") OR (" + FundsHealth.CHILD2_FAILED_FROZEN + "))";

  private final JdbcTemplate jdbc;
  private final TransferService transfers;
  private final AccountTransferService accountTransfers;
  private final FundTxService funds;
  private final WalletOps wallets;
  private final MtGatewayClient gateway;
  private final Customers customers;
  private final Templates templates;
  private final Audit audit;
  private final Clock clock;
  private final TransactionTemplate tx;

  TransferReconService(JdbcTemplate jdbc, TransferService transfers, AccountTransferService accountTransfers, FundTxService funds, WalletOps wallets, MtGatewayClient gateway, Customers customers,
      Templates templates, Audit audit, Clock clock, PlatformTransactionManager txm) {
    this.jdbc = jdbc;
    this.transfers = transfers;
    this.accountTransfers = accountTransfers;
    this.funds = funds;
    this.wallets = wallets;
    this.gateway = gateway;
    this.customers = customers;
    this.templates = templates;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  @Override
  public Day reconcile(LocalDate day) {
    LocalDateTime dayEnd = LocalDateTime.ofInstant(ServerTime.dayEndUtc(day), ZoneOffset.UTC);
    List<Long> ids = jdbc.queryForList("SELECT id FROM fund_tx WHERE " + FAILED_FROZEN
        + " AND created_at < ? ORDER BY id", Long.class, Timestamp.valueOf(dayEnd));
    int unfrozen = 0;
    int done = 0;
    int kept = 0;
    List<Judged> judged = new ArrayList<>();
    for (long id : ids) {
      Judged j;
      try {
        j = judge(id);
      } catch (RuntimeException e) {
        // 复审 🟡2 升级必修：一张单出错不能拖垮整批（否则之后每晚都卡在这张）——这张记错误、继续冻结、算进提醒，其他单照常判
        log.error("划转对账：资金单 {} 处理出错，继续冻结，下一天再判：{}", id, e.toString(), e);
        j = failed(id, e);
      }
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

  @Override
  public int waiting(LocalDate day) {
    LocalDateTime dayEnd = LocalDateTime.ofInstant(ServerTime.dayEndUtc(day), ZoneOffset.UTC);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE " + FAILED_FROZEN
        + " AND created_at < ?", Integer.class, Timestamp.valueOf(dayEnd));
    return n == null ? 0 : n;
  }

  /** 处理出错的那张：尽量带上单号和客户（再读也出错就用 #id），结果算 KEPT */
  private Judged failed(long id, RuntimeException e) {
    String txNo = "#" + id;
    long customer = 0;
    try {
      FundTx f = funds.byId(id);
      if (f != null) {
        txNo = f.txNo();
        customer = f.customerId();
      }
    } catch (RuntimeException again) {
      log.warn("划转对账：资金单 {} 再读也出错：{}", id, again.toString());
    }
    return new Judged(txNo, customer, KEPT, "处理出错：" + e.getMessage());
  }

  /** 一张单：事务外查 MT5，事务里先锁单、锁后重读再动；别人已处理过（锁后看到不是还冻着的失败单）返回 null */
  private Judged judge(long id) {
    FundTx f = funds.byId(id);
    if (f == null || f.status() != FundTxStatus.FAILED) return null;
    List<Map<String, Object>> deals;
    java.time.Instant created = f.createdAt().toInstant(ZoneOffset.UTC);
    java.time.Instant from = created.minusSeconds(LOOKBACK_SECONDS);
    java.time.Instant cap = created.plusSeconds(MAX_AFTER_CREATED_SECONDS);
    java.time.Instant at = clock.instant();
    java.time.Instant to = at.isBefore(cap) ? at : cap;
    try {
      deals = gateway.findBalanceDeals(f.login(), DocNo.mt5Comment(f.txNo()), from, to);
    } catch (RuntimeException e) {
      log.warn("划转对账：{} 查 MT5 出错，继续冻结，下一天再判：{}", f.txNo(), e.toString());
      return new Judged(f.txNo(), f.customerId(), KEPT, "查 MT5 出错：" + e.getMessage());
    }
    boolean child = f.type() == app.crm.funds.api.FundTxType.TRANSFER_CHILD;
    // crm-fund-dup-detect#1：数全部；同单号两笔及以上 → 不改判完成、不解冻，继续冻结（日对账差异照出，人工处理）。
    // 互转第二段同样（crm-transfer-child-manual#2）：查到多笔直接回继续冻结，不调 reconcileSecond，免得改判完成、结算冻结后多出来的那笔看不见
    SameNoDeals scan = SameNoDeals.of(deals, d -> child ? AccountTransferService.matches(f, d) : TransferService.matches(f, d));
    if (scan.kind() == SameNoDeals.Kind.DUPLICATE) {
      log.warn("划转对账：{} 在 MT5 查到同单号 {} 笔（{}），继续冻结", f.txNo(), scan.balance().size(), scan.describe());
      transfers.alertDuplicateKept(f, scan);
      return new Judged(f.txNo(), f.customerId(), KEPT, scan.reason());
    }
    Map<String, Object> match = scan.match();
    // 以前的口径照旧：查到同单号成交（包括不是余额类的）但没有对得上的 → 继续冻结
    if (match == null && !deals.isEmpty()) {
      log.warn("划转对账：{} 在 MT5 查到 {} 笔同单号成交但金额对不上，继续冻结", f.txNo(), deals.size());
      return new Judged(f.txNo(), f.customerId(), KEPT, "MT5 有同单号成交但金额对不上（" + deals.size() + " 笔）");
    }
    Object ticket = match == null ? null : match.get("ticket");
    if (child) {
      // 互转第二段：父单一起推进（查不到 → 解冻、部分完成；查到 → 改判完成、父单完成），在 AccountTransferService 里和 applySecond 同一锁顺序
      Boolean found = accountTransfers.reconcileSecond(id, f.customerId(), f.parentTxId(), ticket == null ? null : String.valueOf(ticket));
      if (found == null) return null;
      return found ? new Judged(f.txNo(), f.customerId(), DONE, "MT5 成交 " + ticket) : new Judged(f.txNo(), f.customerId(), UNFROZEN, "MT5 查不到");
    }
    // E-44 只发站内信（说明书 32-2），文字在模板表（V49 种子，后台可改）。规则 15（crm-rule15-legacy#1 PR②）：模板在事务外渲染——
    // 锁顺序检查把 if / else 两支按源码先后都算走到，事务里读模板会接到另一支的锁钱包前面；金额、账号建单后不变，用事务外读到的
    Templates.Notice returned = ticket == null ? templates.renderNotice(TemplateKey.CUST_TRANSFER_RETURNED,
        MailVars.of().put("amount", money(f.amount())).put("login", String.valueOf(f.login()))) : null;
    return tx.execute(s -> {
      // #177 方向 B：第一句锁客户行（后面写站内信、钱包流水，都带客户外键）；资金单的客户号建单后不变，用事务外读到的
      customers.lockForUpdate(f.customerId());
      // 再锁这张资金单（"资金单"层，不带 JOIN / 子查询）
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
        customers.addNotice(locked.customerId(), E44, returned.titleZh(), returned.titleEn(), returned.bodyZh(), returned.bodyEn());
        return new Judged(locked.txNo(), locked.customerId(), UNFROZEN, "MT5 查不到");
      } else {
        wallets.settleFrozen(locked.customerId(), "MAIN", locked.amount(), locked.id());
        funds.rejudgeTransferDone(id, system, "日对账在 MT5 查到这笔（成交 " + ticket + "），改判完成");
        jdbc.update("UPDATE fund_tx SET mt5_deal = ?, updated_at = ? WHERE id = ?", String.valueOf(ticket), now, id);
        customers.addNotice(locked.customerId(), "E-16", "划转完成", "Transfer completed",
            "已从钱包划转 " + money(locked.amount()) + " 到交易账号 " + locked.login() + "（对账确认 MT5 已到账）。",
            "Transferred " + money(locked.amount()) + " from your wallet to trading account " + locked.login() + " (confirmed by reconciliation).");
        return new Judged(locked.txNo(), locked.customerId(), DONE, "MT5 成交 " + ticket);
      }
    });
  }

  private static String money(BigDecimal v) {
    return v == null ? "0.00" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }
}
