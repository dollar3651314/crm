package app.crm.mtsync.internal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.rebate.contract.LockWaits;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * B5-5"只能一个"：组同步和账号同步同时发现同一次改组 → 只一段（{@link GroupSegments}，account_group_log.open_login 唯一键 + 按主键的条件更新）。
 * 真并发：第一个事务写完段不提交，第二个事务排到 account_group_log 的锁上（轮询 data_lock_waits，不用固定 sleep），再放第一个提交。
 * 每个用例用新的登录号（库是共用的），不动别人的行。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b55-seg"})
@ActiveProfiles("test")
class GroupSegmentsConcurrencyTest {
  static final AtomicLong SEQ = new AtomicLong(System.currentTimeMillis() % 1_000_000_000L * 1000 + 777);

  @Autowired
  GroupSegments segments;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;
  @Autowired
  Environment env;

  /** 第一个事务 ensure 完停住，第二个事务同时 ensure；返回两边的结果 */
  GroupSegments.Outcome[] race(long login, String group) throws Exception {
    TransactionTemplate tx = new TransactionTemplate(txm);
    CountDownLatch inside = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<GroupSegments.Outcome> one = pool.submit(() -> tx.execute(s -> {
        GroupSegments.Outcome o = segments.ensure(login, group);
        inside.countDown();
        try {
          release.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return o;
      }));
      assertThat(inside.await(20, TimeUnit.SECONDS)).isTrue();
      Future<GroupSegments.Outcome> two = pool.submit(() -> tx.execute(s -> segments.ensure(login, group)));
      LockWaits.await(env, "account_group_log", 1, List.of(two));
      release.countDown();
      return new GroupSegments.Outcome[] {one.get(20, TimeUnit.SECONDS), two.get(20, TimeUnit.SECONDS)};
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  List<Map<String, Object>> segs(long login) {
    return jdbc.queryForList("SELECT new_group, effective_from_mt5_utc, effective_to_mt5_utc FROM account_group_log WHERE login = ? ORDER BY id", login);
  }

  @Test
  @DisplayName("只能一个：同一次改组两个事务同时发现 → 只关一次旧段、只开一段新段（后到的等先到的提交后改 0 行）")
  void regroupOnlyOnce() throws Exception {
    long login = SEQ.incrementAndGet();
    new TransactionTemplate(txm).executeWithoutResult(s -> assertThat(segments.ensure(login, "real\\std")).isEqualTo(GroupSegments.Outcome.FIRST));
    GroupSegments.Outcome[] r = race(login, "real\\pro");
    assertThat(r).containsExactly(GroupSegments.Outcome.REGROUPED, GroupSegments.Outcome.NONE);
    List<Map<String, Object>> s = segs(login);
    assertThat(s).hasSize(2);
    assertThat(s.get(0).get("new_group")).isEqualTo("real\\std");
    assertThat(s.get(0).get("effective_to_mt5_utc")).isNotNull();
    assertThat(s.get(1).get("new_group")).isEqualTo("real\\pro");
    assertThat(s.get(1).get("effective_from_mt5_utc")).isEqualTo(s.get(0).get("effective_to_mt5_utc"));
    assertThat(s.get(1).get("effective_to_mt5_utc")).isNull();
  }

  @Test
  @DisplayName("只能一个：新账号两个事务同时写第一段 → 只一段（唯一键，后到的撞键当作别人写了，不报错）")
  void firstSegmentOnlyOnce() throws Exception {
    long login = SEQ.incrementAndGet();
    GroupSegments.Outcome[] r = race(login, "real\\std");
    assertThat(r).containsExactly(GroupSegments.Outcome.FIRST, GroupSegments.Outcome.NONE);
    assertThat(segs(login)).hasSize(1);
  }
}
