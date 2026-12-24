package app.crm.customer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.customer.api.Customers;
import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * crm-rule15-legacy#1 PR②（规则 15 #11，主会话 12-23 定方案 C）：站内信 {@link Customers#addNotice} 不再普通读客户行的 status，
 * 用本事务锁客户行时加锁读出、存在 {@code CustomerLocks} 里的状态；本事务自己改状态（{@link Customers#setStatus}）同步更新；
 * 本事务没锁这位客户（或不在事务里）直接报错——生产也报，不只测试断言。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-notice-held-status")
@ActiveProfiles("test")
// #145 收尾（主会话 12-24 授权改别人用例，只改收尾不改断言）：类结束把本类造的、能删的客户 / 员工 / 资金单删掉，只增表挡住的留下进名单
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class CustomerNoticeHeldStatusDbTest {
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;

  private long customer() {
    String email = "notice-held" + System.nanoTime() + "@example.test";
    return customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "站内信状态",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 23, 2, 0)));
  }

  private int notices(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ?", Integer.class, customerId);
  }

  private boolean notice(long customerId) {
    return customers.addNotice(customerId, "R15-11", "标题", "Title", "正文", "Body");
  }

  @Test
  @DisplayName("同一事务里先把客户改成 DISABLED 再写站内信：按改后的状态，不写")
  void disabledInSameTxIsSeen() {
    long c = customer();
    Boolean wrote = new TransactionTemplate(txm).execute(s -> {
      customers.lockForUpdate(c);
      customers.setStatus(c, Customers.DISABLED, "SYSTEM", null, LocalDateTime.now());
      return notice(c);
    });
    assertThat(wrote).isFalse();
    assertThat(notices(c)).isZero();
  }

  @Test
  @DisplayName("锁住时已停用、同一事务里恢复成正常再写：按改后的状态，写")
  void reEnabledInSameTxIsSeen() {
    long c = customer();
    jdbc.update("UPDATE customer SET status = 'DISABLED' WHERE id = ?", c);
    Boolean wrote = new TransactionTemplate(txm).execute(s -> {
      customers.lockForUpdate(c);
      boolean before = notice(c);
      customers.setStatus(c, Customers.ACTIVE, "SYSTEM", null, LocalDateTime.now());
      return !before && notice(c);
    });
    assertThat(wrote).as("停用时不写、恢复后写").isTrue();
    assertThat(notices(c)).isEqualTo(1);
  }

  @Test
  @DisplayName("锁住时读到的是最新提交的状态：锁之前别的连接已停用，不写")
  void lockReadsCommittedStatus() {
    long c = customer();
    jdbc.update("UPDATE customer SET status = 'DISABLED' WHERE id = ?", c);
    Boolean wrote = new TransactionTemplate(txm).execute(s -> {
      customers.lockForUpdate(c);
      return notice(c);
    });
    assertThat(wrote).isFalse();
    assertThat(notices(c)).isZero();
  }

  @Test
  @DisplayName("本事务没锁这位客户就写站内信：报错（事务里锁了别的客户也算没锁；不在事务里也报）")
  void notHeldThrows() {
    long c = customer();
    long other = customer();
    assertThatThrownBy(() -> new TransactionTemplate(txm).execute(s -> {
      customers.lockForUpdate(other);
      return notice(c);
    })).isInstanceOf(IllegalStateException.class).hasMessageContaining("没先锁客户 " + c);
    assertThatThrownBy(() -> notice(c)).isInstanceOf(IllegalStateException.class);
    assertThat(notices(c)).isZero();
  }
}
