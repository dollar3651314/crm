package app.crm.common.email;

import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 邮箱全系统唯一（Amos 2026-12-18："系统中的邮箱不应该区分大小写……全系统邮箱都是唯一的，不可以有重复"；追问后定"员工和客户也不能重复"）：
 * 员工（{@code staff}）和客户（{@code customer}）合起来，去掉首尾空格、按小写比较，一个邮箱只能有一个人用。
 * 两张表各自的唯一键（{@code uk_staff_email}、{@code uk_customer_email}）只管本表；跨表靠这里。
 *
 * <p><b>并发怎么保证（不加迁移）</b>：V28～V33 预留给外包第 4 批、还没合进来（{@code db/migration-reserved.json}，{@code check-migrations.mjs} 的
 * checkReserved 不许我方用这些号、也不许用更大的号），所以不建"邮箱登记表"、不加跨表唯一键，改用 MySQL 命名锁：
 * 每个新建员工 / 注册客户的事务在<b>第一次普通读之前</b>调 {@link #claim}，按"库名 + 小写邮箱"的 SHA-256 拿命名锁（{@code GET_LOCK}），
 * 事务提交或回滚之后才放（{@link TransactionSynchronization#afterCompletion}，同一条连接上 {@code RELEASE_LOCK}）。
 * 同一邮箱（不分大小写）的两个事务因此一个接一个：后一个拿到锁时前一个已经提交，它的第一次读（可重复读的快照这时才建）看得到前一个插的行，查到就拦。
 * claim 只拿锁、不读表（crm-rule15-legacy-review#1 🔴1：以前拿锁后马上读员工、客户两张表，快照定在之后的角色行 / 客户号等加锁读之前，LockOrder 规则 15 #5）；
 * 调用方拿完锁、再做完本事务要的加锁读，然后才调 {@link #owner} / {@link #staffUses} 查占用。
 *
 * <p><b>局限</b>（写进项目地图第 4 节）：
 * <ul>
 *   <li>必须排在事务里第一次普通读之前：之前已经普通读过表的话，快照早于前一个事务的提交，查不到它插的行。调用点都放在方法开头，
 *       {@code EmailClaimRuleTest} 查"写 staff / customer 邮箱列的 SQL、调登记的仓库方法的地方都先调了 claim"；先后顺序靠审查和并发用例。</li>
 *   <li>只挡走应用的写入；直接在库里插（测试种子、e2e 的 {@code seedStaff}）不经过这里。库里已有的跨表重复不会被清掉（没有迁移），只是之后新建不出来。</li>
 *   <li>命名锁跟着连接走：放锁那一步失败（连接已断）时，锁随连接关闭才放；日志关键字 {@code EMAIL_LOCK_RELEASE_FAILED}。</li>
 * </ul>
 */
@Component
public class EmailOwners {
  private static final Logger log = LoggerFactory.getLogger(EmailOwners.class);

  /**
   * 等锁最多几秒：和 InnoDB 行锁默认等待（innodb_lock_wait_timeout 50 秒，部署没改）一样。拿着邮箱锁的事务自己可能在等行锁（例如新建员工等角色行），
   * 比它短的话后到的会先超时回 500（StaffConcurrencyTest"两个超管同时用作废邮箱新建"在 10 秒时实测出来）
   */
  static final int WAIT_SECONDS = 50;
  /** 锁名：库名 + 小写邮箱取 SHA-256 前 48 位十六进制（MySQL 锁名最长 64 个字；带库名，同一台 MySQL 上的几个库互不干扰） */
  static final String LOCK_NAME = "CONCAT('crm-email:', LEFT(SHA2(CONCAT(DATABASE(), '/', ?), 256), 48))";

  /** 这个邮箱现在被谁用着 */
  public enum Owner {
    NONE, STAFF, CUSTOMER
  }

  private final JdbcTemplate jdbc;

  public EmailOwners(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** 全系统统一的比较口径：去首尾空格、小写（R-01-05、R-14-05） */
  public static String normalize(String email) {
    return email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
  }

  /**
   * 不加锁看一眼（发验证码前、提交注册前的预检；挡不住并发，并发靠 {@link #claim}）。
   * 员工只算没作废的（"邀请已作废"的不算占用，Amos 12-10 默认②；腾出来的作废记录 email_lc 是占位 voided:员工号，本来也对不上）；客户不分状态都算。
   */
  public Owner owner(String emailLc) {
    if (staffUses(emailLc)) return Owner.STAFF;
    Integer customer = jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, emailLc);
    return customer != null && customer > 0 ? Owner.CUSTOMER : Owner.NONE;
  }

  /** 有没有没作废的员工用着这个邮箱（门户注册的预检用：客户那半边门户自己查） */
  public boolean staffUses(String emailLc) {
    Integer staff = jdbc.queryForObject("SELECT COUNT(*) FROM staff WHERE email_lc = ? AND status <> 'VOIDED'", Integer.class, emailLc);
    return staff != null && staff > 0;
  }

  /**
   * 在事务里、第一次普通读之前调：拿这个邮箱的命名锁（事务结束才放）。只拿锁、不读表：调用方做完本事务的加锁读之后再调 {@link #owner} 查占用（规则 15）。
   * 不在事务里调直接报错（锁会一直挂在连接上）；等锁超过 {@link #WAIT_SECONDS} 秒抛 {@link IllegalStateException}（兜底回 500，日志关键字 EMAIL_LOCK_TIMEOUT）。
   */
  public void claim(String emailLc) {
    if (!TransactionSynchronizationManager.isActualTransactionActive() || !TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("EmailOwners.claim 要在事务里调（命名锁在事务结束时放）");
    }
    // 先登记放锁回调、再拿锁（PR #61 审查）：反过来的话，GET_LOCK 在库里已经拿到、但取结果时抛错（网络断、读超时等），
    // 回调还没登记，锁就跟着这条连接回了连接池，同一邮箱以后的新建 / 注册都要等 50 秒超时。先登记的话，没拿到锁时 RELEASE_LOCK 回 0，不碍事。
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override
      public void afterCompletion(int status) {
        release(emailLc);
      }
    });
    Integer got = jdbc.queryForObject("SELECT GET_LOCK(" + LOCK_NAME + ", ?)", Integer.class, emailLc, WAIT_SECONDS);
    if (got == null || got != 1) {
      log.error("EMAIL_LOCK_TIMEOUT 等邮箱锁超过 {} 秒（同一邮箱的另一个新建 / 注册事务没做完）", WAIT_SECONDS);
      throw new IllegalStateException("EMAIL_LOCK_TIMEOUT");
    }
  }

  /** 事务结束后放锁：这时连接还绑在当前线程上（Spring 先通知 afterCompletion、再还连接），用的是拿锁的同一条连接 */
  private void release(String emailLc) {
    try {
      jdbc.queryForObject("SELECT RELEASE_LOCK(" + LOCK_NAME + ")", Integer.class, emailLc);
    } catch (RuntimeException e) {
      log.error("EMAIL_LOCK_RELEASE_FAILED 放邮箱锁失败，锁要等这条连接关掉才放", e);
    }
  }
}
