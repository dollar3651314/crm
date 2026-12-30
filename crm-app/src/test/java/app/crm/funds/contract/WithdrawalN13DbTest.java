package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Reviewer;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;

/**
 * 第 6 批 B6-10：出金的 N13 安全提醒（说明书 32 的 E-46，AC-32-09 前半；技术方案 98）。走真的 提交 → 审批中心领取 → 通过，和财务退回钱包；
 * 收件人只来自 SECURITY_ALERT_EMAILS（测试配置 alert1、alert2）。和本包别的出金契约用例同一套上下文。
 * 只数本用例的信：主题里带审批单号 / 出金单号 / 审批人员工号。
 */
class WithdrawalN13DbTest extends WithdrawalPayoutContractSupport {
  static final List<String> SECURITY = List.of("alert1@example.test", "alert2@example.test");

  @Autowired
  WithdrawalPayoutService svc;
  @Autowired
  Environment env;

  /** 主题里含 key 的 N13 提醒，按收件人排 */
  List<String> n13To(String key) {
    return jdbc.queryForList("SELECT to_addr FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? ORDER BY to_addr", String.class, "%" + key + "%");
  }

  String approvalNo(long withdrawalId) {
    return jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, ops.approvalId(withdrawalId));
  }

  /** 每张出金一个新客户（出金提交按客户每分钟限次），钱包先入够这一笔 */
  WithdrawalPayoutOps.View approveBy(Reviewer r, String amount) {
    long customerId = customer(m(amount).add(m("10.00")).toPlainString());
    WithdrawalPayoutOps.View v = ops.submit(customerId, "TRC20", TRON_ADDRESS, m(amount), rid());
    long aid = ops.approvalId(v.id());
    tx(() -> center.claim(r, aid));
    tx(() -> {
      center.approve(r, aid);
      return null;
    });
    return ops.get(v.id());
  }

  private AdminContext finance() {
    return new AdminContext(1, "财务", "finance@example.test", "sa", Set.of("KH-17", "ZJ-05"), "127.0.0.1", null, false, "ALL");
  }

  @Test
  @DisplayName("E-46 出金通过：4,999.99 不发、5,000.00 发一封给每个安全提醒收件人（主题有单号、金额，中英一封）；驳回的 9,000.00 不发")
  void 大额出金通过才提醒() {
    Reviewer r = reviewer();
    WithdrawalPayoutOps.View small = approveBy(r, "4999.99");
    WithdrawalPayoutOps.View big = approveBy(r, "5000.00");
    assertThat(n13To(approvalNo(small.id()))).isEmpty();
    assertThat(n13To(approvalNo(big.id()))).containsExactlyElementsOf(SECURITY);
    String subject = jdbc.queryForObject("SELECT subject FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? LIMIT 1", String.class,
        "%" + approvalNo(big.id()) + "%");
    assertThat(subject).contains("大额审批通过").contains("5000.00 USDT").contains("Large approval");
    assertThat(subject).doesNotContain("4999.99");

    // 驳回不发
    WithdrawalPayoutOps.View v = ops.submit(customer("9100.00"), "TRC20", TRON_ADDRESS, m("9000.00"), rid());
    long aid = ops.approvalId(v.id());
    tx(() -> center.claim(r, aid));
    tx(() -> {
      center.reject(r, aid, "地址不对");
      return null;
    });
    assertThat(n13To(approvalNo(v.id()))).isEmpty();
  }

  @Test
  @DisplayName("E-47 同一审批人当天累计：4,999.99 + 5,000.00 + 9,000.00 = 18,999.99 不发；再通过 1,000.01 到 20,000.00 发一封『跨过 20,000』；再 100.00 不再发；另一位审批人各算各的")
  void 当天累计跨档() {
    Reviewer r = reviewer();
    Reviewer other = reviewer();
    String who = "员工号 " + r.staffId() + "）";
    approveBy(r, "4999.99");
    approveBy(r, "5000.00");
    approveBy(r, "9000.00");
    assertThat(n13To(who)).as("18,999.99 还没到 20,000").isEmpty();
    approveBy(other, "1500.00");
    assertThat(n13To(who)).as("别的审批人通过的不算进来").isEmpty();
    approveBy(r, "1000.01");
    assertThat(n13To(who)).containsExactlyElementsOf(SECURITY);
    String subject = jdbc.queryForObject("SELECT subject FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? LIMIT 1", String.class, "%" + who + "%");
    assertThat(subject).contains("跨过 20,000 USDT").contains("passed 20,000 USDT");
    approveBy(r, "100.00");
    assertThat(n13To(who)).as("同一档只发一次").hasSize(2);
    assertThat(jdbc.queryForMap("SELECT total, alerted_tier FROM approval_day_total WHERE reviewer_id = ?", r.staffId()))
        .satisfies(m -> {
          assertThat((java.math.BigDecimal) m.get("total")).isEqualByComparingTo("20100.00");
          assertThat(((Number) m.get("alerted_tier")).intValue()).isEqualTo(1);
        });
    approveBy(r, "19900.00"); // 20,100.00 + 19,900.00 = 40,000.00：正好到第 2 档
    assertThat(n13To("跨过 40,000 USDT：出金契约审批人（" + who)).as("跨过 40,000 再发一封").containsExactlyElementsOf(SECURITY);
  }

  @Test
  @DisplayName("E-47 并发（闸门 data_lock_waits）：同一审批人当天已通过 10.00，再同时通过两张 10,000.00 → 两张都排在累计行的锁后面，合计 20,010.00、第 1 档只发一封（每个收件人一封），不漏加、不重发")
  void 当天累计并发不漏不重() throws Exception {
    Reviewer r = reviewer();
    String who = "员工号 " + r.staffId() + "）";
    approveBy(r, "10.00");
    java.time.LocalDate day = jdbc.queryForObject("SELECT server_day FROM approval_day_total WHERE reviewer_id = ?", java.time.LocalDate.class, r.staffId());
    long[] aids = new long[2];
    for (int i = 0; i < 2; i++) {
      WithdrawalPayoutOps.View v = ops.submit(customer("10010.00"), "TRC20", TRON_ADDRESS, m("10000.00"), rid());
      aids[i] = ops.approvalId(v.id());
      long aid = aids[i];
      tx(() -> center.claim(r, aid));
    }
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try (WalletGate gate = WalletGate.dayTotal(env, r.staffId(), day)) {
      List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>();
      for (long aid : aids) fs.add(pool.submit(() -> tx(() -> {
        center.approve(r, aid);
        return null;
      })));
      gate.await(2, fs);
      assertThat(gate.waiting()).as("两张都排在累计行的锁上").isEqualTo(2);
      gate.close();
      for (java.util.concurrent.Future<?> f : fs) f.get(30, java.util.concurrent.TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertThat(jdbc.queryForObject("SELECT total FROM approval_day_total WHERE reviewer_id = ?", java.math.BigDecimal.class, r.staffId()))
        .isEqualByComparingTo("20010.00");
    assertThat(n13To(who)).as("跨过 20,000 只发一封").containsExactlyElementsOf(SECURITY);
  }

  @Test
  @DisplayName("E-47 一张单一次跨过两档（当天 0 → 45,000.00）：只发最高一档『跨过 40,000』一封（每个收件人一封），不补发 20,000 那档；累计行记到第 2 档；再通过 100.00 不再发")
  void 一次跨多档只发最高一档() {
    Reviewer r = reviewer();
    String who = "员工号 " + r.staffId() + "）";
    approveBy(r, "45000.00");
    assertThat(n13To(who)).as("只发一封（每个收件人一封）").containsExactlyElementsOf(SECURITY);
    assertThat(n13To("跨过 40,000 USDT：出金契约审批人（" + who)).containsExactlyElementsOf(SECURITY);
    assertThat(n13To("跨过 20,000 USDT：出金契约审批人（" + who)).as("不补发低的那档").isEmpty();
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? LIMIT 1", String.class, "%" + who + "%"))
        .as("合计带千分位、两位小数（TZ-4）").contains("合计 45,000.00 USDT");
    assertThat(jdbc.queryForObject("SELECT alerted_tier FROM approval_day_total WHERE reviewer_id = ?", Integer.class, r.staffId())).isEqualTo(2);
    approveBy(r, "100.00");
    assertThat(n13To(who)).as("45,100.00 还在第 2 档").hasSize(SECURITY.size());
  }

  @Test
  @DisplayName("E-47 并发（当天第一笔，累计行还不存在）：同一审批人同时通过两张 15,000.00（闸门同时放、5 轮）→ 两张都算进去 30,000.00、跨过 20,000 只发一封，不漏加、不重发")
  void 累计行还不存在时两张同时通过() throws Exception {
    for (int round = 0; round < 5; round++) {
      Reviewer r = reviewer();
      String who = "员工号 " + r.staffId() + "）";
      long[] aids = new long[2];
      for (int i = 0; i < 2; i++) {
        WithdrawalPayoutOps.View v = ops.submit(customer("15010.00"), "TRC20", TRON_ADDRESS, m("15000.00"), rid());
        aids[i] = ops.approvalId(v.id());
        long aid = aids[i];
        tx(() -> center.claim(r, aid));
      }
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval_day_total WHERE reviewer_id = ?", Integer.class, r.staffId())).as("开始时还没有累计行").isZero();
      java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
      java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
      try {
        List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>();
        for (long aid : aids) fs.add(pool.submit(() -> {
          start.await(10, java.util.concurrent.TimeUnit.SECONDS);
          return tx(() -> {
            center.approve(r, aid);
            return null;
          });
        }));
        for (java.util.concurrent.Future<?> f : fs) f.get(30, java.util.concurrent.TimeUnit.SECONDS);
      } finally {
        pool.shutdownNow();
      }
      assertThat(jdbc.queryForObject("SELECT total FROM approval_day_total WHERE reviewer_id = ?", java.math.BigDecimal.class, r.staffId()))
          .as("第 " + round + " 轮：两张都算进去").isEqualByComparingTo("30000.00");
      assertThat(n13To(who)).as("第 " + round + " 轮：跨过 20,000 只发一封").containsExactlyElementsOf(SECURITY);
    }
  }

  @Test
  @DisplayName("E-46 TG-1 前退回：付款状态不明满 24 小时、附人工核对结果退回 5,000.00 → 发一封；退回 100.00 不发；没附核对结果被拒 → 不发")
  void tg1前退回大额提醒() {
    TOPUP.loseWithdrawReply = true;
    WithdrawalPayoutOps.View big = approveBy(reviewer(), "5000.00");
    WithdrawalPayoutOps.View small = approveBy(reviewer(), "100.00");
    assertThat(big.status()).isEqualTo("PAYOUT_UNKNOWN");
    for (WithdrawalPayoutOps.View v : List.of(big, small)) {
      jdbc.update("UPDATE fund_tx SET unknown_at_utc=? WHERE id=?", LocalDateTime.now(ZoneOffset.UTC).minusHours(25), v.id());
    }
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> svc.refund(big.id(), "核实失败", null, finance())).hasMessageContaining("核对结果");
    assertThat(n13To(big.txNo())).as("被拒不发").isEmpty();
    svc.refund(big.id(), "核实失败", "TopUP 后台截图", finance());
    svc.refund(small.id(), "核实失败", "TopUP 后台截图", finance());
    assertThat(n13To(big.txNo())).containsExactlyElementsOf(SECURITY);
    assertThat(jdbc.queryForObject("SELECT subject FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? LIMIT 1", String.class, "%" + big.txNo() + "%"))
        .contains("人工核对").contains("5000.00 USDT").doesNotContain("TG-1");
    assertThat(n13To(small.txNo())).isEmpty();
  }
}
