package app.crm.recon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.customer.api.Customers;
import app.crm.recon.api.ReconDiffs;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 第 3 批 B3-4 我方登记：recon 的 api 记对账差异（recon_diff，唯一 (server_day, party, diff_type, ref_no)，重跑只更新不新增，技术方案 7.3）。
 * 表在外包 B3-4 的 V25 里建：本分支单独基于 staging 时这个类红，合进外包分支后绿。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-recon-diffs")
@ActiveProfiles("test")
class ReconDiffsDbTest {
  @Autowired
  ReconDiffs diffs;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;

  private long customer() {
    String email = "recon-" + System.nanoTime() + "@example.test";
    return customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "对账客户",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 17, 2, 0)));
  }

  private ReconDiffs.NewDiff missing(LocalDate day, String ev, long c, String detail) {
    return new ReconDiffs.NewDiff(day, ReconDiffs.PARTY_TOPUP, ReconDiffs.TOPUP_MISSING, ev, c, null, null, new BigDecimal("100.12"),
        "100.123456", detail);
  }

  private long rows(String ref) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE ref_no = ?", Long.class, ref);
  }

  @Test
  @DisplayName("连记两轮同一条差异：第一次 true、第二次 false，只有一行；seen_count = 2，状态 / 金额 / 说明保持第一次的")
  void twoRoundsOneRow() {
    long c = customer();
    String ev = "ev-" + System.nanoTime();
    LocalDate day = LocalDate.of(2026, 12, 17);
    assertThat(diffs.record(missing(day, ev, c, "第一轮"))).isTrue();
    assertThat(diffs.record(missing(day, ev, c, "第二轮"))).isFalse();
    assertThat(rows(ev)).isEqualTo(1);
    Map<String, Object> r = jdbc.queryForMap("SELECT party, diff_type, status, seen_count, customer_id, fund_tx_id, crm_amount, party_amount,"
        + " party_amount_raw, detail, CAST(server_day AS CHAR) AS day, found_at_utc, last_seen_at_utc FROM recon_diff WHERE ref_no = ?", ev);
    assertThat(r.get("party")).isEqualTo("TOPUP");
    assertThat(r.get("diff_type")).isEqualTo("TOPUP_MISSING");
    assertThat(r.get("status")).isEqualTo(ReconDiffs.OPEN);
    assertThat(((Number) r.get("seen_count")).intValue()).isEqualTo(2);
    assertThat(((Number) r.get("customer_id")).longValue()).isEqualTo(c);
    assertThat(r.get("fund_tx_id")).isNull();
    assertThat(r.get("crm_amount")).isNull();
    assertThat((BigDecimal) r.get("party_amount")).isEqualByComparingTo("100.12");
    assertThat(r.get("party_amount_raw")).isEqualTo("100.123456");
    assertThat(r.get("detail")).isEqualTo("第一轮");
    assertThat(r.get("day")).isEqualTo("2026-12-17");
    assertThat(r.get("found_at_utc")).isNotNull();
    assertThat(r.get("last_seen_at_utc")).isNotNull();
  }

  @Test
  @DisplayName("唯一键四个部分任一不同就是另一条：换服务器日、换类型各多一行")
  void keyParts() {
    long c = customer();
    String ev = "ev-" + System.nanoTime();
    assertThat(diffs.record(missing(LocalDate.of(2026, 12, 17), ev, c, null))).isTrue();
    assertThat(diffs.record(missing(LocalDate.of(2026, 12, 18), ev, c, null))).isTrue();
    assertThat(diffs.record(new ReconDiffs.NewDiff(LocalDate.of(2026, 12, 17), ReconDiffs.PARTY_TOPUP, ReconDiffs.TOPUP_REVERSED, ev, c, null,
        new BigDecimal("100.12"), null, null, "冲正"))).isTrue();
    assertThat(rows(ev)).isEqualTo(3);
  }

  @Test
  @DisplayName("参数不合法（日子 / 对账方 / 类型 / 关联号为空、对账方不认识、关联号超长）：抛错、不写；说明超长截到 500 字")
  void badInput() {
    long c = customer();
    String ev = "ev-" + System.nanoTime();
    LocalDate day = LocalDate.of(2026, 12, 17);
    assertThatThrownBy(() -> diffs.record(missing(null, ev, c, null))).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> diffs.record(new ReconDiffs.NewDiff(day, "BANK", ReconDiffs.TOPUP_MISSING, ev, c, null, null, null, null, null)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> diffs.record(new ReconDiffs.NewDiff(day, ReconDiffs.PARTY_TOPUP, " ", ev, c, null, null, null, null, null)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> diffs.record(missing(day, "", c, null))).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> diffs.record(missing(day, "x".repeat(129), c, null))).isInstanceOf(IllegalArgumentException.class);
    assertThat(rows(ev)).isZero();
    assertThat(diffs.record(missing(day, ev, c, "长".repeat(600)))).isTrue();
    assertThat(jdbc.queryForObject("SELECT CHAR_LENGTH(detail) FROM recon_diff WHERE ref_no = ?", Integer.class, ev)).isEqualTo(500);
  }

  @Test
  @DisplayName("两轮扫描并发记同一条差异（8 线程，真多线程 5 轮）：只有 1 个返回 true，只有一行，seen_count = 8")
  void concurrentOneRow() throws Exception {
    long c = customer();
    for (int round = 0; round < 5; round++) {
      String ev = "ev-" + System.nanoTime() + "-" + round;
      ExecutorService pool = Executors.newFixedThreadPool(8);
      CountDownLatch go = new CountDownLatch(1);
      List<Future<Boolean>> fs = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        fs.add(pool.submit(() -> {
          go.await();
          return diffs.record(missing(LocalDate.of(2026, 12, 17), ev, c, null));
        }));
      }
      go.countDown();
      int news = 0;
      for (Future<Boolean> f : fs) if (f.get(30, TimeUnit.SECONDS)) news++;
      pool.shutdown();
      assertThat(news).as("第 %d 轮", round).isEqualTo(1);
      assertThat(rows(ev)).as("第 %d 轮", round).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT seen_count FROM recon_diff WHERE ref_no = ?", Integer.class, ev)).as("第 %d 轮", round).isEqualTo(8);
    }
  }

  @Autowired
  org.springframework.transaction.PlatformTransactionManager txm;

  private ReconDiffs.NewDiff conflict(LocalDate day, String deal, String detail) {
    return new ReconDiffs.NewDiff(day, ReconDiffs.PARTY_MT5, ReconDiffs.DEAL_CONFLICT, deal, null, null, null, null, null, detail);
  }

  @Test
  @DisplayName("crm-batch-b#1（遗留 返佣与IB B1）：成交内容冲突两轮同时算出同一个 #n（另一轮先提交、本轮的快照看不到）——本轮换成 #n+1 另记一条，不丢；内容一样的按又见到一次")
  void contentConflictRaceTakesNextNumber() {
    LocalDate day = LocalDate.of(2026, 12, 17);
    String deal = String.valueOf(900_000_000L + (System.nanoTime() % 100_000_000L));
    assertThat(diffs.recordContentConflict(conflict(day, deal, "内容 A"))).isEqualTo(deal);
    var outer = new org.springframework.transaction.support.TransactionTemplate(txm);
    var inner = new org.springframework.transaction.support.TransactionTemplate(txm);
    inner.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    String[] got = new String[2];
    outer.executeWithoutResult(s -> {
      // 本轮先读一次，定下快照（只看得到 deal 那一条）
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE ref_no LIKE ?", Long.class, deal + "%")).isEqualTo(1);
      // 另一轮（另一个连接）先记了内容 B，拿走 deal#2 并提交
      inner.executeWithoutResult(s2 -> got[0] = diffs.recordContentConflict(conflict(day, deal, "内容 B")));
      // 本轮内容 C：快照里看不到 #2，也会算出 #2——撞键后要换 #3
      got[1] = diffs.recordContentConflict(conflict(day, deal, "内容 C"));
    });
    assertThat(got).containsExactly(deal + "#2", deal + "#3");
    assertThat(jdbc.queryForList("SELECT CONCAT(ref_no, '=', detail) FROM recon_diff WHERE ref_no LIKE ? ORDER BY id", String.class, deal + "%"))
        .containsExactly(deal + "=内容 A", deal + "#2=内容 B", deal + "#3=内容 C");

    // 同样的竞争，但本轮的内容和另一轮一样：不另记，按又见到一次（seen_count + 1），返回 null（不再提醒）
    outer.executeWithoutResult(s -> {
      jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE ref_no LIKE ?", Long.class, deal + "%");
      inner.executeWithoutResult(s2 -> got[0] = diffs.recordContentConflict(conflict(day, deal, "内容 D")));
      got[1] = diffs.recordContentConflict(conflict(day, deal, "内容 D"));
    });
    assertThat(got[0]).isEqualTo(deal + "#4");
    assertThat(got[1]).isNull();
    assertThat(jdbc.queryForObject("SELECT seen_count FROM recon_diff WHERE ref_no = ?", Integer.class, deal + "#4")).isEqualTo(2);
    assertThat(rows(deal + "#5")).isZero();
    // 号被占、内容不同那几次（本轮 C 撞 deal、deal#2；D 撞 deal、#2、#3）不改那一行：次数还是 1
    assertThat(jdbc.queryForList("SELECT CONCAT(ref_no, '=', seen_count) FROM recon_diff WHERE ref_no IN (?, ?, ?) ORDER BY id", String.class,
        deal, deal + "#2", deal + "#3")).containsExactly(deal + "=1", deal + "#2=1", deal + "#3=1");
    jdbc.update("DELETE FROM recon_diff WHERE ref_no LIKE ?", deal + "%");
  }

  @Test
  @DisplayName("#339 审查 🟡2：4 个线程同时给同一笔成交记 4 份不同内容——成功的各占一个号不重号；被 MySQL 选中死锁 / 锁等待失败的整轮回滚（同事务的标记行也没有），下一轮补上，最后 4 份都在、号连续")
  void contentConflictFourThreads() throws Exception {
    LocalDate day = LocalDate.of(2026, 12, 17);
    String deal = String.valueOf(800_000_000L + (System.nanoTime() % 100_000_000L));
    String mark = "mk-" + deal;
    int threads = 4;
    var tt = new org.springframework.transaction.support.TransactionTemplate(txm);
    CountDownLatch go = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Future<String>> fs = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        String content = "线程 " + i;
        fs.add(pool.submit(() -> {
          go.await();
          try {
            // 一轮 = 记差异 + 同一事务里的另一行（代替真代码里的提醒）；失败时两样都要回滚
            return tt.execute(s -> {
              String ref = diffs.recordContentConflict(conflict(day, deal, content));
              diffs.recordWithoutCustomer(new ReconDiffs.NewDiff(day, ReconDiffs.PARTY_MT5, ReconDiffs.DEAL_CONFLICT, mark + "-" + content.hashCode(),
                  null, null, null, null, null, content));
              return ref;
            });
          } catch (org.springframework.dao.PessimisticLockingFailureException e) {
            return "FAILED:" + content;
          }
        }));
      }
      go.countDown();
      List<String> got = new ArrayList<>();
      for (Future<String> f : fs) got.add(f.get(60, TimeUnit.SECONDS));
      List<String> failed = got.stream().filter(g -> g.startsWith("FAILED:")).map(g -> g.substring(7)).toList();
      List<String> ok = got.stream().filter(g -> !g.startsWith("FAILED:")).toList();
      assertThat(ok).as("成功的不重号").doesNotHaveDuplicates().doesNotContainNull();
      for (String c : failed) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE ref_no LIKE ? AND detail = ?", Long.class, deal + "%", c))
            .as("失败的 %s 整轮回滚：差异没记", c).isZero();
        assertThat(rows(mark + "-" + c.hashCode())).as("失败的 %s 整轮回滚：同事务的标记行也没有", c).isZero();
      }
      // 下一轮（真代码里是下一次拉成交又见到这笔）补上
      for (String c : failed) assertThat(diffs.recordContentConflict(conflict(day, deal, c))).isNotNull();
      List<String> all = jdbc.queryForList("SELECT ref_no FROM recon_diff WHERE ref_no = ? OR ref_no LIKE ?", String.class, deal, deal + "#%");
      assertThat(all).containsExactlyInAnyOrder(deal, deal + "#2", deal + "#3", deal + "#4");
      assertThat(jdbc.queryForList("SELECT detail FROM recon_diff WHERE ref_no = ? OR ref_no LIKE ?", String.class, deal, deal + "#%"))
          .containsExactlyInAnyOrder("线程 0", "线程 1", "线程 2", "线程 3");
    } finally {
      pool.shutdownNow();
      jdbc.update("DELETE FROM recon_diff WHERE ref_no LIKE ? OR ref_no LIKE ?", deal + "%", mark + "%");
    }
  }

  @Test
  @DisplayName("#339 复审 🟡：一轮的第二步确定失败（强行抛错）→ 差异和同事务的标记行一起回滚；下一轮补上、占的还是同一个号")
  void contentConflictRoundFailsRollsBack() {
    LocalDate day = LocalDate.of(2026, 12, 17);
    String deal = String.valueOf(900_000_000L + (System.nanoTime() % 100_000_000L));
    String mark = "mk-" + deal;
    var tt = new org.springframework.transaction.support.TransactionTemplate(txm);
    try {
      assertThat(diffs.recordContentConflict(conflict(day, deal, "第一次"))).isEqualTo(deal);
      assertThatThrownBy(() -> tt.executeWithoutResult(s -> {
        assertThat(diffs.recordContentConflict(conflict(day, deal, "第二次"))).isEqualTo(deal + "#2");
        diffs.recordWithoutCustomer(new ReconDiffs.NewDiff(day, ReconDiffs.PARTY_MT5, ReconDiffs.DEAL_CONFLICT, mark,
            null, null, null, null, null, "第二次"));
        assertThat(rows(deal + "#2")).as("事务里看得见自己写的").isEqualTo(1);
        throw new IllegalStateException("第二步失败（测试注入）");
      })).isInstanceOf(IllegalStateException.class).hasMessageContaining("测试注入");
      assertThat(rows(deal + "#2")).as("失败的一轮整轮回滚：差异没记").isZero();
      assertThat(rows(mark)).as("失败的一轮整轮回滚：同事务的标记行也没有").isZero();
      assertThat(rows(deal)).as("之前那一轮提交了的不受影响").isEqualTo(1);
      assertThat(diffs.recordContentConflict(conflict(day, deal, "第二次"))).as("下一轮补上，还是 #2").isEqualTo(deal + "#2");
    } finally {
      jdbc.update("DELETE FROM recon_diff WHERE ref_no LIKE ? OR ref_no = ?", deal + "%", mark);
    }
  }
}
