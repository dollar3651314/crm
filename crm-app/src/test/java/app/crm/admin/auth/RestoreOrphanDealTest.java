package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.arch.LeftoverRowsGuard;
import app.crm.arch.TestRows;
import app.crm.common.docno.DocNo;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.recon.api.ReconOps;
import app.crm.risk.api.Restrictions;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * B7-5 ②：恢复后孤儿成交（MT5 有这笔余额成交、库里没有对应资金单）。主会话 01-01 定做法 A：只读夜间链整天补拉记下的 {@code refill_seen}，
 * 没拉完的天列出来、不触发拉取。方向按成交金额：MT5 加了钱扣回（加恢复后差异限制），MT5 扣了钱补加（不加限制），都走调账审批；
 * 比对的人不能自己处理（超管例外）；日对账和孤儿成交同一笔只处理一次（两种先后顺序都测）。
 * <p>日子放在 2177 年之后（别的类用到 2167 年左右），每个用例错开 5 天；settle_run / refill_seen / recon_batch / recon_diff 按这几天用迁移账号删。
 * 业务表的行类结束时能删的都删（{@link TestRows#deleteDeletableSince}）；真扣钱那条用例的客户有只增的钱包流水、审批的员工有只增的审批步骤，删不掉，
 * 登记在留行名单（主会话 01-01 依 Amos 12-24 授权批准）。
 */
class RestoreOrphanDealTest extends ApprovalTestSupport {
  static final String BASE = "/api/admin/funds/restore-check/orphans";
  static final String DIFFS = "/api/admin/recon/diffs";
  static final AtomicLong SEQ = new AtomicLong(System.currentTimeMillis() % 1_000_000_000L * 1000);
  static final AtomicLong DAY = new AtomicLong();
  static final int YEARS = 150 + (int) (SEQ.get() / 1000 % 40);
  static final Instant BASE_T = Instant.parse("2027-03-10T10:00:00Z");

  static LeftoverRowsGuard.Marks marks;

  @BeforeAll
  static void markRows() {
    marks = TestRows.mark();
  }

  @AfterAll
  static void deleteRows() {
    TestRows.deleteDeletableSince(marks);
  }

  @Autowired Customers customers;
  @Autowired WalletOps wallet;
  @Autowired Wallets wallets;
  @Autowired Restrictions restrictions;
  @Autowired ReconOps recon;
  @Autowired org.springframework.transaction.PlatformTransactionManager txm;

  /** 今天（服务器日）；D0 = 恢复点 − 1 小时那天，D1 在中间 */
  LocalDate today;
  LocalDate d0;
  LocalDate d1;

  @BeforeEach
  void setUp() {
    Instant t = BASE_T.atZone(ZoneOffset.UTC).plusYears(YEARS).toInstant().plus(Duration.ofDays(DAY.getAndAdd(5)));
    today = ServerTime.serverDay(t);
    clock.set(ServerTime.dayStartUtc(today).plus(Duration.ofHours(10)));
    clearDays();
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("UPDATE recon_diff SET status='DONE' WHERE diff_type IN ('RESTORE_ORPHAN_PAYOUT','RESTORE_ORPHAN_DEPOSIT','RESTORE_ORPHAN_DEAL')");
  }

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("UPDATE recon_diff SET status='DONE' WHERE diff_type IN ('RESTORE_ORPHAN_PAYOUT','RESTORE_ORPHAN_DEPOSIT','RESTORE_ORPHAN_DEAL')");
    clearDays();
  }

  /** 用迁移账号删这几天的补拉、日结记录、对账批次和差异（运行账号对这几张表没有 DELETE） */
  void clearDays() {
    try (Connection c = TestRows.connectMigrate()) {
      for (String tbl : List.of("settle_run", "refill_seen", "recon_batch", "recon_diff")) {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + tbl + " WHERE server_day BETWEEN ? AND ?")) {
          ps.setDate(1, Date.valueOf(today.minusDays(4)));
          ps.setDate(2, Date.valueOf(today.plusDays(1)));
          ps.executeUpdate();
        }
      }
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  // ---------------------------------------------------------------- 造数据

  /** 恢复：恢复点 = 今天 10:00 − 2 天，恢复命令 = 现在，待确认 */
  void restore() {
    Instant point = clock.instant().minus(Duration.ofDays(2));
    d0 = ServerTime.serverDay(point.minus(Duration.ofHours(1)));
    d1 = d0.plusDays(1);
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc, restore_point_utc) VALUES (1, 1, ?, ?)",
        Timestamp.valueOf(utc(clock.instant())), Timestamp.valueOf(utc(point)));
  }

  static LocalDateTime utc(Instant t) {
    return LocalDateTime.ofInstant(t, ZoneOffset.UTC);
  }

  long customer(String amount) {
    String email = "b75d-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", id);
    wallets.createBoth(id);
    if (new BigDecimal(amount).signum() > 0) {
      new TransactionTemplate(txm).executeWithoutResult(s -> wallet.credit(id, Wallets.MAIN, new BigDecimal(amount), null));
    }
    return id;
  }

  /** 给客户开一个 MT5 账号（mt_account 一行），返回登录号 */
  long login(long customerId) {
    long login = 70_000_000L + SEQ.incrementAndGet() % 20_000_000L;
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?,?,'real\\\\std',100,0,0,'ACTIVE',?)",
        login, customerId, utc(clock.instant()));
    return login;
  }

  String no(long c) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, c);
  }

  /** 一个库里没有的单号 */
  String txNo(DocNo.Type t, LocalDate day) {
    return DocNo.format(t, day, 900_000 + SEQ.incrementAndGet() % 99_999);
  }

  long deal() {
    return 9_000_000_000L + SEQ.incrementAndGet();
  }

  /** 整天补拉记下的一笔成交（action ≥ 2 是余额类） */
  long seen(LocalDate day, long login, int action, String profit, String comment) {
    long deal = deal();
    jdbc.update("INSERT INTO refill_seen (server_day, deal, login, action, volume_raw, profit_raw, comment) VALUES (?,?,?,?,0,?,?)",
        Date.valueOf(day), deal, login, action, profit, comment);
    return deal;
  }

  /** 这一天整天补拉做完了（完成标记在、最后一页不满） */
  void refillDone(LocalDate day) {
    jdbc.update("INSERT INTO settle_run (server_day, refill_deals, refill_pages, refill_last_partial, refill_done_utc) VALUES (?, 1, 1, 1, ?)",
        Date.valueOf(day), utc(clock.instant()));
  }

  /** 库里有这张资金单（钱包 → MT5 已完成） */
  String fundTx(long c, long login, String amount, LocalDate day) {
    String tx = txNo(DocNo.Type.W2M, day);
    LocalDateTime t = utc(ServerTime.dayStartUtc(day).plus(Duration.ofHours(1)));
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, amount, wallet_kind, server_day, created_at, updated_at)"
        + " VALUES (?, 'WALLET_TO_MT5', 'DONE', ?, ?, ?, 'MAIN', ?, ?, ?)", tx, c, login, new BigDecimal(amount), day, t, t);
    return tx;
  }

  JsonNode scan(Who by) throws Exception {
    return body(post(BASE + "/scan-deals", by).andExpect(status().isOk()));
  }

  long diffId(long deal) {
    return jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type = 'RESTORE_ORPHAN_DEAL' AND ref_no = ?", Long.class, String.valueOf(deal));
  }

  long orphanRows(long deal) {
    return count("SELECT COUNT(*) FROM recon_diff WHERE diff_type = 'RESTORE_ORPHAN_DEAL' AND ref_no = ?", String.valueOf(deal));
  }

  String diffStatus(long id) {
    return jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, id);
  }

  /**
   * 被拒后核副作用（scripts/check-rejection-side-effects）：这位员工名下的审计条数（按 actor_type + actor_id，不数全表）、他记下的孤儿成交条数，
   * 差异的状态 / 领取人 / 处理方式（d &gt; 0 时），客户的资金单条数和"恢复后差异"限制（c 不为空时）；被拒前后读同一个，要相等
   */
  List<Object> snap(Who by, long d, Long c) {
    List<Object> out = new java.util.ArrayList<>();
    out.add(count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ?", by.id()));
    out.add(count("SELECT COUNT(*) FROM recon_diff WHERE diff_type = 'RESTORE_ORPHAN_DEAL' AND recorded_by = ?", by.id()));
    if (d > 0) out.add(String.valueOf(jdbc.queryForMap("SELECT status, claimed_by, handle_method FROM recon_diff WHERE id = ?", d)));
    if (c != null) {
      out.add(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", c));
      out.add(restricted(c));
    }
    return out;
  }

  boolean restricted(long c) {
    return restrictions.active(c, Restrictions.RESTORE_DIFF);
  }

  String rowActions(long deal, Who by) throws Exception {
    JsonNode items = getOk(DIFFS + "?q=" + deal, by).get("items");
    assertThat(items.size()).as("按成交号搜到这一条").isEqualTo(1);
    return items.get(0).get("actions").toString();
  }

  /** 发起调账（从差异）：返回请求结果 */
  org.springframework.test.web.servlet.ResultActions adjust(Who by, long c, long diff, String direction, String source, String amount, String kind)
      throws Exception {
    return post("/api/admin/funds/adjustments", by, Map.of("customerNo", no(c), "walletKind", kind, "direction", direction,
        "amount", new BigDecimal(amount), "source", source, "reconDiffId", diff, "reason", "恢复后孤儿成交"));
  }

  /** 审批人领取、通过这张调账单的审批 */
  void approve(long adj, Who by) throws Exception {
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE ref_id = ? ORDER BY id DESC LIMIT 1", Long.class, String.valueOf(adj));
    post("/api/admin/approvals/" + aid + "/claim", by).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", by).andExpect(status().isOk());
  }

  // ---------------------------------------------------------------- 主流程

  @Test
  @DisplayName("B7-5 ② 主流程：只比拉完了的天（今天、最后一页没拉满的天、有 V47 之前旧记录的天列进没拉完）；W2M +100 / M2W −50 / 互转 +30（账号不在库里）/ "
      + "同一单号两笔各记一条；库里有单的、备注不是 CRM#、DEP 单号、交易成交、金额 0 的都不算；多拿钱的客户加限制；再比一次不重复记")
  void mainFlow() throws Exception {
    Who scanner = who("fn", "财务比对");
    long c = customer("0");
    long l = login(c);
    long c2 = customer("0");
    long l2 = login(c2);
    restore();
    refillDone(d0);
    refillDone(d1);
    long w2m = seen(d1, l, 2, "100.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    long m2w = seen(d1, l2, 2, "-50.00", DocNo.mt5Comment(txNo(DocNo.Type.M2W, d1)));
    long trf = seen(d0, 88_000_001L, 2, "30.00", DocNo.mt5Comment(txNo(DocNo.Type.TRF, d0)));
    String twice = DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1));
    long t1 = seen(d1, l, 2, "10.00", twice);
    long t2 = seen(d1, l, 2, "10.00", twice);
    long inCrm = seen(d1, l, 2, "20.00", DocNo.mt5Comment(fundTx(c, l, "20.00", d1)));
    long manual = seen(d1, l, 2, "5.00", "manual deposit");
    long dep = seen(d1, l, 2, "6.00", DocNo.mt5Comment(txNo(DocNo.Type.DEP, d1)));
    long trade = seen(d1, l, 0, "7.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    long zero = seen(d1, l, 2, "0.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    // 今天没有完成标记：有成交也不比
    long notDone = seen(today, l, 2, "40.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, today)));

    JsonNode r = scan(scanner);
    assertThat(r.get("orphansNew").asInt()).as("W2M、M2W、互转、同号两笔").isEqualTo(5);
    assertThat(r.get("orphansSeen").asInt()).isZero();
    assertThat(r.get("complete").asBoolean()).isFalse();
    assertThat(r.get("incompleteDays").toString()).isEqualTo("[\"" + today + "\"]");
    for (long d : List.of(inCrm, manual, dep, trade, zero, notDone)) assertThat(orphanRows(d)).as("不算：" + d).isZero();
    Map<String, Object> a = jdbc.queryForMap("SELECT party, customer_id, crm_amount, party_amount, party_amount_raw, login, recorded_by, server_day"
        + " FROM recon_diff WHERE id = ?", diffId(w2m));
    assertThat(a.get("party")).isEqualTo("MT5");
    assertThat(((Number) a.get("customer_id")).longValue()).isEqualTo(c);
    assertThat((BigDecimal) a.get("crm_amount")).isEqualByComparingTo("100.00");
    assertThat((BigDecimal) a.get("party_amount")).isEqualByComparingTo("100.00");
    assertThat(a.get("party_amount_raw")).isEqualTo("100.00");
    assertThat(((Number) a.get("login")).longValue()).isEqualTo(l);
    assertThat(((Number) a.get("recorded_by")).longValue()).as("比对的人记为记录人").isEqualTo(scanner.id());
    assertThat(a.get("server_day").toString()).isEqualTo(d1.toString());
    assertThat(jdbc.queryForObject("SELECT crm_amount FROM recon_diff WHERE id = ?", BigDecimal.class, diffId(m2w))).isEqualByComparingTo("-50.00");
    assertThat(jdbc.queryForObject("SELECT customer_id FROM recon_diff WHERE id = ?", Long.class, diffId(trf))).as("账号不在库里，认不出客户").isNull();
    assertThat(orphanRows(t1) + orphanRows(t2)).as("同一单号两笔成交各一条").isEqualTo(2);
    assertThat(restricted(c)).as("MT5 多加了钱 → 恢复后差异限制").isTrue();
    assertThat(restricted(c2)).as("MT5 扣了钱（客户少拿）不加限制").isFalse();
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '比对恢复后 MT5 成交' AND actor_type = 'STAFF' AND actor_id = ?", scanner.id())).isEqualTo(1);

    // 再比一次：不重复记
    JsonNode again = scan(scanner);
    assertThat(again.get("orphansNew").asInt()).isZero();
    assertThat(again.get("orphansSeen").asInt()).isEqualTo(5);
    assertThat(orphanRows(w2m)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM restriction WHERE customer_id = ? AND type = 'RESTORE_DIFF'", c)).as("限制不重复加").isEqualTo(1);

    // 今天补拉做完以后再比，今天那笔才记
    refillDone(today);
    JsonNode third = scan(scanner);
    assertThat(third.get("orphansNew").asInt()).isEqualTo(1);
    assertThat(third.get("complete").asBoolean()).isTrue();
    assertThat(orphanRows(notDone)).isEqualTo(1);
  }

  @Test
  @DisplayName("B7-5 ② 闸：最后一页没拉满的天、有 V47 之前旧记录（action 空）的天都算没拉完，这天的成交不比")
  void gateIncomplete() throws Exception {
    Who scanner = who("fn", "财务比对");
    long c = customer("0");
    long l = login(c);
    restore();
    jdbc.update("INSERT INTO settle_run (server_day, refill_deals, refill_pages, refill_last_partial, refill_done_utc) VALUES (?, 1, 1, 0, ?)",
        Date.valueOf(d0), utc(clock.instant()));
    refillDone(d1);
    long p = seen(d0, l, 2, "11.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d0)));
    long q = seen(d1, l, 2, "12.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    jdbc.update("INSERT INTO refill_seen (server_day, deal) VALUES (?, ?)", Date.valueOf(d1), deal());
    JsonNode r = scan(scanner);
    assertThat(r.get("orphansNew").asInt()).isZero();
    assertThat(r.get("incompleteDays").toString()).isEqualTo("[\"" + d0 + "\",\"" + d1 + "\",\"" + today + "\"]");
    assertThat(orphanRows(p) + orphanRows(q)).isZero();
    assertThat(restricted(c)).isFalse();
  }

  @Test
  @DisplayName("B7-5 ② 没有恢复记录 → 409 RESTORE_NONE，不记差异")
  void noRestore() throws Exception {
    Who scanner = who("fn", "财务比对");
    List<Object> s0 = snap(scanner, 0, null);
    post(BASE + "/scan-deals", scanner).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESTORE_NONE"));
    assertThat(snap(scanner, 0, null)).as("被拒：不记差异、不记审计").isEqualTo(s0);
  }

  // ---------------------------------------------------------------- 处理

  @Test
  @DisplayName("B7-5 ② 多拿钱（+100）：比对的人不能扣回、按钮不给；别的同事只能扣回（不能标已处理、不能补加、金额要等于成交额、只能主钱包），"
      + "审批通过后恢复待确认期间停在已通过·等执行，钱不动")
  void gainClawbackOnly() throws Exception {
    Who scanner = who("fn", "财务比对");
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long c = customer("0");
    long l = login(c);
    restore();
    refillDone(d1);
    long deal = seen(d1, l, 2, "100.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    scan(scanner);
    long d = diffId(deal);

    post(DIFFS + "/" + d + "/claim", scanner).andExpect(status().isOk());
    assertThat(rowActions(deal, scanner)).doesNotContain("clawback").doesNotContain("addBack").doesNotContain("close");
    long adj0 = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c);
    List<Object> g0 = snap(scanner, d, c);
    adjust(scanner, c, d, "SUBTRACT", "CLAWBACK", "100.00", "MAIN").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORTER_SELF"));
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c)).isEqualTo(adj0);
    assertThat(snap(scanner, d, c)).as("被拒不改差异、不记审计").isEqualTo(g0);
    post(DIFFS + "/" + d + "/release", scanner).andExpect(status().isOk());

    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    assertThat(rowActions(deal, f1)).contains("clawback").doesNotContain("addBack").doesNotContain("close");
    List<Object> g1 = snap(f1, d, c);
    post(DIFFS + "/" + d + "/close", f1, Map.of("reason", "想直接标")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_METHOD"));
    adjust(f1, c, d, "ADD", "ADD_BACK", "100.00", "MAIN").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SOURCE_INVALID"));
    adjust(f1, c, d, "SUBTRACT", "CLAWBACK", "99.00", "MAIN").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DIFF_AMOUNT"));
    adjust(f1, c, d, "SUBTRACT", "CLAWBACK", "100.00", "COMMISSION").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DIFF_WALLET"));
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c)).isEqualTo(adj0);
    assertThat(snap(f1, d, c)).as("四次被拒都不改差异、不记审计").isEqualTo(g1);
    long adj = body(adjust(f1, c, d, "SUBTRACT", "CLAWBACK", "100.00", "MAIN").andExpect(status().isOk())).get("id").asLong();
    assertThat(diffStatus(d)).isEqualTo("WAITING_ADJUSTMENT");
    approve(adj, f2);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, adj)).isEqualTo("APPROVED_WAITING");
    WalletOps.State s = wallet.read(c, Wallets.MAIN);
    assertThat(s.balance()).isEqualByComparingTo("0");
    assertThat(s.debt()).as("等执行，不记欠款").isEqualByComparingTo("0");
    assertThat(restricted(c)).isTrue();
  }

  @Test
  @DisplayName("B7-5 ② 少拿钱（−50）：比对的人不能补加、不能标已处理；别的同事只能补加（不能扣回、金额 = 成交额绝对值），不能标已处理（crm-review#76 🟡3）；不加限制")
  void lossAddBackOrClose() throws Exception {
    Who scanner = who("fn", "财务比对");
    Who f1 = who("fn", "财务F1");
    long c = customer("0");
    long l = login(c);
    restore();
    refillDone(d1);
    long deal = seen(d1, l, 2, "-50.00", DocNo.mt5Comment(txNo(DocNo.Type.M2W, d1)));
    long deal2 = seen(d1, l, 2, "-8.00", DocNo.mt5Comment(txNo(DocNo.Type.TRF, d1)));
    scan(scanner);
    long d = diffId(deal);
    long d2 = diffId(deal2);
    assertThat(restricted(c)).isFalse();

    post(DIFFS + "/" + d2 + "/claim", scanner).andExpect(status().isOk());
    List<Object> l0 = snap(scanner, d2, c);
    post(DIFFS + "/" + d2 + "/close", scanner, Map.of("reason", "自己比对自己关")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("IMPORTER_SELF"));
    adjust(scanner, c, d2, "ADD", "ADD_BACK", "8.00", "MAIN").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORTER_SELF"));
    assertThat(diffStatus(d2)).isEqualTo("PROCESSING");
    assertThat(snap(scanner, d2, c)).as("被拒不改差异、不记审计").isEqualTo(l0);
    post(DIFFS + "/" + d2 + "/release", scanner).andExpect(status().isOk());

    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    assertThat(rowActions(deal, f1)).contains("addBack").doesNotContain("close").doesNotContain("clawback");
    List<Object> l1 = snap(f1, d, c);
    adjust(f1, c, d, "SUBTRACT", "CLAWBACK", "50.00", "MAIN").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SOURCE_INVALID"));
    adjust(f1, c, d, "ADD", "ADD_BACK", "49.99", "MAIN").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DIFF_AMOUNT"));
    assertThat(snap(f1, d, c)).as("两次被拒都不建调账、不改差异、不记审计").isEqualTo(l1);
    long adj = body(adjust(f1, c, d, "ADD", "ADD_BACK", "50.00", "MAIN").andExpect(status().isOk())).get("id").asLong();
    assertThat(diffStatus(d)).isEqualTo("WAITING_ADJUSTMENT");
    assertThat(jdbc.queryForObject("SELECT source FROM fund_tx WHERE id = ?", String.class, adj)).isEqualTo("ADD_BACK");

    post(DIFFS + "/" + d2 + "/claim", f1).andExpect(status().isOk());
    List<Object> l2 = snap(f1, d2, c);
    post(DIFFS + "/" + d2 + "/close", f1, Map.of("reason", "MT5 上核实是人工操作，已线下处理")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("DIFF_METHOD"));
    assertThat(snap(f1, d2, c)).as("被拒不记审计、不改差异").isEqualTo(l2);
    assertThat(diffStatus(d2)).isEqualTo("PROCESSING");
  }

  @Test
  @DisplayName("B7-5 ② 超管（Amos 12-23 第 92 条）自己比对、自己发起扣回可以；财务只能换人")
  void superAdminAlone() throws Exception {
    Who sa = who("sa", "超管");
    long c = customer("0");
    long l = login(c);
    restore();
    refillDone(d1);
    long deal = seen(d1, l, 2, "30.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    scan(sa);
    long d = diffId(deal);
    post(DIFFS + "/" + d + "/claim", sa).andExpect(status().isOk());
    assertThat(rowActions(deal, sa)).contains("clawback");
    adjust(sa, c, d, "SUBTRACT", "CLAWBACK", "30.00", "MAIN").andExpect(status().isOk());
    assertThat(diffStatus(d)).isEqualTo("WAITING_ADJUSTMENT");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '发起调账' AND actor_type = 'STAFF' AND actor_id = ? AND CAST(after_json AS CHAR) LIKE '%比对记下这条孤儿成交的也是本人%'",
        sa.id())).as("#355 审查 🟢1：孤儿成交的单人说明按类型给话").isEqualTo(1);
  }

  @Test
  @DisplayName("B7-5 ② 认不出客户的（账号不在库里）：没有扣回 / 补加按钮；财务不能标已处理（crm-review#76 🟡3），超管附说明一个人标已处理、审计标超管单人完成")
  void unknownLoginClose() throws Exception {
    Who scanner = who("fn", "财务比对");
    Who f1 = who("fn", "财务F1");
    Who sa = who("sa", "超管");
    restore();
    refillDone(d1);
    long deal = seen(d1, 88_000_002L, 2, "70.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    scan(scanner);
    long d = diffId(deal);
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    assertThat(rowActions(deal, f1)).doesNotContain("close").doesNotContain("clawback").doesNotContain("addBack");
    List<Object> u0 = snap(f1, d, null);
    post(DIFFS + "/" + d + "/close", f1, Map.of("reason", "账号是测试服的，已核")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("DIFF_METHOD"));
    assertThat(snap(f1, d, null)).as("被拒不改差异、不记审计").isEqualTo(u0);
    post(DIFFS + "/" + d + "/release", f1).andExpect(status().isOk());
    post(DIFFS + "/" + d + "/claim", sa).andExpect(status().isOk());
    assertThat(rowActions(deal, sa)).contains("close").doesNotContain("clawback").doesNotContain("addBack");
    post(DIFFS + "/" + d + "/close", sa, Map.of("reason", "账号是测试服的，已核")).andExpect(status().isOk());
    assertThat(diffStatus(d)).isEqualTo("DONE");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '核实后标已处理对账差异' AND object_id = ? AND CAST(after_json AS CHAR) LIKE '%超管单人完成%'",
        String.valueOf(d))).isEqualTo(1);
  }

  // ---------------------------------------------------------------- 调账审批人不能是记录人（crm-batch-b#7，#355 审查 🟡2）

  /** 审批单 id（调账单 → 审批单，按类型找） */
  long approvalOf(long adj) {
    return jdbc.queryForObject("SELECT id FROM approval WHERE type = 'ADJUSTMENT' AND ref_id = ?", Long.class, String.valueOf(adj));
  }

  /** 审批被拒前后核副作用：这位员工名下的审计条数、审批单状态 / 领取人、调账单状态、差异状态 */
  List<Object> approvalSnap(Who by, long aid, long adj, long d) {
    List<Object> out = new java.util.ArrayList<>();
    out.add(count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ?", by.id()));
    out.add(String.valueOf(jdbc.queryForMap("SELECT status, claimed_by FROM approval WHERE id = ?", aid)));
    out.add(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, adj));
    out.add(diffStatus(d));
    return out;
  }

  /** 列表里这张审批单对这位员工的 canAct / why */
  String listWhy(Who by, long aid) throws Exception {
    for (JsonNode it : getOk("/api/admin/approvals?tab=all", by).path("rows")) {
      if (it.path("id").asLong() == aid) return it.path("canAct").asBoolean() + " " + it.path("why").asString("");
    }
    return "看不到";
  }

  @Test
  @DisplayName("crm-batch-b#7：比对记下孤儿成交的人（非管理员）不能审它的扣回调账——领取、通过、驳回都 409 IMPORTER_SELF（不改审批单、调账单、差异，不记审计），"
      + "列表置灰；另一位同事能审")
  void recorderCannotApproveAdjustment() throws Exception {
    Who scanner = who("fn", "财务比对");
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long c = customer("0");
    long l = login(c);
    restore();
    refillDone(d1);
    long deal = seen(d1, l, 2, "40.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    scan(scanner);
    long d = diffId(deal);
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    long adj = body(adjust(f1, c, d, "SUBTRACT", "CLAWBACK", "40.00", "MAIN").andExpect(status().isOk())).get("id").asLong();
    long aid = approvalOf(adj);

    List<Object> s0 = approvalSnap(scanner, aid, adj, d);
    post("/api/admin/approvals/" + aid + "/claim", scanner).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORTER_SELF"))
        .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("导入或记下这条差异的人不能审")));
    assertThat(approvalSnap(scanner, aid, adj, d)).as("领取被拒：什么都不改").isEqualTo(s0);
    // 通过、驳回：假设记录人已经领着（例如领取后才比对记下），同一个判断再拦
    jdbc.update("UPDATE approval SET status = 'CLAIMED', claimed_by = ?, claimed_by_name = ?, claimed_at = ? WHERE id = ?", scanner.id(), "财务比对",
        Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)), aid);
    List<Object> s1 = approvalSnap(scanner, aid, adj, d);
    post("/api/admin/approvals/" + aid + "/approve", scanner).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORTER_SELF"));
    post("/api/admin/approvals/" + aid + "/reject", scanner, Map.of("reason", "自己记的自己驳")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("IMPORTER_SELF"));
    assertThat(approvalSnap(scanner, aid, adj, d)).as("通过、驳回被拒：什么都不改").isEqualTo(s1);
    jdbc.update("UPDATE approval SET status = 'PENDING', claimed_by = NULL, claimed_by_name = NULL, claimed_at = NULL WHERE id = ?", aid);
    assertThat(listWhy(scanner, aid)).isEqualTo("false IMPORTER_SELF");
    assertThat(listWhy(f2, aid)).startsWith("true");

    approve(adj, f2);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, adj)).isEqualTo("APPROVED_WAITING");
  }

  @Test
  @DisplayName("crm-batch-b#7 / Amos 12-23：管理员（超管）自己比对记下的孤儿成交，别人发起的补加调账管理员能自己领取、通过，审计标管理员单人完成")
  void adminRecorderApprovesAlone() throws Exception {
    Who sa = who("sa", "超管");
    Who f1 = who("fn", "财务F1");
    long c = customer("0");
    long l = login(c);
    restore();
    refillDone(d1);
    long deal = seen(d1, l, 2, "-12.00", DocNo.mt5Comment(txNo(DocNo.Type.M2W, d1)));
    scan(sa);
    long d = diffId(deal);
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    long adj = body(adjust(f1, c, d, "ADD", "ADD_BACK", "12.00", "MAIN").andExpect(status().isOk())).get("id").asLong();
    long aid = approvalOf(adj);
    assertThat(listWhy(sa, aid)).startsWith("true");
    post("/api/admin/approvals/" + aid + "/claim", sa).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", sa).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, adj)).isEqualTo("APPROVED_WAITING");
    for (String action : List.of("领取", "通过")) {
      assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = ?"
          + " AND CAST(after_json AS CHAR) LIKE '%审批的这张调账是从本人导入 / 记下的差异发起的%'", String.valueOf(aid), action))
          .as(action + "的审计标管理员单人完成").isEqualTo(1);
    }
  }

  // ---------------------------------------------------------------- 日对账和孤儿成交只处理一次

  @Test
  @DisplayName("B7-5 ② 顺序①：先比对记下孤儿成交，再跑这天的 MT5 日对账 → 日对账不再对这笔记 MT5_NON_CRM_BALANCE")
  void orphanFirstThenDailyRecon() throws Exception {
    Who scanner = who("fn", "财务比对");
    long c = customer("0");
    long l = login(c);
    restore();
    refillDone(d1);
    long deal = seen(d1, l, 2, "100.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    long other = seen(d1, l, 2, "5.00", "manual deposit");
    scan(scanner);
    assertThat(orphanRows(deal)).isEqualTo(1);
    recon.runMt5(d1);
    assertThat(count("SELECT COUNT(*) FROM recon_diff WHERE diff_type = 'MT5_NON_CRM_BALANCE' AND ref_no = ?", String.valueOf(deal))).isZero();
    assertThat(count("SELECT COUNT(*) FROM recon_diff WHERE diff_type = 'MT5_NON_CRM_BALANCE' AND ref_no = ?", String.valueOf(other)))
        .as("别的余额成交照旧记").isEqualTo(1);
  }

  @Test
  @DisplayName("B7-5 ② 顺序②：日对账先记了 MT5_NON_CRM_BALANCE，再比对 → 照样记孤儿成交，日对账那条自动关闭（处理方式 CLOSE，已处理完的不改）；认领被拒（不建 MT5_BALANCE 单）；"
      + "两边合计只有孤儿成交这一张扣回调账")
  void dailyReconFirstThenOrphan() throws Exception {
    Who scanner = who("fn", "财务比对");
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long c = customer("0");
    long l = login(c);
    restore();
    refillDone(d1);
    long deal = seen(d1, l, 2, "100.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    long handledDeal = seen(d1, l, 2, "7.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    recon.runMt5(d1);
    long nonCrm = jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type = 'MT5_NON_CRM_BALANCE' AND ref_no = ?", Long.class, String.valueOf(deal));
    post(DIFFS + "/" + nonCrm + "/claim", f1).andExpect(status().isOk());
    // 另一笔日对账那条比对前已经有人处理完（已处理、处理方式 ACKNOWLEDGE、处理人 F2）：比对只关没处理完的，不改它
    long handled = jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type = 'MT5_NON_CRM_BALANCE' AND ref_no = ?", Long.class, String.valueOf(handledDeal));
    jdbc.update("UPDATE recon_diff SET status = 'DONE', handle_method = 'ACKNOWLEDGE', handled_by = ?, handle_reason = '已核' WHERE id = ?", f2.id(), handled);

    JsonNode r = scan(scanner);
    assertThat(r.get("orphansNew").asInt()).isEqualTo(2);
    assertThat(r.get("nonCrmClosed").asInt()).as("已处理完的那条不算").isEqualTo(1);
    Map<String, Object> kept = jdbc.queryForMap("SELECT status, handle_method, handled_by, handle_reason FROM recon_diff WHERE id = ?", handled);
    assertThat(kept.get("handle_method")).as("已处理完的不被比对改写").isEqualTo("ACKNOWLEDGE");
    assertThat(((Number) kept.get("handled_by")).longValue()).isEqualTo(f2.id());
    assertThat(kept.get("handle_reason")).isEqualTo("已核");
    Map<String, Object> closed = jdbc.queryForMap("SELECT status, handle_method, handled_by FROM recon_diff WHERE id = ?", nonCrm);
    assertThat(closed.get("status")).isEqualTo("DONE");
    assertThat(closed.get("handle_method")).isEqualTo("CLOSE");
    assertThat(((Number) closed.get("handled_by")).longValue()).isEqualTo(scanner.id());

    // 比对和关闭之间有人领着这条去认领（改回处理中模拟）：认领被拒，不建 MT5_BALANCE 单
    jdbc.update("UPDATE recon_diff SET status = 'PROCESSING', claimed_by = ? WHERE id = ?", f1.id(), nonCrm);
    List<Object> k0 = snap(f1, nonCrm, c);
    post(DIFFS + "/" + nonCrm + "/acknowledge", f1, Map.of("reason", "认领")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("DIFF_METHOD"));
    assertThat(snap(f1, nonCrm, c)).as("认领被拒：不建资金单、不改差异、不记审计").isEqualTo(k0);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE type = 'MT5_BALANCE' AND customer_id = ?", c)).isZero();
    jdbc.update("UPDATE recon_diff SET status = 'DONE' WHERE id = ?", nonCrm);

    long d = diffId(deal);
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    long adj = body(adjust(f1, c, d, "SUBTRACT", "CLAWBACK", "100.00", "MAIN").andExpect(status().isOk())).get("id").asLong();
    approve(adj, f2);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c)).as("只有一张调账").isEqualTo(1);
    assertThat(wallet.read(c, Wallets.MAIN).balance()).as("恢复待确认，等执行，钱不动").isEqualByComparingTo("0");
  }

  @Test
  @DisplayName("B7-5 ② 真扣一次（主会话 01-01 依 Amos 12-24 授权）：恢复确认后扣回调账审批通过当场执行，余额 60 扣 100 → 余额 0、欠款 40，差异已处理、系统撤限制；"
      + "再比对一次不新记、钱不再变，同一条差异不能再发起扣回")
  void clawbackExecutesOnce() throws Exception {
    Who scanner = who("fn", "财务比对");
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long c = customer("60.00");
    long l = login(c);
    restore();
    refillDone(d1);
    long deal = seen(d1, l, 2, "100.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    scan(scanner);
    long d = diffId(deal);
    assertThat(restricted(c)).isTrue();
    jdbc.update("UPDATE restore_state SET pending = 0");
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    long adj = body(adjust(f1, c, d, "SUBTRACT", "CLAWBACK", "100.00", "MAIN").andExpect(status().isOk())).get("id").asLong();
    approve(adj, f2);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, adj)).isEqualTo("DONE");
    assertThat(diffStatus(d)).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT handle_method FROM recon_diff WHERE id = ?", String.class, d)).isEqualTo("CLAWBACK");
    WalletOps.State s = wallet.read(c, Wallets.MAIN);
    assertThat(s.balance()).isEqualByComparingTo("0");
    assertThat(s.debt()).isEqualByComparingTo("40.00");
    assertThat(restricted(c)).as("孤儿差异全部处理完，系统撤").isFalse();
    long ledger = count("SELECT COUNT(*) FROM wallet_ledger l JOIN wallet w ON w.id = l.wallet_id WHERE w.customer_id = ?", c);

    JsonNode again = scan(scanner);
    assertThat(again.get("orphansNew").asInt()).isZero();
    assertThat(orphanRows(deal)).isEqualTo(1);
    assertThat(diffStatus(d)).isEqualTo("DONE");
    List<Object> e0 = snap(f1, d, c);
    adjust(f1, c, d, "SUBTRACT", "CLAWBACK", "100.00", "MAIN").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_STATE"));
    assertThat(snap(f1, d, c)).as("再扣被拒：不建调账、不记审计").isEqualTo(e0);
    WalletOps.State s2 = wallet.read(c, Wallets.MAIN);
    assertThat(s2.balance()).isEqualByComparingTo("0");
    assertThat(s2.debt()).isEqualByComparingTo("40.00");
    assertThat(count("SELECT COUNT(*) FROM wallet_ledger l JOIN wallet w ON w.id = l.wallet_id WHERE w.customer_id = ?", c)).as("钱包流水不再多").isEqualTo(ledger);
    assertThat(restricted(c)).isFalse();
  }

  // ---------------------------------------------------------------- 并发

  @Test
  @DisplayName("B7-5 ② 两位同事同时点比对（门闩同时放）：每笔成交只记一条、限制只加一条")
  void concurrentScanOnce() throws Exception {
    Who a = who("fn", "财务A");
    Who b = who("fn", "财务B");
    long c = customer("0");
    long l = login(c);
    restore();
    refillDone(d1);
    long x = seen(d1, l, 2, "15.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    long y = seen(d1, l, 2, "16.00", DocNo.mt5Comment(txNo(DocNo.Type.W2M, d1)));
    CountDownLatch go = new CountDownLatch(1);
    Future<JsonNode> fa = pool.submit(() -> {
      go.await();
      return scan(a);
    });
    Future<JsonNode> fb = pool.submit(() -> {
      go.await();
      return scan(b);
    });
    go.countDown();
    JsonNode ra = fa.get(60, TimeUnit.SECONDS);
    JsonNode rb = fb.get(60, TimeUnit.SECONDS);
    assertThat(ra.get("orphansNew").asInt() + rb.get("orphansNew").asInt()).isEqualTo(2);
    assertThat(orphanRows(x)).isEqualTo(1);
    assertThat(orphanRows(y)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM restriction WHERE customer_id = ? AND type = 'RESTORE_DIFF'", c)).isEqualTo(1);
  }
}
