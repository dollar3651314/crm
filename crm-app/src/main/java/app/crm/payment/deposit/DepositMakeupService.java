package app.crm.payment.deposit;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.AuditQuery;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import app.crm.funds.api.Wallets;
import app.crm.payment.topup.TopUpClient;
import app.crm.recon.api.ReconDiffs;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 第 6 批 B6-4 补单入账（ZJ-06；说明书 R-04-11、AC-04-01、AC-04-52；技术方案 5.8 方案 B、7.7；N12 ②）。
 *
 * <p>对账差异页 {@code TOPUP_MISSING} 那一行"补单入账（按实付金额）"：领取人（处理中、本人领取）点了以后，先在事务外向 TopUP 再查一次这个客户的到账，
 * 找到编号 = 差异关联号的那一笔（查不到 / TopUP 不通就不补，报错），然后一个事务：
 * <ol>
 *   <li>第一句锁客户行（和回调入账同一把锁、同一个顺序：客户行 → 入金单 → 钱包 → 流水 → 差异）；</li>
 *   <li>锁住以后按（链、交易哈希）看这笔有没有入过账（回调先到了、或者别人已补）——有就 409，不入第二次；</li>
 *   <li>和回调入账共用 {@link TopUpCallbackService#book}：建入金单（{@code provider_event_id = makeup:到账编号}，唯一键挡第二张）、
 *       {@code makeup = 1}（24 小时内这笔不能出金）、{@code credit} 实付到分（先还欠款）、首次入金、业绩入金事件按 TopUP 到账时刻、客户入账通知、
 *       一条已接受的回调记录（{@code callback_type = makeup}，之后迟到的回调按交易哈希找到它、记"已去重"）；</li>
 *   <li>审计；最后一句条件更新差异到已处理（{@link ReconDiffs#finishMakeup}），改不到就抛错，整个回滚。</li>
 * </ol>
 */
@Service
public class DepositMakeupService {
  static final String EVENT_PREFIX = "makeup:";

  private final JdbcTemplate jdbc;
  private final ReconDiffs diffs;
  private final Customers customers;
  private final Wallets wallets;
  private final FundTxService funds;
  private final TopUpClient topup;
  private final TopUpCallbackService callback;
  private final DocNoAllocator docNo;
  private final TransactionTemplate tx;
  private final Audit audit;
  private final java.time.Clock clock;

  public DepositMakeupService(JdbcTemplate jdbc, ReconDiffs diffs, Customers customers, Wallets wallets, FundTxService funds, TopUpClient topup,
      TopUpCallbackService callback, DocNoAllocator docNo, TransactionTemplate tx, Audit audit, java.time.Clock clock) {
    this.jdbc = jdbc;
    this.diffs = diffs;
    this.customers = customers;
    this.wallets = wallets;
    this.funds = funds;
    this.topup = topup;
    this.callback = callback;
    this.docNo = docNo;
    this.tx = tx;
    this.audit = audit;
    this.clock = clock;
  }

  public Map<String, Object> makeup(AdminContext ctx, long diffId) {
    // 先核数据范围，再做跟这条差异有关的检查（crm-batch-b#1：以前这里不核范围，只靠"领取时核过"；范围外的单号能按 409 探出存在，
    // 领取后范围变窄的领取人还能补单、去 TopUP 查）
    ReconDiffs.Diff d = diffs.findVisible(ctx, diffId, "POST /api/admin/recon/diffs/{id}/makeup");
    // B7-5：恢复后孤儿入金（备份后到账、恢复后库里没有）同样按实付补单入账（R-43-08；补单入账 24 小时内不能出金照旧）
    boolean orphan = ReconDiffs.RESTORE_ORPHAN_DEPOSIT.equals(d.type());
    if (!ReconDiffs.PARTY_TOPUP.equals(d.party()) || !(ReconDiffs.TOPUP_MISSING.equals(d.type()) || orphan) || d.customerId() == null) {
      throw new BizException(409, "DIFF_METHOD", "只有\"TopUP 有到账、crm 没有\"的差异能补单入账");
    }
    if (!ReconDiffs.PROCESSING.equals(d.status()) || d.claimedBy() == null || d.claimedBy() != ctx.staffId()) {
      throw new BizException(409, "DIFF_NOT_MINE", "先领取这条差异，且只能由领取人处理（别人领取的、已处理的都不行），请刷新");
    }
    long customerId = d.customerId();
    TopUpCallbackService.CustomerRow customer = callback.customerRow(customerId);
    // 事务外再向 TopUP 查一次（不在事务里等外部接口）：金额、链、交易哈希、到账时刻都以 TopUP 现在说的为准
    TopUpArrivalsService.Item item = null;
    String raw = null;
    JsonNode res = topup.deposits(customer.no());
    for (JsonNode n : res.path("items")) {
      if (d.refNo().equals(n.path("id").asString("").strip())) {
        item = TopUpArrivalsService.Item.of(n);
        raw = n.toString();
        break;
      }
    }
    if (item == null) throw new BizException(409, "MAKEUP_NOT_FOUND", "TopUP 现在查不到这笔到账（编号 " + d.refNo() + "），不能补单，请核实");
    BigDecimal paidRaw;
    BigDecimal fee;
    try {
      paidRaw = new BigDecimal(item.amountRaw());
      fee = item.feeRaw().isEmpty() ? BigDecimal.ZERO : new BigDecimal(item.feeRaw());
    } catch (NumberFormatException e) {
      throw new BizException(409, "MAKEUP_AMOUNT", "TopUP 返回的金额格式不对，不能补单");
    }
    BigDecimal paid = paidRaw.setScale(2, RoundingMode.HALF_UP);
    if (paid.signum() <= 0) throw new BizException(409, "MAKEUP_AMOUNT", "实付金额不大于 0，不能补单");
    final TopUpArrivalsService.Item it = item;
    final String itemRaw = raw;
    String eventId = EVENT_PREFIX + d.refNo();
    String no = docNo.next(FundTxType.DEPOSIT.docNoType(), ServerTime.serverDay(clock.instant()));
    Audit.Actor actor = Audit.Actor.staff(ctx.staffId(), ctx.name());
    NewFundTx cmd = NewFundTx.of(FundTxType.DEPOSIT).customer(customerId).amount(paid).provider("TOPUP", eventId)
        .paid(paidRaw.toPlainString(), paid, fee).source("MAKEUP").to(it.chain(), it.address()).makeup(true)
        .reason("对账差异补单（TopUP 到账编号 " + d.refNo() + "）").actor(actor).txNo(no);
    // 钱包在入账事务之前建好、每句单独提交（crm-wallet-odku-deadlock#1）：事务里 ODKU 撞上已有的钱包时，InnoDB 把这次插入的锁留在钱包主键的 supremum 上，
    // 两位客户同时入账，各自第二句 ODKU（COMMISSION）的插入意向锁互等 → 1213（INNODB STATUS 实测）。建钱包幂等；事务里不再建，
    // 钱包不在时 credit 锁钱包报 404 WALLET_NOT_FOUND（不悄悄再建）
    wallets.ensureBoth(customerId);
    try {
      FundTx fund = app.crm.customer.api.CustomerLocks.retrying(customer.parentIbId(), guess -> tx.execute(s -> {
        // #177 方向 B 复审 ②：第一步锁本人和上级 IB（首次入金要给上级发站内信），上级按锁住时读到的核对
        Long lockedParent = customers.lockWithParent(customerId, guess).customer().parentIbId();
        // #194 审查 🔴1：先插这条补单的占位回调记录、再加锁读回调记录（见 TopUpCallbackService.insertPending 的"单向等、不成环"）；
        // 已入账时抛错整个事务回滚，占位行跟着没了
        long callbackId = callback.insertPending(eventId, "makeup", customerId, customer.no(), it.chain(), it.address(), it.txid(), itemRaw,
            "对账差异 " + diffId + " 补单入账（" + ctx.name() + "）");
        Long prior = TopUpCallbackService.bookedFund(jdbc, customerId, it.chain(), it.txid());
        boolean ftdReversed = TopUpCallbackService.ftdReversedBefore(jdbc, customerId);
        // 规则 15（crm-rule15-legacy#1 PR②）：已入账就回滚出事务再读入金单号报错（事务里普通读会被当成锁钱包之前定了快照）
        if (prior != null) throw new AlreadyBooked(prior);
        FundTx f = callback.book(customer.withParent(lockedParent), cmd, paid, it.at(), it.at(), callbackId, null, ftdReversed);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", ReconDiffs.DONE);
        after.put("method", ReconDiffs.METHOD_MAKEUP);
        after.put("fundTxNo", f.txNo());
        after.put("amount", paid.toPlainString());
        after.put("amountRaw", paidRaw.toPlainString());
        audit.write(new Audit.Entry(actor, AuditQuery.FUNDS, "recon_diff", String.valueOf(diffId), "补单入账", Map.of("status", ReconDiffs.PROCESSING),
            after, Map.of("refNo", d.refNo(), "customerNo", customer.no()), ctx.ip(), "TopUP 有到账、crm 没有，按实付补单", true));
        // 最后一句：差异条件更新（任务书 -6：钱的事务里差异更新放最后）
        if (!diffs.finishMakeup(diffId, ctx.staffId(), f.id())) {
          throw new BizException(409, "DIFF_NOT_MINE", "这条差异刚被放回或处理了，补单没做，请刷新");
        }
        return f;
      }));
      return Map.of("id", diffId, "status", ReconDiffs.DONE, "fundTxId", fund.id(), "fundTxNo", fund.txNo(), "paidAmount", paid.toPlainString());
    } catch (AlreadyBooked e) {
      throw new BizException(409, "MAKEUP_DONE", "这笔到账已经入账（入金单 " + funds.byId(e.fundTxId).txNo() + "），不能再补");
    } catch (DuplicateKeyException e) {
      // 入金单唯一键 (provider, provider_event_id) 挡住的第二张：同一到账编号已经补过
      throw new BizException(409, "MAKEUP_DONE", "这笔到账已经补过单，不能再补");
    }
  }

  /** 补单事务里发现这笔到账已入账：带着那张入金单的 id 回滚出事务 */
  private static final class AlreadyBooked extends RuntimeException {
    private static final long serialVersionUID = 1L;
    final long fundTxId;

    AlreadyBooked(long fundTxId) {
      super(null, null, false, false);
      this.fundTxId = fundTxId;
    }
  }
}
