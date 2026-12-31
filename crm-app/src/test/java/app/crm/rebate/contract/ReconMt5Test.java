package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.docno.DocNo;
import app.crm.common.time.ServerTime;
import app.crm.nightly.api.NightlyOps;
import app.crm.rebate.api.SettlementOps;
import app.crm.recon.api.ReconOps;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * 第 6 批 B6-2 crm ↔ MT5 日对账（任务书 -2 B6-2 必测；技术方案 7.3）。造数沿用契约 E（{@link CommissionCalcContractSupport}）：MT5 一端是
 * {@link CommissionCalcMt5Fake}（回包键照 mt5-sim），crm 的划转单直接插 {@code fund_tx}（钱包、MT5 不经过；本块只比对、不动钱）。
 * 每个用例：D 日造成交（定时拉取先入成交副本）→ 改 MT5（删 / 改 / 不给）→ 时钟到 D+1 00:20 → 夜间链跑 D（①补拉 → ②日结 → ③对账）或直接调对账，
 * 每条差异都核对类型、关联号、两边金额 / 成交量、客户，批次核对一致数、差异数。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b62-recon"})
@ActiveProfiles("test")
@Import(CommissionCalcContractSupport.Config.class)
class ReconMt5Test extends CommissionCalcContractSupport {
  @Autowired
  ReconOps recon;
  @Autowired
  NightlyOps nightly;
  @Autowired
  SettlementOps settle;
  @Autowired
  Environment env;

  /** 和契约 F（3～42 年）、夜间链（45～84 年）错开：本类 85～124 年（成交副本只追加、删不掉，本机库复用时靠年份错开） */
  static final int YEARS = 85 + (int) (SEQ.get() / 1000 % 40);
  static final String RECIPIENT = "recon-b62-" + SEQ.get() + "@example.test";

  LocalDate day;

  @BeforeEach
  void setDay() {
    now = BASE.atZone(ZoneOffset.UTC).plusYears(YEARS).toInstant().plus(Duration.ofDays(DAY.getAndAdd(4)));
    clock.set(now);
    fixture.cursorAt(now.minus(Duration.ofMinutes(30)));
    day = ServerTime.serverDay(now);
    clearDays(day.minusDays(1), day.plusDays(4));
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('RECON', ?, UTC_TIMESTAMP(3))", RECIPIENT);
  }

  /** 用例插的 mt_change RECON 行（用例结束删掉，免得别的用例数到） */
  final List<Long> strangers = new java.util.ArrayList<>();

  @AfterEach
  void cleanUp() {
    for (long l : strangers) jdbc.update("DELETE FROM mt_change WHERE login = ? AND source = 'RECON'", l);
    jdbc.update("DELETE FROM alert_recipient WHERE category = 'RECON' AND email = ?", RECIPIENT);
    jdbc.update("DELETE FROM mail_outbox WHERE kind IN ('RECON_DIFF', 'NIGHTLY_ALERT') AND status = 'PENDING'");
    clearDays(day.minusDays(1), day.plusDays(4));
  }

  /** 用迁移账号删这几天的日闸、补拉、明细、链、对账批次和差异（成交副本只追加，删不掉也不删） */
  void clearDays(LocalDate from, LocalDate to) {
    try (Connection c = DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""))) {
      for (String t : List.of("day_gate", "settle_run", "refill_seen", "commission_item", "nightly_run", "nightly_day", "nightly_alert", "recon_batch", "recon_diff")) {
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

  // ------------------------------------------------------------------ 造数

  long customerOf(long login) {
    return jdbc.queryForObject("SELECT customer_id FROM mt_account WHERE login = ?", Long.class, login);
  }

  /** 插一张 crm 划转单（直接写表），返回单号；时刻是 UTC */
  String tx(String type, Integer leg, long login, String amount, String status, Instant created, Instant updated) {
    DocNo.Type t = switch (type) {
      case "WALLET_TO_MT5" -> DocNo.Type.W2M;
      case "MT5_TO_WALLET" -> DocNo.Type.M2W;
      default -> DocNo.Type.TRF;
    };
    String no = DocNo.format(t, ServerTime.serverDay(created), next());
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, amount, leg, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", no, type,
        status, customerOf(login), login, new BigDecimal(amount), leg, utc(created), utc(updated));
    return no;
  }

  /** MT5 一笔余额类成交（action 2），备注、金额照给 */
  CommissionCalcMt5Fake.Deal balance(long login, Instant time, String comment, double profit) {
    CommissionCalcMt5Fake.Deal d = new CommissionCalcMt5Fake.Deal(next(), login, time, 2, 0, "", 0, 0, comment, profit);
    mt5.add(d);
    return d;
  }

  static LocalDateTime utc(Instant t) {
    return LocalDateTime.ofInstant(t, ZoneOffset.UTC);
  }

  /** 定时拉取一轮（成交进副本、算佣） */
  void pull() {
    assertThat(ops.runRound().outcome()).isEqualTo(app.crm.rebate.api.CommissionCalcOps.Outcome.DONE);
  }

  /** 时钟到 D+1 00:20，整天补拉一直跑到完成（补漏的算掉） */
  void refillDone() {
    clock.set(ServerTime.toUtc(day.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
    for (int i = 0; i < 5; i++) {
      if (settle.refill(day).outcome() == SettlementOps.Outcome.DONE) return;
    }
    throw new AssertionError("整天补拉 5 轮还没完成");
  }

  /** 这一天的差异：类型 关联号 客户 crm金额 对方金额 crm成交量 对方成交量 次数 */
  List<String> diffs() {
    return jdbc.queryForList("SELECT CONCAT_WS(' ', diff_type, ref_no, IFNULL(customer_id, '-'), IFNULL(crm_amount, '-'), IFNULL(party_amount, '-'),"
        + " IFNULL(crm_volume_raw, '-'), IFNULL(party_volume_raw, '-'), seen_count) FROM recon_diff WHERE server_day = ? AND party = 'MT5'"
        // 按数字排：关联号是"成交号:IB id"，按字符串排时 IB id 跨位数（998、999、1001）顺序会乱（#122 CI 实测）
        + " ORDER BY diff_type, CAST(SUBSTRING_INDEX(ref_no, ':', 1) AS UNSIGNED), CAST(IF(LOCATE(':', ref_no) > 0, SUBSTRING_INDEX(ref_no, ':', -1), '0') AS UNSIGNED)",
        String.class, Date.valueOf(day));
  }

  String batch() {
    return jdbc.queryForObject("SELECT CONCAT_WS(' ', status, match_count, diff_count, coverage_done, attempt, mailed_utc IS NOT NULL) FROM recon_batch"
        + " WHERE server_day = ? AND party = 'MT5'", String.class, Date.valueOf(day));
  }

  int mails() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'RECON_DIFF' AND to_addr = ? AND subject LIKE ?", Integer.class, RECIPIENT,
        "%" + day + "%");
  }

  // ------------------------------------------------------------------ 主流程

  @Test
  @DisplayName("AC-13-53 AC-13-54 主流程：夜间链第 ③ 步对 D 日——crm 完成 MT5 没有 → \"crm 完成但 MT5 没有\"（两边金额写清、钱包不动）；"
      + "crm 100.00、MT5 90.00 → \"金额不一致\" 100.00 / 90.00；一致的（含只差 0.001、MT5→钱包为负）不出差异；批次一致 3、差异 2，邮件一封、首页待办有；"
      + "重跑同一天：差异条数不变、次数 + 1，不再发信")
  void mainFlowAndRerun() {
    Instant t = now.minusSeconds(600);
    String missing = tx("MT5_TO_WALLET", null, w.budi, "50.00", "DONE", t, t.plusSeconds(5));
    String mismatch = tx("WALLET_TO_MT5", null, w.budi, "100.00", "DONE", t, t.plusSeconds(5));
    balance(w.budi, t.plusSeconds(2), "CRM#" + mismatch, 90.0);
    String ok = tx("WALLET_TO_MT5", null, w.budi, "30.00", "DONE", t, t.plusSeconds(5));
    balance(w.budi, t.plusSeconds(3), "CRM#" + ok, 30.0);
    String tiny = tx("MT5_TO_WALLET", null, w.sari, "20.00", "DONE", t, t.plusSeconds(5));
    balance(w.sari, t.plusSeconds(4), "CRM#" + tiny, -20.001);
    out(w.budi, now.minusSeconds(400), w.eur, 10_000);
    pull();
    BigDecimal walletBefore = jdbc.queryForObject("SELECT COALESCE(SUM(balance), 0) FROM wallet WHERE customer_id = ?", BigDecimal.class, customerOf(w.budi));
    int fundTxBefore = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", Integer.class, customerOf(w.budi));

    clock.set(ServerTime.toUtc(day.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
    assertThat(nightly.runDay(day)).isTrue();
    assertThat(nightly.status(day).steps().get(2).status()).isEqualTo("DONE");
    // B6-4 起第 ③ 步也跑 TopUP 入金对账：测试配置没配 TopUP 地址，每个客户都查失败、不判（覆盖 0 / M，M 是库里有入金地址的客户数，共享库里不固定）
    assertThat(nightly.status(day).steps().get(2).detail()).startsWith("MT5：一致 3、差异 2；TopUP 入金：覆盖 0 / ")
        // B6-5 起再跑出金付款状态：没配 TopUP 地址都查不通、不判；共享库里应判几张不固定
        .matches("^.* 个客户、一致 0、差异 0；TopUP 出金：覆盖 0 / \\d+ 张、一致 0、差异 0$");
    long budiCust = customerOf(w.budi);
    assertThat(diffs()).containsExactly(
        "AMOUNT_MISMATCH " + mismatch + " " + budiCust + " 100.00 90.00 - - 1",
        "MT5_MISSING " + missing + " " + budiCust + " 50.00 - - - 1");
    assertThat(batch()).isEqualTo("DONE 3 2 4 1 1");
    assertThat(mails()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'RECON_DIFF' AND to_addr = ? AND subject LIKE ?", String.class, RECIPIENT, "%" + day + "%"))
        .contains("MT5_MISSING " + missing).contains("AMOUNT_MISMATCH " + mismatch);
    assertThat(jdbc.queryForObject("SELECT subject FROM mail_outbox WHERE kind = 'RECON_DIFF' AND to_addr = ? AND subject LIKE ?", String.class, RECIPIENT, "%" + day + "%"))
        .isEqualTo("【对账差异】" + day + " MT5：一致 3 条、差异 2 条 / [Reconciliation] " + day + " MT5: 3 matched, 2 differences");
    assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(balance), 0) FROM wallet WHERE customer_id = ?", BigDecimal.class, budiCust)).as("钱包不自动变")
        .isEqualByComparingTo(walletBefore);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", Integer.class, budiCust)).as("不自动建单").isEqualTo(fundTxBefore);

    // 重跑第 ③ 步（crm nightly rerun D --from 3）：差异只更新次数，批次 attempt 2，不再发信
    nightly.rerun(day, 3, "张三", java.util.Map.of());
    assertThat(nightly.runDay(day)).isTrue();
    assertThat(nightly.status(day).steps().get(2).status()).isEqualTo("DONE");
    assertThat(diffs()).containsExactly(
        "AMOUNT_MISMATCH " + mismatch + " " + budiCust + " 100.00 90.00 - - 2",
        "MT5_MISSING " + missing + " " + budiCust + " 50.00 - - - 2");
    assertThat(batch()).isEqualTo("DONE 3 2 4 2 1");
    assertThat(mails()).as("重跑不重复发").isEqualTo(1);
  }

  @Test
  @DisplayName("AC-38-19 AC-08-60 未知账号的成交：不出佣金明细；账号同步在受管组里见过的 → 对账差异一条\"crm 没有这个账号\"（关联号 = 登录号）；"
      + "不受管组（demo\\x，补拉掩码 * 也拉进来了）的号同样有成交 → 不出差异（#114 审查 🔴1）；"
      + "遗留资金 A 第 3 条 ②（并进这条用例，不多造客户）：提醒邮箱\"对账差异\"类一个收件人都没有 → 有差异也不标已发、不发；配上收件人后重跑 → 发一封、标已发")
  void unknownLogin() {
    List<String> others = jdbc.queryForList("SELECT email FROM alert_recipient WHERE category = 'RECON' AND email <> ?", String.class, RECIPIENT);
    jdbc.update("DELETE FROM alert_recipient WHERE category = 'RECON'");
    try {
      long stranger = next();
      long demo = next();
      // 账号同步在受管组里见到 crm 没有的号会写一条 RECON 变更（MtSyncService）；demo\x 组的号同步不管，没有这一行
      jdbc.update("INSERT INTO mt_change (kind, login, field, before_value, after_value, source, severity, status, detected_at) VALUES ('ACCOUNT', ?, 'login', NULL, ?, 'RECON', 'LOW', 'NEW', UTC_TIMESTAMP(3))",
          stranger, String.valueOf(stranger));
      strangers.add(stranger);
      deal(demo, now.minusSeconds(350), 1, 1, w.eur, 10_000, 10_000);
      CommissionCalcMt5Fake.Deal d = deal(stranger, now.minusSeconds(400), 1, 1, w.eur, 10_000, 10_000);
      deal(stranger, now.minusSeconds(300), 1, 1, w.eur, 10_000, 10_000);
      pull();
      refillDone();
      ReconOps.Batch b = recon.runMt5(day);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM commission_item WHERE deal = ?", Integer.class, d.deal())).isZero();
      assertThat(diffs()).containsExactly("UNKNOWN_LOGIN " + stranger + " - - - - - 1");
      assertThat(jdbc.queryForObject("SELECT login FROM recon_diff WHERE server_day = ? AND diff_type = 'UNKNOWN_LOGIN'", Long.class, Date.valueOf(day))).isEqualTo(stranger);
      assertThat(b.diffs()).isEqualTo(1);
      assertThat(b.matched()).as("三笔交易成交本身一致（demo 那笔也在补拉里）").isEqualTo(3);
      // 没收件人：不标已发（变异：没收件人照样写 mailed_utc → 下面重跑后 0 封，本用例失败）
      assertThat(b.mailed()).isFalse();
      assertThat(batch()).endsWith(" 0");
      assertThat(mails()).isZero();
      jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('RECON', ?, UTC_TIMESTAMP(3))", RECIPIENT);
      assertThat(recon.runMt5(day).mailed()).as("配上收件人重跑：发").isTrue();
      assertThat(batch()).endsWith(" 1");
      assertThat(mails()).isEqualTo(1);
    } finally {
      for (String e : others) jdbc.update("INSERT IGNORE INTO alert_recipient (category, email, created_at) VALUES ('RECON', ?, UTC_TIMESTAMP(3))", e);
    }
  }

  @Test
  @DisplayName("F17 MT5 删了 / 改了成交量：有佣金明细的按拿过钱的 IB 一条（关联号 deal:IB、客户 = IB、crm 金额 = 这个 IB 的佣金），没有明细的整笔一条；副本不改")
  void dealMissingAndVolumePerIb() {
    CommissionCalcMt5Fake.Deal gone = out(w.budi, now.minusSeconds(500), w.eur, 10_000);
    CommissionCalcMt5Fake.Deal shrunk = out(w.budi, now.minusSeconds(400), w.eur, 10_000);
    CommissionCalcMt5Fake.Deal goneNoItems = out(w.sari, now.minusSeconds(300), w.eur, 10_000);
    pull();
    assertThat(amounts(gone.deal())).hasSize(3);
    mt5.remove(gone.deal());
    mt5.remove(goneNoItems.deal());
    mt5.replace(new CommissionCalcMt5Fake.Deal(shrunk.deal(), shrunk.login(), shrunk.time(), 1, 1, w.eur, 5_000, 5_000));
    refillDone();
    recon.runMt5(day);
    long aC = jdbc.queryForObject("SELECT customer_id FROM ib_node WHERE id = ?", Long.class, w.a);
    long bC = jdbc.queryForObject("SELECT customer_id FROM ib_node WHERE id = ?", Long.class, w.b);
    long cC = w.cCust;
    assertThat(diffs()).containsExactly(
        // crm-deal-conflict#1：改了成交量的那笔，整天补拉时同一 deal 号内容不同（拉取时记，不按 IB 拆、可能影响佣金；补拉里分页见到两次）；扣回仍走下面的 VOLUME_MISMATCH
        "DEAL_CONFLICT " + shrunk.deal() + " - - - 10000 5000 2",
        "DEAL_MISSING " + gone.deal() + ":" + w.a + " " + aC + " 1.00 - 10000 - 1",
        "DEAL_MISSING " + gone.deal() + ":" + w.b + " " + bC + " 3.00 - 10000 - 1",
        "DEAL_MISSING " + gone.deal() + ":" + w.c + " " + cC + " 6.00 - 10000 - 1",
        "DEAL_MISSING " + goneNoItems.deal() + " " + customerOf(w.sari) + " - - 10000 - 1",
        "VOLUME_MISMATCH " + shrunk.deal() + ":" + w.a + " " + aC + " 1.00 - 10000 5000 1",
        "VOLUME_MISMATCH " + shrunk.deal() + ":" + w.b + " " + bC + " 3.00 - 10000 5000 1",
        "VOLUME_MISMATCH " + shrunk.deal() + ":" + w.c + " " + cC + " 6.00 - 10000 5000 1");
    assertThat(jdbc.queryForObject("SELECT volume_raw FROM deal_copy WHERE deal = ?", Long.class, shrunk.deal())).as("副本不改").isEqualTo(10_000L);
    // #114 审查 🟡3：扣回对象显式写在 ib_id——按 IB 拆的是这个 IB，整笔一条为空（客户是交易员，不能扣回）
    assertThat(jdbc.queryForList("SELECT CONCAT_WS(' ', ref_no, IFNULL(ib_id, '-')) FROM recon_diff WHERE server_day = ? AND party = 'MT5' AND diff_type = 'DEAL_MISSING'"
        // 按数字排（同 diffs()；#228 复审 🟡4，按字符串排时 IB id 跨位数顺序会乱，scripts/check-test-refno-order.mjs 把关）
        + " ORDER BY CAST(SUBSTRING_INDEX(ref_no, ':', 1) AS UNSIGNED), CAST(IF(LOCATE(':', ref_no) > 0, SUBSTRING_INDEX(ref_no, ':', -1), '0') AS UNSIGNED)",
        String.class, Date.valueOf(day))).containsExactly(gone.deal() + ":" + w.a + " " + w.a, gone.deal() + ":" + w.b + " " + w.b, gone.deal() + ":" + w.c + " " + w.c,
            goneNoItems.deal() + " -");
  }

  @Test
  @DisplayName("余额类成交：备注不是 CRM# → \"MT5 后台直接改余额\"（关联号 = deal）；备注 CRM#单号但 crm 单失败 → \"MT5 有、crm 没完成\"；互转两段（第 1 段扣、第 2 段加）都一致")
  void balanceKinds() {
    Instant t = now.minusSeconds(600);
    CommissionCalcMt5Fake.Deal manual = balance(w.budi, t, "manual fix", 10.0);
    String failed = tx("WALLET_TO_MT5", null, w.budi, "40.00", "FAILED", t, t.plusSeconds(5));
    balance(w.budi, t.plusSeconds(1), "CRM#" + failed, 40.0);
    String leg1 = tx("TRANSFER_CHILD", 1, w.budi, "15.00", "DONE", t, t.plusSeconds(5));
    String leg2 = tx("TRANSFER_CHILD", 2, w.sari, "15.00", "DONE", t, t.plusSeconds(6));
    balance(w.budi, t.plusSeconds(2), "CRM#" + leg1, -15.0);
    balance(w.sari, t.plusSeconds(3), "CRM#" + leg2, 15.0);
    pull();
    refillDone();
    ReconOps.Batch b = recon.runMt5(day);
    long budiCust = customerOf(w.budi);
    assertThat(diffs()).containsExactly(
        "CRM_NOT_DONE " + failed + " " + budiCust + " 40.00 40.00 - - 1",
        "MT5_NON_CRM_BALANCE " + manual.deal() + " " + budiCust + " - 10.00 - - 1");
    assertThat(b.matched()).isEqualTo(2);
  }

  @Test
  @DisplayName("同一张单 MT5 执行了两次（#114 审查 🔴2 🟡7）：同一天两笔（合计正好等于 crm 金额）→ \"金额不一致\"；D 日一笔、D+1 日又一笔（各天单看都对得上）→ D 日记\"金额不一致\"、写明别的日子那笔")
  void sameOrderTwice() {
    Instant t = now.minusSeconds(600);
    String twiceSameDay = tx("WALLET_TO_MT5", null, w.budi, "40.00", "DONE", t, t.plusSeconds(5));
    balance(w.budi, t.plusSeconds(1), "CRM#" + twiceSameDay, 20.0);
    balance(w.budi, t.plusSeconds(2), "CRM#" + twiceSameDay, 20.0);
    String twiceCrossDay = tx("WALLET_TO_MT5", null, w.budi, "30.00", "DONE", t, t.plusSeconds(5));
    balance(w.budi, t.plusSeconds(3), "CRM#" + twiceCrossDay, 30.0);
    CommissionCalcMt5Fake.Deal again = balance(w.budi, ServerTime.toUtc(day.plusDays(1).atTime(0, 5), ServerTime.Pass.FIRST), "CRM#" + twiceCrossDay, 30.0);
    pull();
    refillDone();
    // D+1 00:20：定时拉取把 D+1 00:05 那笔也拉进成交副本
    pull();
    assertThat(jdbc.queryForObject("SELECT server_day FROM deal_copy WHERE deal = ?", LocalDate.class, again.deal())).isEqualTo(day.plusDays(1));
    ReconOps.Batch b = recon.runMt5(day);
    long budiCust = customerOf(w.budi);
    assertThat(diffs()).containsExactlyInAnyOrder(
        "AMOUNT_MISMATCH " + twiceCrossDay + " " + budiCust + " 30.00 30.00 - - 1",
        "AMOUNT_MISMATCH " + twiceSameDay + " " + budiCust + " 40.00 40.00 - - 1");
    assertThat(jdbc.queryForObject("SELECT detail FROM recon_diff WHERE server_day = ? AND ref_no = ?", String.class, Date.valueOf(day), twiceCrossDay))
        .contains(again.deal() + "@" + day.plusDays(1));
    assertThat(jdbc.queryForObject("SELECT detail FROM recon_diff WHERE server_day = ? AND ref_no = ?", String.class, Date.valueOf(day), twiceSameDay))
        .contains("这一天有 2 笔");
    assertThat(b.matched()).isZero();

    // crm-fund-dup-detect#1：D+1 日对账（按单号跨日合计）——twiceCrossDay 这一天只有 1 笔（again），加上 D 日那笔共 2 笔 → 照样出差异，
    // 说明里写这一天那笔和 D 日那笔的成交号、跨日合计 60.00；twiceSameDay 改成待人工、D+1 又来 1 笔 → "MT5 有、crm 没完成"，说明里写出 D 日两笔、跨日合计 60.00
    CommissionCalcMt5Fake.Deal third = balance(w.budi, ServerTime.toUtc(day.plusDays(1).atTime(0, 30), ServerTime.Pass.FIRST), "CRM#" + twiceSameDay, 20.0);
    List<String> dDeals = jdbc.queryForList("SELECT CAST(deal AS CHAR) FROM deal_copy WHERE login = ? AND server_day = ? AND JSON_UNQUOTE(raw_json->'$.Comment') = ? ORDER BY deal",
        String.class, w.budi, Date.valueOf(day), "CRM#" + twiceSameDay);
    String crossFirst = jdbc.queryForObject("SELECT CAST(deal AS CHAR) FROM deal_copy WHERE login = ? AND server_day = ? AND JSON_UNQUOTE(raw_json->'$.Comment') = ?",
        String.class, w.budi, Date.valueOf(day), "CRM#" + twiceCrossDay);
    jdbc.update("UPDATE fund_tx SET status = 'MANUAL' WHERE tx_no = ?", twiceSameDay);
    try {
      LocalDate d = day;
      day = d.plusDays(1);
      clock.set(ServerTime.toUtc(day.atTime(1, 0), ServerTime.Pass.FIRST));
      pull();
      refillDone();
      recon.runMt5(day);
      assertThat(diffs()).containsExactly(
          "AMOUNT_MISMATCH " + twiceCrossDay + " " + budiCust + " 30.00 30.00 - - 1",
          "CRM_NOT_DONE " + twiceSameDay + " " + budiCust + " 40.00 20.00 - - 1");
      assertThat(jdbc.queryForObject("SELECT detail FROM recon_diff WHERE server_day = ? AND ref_no = ?", String.class, Date.valueOf(day), twiceCrossDay))
          .contains("这一天 1 笔：" + again.deal()).contains(crossFirst + "@" + d).contains("跨日合计 60.00");
      assertThat(dDeals).hasSize(2);
      assertThat(jdbc.queryForObject("SELECT detail FROM recon_diff WHERE server_day = ? AND ref_no = ?", String.class, Date.valueOf(day), twiceSameDay))
          .contains(dDeals.get(0) + "@" + d).contains(dDeals.get(1) + "@" + d).contains("跨日合计 60.00");
      assertThat(third.deal()).isPositive();
    } finally {
      jdbc.update("UPDATE fund_tx SET status = 'DONE' WHERE tx_no = ?", twiceSameDay); // 不留进行中的资金单（LeftoverRowsGuard 硬规则）
    }
  }

  @Test
  @DisplayName("跨日（任务书反例）：D 日 23:58 建单、D+1 00:19 才成交和完成 → D 日不算差异；D 日 00:00 完成、MT5 成交落在 D−1 日 23:59 → 到别的日子的副本找到，算一致")
  void crossDay() {
    // 时钟放到 D 日 00:10（服务器时间），游标 30 分钟前：前一天 23:59:59 的成交这一轮能拉进副本
    Instant d0010 = ServerTime.toUtc(day.atTime(0, 10), ServerTime.Pass.FIRST);
    clock.set(d0010);
    fixture.cursorAt(d0010.minus(Duration.ofMinutes(30)));
    Instant prevEnd = ServerTime.toUtc(day.minusDays(1).atTime(23, 59, 59), ServerTime.Pass.FIRST);
    String early = tx("WALLET_TO_MT5", null, w.budi, "25.00", "DONE", prevEnd.minusSeconds(60), ServerTime.toUtc(day.atTime(0, 0, 5), ServerTime.Pass.FIRST));
    balance(w.budi, prevEnd, "CRM#" + early, 25.0);
    pull();
    // D 日 23:58 建单，D+1 00:19:30 才完成；MT5 成交在 D+1 00:19（D 日整天补拉里没有，00:20 那轮拉取也还拉不到：只拉现在 − 2 分钟以前的）
    Instant d2358 = ServerTime.toUtc(day.atTime(23, 58), ServerTime.Pass.FIRST);
    String late = tx("WALLET_TO_MT5", null, w.budi, "35.00", "DONE", d2358, ServerTime.toUtc(day.plusDays(1).atTime(0, 19, 30), ServerTime.Pass.FIRST));
    balance(w.budi, ServerTime.toUtc(day.plusDays(1).atTime(0, 19), ServerTime.Pass.FIRST), "CRM#" + late, 35.0);
    refillDone();
    ReconOps.Batch b = recon.runMt5(day);
    assertThat(diffs()).isEmpty();
    assertThat(b.matched()).as("前一天成交的那张").isEqualTo(1);
  }

  @Test
  @DisplayName("补拉分页中途失败：没有完成标记 → 对账不比、批次记失败、不出假差异；重试补拉完成后再对 → 没有差异")
  void partialRefillNoFalseDiffs() {
    // 一页 1000 笔，造 1001 笔（自然流量账号，不计佣，拉得快）：整天补拉要两页
    Instant start = now.minusSeconds(1500);
    for (int i = 0; i < CommissionCalcMt5Fake.MAX + 1; i++) deal(w.sari, start.plusMillis(i * 1000L), 1, 1, w.eur, 100, 100);
    fixture.cursorAt(now.minus(Duration.ofMinutes(40)));
    pull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deal_copy WHERE login = ? AND server_day = ?", Integer.class, w.sari, Date.valueOf(day)))
        .isEqualTo(CommissionCalcMt5Fake.MAX + 1);
    clock.set(ServerTime.toUtc(day.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
    mt5.failBatchCall(2);
    assertThatThrownBy(() -> settle.refill(day)).hasMessageContaining("deal/get_batch");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refill_seen WHERE server_day = ?", Integer.class, Date.valueOf(day))).as("第一页记下了")
        .isEqualTo(CommissionCalcMt5Fake.MAX);
    assertThatThrownBy(() -> recon.runMt5(day)).isInstanceOf(IllegalStateException.class).hasMessageContaining("整天补拉还没完成");
    assertThat(diffs()).as("不拿半截数据比").isEmpty();
    assertThat(batch()).startsWith("FAILED ");

    refillDone();
    ReconOps.Batch b = recon.runMt5(day);
    assertThat(diffs()).isEmpty();
    assertThat(b.matched()).isEqualTo(CommissionCalcMt5Fake.MAX + 1);
    assertThat(batch()).isEqualTo("DONE " + (CommissionCalcMt5Fake.MAX + 1) + " 0 " + (CommissionCalcMt5Fake.MAX + 1) + " 2 0");
  }
}
