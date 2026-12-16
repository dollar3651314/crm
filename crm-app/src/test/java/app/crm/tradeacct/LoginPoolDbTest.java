package app.crm.tradeacct;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.tradeacct.api.LoginPool;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * V11 号池：并发取号真多线程（8 线程同时抢），状态机只走合法迁移；被拒/不明的号不被标成已用（技术方案 4.3）。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-login-pool")
@ActiveProfiles("test")
class LoginPoolDbTest {
  @Autowired
  LoginPool pool;
  @Autowired
  JdbcTemplate jdbc;

  /** 本用例碰过的号，用例结束只回滚这几行，不把 100 万行全表 UPDATE 一遍。 */
  private final List<Long> touched = new ArrayList<>();

  @AfterEach
  void resetPool() {
    for (Long login : touched) {
      jdbc.update("UPDATE mt_login_pool SET status = 'FREE', reserved_at = NULL, sent_at = NULL, used_at = NULL, void_reason = NULL, "
          + "opened_order_id = NULL, updated_at = CURRENT_TIMESTAMP(3) WHERE login = ?", login);
    }
    touched.clear();
  }

  @Test
  @DisplayName("V11 已建号池：8000000–8999999 共 100 万个号，初始空闲")
  void seedRange() {
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM mt_login_pool", Long.class);
    Long min = jdbc.queryForObject("SELECT MIN(login) FROM mt_login_pool", Long.class);
    Long max = jdbc.queryForObject("SELECT MAX(login) FROM mt_login_pool", Long.class);
    Long free = jdbc.queryForObject("SELECT COUNT(*) FROM mt_login_pool WHERE status = 'FREE'", Long.class);
    assertThat(total).isEqualTo(1_000_000L);
    assertThat(min).isEqualTo(8_000_000L);
    assertThat(max).isEqualTo(8_999_999L);
    assertThat(free).isEqualTo(total);
  }

  @Test
  @DisplayName("8 线程并发取号：8 个不同号，没有重复、没有超号段；库里只有 8 行 RESERVED")
  void concurrentClaimNoDuplicate() throws Exception {
    int n = 8;
    ExecutorService exec = Executors.newFixedThreadPool(n);
    List<Callable<Long>> jobs = new ArrayList<>();
    for (int i = 0; i < n; i++) jobs.add(() -> pool.claimReserved());
    List<Future<Long>> fs = exec.invokeAll(jobs);
    List<Long> logins = new ArrayList<>();
    for (Future<Long> f : fs) logins.add(f.get());
    exec.shutdown();
    touched.addAll(logins);
    assertThat(new HashSet<>(logins)).hasSize(n);
    assertThat(logins).allMatch(l -> l >= 8_000_000L && l <= 8_999_999L);
    Long reserved = jdbc.queryForObject("SELECT COUNT(*) FROM mt_login_pool WHERE status = 'RESERVED'", Long.class);
    assertThat(reserved).isEqualTo((long) n);
  }

  @Test
  @DisplayName("状态机：预留→已发→已用；明确拒绝作废；超时不明；非法跳转被拒且行不变")
  void stateTransitions() {
    long used = pool.claimReserved();
    touched.add(used);
    pool.markSent(used);
    pool.markUsed(used);
    assertThat(status(used)).isEqualTo(LoginPool.USED);

    long refused = pool.claimReserved();
    touched.add(refused);
    pool.markVoid(refused, "13 Invalid account");
    assertThat(status(refused)).isEqualTo(LoginPool.VOID);
    assertThat(jdbc.queryForObject("SELECT void_reason FROM mt_login_pool WHERE login = ?", String.class, refused))
        .contains("13");

    long unknown = pool.claimReserved();
    touched.add(unknown);
    pool.markUnknown(unknown, "read timeout");
    assertThat(status(unknown)).isEqualTo(LoginPool.UNKNOWN);

    // 作废号不能再被当成成功号
    assertThatThrownBy(() -> pool.markUsed(refused)).isInstanceOf(BizException.class);
    assertThat(status(refused)).isEqualTo(LoginPool.VOID);

    Map<String, Long> counts = pool.counts();
    assertThat(counts.get(LoginPool.USED)).isEqualTo(1L);
    assertThat(counts.get(LoginPool.VOID)).isEqualTo(1L);
    assertThat(counts.get(LoginPool.UNKNOWN)).isEqualTo(1L);
  }

  private String status(long login) {
    return jdbc.queryForObject("SELECT status FROM mt_login_pool WHERE login = ?", String.class, login);
  }
}
