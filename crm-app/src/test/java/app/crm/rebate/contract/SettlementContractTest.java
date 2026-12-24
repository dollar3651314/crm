package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.time.ServerTime;
import app.crm.rebate.api.CommissionCalcOps.Outcome;
import app.crm.rebate.api.SettlementOps;
import app.crm.rebate.api.SettlementOps.Settlement;
import app.crm.rebate.internal.SettlementQuery;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Date;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * 契约 F：日结与佣金入账（第 5 批 B5-3；技术方案 7.1）。造数沿用契约 E 的那一套（{@link CommissionCalcContractSupport}，原样不改）：
 * budi（上级 C）每笔 1.00 手 EURxx（产品组格）→ A 1.00 / B 3.00 / C 6.00。
 * 并发用例用闸门（不靠睡）：另一条连接拿着锁或测试钩子停在事务里，从 {@code performance_schema.data_locks} 看到对方确实在等锁再放开。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b53-settle"})
@ActiveProfiles("test")
@Import({CommissionCalcContractSupport.Config.class, SettlementContractTest.HookConfig.class})
// #145 收尾（主会话 12-24 授权改别人用例，只改收尾不改断言）：类结束把本类造的、能删的客户 / 员工 / 资金单删掉，只增表挡住的留下进名单
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class SettlementContractTest extends CommissionCalcContractSupport {
  @Autowired
  SettlementOps settle;
  @Autowired
  SettlementQuery query;
  @Autowired
  IbHook ibHook;
  @Autowired
  Environment env;

  static final class IbHook implements SettlementOps.AfterIbHook {
    volatile LongConsumer action = ib -> {};

    @Override
    public void afterIb(long ib) {
      action.accept(ib);
    }
  }

  @TestConfiguration
  static class HookConfig {
    @Bean
    IbHook settlementIbHook() {
      return new IbHook();
    }
  }

  LocalDate day;
  final ExecutorService pool = Executors.newFixedThreadPool(2);

  /**
   * 契约 E 的用例从 2027-01 起每个用例挪一天，库在本机会被重复用：日闸、日结单按服务器日只有一份，上一次跑留下的"已结"会让这次的同一天直接跳过补拉。
   * 所以本类整体再往后挪 3～42 年（每次 JVM 换一个，仍在 1～2 月、不碰夏令时；CI 每次是新库，挪不挪都一样）
   */
  static final int YEARS = 3 + (int) (SEQ.get() / 1000 % 40);

  @BeforeEach
  void setDay() {
    // 每个用例占 4 天（有的用例要结 D 和 D+1），免得别的用例结 D+1 时把这个用例的 D 关了闸
    now = BASE.atZone(ZoneOffset.UTC).plusYears(YEARS).toInstant().plus(Duration.ofDays(DAY.getAndAdd(4)));
    clock.set(now);
    fixture.cursorAt(now.minus(Duration.ofMinutes(30)));
    day = ServerTime.serverDay(now);
    ibHook.action = ib -> {};
    // 隔离（#95 审查第 1 条）：只清自己占的这几天（D−1～D+4）留下的日闸、补拉记录——本机测试库跨运行复用，上一次运行的 runDue 可能已经把这几天关了。
    // runDue 会补结所有早于今天还开着的日闸（不设窗口），所以断言一律只看自己的这几天
    clearDays(day.minusDays(1), day.plusDays(4));
  }

  /** 用迁移账号删 [from, to] 这几天的 day_gate / settle_run / refill_seen 和进这几天的明细（运行账号没有 DELETE；deal_copy 只追加，不删） */
  void clearDays(LocalDate from, LocalDate to) {
    try (Connection c = connect()) {
      for (String t : List.of("day_gate", "settle_run", "refill_seen", "commission_item")) {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + t + " WHERE " + ("commission_item".equals(t) ? "settle_day" : "server_day") + " BETWEEN ? AND ?")) {
          ps.setDate(1, Date.valueOf(from));
          ps.setDate(2, Date.valueOf(to));
          ps.executeUpdate();
        }
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  @AfterEach
  void stop() {
    ibHook.action = ib -> {};
    pool.shutdownNow();
  }

  /** 把时钟拨到服务器墙上时间 d h:m */
  void at(LocalDate d, int h, int m) {
    clock.set(ServerTime.toUtc(d.atTime(h, m), ServerTime.Pass.FIRST));
  }

  Instant wall(LocalDate d, int h, int m, int s) {
    return ServerTime.toUtc(d.atTime(h, m, s), ServerTime.Pass.FIRST);
  }

  /** 共同前置：budi 两笔 1.00 手 → C 12.00 / B 6.00 / A 2.00（待结算） */
  List<CommissionCalcMt5Fake.Deal> twoDeals() {
    var d1 = out(w.budi, now.minusSeconds(400), w.eur, 10_000);
    var d2 = out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    return List.of(d1, d2);
  }

  BigDecimal[] wallet(long customer) {
    List<Map<String, Object>> r = jdbc.queryForList("SELECT balance, frozen, debt FROM wallet WHERE customer_id = ? AND kind = 'COMMISSION'", customer);
    if (r.isEmpty()) return new BigDecimal[] {new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("0.00")};
    return new BigDecimal[] {(BigDecimal) r.get(0).get("balance"), (BigDecimal) r.get(0).get("frozen"), (BigDecimal) r.get(0).get("debt")};
  }

  int count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Integer.class, args);
  }

  int commissionIn(long customer) {
    return count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_IN'", customer);
  }

  int noticesE28(long customer) {
    return count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-28'", customer);
  }

  Settlement of(long ib) {
    return settle.of(ib, day).orElseThrow(() -> new AssertionError("IB " + ib + " 没有 " + day + " 的日结单"));
  }

  // ------------------------------------------------------------------ 主流程

  @Test
  @DisplayName("AC-11-01 主流程：00:19 不结；00:20 定时一轮 → C 12.00（2 笔 2.00 手）/ B 6.00 / A 2.00 各一张已入账，明细已结算，佣金钱包 +、一张佣金入账资金单、E-28；闸已结；补拉记了每个 deal 号")
  void mainPath() {
    var deals = twoDeals();
    // AC-11-57：日结前门户"待结算"12.00、佣金钱包 0.00；明细只有自己那一层
    assertThat(query.summary(w.cCust)).containsEntry("pending", "12.00").containsEntry("balance", "0.00");
    var mine = query.myItems(w.cCust, 10, null);
    assertThat(mine.items()).hasSize(2).allSatisfy(m -> assertThat(m).containsEntry("amount", "6.00").containsEntry("status", "PENDING"));

    at(day.plusDays(1), 0, 19);
    assertThat(settle.runDue()).anySatisfy(r -> assertThat(r).isEqualTo(new SettlementOps.Run(SettlementOps.Outcome.NOT_DUE, day, 0, 0)));
    assertThat(settle.of(w.c, day)).isEmpty();

    // 补结不设窗口：很久以前还开着的日闸（例如手动补拉一笔一年多前的成交时建的）定时照样结
    LocalDate ancient = day.minusDays(400);
    clearDays(ancient, ancient);
    jdbc.update("INSERT INTO day_gate (server_day, status) VALUES (?, 'OPEN')", Date.valueOf(ancient));
    at(day.plusDays(1), 0, 20);
    var runs = settle.runDue();
    assertThat(runs).anySatisfy(r -> {
      assertThat(r.serverDay()).isEqualTo(day);
      assertThat(r.outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    });
    assertThat(runs).anySatisfy(r -> assertThat(r).isEqualTo(new SettlementOps.Run(SettlementOps.Outcome.DONE, ancient, 0, 0)));
    assertThat(jdbc.queryForObject("SELECT status FROM day_gate WHERE server_day = ?", String.class, Date.valueOf(ancient))).isEqualTo("CLOSED");
    Settlement c = of(w.c);
    assertThat(c.status()).isEqualTo(SettlementOps.CREDITED);
    assertThat(c.amount()).isEqualByComparingTo("12.00");
    assertThat(c.dealCount()).isEqualTo(2);
    assertThat(c.itemCount()).isEqualTo(2);
    assertThat(c.volumeRaw()).isEqualTo(20_000);
    assertThat(c.fundTxId()).isNotNull();
    assertThat(of(w.b).amount()).isEqualByComparingTo("6.00");
    assertThat(of(w.a).amount()).isEqualByComparingTo("2.00");
    for (var d : deals) assertThat(ops.itemsOf(d.deal())).allSatisfy(i -> assertThat(i.status()).isEqualTo(SettlementOps.ITEM_SETTLED));

    // 钱：C 佣金钱包 +12.00，一张"佣金入账"资金单（建单即完成）、一条 CREDIT 流水挂着这张单
    assertThat(wallet(w.cCust)[0]).isEqualByComparingTo("12.00");
    assertThat(jdbc.queryForMap("SELECT type, status, amount, wallet_kind FROM fund_tx WHERE id = ?", c.fundTxId()))
        .containsEntry("type", "COMMISSION_IN").containsEntry("status", "DONE").containsEntry("wallet_kind", "COMMISSION");
    assertThat(count("SELECT COUNT(*) FROM wallet_ledger WHERE fund_tx_id = ? AND kind = 'CREDIT' AND delta = 12.00", c.fundTxId())).isEqualTo(1);
    // E-28：站内信 + 邮件
    assertThat(noticesE28(w.cCust)).isEqualTo(1);
    String email = jdbc.queryForObject("SELECT email FROM customer WHERE id = ?", String.class, w.cCust);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND subject LIKE '%12.00%'", email)).isEqualTo(1);
    // 闸、任务记录、补拉见到的成交
    assertThat(jdbc.queryForObject("SELECT status FROM day_gate WHERE server_day = ?", String.class, Date.valueOf(day))).isEqualTo("CLOSED");
    assertThat(jdbc.queryForObject("SELECT refill_done_utc IS NOT NULL AND done_utc IS NOT NULL FROM settle_run WHERE server_day = ?", Boolean.class, Date.valueOf(day))).isTrue();
    assertThat(jdbc.queryForList("SELECT deal FROM refill_seen WHERE server_day = ?", Long.class, Date.valueOf(day))).containsAll(deals.stream().map(d -> d.deal()).toList());
    // 预建了今天、明天的日闸
    assertThat(count("SELECT COUNT(*) FROM day_gate WHERE server_day IN (?, ?) AND status = 'OPEN'", Date.valueOf(day.plusDays(1)), Date.valueOf(day.plusDays(2)))).isEqualTo(2);

    // 门户：待结算 0、佣金钱包 12.00、可提 12.00（AC-11-57）
    assertThat(query.summary(w.cCust)).containsEntry("pending", "0.00").containsEntry("balance", "12.00").containsEntry("available", "12.00")
        .containsEntry("commissionFrozen", false);
    // 后台日结单列表
    var page = query.settlements(new SettlementQuery.Filter(day.toString(), day.toString(), customerNo(w.cCust), null), 10, null);
    assertThat(page.total()).isEqualTo(1);
    assertThat(page.items().get(0)).containsEntry("amount", "12.00").containsEntry("deals", 2).containsEntry("lots", "2.00").containsEntry("status", "CREDITED");
    assertThat((String) page.items().get(0).get("fundTxNo")).startsWith("COM-");
  }

  String customerNo(long customer) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, customer);
  }

  @Test
  @DisplayName("AC-11-51 重跑：再结一次同一天 → 日结单还是每人一张，C 佣金钱包仍是 +12.00 一次，资金单不变")
  void rerunDoesNotCreditTwice() {
    twoDeals();
    at(day.plusDays(1), 0, 20);
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    var again = settle.settle(day);
    assertThat(again.outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    assertThat(again.settled()).isZero();
    assertThat(count("SELECT COUNT(*) FROM settlement WHERE ib_id = ? AND server_day = ?", w.c, Date.valueOf(day))).isEqualTo(1);
    assertThat(wallet(w.cCust)[0]).isEqualByComparingTo("12.00");
    assertThat(commissionIn(w.cCust)).isEqualTo(1);
    assertThat(noticesE28(w.cCust)).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-11-56 / AC-32-08：只有 0.00 明细（未配返佣）→ 0.00 日结单、已入账，不建资金单、不写流水、不发 E-28")
  void zeroSettlement() {
    String gold = newSymbol("XA", "Metals\\Spot");
    out(w.budi, now.minusSeconds(300), gold, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    at(day.plusDays(1), 0, 20);
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    Settlement c = of(w.c);
    assertThat(c.amount()).isEqualByComparingTo("0.00");
    assertThat(c.status()).isEqualTo(SettlementOps.CREDITED);
    assertThat(c.fundTxId()).isNull();
    assertThat(commissionIn(w.cCust)).isZero();
    assertThat(count("SELECT COUNT(*) FROM wallet_ledger l JOIN wallet x ON x.id = l.wallet_id WHERE x.customer_id = ?", w.cCust)).isZero();
    assertThat(noticesE28(w.cCust)).isZero();
  }

  @Test
  @DisplayName("F18：C 这一刻佣金被冻结 → C 的日结单已冻结 12.00、不动钱、不发 E-28；B、A 照常入账；门户可提 0、已冻结日结单 12.00")
  void frozenAtSettlement() {
    twoDeals();
    freeze(w.cCust);
    at(day.plusDays(1), 0, 20);
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    Settlement c = of(w.c);
    assertThat(c.status()).isEqualTo(SettlementOps.FROZEN);
    assertThat(c.amount()).isEqualByComparingTo("12.00");
    assertThat(c.fundTxId()).isNull();
    assertThat(wallet(w.cCust)[0]).isEqualByComparingTo("0.00");
    assertThat(noticesE28(w.cCust)).isZero();
    assertThat(of(w.b).status()).isEqualTo(SettlementOps.CREDITED);
    assertThat(query.summary(w.cCust)).containsEntry("commissionFrozen", true).containsEntry("frozenSettlements", "12.00").containsEntry("available", "0.00");
  }

  void freeze(long customer) {
    jdbc.update("INSERT INTO restriction (customer_id, type, status, reason, added_by_type, added_by_name, added_at_utc, created_at, updated_at)"
        + " VALUES (?, 'COMMISSION_FREEZE', 'ACTIVE', '核查', 'STAFF', '风控', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", customer);
  }

  @Test
  @DisplayName("S-Q39：C 佣金钱包欠款 3.00 → 日结 12.00 先还欠款：欠款 0、余额 9.00，日结单记还了 3.00")
  void repaysDebtFirst() {
    twoDeals();
    jdbc.update("INSERT INTO wallet (customer_id, kind, balance, frozen, debt, version, created_at, updated_at) VALUES (?, 'COMMISSION', 0.00, 0.00, 3.00, 0, ?, ?)"
        + " ON DUPLICATE KEY UPDATE debt = 3.00", w.cCust, LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2026, 12, 1, 0, 0));
    at(day.plusDays(1), 0, 20);
    settle.settle(day);
    BigDecimal[] x = wallet(w.cCust);
    assertThat(x[0]).isEqualByComparingTo("9.00");
    assertThat(x[2]).isEqualByComparingTo("0.00");
    assertThat(jdbc.queryForObject("SELECT repaid FROM settlement WHERE id = ?", BigDecimal.class, of(w.c).id())).isEqualByComparingTo("3.00");
  }

  @Test
  @DisplayName("AC-38-13（F13）：23:59:59 和次日 00:00:00 两笔分别进相邻两天的日结单")
  void dayBoundary() {
    LocalDate next = day.plusDays(1);
    var late = out(w.budi, wall(day, 23, 59, 59), w.eur, 10_000);
    var early = out(w.budi, wall(next, 0, 0, 0), w.eur, 10_000);
    at(next, 0, 5);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    at(next, 0, 20);
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    assertThat(of(w.c).amount()).isEqualByComparingTo("6.00");
    assertThat(ops.itemsOf(late.deal())).allSatisfy(i -> assertThat(i.status()).isEqualTo(SettlementOps.ITEM_SETTLED));
    assertThat(ops.itemsOf(early.deal())).allSatisfy(i -> {
      assertThat(i.status()).isEqualTo("PENDING");
      assertThat(i.serverDay()).isEqualTo(next);
    });
    at(next.plusDays(1), 0, 20);
    settle.settle(next);
    assertThat(settle.of(w.c, next).orElseThrow().amount()).isEqualByComparingTo("6.00");
  }

  @Test
  @DisplayName("AC-11-63（7.1 第 8 步）：D 日结完后才补到一笔 D 日 23:50 的成交 → 进 D+1（发现那天）的日结单，D 的不变；结 D+1 时记 1 笔迟到成交、给有 FY-05 的员工 E-45")
  void lateDealGoesToDiscoveryDay() {
    long staffId = opsStaff();
    out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    ops.runRound();
    LocalDate next = day.plusDays(1);
    at(next, 0, 20);
    settle.settle(day);
    assertThat(of(w.c).amount()).isEqualByComparingTo("6.00");
    // D+1 15:00 模拟器才出现 D 23:50 的平仓（游标早过了，靠手动补拉入库；正常怎么补到见 PR 待统一修复）
    var late = out(w.budi, wall(day, 23, 50, 0), w.eur, 10_000);
    at(next, 15, 0);
    assertThat(ops.pull(wall(day, 23, 0, 0), wall(day, 23, 59, 59)).pulled()).isEqualTo(1);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(jdbc.queryForList("SELECT DISTINCT settle_day FROM commission_item WHERE deal = ?", LocalDate.class, late.deal())).containsExactly(next);
    assertThat(ops.itemsOf(late.deal())).allSatisfy(i -> assertThat(i.serverDay()).isEqualTo(day));
    assertThat(of(w.c).amount()).isEqualByComparingTo("6.00");
    at(next.plusDays(1), 0, 20);
    var r = settle.settle(next);
    assertThat(r.late()).isEqualTo(1);
    Settlement cNext = settle.of(w.c, next).orElseThrow();
    assertThat(cNext.amount()).isEqualByComparingTo("6.00");
    assertThat(cNext.lateDeals()).isEqualTo(1);
    assertThat(jdbc.queryForMap("SELECT JSON_UNQUOTE(JSON_EXTRACT(params_json, '$.count')) AS n, JSON_UNQUOTE(JSON_EXTRACT(params_json, '$.day')) AS d"
        + " FROM staff_notice WHERE recipient_staff_id = ? AND event_code = 'E-45'", staffId)).containsEntry("n", "1").containsEntry("d", next.toString());
  }

  // ------------------------------------------------------------------ 漏入账（#95 审查第 2 条）

  @Test
  @DisplayName("漏入账 ①：C 那个事务撞了别的唯一键（不是日结单已存在）→ C 没结成、明细留在待结算；B、A 照常入账；闸不关（CLOSING）、给 FY-05 发高级提醒 RB-STUCK；修好后下一轮结掉、闸关上")
  void otherDuplicateIsNotSettled() {
    long staffId = opsStaff();
    twoDeals();
    ibHook.action = ib -> {
      if (ib == w.c) throw new org.springframework.dao.DuplicateKeyException("模拟：撞了别的唯一键");
    };
    at(day.plusDays(1), 0, 20);
    var r = settle.settle(day);
    assertThat(r.outcome()).isEqualTo(SettlementOps.Outcome.UNSETTLED);
    assertThat(settle.of(w.c, day)).as("C 的事务回滚了：没有日结单").isEmpty();
    assertThat(count("SELECT COUNT(*) FROM commission_item WHERE ib_id = ? AND settle_day = ? AND status = 'PENDING'", w.c, Date.valueOf(day))).isEqualTo(2);
    assertThat(wallet(w.cCust)[0]).isEqualByComparingTo("0.00");
    assertThat(of(w.b).amount()).isEqualByComparingTo("6.00");
    assertThat(of(w.a).amount()).isEqualByComparingTo("2.00");
    assertThat(jdbc.queryForObject("SELECT status FROM day_gate WHERE server_day = ?", String.class, Date.valueOf(day))).isEqualTo("CLOSING");
    assertThat(jdbc.queryForMap("SELECT JSON_UNQUOTE(JSON_EXTRACT(params_json, '$.count')) AS n, JSON_UNQUOTE(JSON_EXTRACT(params_json, '$.day')) AS d"
        + " FROM staff_notice WHERE recipient_staff_id = ? AND event_code = 'RB-STUCK'", staffId)).containsEntry("n", "1").containsEntry("d", day.toString());
    // 每分钟重试不刷屏：同一天同一人只一条
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.UNSETTLED);
    assertThat(count("SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id = ? AND event_code = 'RB-STUCK'", staffId)).isEqualTo(1);
    // 修好（不再撞）→ 定时下一轮结掉 C、闸关上
    ibHook.action = ib -> {};
    at(day.plusDays(1), 0, 21);
    assertThat(settle.runDue()).anySatisfy(x -> assertThat(x).isEqualTo(new SettlementOps.Run(SettlementOps.Outcome.DONE, day, 1, 0)));
    assertThat(of(w.c).amount()).isEqualByComparingTo("12.00");
    assertThat(wallet(w.cCust)[0]).isEqualByComparingTo("12.00");
    assertThat(jdbc.queryForObject("SELECT status FROM day_gate WHERE server_day = ?", String.class, Date.valueOf(day))).isEqualTo("CLOSED");
  }

  @Test
  @DisplayName("漏入账 ②：明细里的 IB 不在 IB 树里 → 不算\"已结\"、闸不关（CLOSING）、发 RB-STUCK；别的 IB 照常入账")
  void unknownIbKeepsGateOpen() {
    long staffId = opsStaff();
    twoDeals();
    long ghost = 900_000_000L + next();
    try {
      ghostCase(staffId, ghost);
    } finally {
      // 别留一条永远结不掉的明细给后面用例的 runDue
      try (Connection c = connect(); PreparedStatement ps = c.prepareStatement("DELETE FROM commission_item WHERE ib_id = ?")) {
        ps.setLong(1, ghost);
        ps.executeUpdate();
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  void ghostCase(long staffId, long ghost) {
    jdbc.update("INSERT INTO commission_item (deal, ib_id, layer, login, volume_raw, rate_per_lot, amount, status, server_day, settle_day, time_utc)"
        + " VALUES (?, ?, 1, ?, 10000, 1.00, 1.00, 'PENDING', ?, ?, ?)", 990_000_000L + next(), ghost, w.budi, Date.valueOf(day), Date.valueOf(day),
        LocalDateTime.ofInstant(now.minusSeconds(200), ZoneOffset.UTC));
    at(day.plusDays(1), 0, 20);
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.UNSETTLED);
    assertThat(of(w.c).amount()).isEqualByComparingTo("12.00");
    assertThat(jdbc.queryForObject("SELECT status FROM day_gate WHERE server_day = ?", String.class, Date.valueOf(day))).isEqualTo("CLOSING");
    assertThat(count("SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id = ? AND event_code = 'RB-STUCK'", staffId)).isEqualTo(1);
  }

  /** 一位只有 FY-05 的在职员工 */
  long opsStaff() {
    String name = "b53ops" + next();
    jdbc.update("INSERT INTO role (name, data_scope, builtin, status, version, created_at) VALUES (?, 'ALL', 0, 'ACTIVE', 0, ?)", name, LocalDateTime.of(2026, 12, 1, 0, 0));
    long role = jdbc.queryForObject("SELECT id FROM role WHERE name = ?", Long.class, name);
    jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?, 'FY-05')", role);
    String email = name + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) VALUES (?, ?, ?, ?, 'ACTIVE', 'x', ?)", email, email, name, role,
        LocalDateTime.of(2026, 12, 1, 0, 0));
    return jdbc.queryForObject("SELECT id FROM staff WHERE email = ?", Long.class, email);
  }

  // ------------------------------------------------------------------ 夏令时（T-8、T-10）

  @Test
  @DisplayName("AC-34-02（T-10）：夏令时结束那天（11 月第一个星期日）25 小时，08:30 两遍都有成交 → 整天补拉拉回的 deal 号和模拟器当天的逐个比对差 0、都进当天日结")
  void dstEndDay25Hours() {
    LocalDate d = LocalDate.of(day.getYear(), 11, 1).with(TemporalAdjusters.firstInMonth(DayOfWeek.SUNDAY));
    clearDays(d.minusDays(1), d.plusDays(1));
    assertThat(Duration.between(ServerTime.dayStartUtc(d), ServerTime.dayEndUtc(d))).isEqualTo(Duration.ofHours(25));
    Instant first = ServerTime.toUtc(d.atTime(8, 30), ServerTime.Pass.FIRST);
    Instant second = ServerTime.toUtc(d.atTime(8, 30), ServerTime.Pass.SECOND);
    var all = List.of(out(w.budi, ServerTime.dayStartUtc(d), w.eur, 10_000), out(w.budi, first, w.eur, 10_000), out(w.budi, second, w.eur, 10_000),
        out(w.budi, ServerTime.dayEndUtc(d).minusSeconds(1), w.eur, 10_000));
    day = d;
    at(d.plusDays(1), 0, 20);
    assertThat(settle.settle(d).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    assertThat(jdbc.queryForList("SELECT deal FROM refill_seen WHERE server_day = ? ORDER BY deal", Long.class, Date.valueOf(d)))
        .containsExactlyElementsOf(all.stream().map(x -> x.deal()).sorted().toList());
    assertThat(jdbc.queryForObject("SELECT missing_deals FROM settle_run WHERE server_day = ?", Integer.class, Date.valueOf(d))).isEqualTo(4);
    assertThat(of(w.c).amount()).isEqualByComparingTo("24.00");
    assertThat(of(w.c).dealCount()).isEqualTo(4);
  }

  @Test
  @DisplayName("AC-34-04（T-8）：夏令时开始那天（3 月第二个星期日，例如 2027-03-14）服务器日 23 小时（UTC 前一天 22:00～当天 21:00），日结、日结单列表正常出")
  void dstStartDay23Hours() {
    assertThat(ServerTime.dayStartUtc(LocalDate.of(2027, 3, 14))).isEqualTo(Instant.parse("2027-03-13T22:00:00Z"));
    assertThat(ServerTime.dayEndUtc(LocalDate.of(2027, 3, 14))).isEqualTo(Instant.parse("2027-03-14T21:00:00Z"));
    LocalDate d = LocalDate.of(day.getYear(), 3, 1).with(TemporalAdjusters.dayOfWeekInMonth(2, DayOfWeek.SUNDAY));
    clearDays(d.minusDays(1), d.plusDays(1));
    assertThat(Duration.between(ServerTime.dayStartUtc(d), ServerTime.dayEndUtc(d))).isEqualTo(Duration.ofHours(23));
    out(w.budi, wall(d, 0, 30, 0), w.eur, 10_000);
    out(w.budi, wall(d, 23, 30, 0), w.eur, 10_000);
    day = d;
    at(d.plusDays(1), 0, 20);
    assertThat(settle.settle(d).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    assertThat(of(w.c).amount()).isEqualByComparingTo("12.00");
    assertThat(query.settlements(new SettlementQuery.Filter(d.toString(), d.toString(), customerNo(w.cCust), null), 10, null).total()).isEqualTo(1);
  }

  @Test
  @DisplayName("7.1 第 3 步：时钟告警暂停算佣跨过 00:20 → 不结（PAUSED_CLOCK）；恢复后下一轮自动结")
  void pausedClockThenResumes() {
    twoDeals();
    at(day.plusDays(1), 0, 20);
    clockSample(120_000);
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.PAUSED_CLOCK);
    assertThat(settle.of(w.c, day)).isEmpty();
    jdbc.update("DELETE FROM clock_sample");
    clockSample(0);
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    assertThat(of(w.c).amount()).isEqualByComparingTo("12.00");
  }

  // ------------------------------------------------------------------ 只能一个（真并发，闸门）

  @Test
  @DisplayName("契约 F ①：关闸和算佣同时——算佣事务拿着 D 日闸的共享锁没提交，关闸排在它后面等；放开后这笔进 D 的日结单、没有卡在待结算的明细")
  void closeWaitsForCalcInFlight() throws Exception {
    var d = out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    assertThat(ops.pull(now.minusSeconds(600), now).pulled()).isEqualTo(1);
    // 日闸行先建好：没有行时算佣插行的排他锁也会挡住关闸，测不出共享锁读
    jdbc.update("INSERT INTO day_gate (server_day, status) VALUES (?, 'OPEN') ON DUPLICATE KEY UPDATE server_day = server_day", Date.valueOf(day));
    at(day.plusDays(1), 0, 20);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    hook.action = x -> {
      entered.countDown();
      await(release);
    };
    Future<Boolean> calc = pool.submit(() -> ops.calcDeal(d.deal()));
    assertThat(entered.await(20, TimeUnit.SECONDS)).isTrue();
    hook.action = x -> {};
    Future<SettlementOps.Run> close = pool.submit(() -> settle.closeAndSettle(day));
    awaitWaiting("day_gate", close);
    release.countDown();
    assertThat(calc.get(30, TimeUnit.SECONDS)).isTrue();
    assertThat(close.get(30, TimeUnit.SECONDS).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    assertThat(ops.itemsOf(d.deal())).hasSize(3).allSatisfy(i -> assertThat(i.status()).isEqualTo(SettlementOps.ITEM_SETTLED));
    assertThat(of(w.c).amount()).isEqualByComparingTo("6.00");
  }

  @Test
  @DisplayName("契约 F ②：关闸之后才算到的 D 日成交进发现那天（settle_day = 写明细那一刻的服务器日），不进已关的 D")
  void calcAfterCloseGoesToDiscoveryDay() {
    var d = out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    ops.pull(now.minusSeconds(600), now);
    at(day.plusDays(1), 0, 20);
    settle.closeAndSettle(day);
    assertThat(ops.calcDeal(d.deal())).isTrue();
    assertThat(jdbc.queryForList("SELECT DISTINCT settle_day FROM commission_item WHERE deal = ?", LocalDate.class, d.deal())).containsExactly(day.plusDays(1));
    assertThat(settle.of(w.c, day)).isEmpty();
  }

  @Test
  @DisplayName("契约 F ③：定时和手动重跑同时——第一个停在 C 的事务里没提交，第二个排在后面；放开后每人一张、C 只入账一次")
  void twoRunsAtOnce() throws Exception {
    twoDeals();
    at(day.plusDays(1), 0, 20);
    assertThat(settle.refill(day).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ibHook.action = ib -> {
      if (ib == w.c && entered.getCount() > 0) {
        entered.countDown();
        await(release);
      }
    };
    Future<SettlementOps.Run> first = pool.submit(() -> settle.closeAndSettle(day));
    assertThat(entered.await(20, TimeUnit.SECONDS)).isTrue();
    Future<SettlementOps.Run> second = pool.submit(() -> settle.closeAndSettle(day));
    awaitWaiting(List.of("customer", "settlement"), second);
    release.countDown();
    assertThat(first.get(30, TimeUnit.SECONDS).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    assertThat(second.get(30, TimeUnit.SECONDS).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    assertThat(count("SELECT COUNT(*) FROM settlement WHERE ib_id = ? AND server_day = ?", w.c, Date.valueOf(day))).isEqualTo(1);
    assertThat(of(w.c).amount()).isEqualByComparingTo("12.00");
    assertThat(wallet(w.cCust)[0]).isEqualByComparingTo("12.00");
    assertThat(commissionIn(w.cCust)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM wallet_ledger l JOIN wallet x ON x.id = l.wallet_id WHERE x.customer_id = ? AND l.kind = 'CREDIT'", w.cCust)).isEqualTo(1);
  }

  @Test
  @DisplayName("契约 F ④：\"这一刻冻没冻\"——风控拿着 C 的客户行、正在加冻结佣金还没提交，日结 C 排在后面；提交后读到冻结 → 已冻结、不动钱")
  void freezeInFlightIsSeen() throws Exception {
    twoDeals();
    at(day.plusDays(1), 0, 20);
    assertThat(settle.refill(day).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    try (Connection risk = connect()) {
      risk.setAutoCommit(false);
      try (PreparedStatement ps = risk.prepareStatement("SELECT id FROM customer WHERE id = ? FOR UPDATE")) {
        ps.setLong(1, w.cCust);
        ps.executeQuery().close();
      }
      Future<SettlementOps.Run> run = pool.submit(() -> settle.closeAndSettle(day));
      awaitWaiting("customer", run);
      try (PreparedStatement ps = risk.prepareStatement("INSERT INTO restriction (customer_id, type, status, reason, added_by_type, added_by_name, added_at_utc,"
          + " created_at, updated_at) VALUES (?, 'COMMISSION_FREEZE', 'ACTIVE', '核查', 'STAFF', '风控', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))")) {
        ps.setLong(1, w.cCust);
        ps.executeUpdate();
      }
      risk.commit();
      assertThat(run.get(30, TimeUnit.SECONDS).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    }
    assertThat(of(w.c).status()).isEqualTo(SettlementOps.FROZEN);
    assertThat(wallet(w.cCust)[0]).isEqualByComparingTo("0.00");
    assertThat(of(w.b).status()).isEqualTo(SettlementOps.CREDITED);
  }

  @Test
  @DisplayName("规则 15 #14：日结汇总明细是加锁读（FOR SHARE），EXPLAIN 真实 SQL 走 idx_commission_item_ib_settle、不扫全表（settlement_id 没有索引，只按它筛会锁全表）")
  void settleSumUsesIbSettleIndex() throws Exception {
    twoDeals();
    at(day.plusDays(1), 0, 20);
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    Settlement c = of(w.c);
    // 取生产代码里的那一句（SettlementService 在 internal 包，契约测试不 import，反射读常量，免得这里抄一份走样）
    java.lang.reflect.Field f = Class.forName("app.crm.rebate.internal.SettlementService").getDeclaredField("SUM_SQL");
    f.setAccessible(true);
    String sql = (String) f.get(null);
    assertThat(sql).contains("FOR SHARE");
    List<java.util.Map<String, Object>> plan = jdbc.queryForList("EXPLAIN " + sql, w.c, Date.valueOf(day), SettlementOps.ITEM_SETTLED, c.id());
    assertThat(plan).hasSize(1);
    assertThat(plan.get(0).get("key")).as("走 (ib_id, settle_day, status) 索引：" + plan).isEqualTo("idx_commission_item_ib_settle");
    assertThat(plan.get(0).get("type")).as("不是全表扫描、也不是整个索引扫（#191 审查 🟡1）：" + plan).isIn("range", "ref");
    // 标明细已结那句 UPDATE 同样走 (ib_id, settle_day, status)，只锁这个 IB 这一天（#191 审查 🟡3）
    java.lang.reflect.Field u = Class.forName("app.crm.rebate.internal.SettlementService").getDeclaredField("SETTLE_ITEMS_SQL");
    u.setAccessible(true);
    List<java.util.Map<String, Object>> uplan = jdbc.queryForList("EXPLAIN " + u.get(null), SettlementOps.ITEM_SETTLED, c.id(), w.c, Date.valueOf(day), app.crm.rebate.api.CommissionCalcOps.ITEM_PENDING);
    assertThat(uplan).hasSize(1);
    assertThat(uplan.get(0).get("key")).as("UPDATE 走 (ib_id, settle_day, status) 索引：" + uplan).isEqualTo("idx_commission_item_ib_settle");
    assertThat(uplan.get(0).get("type")).as("UPDATE 不是全表 / 全索引扫：" + uplan).isIn("range", "ref");
    // 汇总值和日结单一致（C：两笔各 6.00）
    assertThat(jdbc.queryForMap(sql.replace(" FOR SHARE OF i", ""), w.c, Date.valueOf(day), SettlementOps.ITEM_SETTLED, c.id()).get("amount").toString())
        .isEqualTo("12.00");
  }

  // ------------------------------------------------------------------ 闸门工具

  static void await(CountDownLatch l) {
    try {
      if (!l.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("闸门 30 秒没放开");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  Connection connect() throws SQLException {
    return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
  }

  void awaitWaiting(String table, Future<?> task) throws Exception {
    awaitWaiting(List.of(table), task);
  }

  /** 等到有事务在等这几张表上的锁（performance_schema.data_locks 里 WAITING）；对方先做完了或 20 秒没排上队就失败——没排队说明那把锁没起作用 */
  void awaitWaiting(List<String> tables, Future<?> task) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    String in = String.join(",", tables.stream().map(t -> "'" + t + "'").toList());
    try (Connection c = connect()) {
      while (true) {
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_STATUS = 'WAITING' AND OBJECT_SCHEMA = DATABASE()"
            + " AND OBJECT_NAME IN (" + in + ")"); ResultSet rs = ps.executeQuery()) {
          rs.next();
          if (rs.getLong(1) > 0) return;
        }
        if (task.isDone()) throw new AssertionError("对方没在 " + tables + " 上排队就做完了（锁没起作用）：" + task.get());
        if (System.nanoTime() > end) throw new AssertionError("20 秒内没有事务在等 " + tables + " 的锁");
        Thread.sleep(20);
      }
    }
  }
}
