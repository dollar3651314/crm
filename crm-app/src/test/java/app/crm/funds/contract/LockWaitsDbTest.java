package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.testsupport.LockWaits;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;

/**
 * crm-restore-flaky#1：共用闸门工具 {@link LockWaits} 的证明用例。放在这个包只为复用出金契约的测试上下文（不多起一个 Spring 上下文）。
 * <p>CI 诊断（PR #176 第 1 次 CI）：转换线程卡在 {@code UPDATE fund_tx ... WHERE id=973}，data_lock_waits 里请求线程 = 阻塞线程 = 转换线程自己，
 * 闸门线程名下只剩表级 IX——闸门的行锁被页重组搬走、记到了等待者的线程号下。这里用本用例自己造的行把它造出来：
 * 等待者先把同一页上别的行改长（页重组 / 分裂），再去改闸门锁住的那行。旧数法（按阻塞线程号）数到 0，新数法（按阻塞事务）数到 1。
 * 只用一位新客户名下的调账单（已完成，不进任何转换和清单），结束删掉。
 */
class LockWaitsDbTest extends WithdrawalPayoutContractSupport {
  @Autowired
  Environment env;

  long newRow(long customer) {
    String no = "LW" + System.nanoTime() % 1_000_000_000_000L;
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, created_at, updated_at)"
        + " VALUES (?, 'ADJUSTMENT', 'DONE', ?, 1.00, 'MAIN', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", no, customer);
    return jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, no);
  }

  /** performance_schema 里记在某线程名下、锁着某行的行锁条数（迁移账号读） */
  long recordLocksUnder(long thread, long row) throws Exception {
    try (Connection c = LockWaits.connect(env);
        PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM performance_schema.data_locks WHERE THREAD_ID = ? AND LOCK_TYPE = 'RECORD'"
            + " AND OBJECT_NAME = 'fund_tx' AND INDEX_NAME = 'PRIMARY' AND LOCK_DATA = ?")) {
      ps.setLong(1, thread);
      ps.setString(2, String.valueOf(row));
      try (java.sql.ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  /** 闸门：迁移账号另开连接锁住一行，返回连接（调用方关） */
  Connection gate(long id) throws Exception {
    Connection c = LockWaits.connect(env);
    c.setAutoCommit(false);
    try (PreparedStatement ps = c.prepareStatement("SELECT id FROM fund_tx WHERE id = ? FOR UPDATE")) {
      ps.setLong(1, id);
      ps.executeQuery().close();
    }
    return c;
  }

  @Test
  @DisplayName("等待者先改长同一页上的行（页重组搬锁）→ 旧数法（按阻塞线程号）数到 0，LockWaits.waitingFor（按阻塞事务）数到 1；闸门一放等待者做完")
  void countsWaiterAfterPageReorganize() throws Exception {
    long c = customer("0");
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < 60; i++) ids.add(newRow(c));
    long gated = ids.get(ids.size() - 1);
    ExecutorService pool = Executors.newFixedThreadPool(1);
    try (Connection g = gate(gated)) {
      long tid = LockWaits.threadId(g);
      List<Future<?>> fs = new ArrayList<>();
      // 等待者：同一事务里先把前面 59 行的 reason 改成 500 字（行变长、页放不下 → 重组 / 分裂），再改闸门那行
      fs.add(pool.submit(() -> tx(() -> {
        jdbc.update("UPDATE fund_tx SET reason = REPEAT('y', 500) WHERE customer_id = ? AND id < ?", c, gated);
        return jdbc.update("UPDATE fund_tx SET reason = 'z' WHERE id = ?", gated);
      })));
      LockWaits.await(env, tid, () -> LockWaits.waitingFor(env, tid), 1, fs, "等闸门的事务");
      assertThat(fs.get(0).isDone()).as("等待者排在闸门后面，还没做完").isFalse();
      assertThat(LockWaits.waitingFor(env, tid)).as("新数法：按阻塞事务，等待者 1 个").isEqualTo(1);
      assertThat(LockWaits.waitingByBlockingThreadLegacy(env, tid))
          .as("旧数法：锁被搬过、挂到等待者名下，按闸门线程号数到 0（证明本用例真造出了 CI 上的场景）").isZero();
      g.rollback();
      assertThat(fs.get(0).get(30, TimeUnit.SECONDS)).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT reason FROM fund_tx WHERE id = ?", String.class, gated)).as("闸门放开后等待者改到了那行").isEqualTo("z");
    } finally {
      pool.shutdownNow();
      jdbc.update("DELETE FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c);
    }
  }

  @Test
  @DisplayName("反过来：闸门自己改长同一页上的行，把第三个事务 T 的行锁搬到闸门线程名下；排在 T 后面的等待者不算等闸门（认闸门事务只看表锁，不看行锁）")
  void lockMovedOntoGateThreadNotCounted() throws Exception {
    long c = customer("0");
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < 60; i++) ids.add(newRow(c));
    long tRow = ids.get(ids.size() - 1);
    long gRow = ids.get(0);
    ExecutorService pool = Executors.newFixedThreadPool(1);
    try (Connection t = gate(tRow); Connection g = gate(gRow)) {
      long gid = LockWaits.threadId(g);
      // 闸门把同一页上别的行（不含 T 锁住的那行）改长 → 页重组 / 分裂，T 的行锁被搬、记到闸门线程名下
      try (PreparedStatement ps = g.prepareStatement("UPDATE fund_tx SET reason = REPEAT('y', 500) WHERE customer_id = ? AND id > ? AND id < ?")) {
        ps.setLong(1, c);
        ps.setLong(2, gRow);
        ps.setLong(3, tRow);
        ps.executeUpdate();
      }
      List<Future<?>> fs = new ArrayList<>();
      fs.add(pool.submit(() -> tx(() -> jdbc.update("UPDATE fund_tx SET reason = 'w' WHERE id = ?", tRow))));
      LockWaits.await(env, LockWaits.threadId(t), () -> LockWaits.waitingAny(env), 1, fs, "在等的事务");
      assertThat(recordLocksUnder(gid, tRow)).as("T 的行锁确实挂到了闸门线程名下（证明场景造出来了）").isPositive();
      assertThat(LockWaits.waitingFor(env, gid)).as("等待者等的是 T，不算等闸门").isZero();
      t.rollback();
      g.rollback();
      assertThat(fs.get(0).get(30, TimeUnit.SECONDS)).isEqualTo(1);
    } finally {
      pool.shutdownNow();
      jdbc.update("DELETE FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c);
    }
  }

  @Test
  @DisplayName("对照：等待者不改别的行 → 新数法数到 1；旧数法至多 1（同一页上别的线程改长行也会搬锁，旧数法可能是 0，所以不要求它是 1）")
  void countsWaiterWithoutReorganize() throws Exception {
    long c = customer("0");
    long gated = newRow(c);
    ExecutorService pool = Executors.newFixedThreadPool(1);
    try (Connection g = gate(gated)) {
      long tid = LockWaits.threadId(g);
      List<Future<?>> fs = new ArrayList<>();
      fs.add(pool.submit(() -> tx(() -> jdbc.update("UPDATE fund_tx SET reason = 'z' WHERE id = ?", gated))));
      LockWaits.await(env, tid, () -> LockWaits.waitingFor(env, tid), 1, fs, "等闸门的事务");
      assertThat(LockWaits.waitingFor(env, tid)).isEqualTo(1);
      // 原来断言旧数法 = 1：#171 的 CI（staging b2f7219 合进去后）数到 0——这一行所在的页被别的线程（测试上下文里的定时任务等）改动时同样会搬锁，
      // 正是本修复要绕开的现象；旧数法只保证不多数
      assertThat(LockWaits.waitingByBlockingThreadLegacy(env, tid)).isBetween(0L, 1L);
      g.rollback();
      assertThat(fs.get(0).get(30, TimeUnit.SECONDS)).isEqualTo(1);
    } finally {
      pool.shutdownNow();
      jdbc.update("DELETE FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c);
    }
  }

  @Test
  @DisplayName("机器检查：测试代码里按阻塞线程号数等待者只许出现在 LockWaits 里（别处一律用 LockWaits.waitingFor）")
  void noBlockingThreadCountsOutsideLockWaits() throws Exception {
    String col = "BLOCKING_" + "THREAD_ID"; // 拆开写，本文件自己不算
    List<String> bad = new ArrayList<>();
    try (Stream<Path> files = Files.walk(Path.of("src/test/java"))) {
      for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
        if (f.endsWith(Path.of("app/crm/testsupport/LockWaits.java"))) continue;
        if (Files.readString(f).contains(col)) bad.add(f.toString());
      }
    }
    assertThat(bad).as("改用 app.crm.testsupport.LockWaits（按阻塞事务认，页重组后线程号不可靠）").isEmpty();
  }
}
