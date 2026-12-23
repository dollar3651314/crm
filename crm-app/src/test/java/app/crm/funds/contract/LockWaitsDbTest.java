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
 * 闸门线程名下只剩表级 IX——闸门的行锁被页重组搬走、记到了等待者的线程号下。这里把它造出来：
 * 等待者先把同一页上别的行改长（页重组 / 分裂），再去改闸门锁住的那行。旧数法（按阻塞线程号）数到 0，新数法（按阻塞事务）数到 1。
 * <p>每条用例用**自己现建的表**（迁移账号建、用完删），表里只有本用例的行：同一页上不会有别的线程（测试上下文里的定时任务等）改动、
 * 把锁搬走——#171 的 CI 上对照用例在 fund_tx 上就是这样数到 0 的（PR #180）。所以"不重组时旧数法 = 1""重组后 = 0"都是确定值。
 * 所有连接都走迁移账号（运行账号对现建的表没有权限）。
 */
class LockWaitsDbTest extends WithdrawalPayoutContractSupport {
  @Autowired
  Environment env;

  /** 现建一张只给本用例用的表，插 n 行（reason 都是空串），返回表名 */
  String probe(int n) throws Exception {
    String t = "lw_probe_" + Long.toHexString(System.nanoTime());
    try (Connection c = LockWaits.connect(env); java.sql.Statement st = c.createStatement()) {
      st.execute("CREATE TABLE " + t + " (id BIGINT PRIMARY KEY AUTO_INCREMENT, reason VARCHAR(600) NOT NULL DEFAULT '') ENGINE=InnoDB");
      StringBuilder sql = new StringBuilder("INSERT INTO " + t + " (reason) VALUES ('')");
      for (int i = 1; i < n; i++) sql.append(",('')");
      st.execute(sql.toString());
    }
    return t;
  }

  void drop(String t) throws Exception {
    try (Connection c = LockWaits.connect(env); java.sql.Statement st = c.createStatement()) {
      st.execute("DROP TABLE IF EXISTS " + t);
    }
  }

  /** 迁移账号另开连接、开事务，锁住表 t 的第 id 行，返回连接（调用方关） */
  Connection gate(String t, long id) throws Exception {
    Connection c = LockWaits.connect(env);
    c.setAutoCommit(false);
    try (PreparedStatement ps = c.prepareStatement("SELECT id FROM " + t + " WHERE id = ? FOR UPDATE")) {
      ps.setLong(1, id);
      ps.executeQuery().close();
    }
    return c;
  }

  /** 迁移账号的一个事务里依次执行这些语句（带一个 long 参数），提交，返回最后一条改到的行数 */
  int txn(String[] sqls, long[] args) throws Exception {
    try (Connection c = LockWaits.connect(env)) {
      c.setAutoCommit(false);
      int n = 0;
      for (int i = 0; i < sqls.length; i++) {
        try (PreparedStatement ps = c.prepareStatement(sqls[i])) {
          if (args[i] >= 0) ps.setLong(1, args[i]);
          n = ps.executeUpdate();
        }
      }
      c.commit();
      return n;
    }
  }

  /** 表 t 上在等的锁请求条数（只看本用例的表，不受别处影响） */
  long waitsOn(String t) throws java.sql.SQLException {
    try (Connection c = LockWaits.connect(env);
        PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM performance_schema.data_lock_waits w"
            + " JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID WHERE l.OBJECT_NAME = ?")) {
      ps.setString(1, t);
      try (java.sql.ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  /** 记在某线程名下、锁着表 t 第 row 行的行锁条数 */
  long recordLocksUnder(String t, long thread, long row) throws Exception {
    try (Connection c = LockWaits.connect(env);
        PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM performance_schema.data_locks WHERE THREAD_ID = ? AND LOCK_TYPE = 'RECORD'"
            + " AND OBJECT_NAME = ? AND INDEX_NAME = 'PRIMARY' AND LOCK_DATA = ?")) {
      ps.setLong(1, thread);
      ps.setString(2, t);
      ps.setString(3, String.valueOf(row));
      try (java.sql.ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  String reason(String t, long id) throws Exception {
    try (Connection c = LockWaits.connect(env); PreparedStatement ps = c.prepareStatement("SELECT reason FROM " + t + " WHERE id = ?")) {
      ps.setLong(1, id);
      try (java.sql.ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getString(1);
      }
    }
  }

  @Test
  @DisplayName("等待者先改长同一页上的行（页重组搬锁）→ 旧数法（按阻塞线程号）数到 0，LockWaits.waitingFor（按阻塞事务）数到 1；闸门一放等待者做完")
  void countsWaiterAfterPageReorganize() throws Exception {
    String t = probe(60);
    ExecutorService pool = Executors.newFixedThreadPool(1);
    try (Connection g = gate(t, 60)) {
      long tid = LockWaits.threadId(g);
      List<Future<Integer>> fs = new ArrayList<>();
      // 等待者：同一事务里先把前面 59 行的 reason 改成 500 字（行变长、页放不下 → 重组 / 分裂），再改闸门那行
      fs.add(pool.submit(() -> txn(new String[] {"UPDATE " + t + " SET reason = REPEAT('y', 500) WHERE id < ?", "UPDATE " + t + " SET reason = 'z' WHERE id = ?"}, new long[] {60, 60})));
      LockWaits.await(env, tid, () -> LockWaits.waitingFor(env, tid), 1, fs, "等闸门的事务");
      assertThat(fs.get(0).isDone()).as("等待者排在闸门后面，还没做完").isFalse();
      assertThat(LockWaits.waitingFor(env, tid)).as("新数法：按阻塞事务，等待者 1 个").isEqualTo(1);
      assertThat(LockWaits.waitingByBlockingThreadLegacy(env, tid))
          .as("旧数法：锁被搬过、挂到等待者名下，按闸门线程号数到 0（证明本用例真造出了 CI 上的场景）").isZero();
      g.rollback();
      assertThat(fs.get(0).get(30, TimeUnit.SECONDS)).isEqualTo(1);
      assertThat(reason(t, 60)).as("闸门放开后等待者改到了那行").isEqualTo("z");
    } finally {
      pool.shutdownNow();
      drop(t);
    }
  }

  @Test
  @DisplayName("反过来：闸门自己改长同一页上的行，把第三个事务 T 的行锁搬到闸门线程名下；排在 T 后面的等待者不算等闸门（认闸门事务只看表锁，不看行锁）")
  void lockMovedOntoGateThreadNotCounted() throws Exception {
    String t = probe(60);
    ExecutorService pool = Executors.newFixedThreadPool(1);
    try (Connection tc = gate(t, 60); Connection g = gate(t, 1)) {
      long gid = LockWaits.threadId(g);
      // 闸门把同一页上别的行（不含 T 锁住的第 60 行）改长 → 页重组 / 分裂，T 的行锁被搬、记到闸门线程名下
      try (PreparedStatement ps = g.prepareStatement("UPDATE " + t + " SET reason = REPEAT('y', 500) WHERE id > 1 AND id < ?")) {
        ps.setLong(1, 60);
        ps.executeUpdate();
      }
      List<Future<Integer>> fs = new ArrayList<>();
      fs.add(pool.submit(() -> txn(new String[] {"UPDATE " + t + " SET reason = 'w' WHERE id = ?"}, new long[] {60})));
      LockWaits.await(env, LockWaits.threadId(tc), () -> waitsOn(t), 1, fs, "在等的事务");
      assertThat(recordLocksUnder(t, gid, 60)).as("T 的行锁确实挂到了闸门线程名下（证明场景造出来了）").isPositive();
      assertThat(LockWaits.waitingFor(env, gid)).as("等待者等的是 T，不算等闸门").isZero();
      tc.rollback();
      g.rollback();
      assertThat(fs.get(0).get(30, TimeUnit.SECONDS)).isEqualTo(1);
    } finally {
      pool.shutdownNow();
      drop(t);
    }
  }

  @Test
  @DisplayName("对照：表里只有本用例的行、等待者不改别的行（页不重组）→ 新旧两种数法都数到 1")
  void countsWaiterWithoutReorganize() throws Exception {
    String t = probe(60);
    ExecutorService pool = Executors.newFixedThreadPool(1);
    try (Connection g = gate(t, 60)) {
      long tid = LockWaits.threadId(g);
      List<Future<Integer>> fs = new ArrayList<>();
      fs.add(pool.submit(() -> txn(new String[] {"UPDATE " + t + " SET reason = 'z' WHERE id = ?"}, new long[] {60})));
      LockWaits.await(env, tid, () -> LockWaits.waitingFor(env, tid), 1, fs, "等闸门的事务");
      assertThat(LockWaits.waitingFor(env, tid)).isEqualTo(1);
      assertThat(LockWaits.waitingByBlockingThreadLegacy(env, tid)).isEqualTo(1);
      g.rollback();
      assertThat(fs.get(0).get(30, TimeUnit.SECONDS)).isEqualTo(1);
    } finally {
      pool.shutdownNow();
      drop(t);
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

  @Test
  @DisplayName("诊断里有各账号空闲连接（Sleep）数和所有池合计（#190 审查 🟡2）：本用例拿着 3 个空闲连接，有账号 Sleep ≥ 3（诊断自己那条在跑语句、不算），池合计总数 ≥ 1")
  void diagnoseShowsSleepAndPoolTotals() throws Exception {
    try (Connection a = LockWaits.connect(env); Connection b2 = LockWaits.connect(env); Connection c3 = LockWaits.connect(env)) {
      String d = LockWaits.diagnose(env, LockWaits.threadId(a));
      assertThat(d).contains("[各账号空闲连接（Sleep）数 / 连接总数").contains("所有池合计 | ");
      String sleepBlock = d.substring(d.indexOf("[各账号空闲连接（Sleep）数"), d.indexOf("[本 JVM 的连接池"));
      assertThat(sleepBlock.lines().skip(1).anyMatch(l -> l.matches("  \\S+ \\| ([3-9]|[1-9]\\d+) \\| [1-9]\\d*"))).as(sleepBlock).isTrue();
      String total = d.lines().filter(l -> l.startsWith("  所有池合计 | ")).findFirst().orElseThrow();
      assertThat(total).as(total).matches("  所有池合计 \\| \\d+ / \\d+ / [1-9]\\d* / \\d+（.*");
    }
  }
}
