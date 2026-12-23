package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.admin.api.AdminContext;
import app.crm.admin.auth.StaffService;
import app.crm.common.email.EmailOwners;
import app.crm.common.error.BizException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 邮箱全系统唯一（Amos 2026-12-18："系统中的邮箱不应该区分大小写……全系统邮箱都是唯一的，不可以有重复"；追问后定"员工和客户也不能重复"）。
 * 写邮箱的入口（生产代码里 INSERT staff / customer 只有这两处，没有改邮箱的入口）：门户注册（发码预检 + 提交）、后台新建员工、服务器命令建首位超管。
 * 每个入口一条"只差大小写、首尾空格被拦"，员工 ↔ 客户双向各一条，闸门式并发两条（谁在等锁看 PROCESSLIST 的 User lock，不靠睡），8 线程 × 5 轮混合并发一条。
 * <p>变异：把 {@link EmailOwners#claim} 里的 GET_LOCK 去掉、或把新建员工里的 claim 挪到读角色之后，闸门两条会失败（PR 正文有实测记录）。
 */
class EmailUniqueTest extends PortalTestSupport {
  @Autowired
  StaffService staffService;
  @Autowired
  EmailOwners owners;
  @Autowired
  PlatformTransactionManager txm;
  @Autowired
  DataSource dataSource;

  final ExecutorService pool = Executors.newFixedThreadPool(8);
  final List<Long> disabledSa = new ArrayList<>();

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
    for (long id : disabledSa) jdbc.update("UPDATE staff SET status = 'ACTIVE' WHERE id = ?", id);
    disabledSa.clear();
  }

  // ---------------------------------------------------------------- 工具

  AdminContext sa() {
    long id = staff("EU Operator");
    return new AdminContext(id, "EU Operator", "EU.Operator@example.test", "sa", Set.of(), "203.0.113.8", "h", false);
  }

  long roleId(String code) {
    return jdbc.queryForObject("SELECT id FROM role WHERE code = ?", Long.class, code);
  }

  /** 直接在库里放一个员工（email 原样、email_lc 小写，和生产写法一致） */
  long seedStaff(String email, String status) {
    String lc = email.strip().toLowerCase(Locale.ROOT);
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, created_at) VALUES (?,?,?,?,?, UTC_TIMESTAMP(3))", email.strip(), lc, "种子员工",
        roleId("fn"), status);
    return jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, lc);
  }

  String sendCode(String email) throws Exception {
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "register", "country", "TH")).andExpect(status().isOk());
    return codeSentTo(email.strip());
  }

  Map<String, Object> reg(String email, String code) {
    Map<String, Object> m = new HashMap<>();
    m.put("email", email);
    m.put("code", code);
    m.put("password", PASSWORD);
    m.put("country", "TH");
    m.put("name", "张三");
    m.put("terms", true);
    m.put("risk", true);
    return m;
  }

  long staffRows(String lc) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM staff WHERE email_lc = ? AND status <> 'VOIDED'", Long.class, lc);
  }

  long customerRows(String lc) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Long.class, lc);
  }

  /** 审计总条数（被拒之前读一次，之后 isEqualTo：被拒不记审计） */
  long audits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class);
  }

  /** 现在有几个连接在等命名锁（GET_LOCK 等锁时 STATE = 'User lock'；运行账号看得到自己账号的连接） */
  long userLockWaits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE STATE = 'User lock'", Long.class);
  }

  void awaitUserLockWaits(int n, String what, Future<?>... done) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      long waiting = userLockWaits();
      for (Future<?> f : done) {
        if (f.isDone()) throw new AssertionError(what + "：请求没等邮箱锁就做完了（" + outcome(f) + "）");
      }
      if (waiting >= n) return;
      if (System.nanoTime() > end) throw new AssertionError(what + "：20 秒内没排上队（在等邮箱锁的 " + waiting + " 个）");
      Thread.sleep(20);
    }
  }

  static String outcome(Future<?> f) {
    try {
      Object o = f.get(30, TimeUnit.SECONDS);
      if (o instanceof MvcResult r) {
        if (r.getResponse().getStatus() == 200) return "OK";
        return body(r).get("code").asString();
      }
      return "OK";
    } catch (java.util.concurrent.ExecutionException e) {
      return e.getCause() instanceof BizException b ? b.code() : "THROWN:" + e.getCause();
    } catch (Exception e) {
      return "THROWN:" + e;
    }
  }

  /** 在职超管都先停掉（首位超管命令只在一个都没有时能用），用完恢复 */
  void noActiveSuperAdmin() {
    List<Long> ids = jdbc.queryForList("SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id WHERE r.code = 'sa' AND s.status = 'ACTIVE'", Long.class);
    for (long id : ids) jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", id);
    disabledSa.addAll(ids);
  }

  // ---------------------------------------------------------------- 每个入口：只差大小写、首尾空格

  @Test
  @DisplayName("Amos 12-18 邮箱全系统唯一 + R-01-05：员工 f1 用着的邮箱，访客用 ` F1@…`（大小写不同、带首尾空格）发注册码 → 409 EMAIL_TAKEN，和已注册客户一字不差（不说是员工），不发信")
  void 发码_员工用着() throws Exception {
    String base = uniqueEmail("eu-staff-code");
    seedStaff(base.toLowerCase(Locale.ROOT), "ACTIVE");
    String probe = "  " + base.toUpperCase(Locale.ROOT) + " ";
    JsonNode staffHit = body(postJson("/api/portal/auth/code", Map.of("email", probe, "purpose", "register", "country", "TH")).andExpect(status().isConflict()));
    // 对照：已注册客户的同一个场景（AC-01-05）
    String cust = uniqueEmail("eu-cust-code");
    seedVerifiedCustomer(cust, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    JsonNode custHit = body(postJson("/api/portal/auth/code", Map.of("email", " " + cust.toUpperCase(Locale.ROOT), "purpose", "register", "country", "TH"))
        .andExpect(status().isConflict()));
    assertThat(staffHit.get("code").asString()).isEqualTo("EMAIL_TAKEN");
    assertThat(staffHit.get("message").asString()).isEqualTo("这个邮箱已注册，去登录");
    assertThat(staffHit.toString()).as("员工用着和客户用着回得一模一样（防探测）").isEqualTo(custHit.toString());
    assertThat(mailsTo(base)).as("不发验证码").isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_email_code WHERE email_lc = ?", Long.class, base.toLowerCase(Locale.ROOT))).isZero();
  }

  @Test
  @DisplayName("Amos 12-18 邮箱全系统唯一：发完码后邮箱被建成了员工（大小写不同），再提交注册 → 409 EMAIL_TAKEN \"这个邮箱已注册，去登录\"，不建客户")
  void 提交注册_员工用着() throws Exception {
    String email = uniqueEmail("eu-staff-reg");
    String code = sendCode(email);
    seedStaff("  " + email.toUpperCase(Locale.ROOT) + "  ", "INVITED");
    long audit0 = audits();
    int mail0 = mailsTo(email).size();
    JsonNode r = body(postJson("/api/portal/auth/register", reg(" " + email + " ", code)).andExpect(status().isConflict()));
    assertThat(r.get("code").asString()).isEqualTo("EMAIL_TAKEN");
    assertThat(r.get("message").asString()).isEqualTo("这个邮箱已注册，去登录");
    assertThat(customerRows(email.toLowerCase(Locale.ROOT))).isZero();
    assertThat(audits()).as("不记审计").isEqualTo(audit0);
    assertThat(mailsTo(email)).as("不发信").hasSize(mail0);
  }

  @Test
  @DisplayName("Amos 12-18 邮箱全系统唯一 + R-14-05 / AC-14-02：客户 rina 用着的邮箱，后台新建员工填 ` RINA@…`（大小写、首尾空格）→ 409 EMAIL_EXISTS \"邮箱已存在\"，不建员工、不发邀请、不记审计")
  void 新建员工_客户用着() throws Exception {
    String cust = uniqueEmail("eu-rina");
    seedVerifiedCustomer(cust, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    AdminContext ctx = sa();
    long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'staff'", Long.class);
    assertThatThrownBy(() -> staffService.create(ctx, " " + cust.toUpperCase(Locale.ROOT) + " ", "Rina", roleId("fn"), "新建", true))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo("EMAIL_EXISTS");
          assertThat(e.getMessage()).isEqualTo("邮箱已存在");
        });
    assertThat(staffRows(cust.toLowerCase(Locale.ROOT))).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'staff'", Long.class)).isEqualTo(audits);
    assertThat(mailsTo(cust)).as("没发邀请（注册时的信是 seed 绕过的，本来就没有）").isEmpty();
  }

  @Test
  @DisplayName("Amos 12-18 邮箱全系统唯一：客户用着的邮箱，服务器命令建首位超管（大小写不同）→ 409 EMAIL_EXISTS \"邮箱已存在\"，不建员工")
  void 首位超管_客户用着() {
    String cust = uniqueEmail("eu-boot");
    seedVerifiedCustomer(cust, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    noActiveSuperAdmin();
    long audit0 = audits();
    assertThatThrownBy(() -> staffService.bootstrap(cust.toUpperCase(Locale.ROOT) + " ", "新超管", "测试", Map.of()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.code()).isEqualTo("EMAIL_EXISTS");
          assertThat(e.getMessage()).isEqualTo("邮箱已存在");
        });
    assertThat(staffRows(cust.toLowerCase(Locale.ROOT))).isZero();
    assertThat(audits()).as("不记审计").isEqualTo(audit0);
    assertThat(mailsTo(cust)).as("不发邀请").isEmpty();
  }

  @Test
  @DisplayName("Amos 12-10 默认② 不变：只剩\"邀请已作废\"的员工记录不算占用——客户能用这个邮箱注册；注册之后再新建同邮箱员工被拦（客户用着）")
  void 作废的员工不算占用() throws Exception {
    String email = uniqueEmail("eu-voided");
    seedStaff(email, "VOIDED");
    String code = sendCode(email.toUpperCase(Locale.ROOT));
    postJson("/api/portal/auth/register", reg(email.toUpperCase(Locale.ROOT), code)).andExpect(status().isOk());
    assertThat(customerRows(email.toLowerCase(Locale.ROOT))).isOne();
    AdminContext ctx = sa();
    long audit0 = audits();
    long staff0 = staffRows(email.toLowerCase(Locale.ROOT));
    int mail0 = mailsTo(email).size();
    assertThatThrownBy(() -> staffService.create(ctx, email, "再建", roleId("fn"), "新建", true))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("EMAIL_EXISTS"));
    assertThat(staffRows(email.toLowerCase(Locale.ROOT))).as("不建员工").isEqualTo(staff0);
    assertThat(audits()).as("不记审计").isEqualTo(audit0);
    assertThat(mailsTo(email)).as("不发邀请").hasSize(mail0);
  }

  @Test
  @DisplayName("邮箱锁的边界：不在事务里调 claim 直接报错；事务提交、回滚后锁都放了（同一邮箱另一条连接马上拿得到）")
  void 锁在事务结束时放() {
    String lc = uniqueEmail("eu-lock").toLowerCase(Locale.ROOT);
    assertThatThrownBy(() -> owners.claim(lc)).isInstanceOf(IllegalStateException.class);
    TransactionTemplate tx = new TransactionTemplate(txm);
    tx.executeWithoutResult(s -> {
      owners.claim(lc);
      assertThat(owners.owner(lc)).isEqualTo(EmailOwners.Owner.NONE);
      assertThat(held(lc)).as("事务里锁着").isTrue();
    });
    assertThat(held(lc)).as("提交后放了").isFalse();
    assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
      owners.claim(lc);
      throw new IllegalArgumentException("回滚");
    })).isInstanceOf(IllegalArgumentException.class);
    assertThat(held(lc)).as("回滚后放了").isFalse();
  }

  @Test
  @DisplayName("邮箱锁不漏（PR #61 审查）：GET_LOCK 在库里已经拿到、取结果时抛错 → 事务回滚后锁照样放了（先登记放锁回调再拿锁；反过来的写法这条失败）")
  void 拿锁后出错也放锁() {
    String lc = uniqueEmail("eu-lock-fail").toLowerCase(Locale.ROOT);
    // GET_LOCK 照常在库里执行（锁真的拿到了），然后假装取结果时出错
    JdbcTemplate failing = new JdbcTemplate(dataSource) {
      @Override
      public <T> T queryForObject(String sql, Class<T> type, Object... args) {
        T r = super.queryForObject(sql, type, args);
        if (sql.contains("GET_LOCK")) throw new org.springframework.dao.RecoverableDataAccessException("模拟：拿到锁后读结果时连接出错");
        return r;
      }
    };
    EmailOwners flaky = new EmailOwners(failing);
    assertThatThrownBy(() -> new TransactionTemplate(txm).executeWithoutResult(s -> {
      try {
        flaky.claim(lc);
      } finally {
        assertThat(held(lc)).as("前提：锁在库里确实拿到了").isTrue();
      }
    })).isInstanceOf(org.springframework.dao.RecoverableDataAccessException.class);
    assertThat(held(lc)).as("回滚后锁放了，没跟着连接回连接池").isFalse();
  }

  boolean held(String lc) {
    return jdbc.queryForObject("SELECT IS_USED_LOCK(" + "CONCAT('crm-email:', LEFT(SHA2(CONCAT(DATABASE(), '/', ?), 256), 48))" + ") IS NOT NULL", Boolean.class,
        lc);
  }

  // ---------------------------------------------------------------- 并发

  @Test
  @DisplayName("Amos 12-18 邮箱全系统唯一·并发（客户 → 员工）：注册事务拿着邮箱锁、刚插了客户还没提交时，后台新建同一邮箱的员工（大写）排在锁后面；注册提交后它回 409 EMAIL_EXISTS，只有一个人")
  void 闸门_注册中再建员工() throws Exception {
    String email = uniqueEmail("eu-gate-c");
    String lc = email.toLowerCase(Locale.ROOT);
    AdminContext ctx = sa();
    CountDownLatch inserted = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    // 闸门：模拟正在进行的注册事务（和 PortalAuthService.register 一样：claim 拿邮箱锁 → 建客户 → 再查员工占没占用；#188 复审 🟡B）
    Future<?> gate = pool.submit(() -> {
      new TransactionTemplate(txm).executeWithoutResult(s -> {
        owners.claim(lc);
        customers.create(new app.crm.customer.api.Customers.NewCustomer(email, lc, "x", "TH", null, null, null, "NATURAL", null, "127.0.0.1",
            LocalDateTime.parse("2026-01-01T00:00:00")));
        assertThat(owners.staffUses(lc)).isFalse();
        inserted.countDown();
        try {
          release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      return null;
    });
    assertThat(inserted.await(20, TimeUnit.SECONDS)).isTrue();
    long audit0 = audits();
    int mail0 = mailsTo(email).size();
    Future<Object> create = pool.submit(() -> staffService.create(ctx, email.toUpperCase(Locale.ROOT), "Gate", roleId("fn"), "新建", true));
    awaitUserLockWaits(1, "新建员工在等邮箱锁", create);
    release.countDown();
    gate.get(30, TimeUnit.SECONDS);
    assertThat(outcome(create)).isEqualTo("EMAIL_EXISTS");
    assertThat(customerRows(lc) + staffRows(lc)).isOne();
    assertThat(audits()).as("新建员工被拒不记审计（闸门直接写库，也不记）").isEqualTo(audit0);
    assertThat(mailsTo(email)).as("不发邀请").hasSize(mail0);
  }

  @Test
  @DisplayName("Amos 12-18 邮箱全系统唯一·并发（员工 → 客户）：新建员工的事务拿着邮箱锁、刚插了员工还没提交时，门户提交注册（大小写不同）排在锁后面；员工提交后注册回 409 EMAIL_TAKEN，只有一个人")
  void 闸门_建员工中再注册() throws Exception {
    String email = uniqueEmail("eu-gate-s");
    String lc = email.toLowerCase(Locale.ROOT);
    String code = sendCode(email);
    CountDownLatch inserted = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    // 闸门：模拟正在进行的新建员工事务（和 StaffService.createTx 一样：claim 拿邮箱锁 →（加锁读）→ 查邮箱占用 → 插员工；这里没有要锁的超管 / 角色行）
    Future<?> gate = pool.submit(() -> {
      new TransactionTemplate(txm).executeWithoutResult(s -> {
        owners.claim(lc);
        assertThat(owners.owner(lc)).isEqualTo(EmailOwners.Owner.NONE);
        jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, created_at) VALUES (?,?,?,?, 'INVITED', UTC_TIMESTAMP(3))", email, lc, "闸门",
            roleId("fn"));
        inserted.countDown();
        try {
          release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      return null;
    });
    assertThat(inserted.await(20, TimeUnit.SECONDS)).isTrue();
    long audit0 = audits();
    long cust0 = customerRows(lc);
    int mail0 = mailsTo(email).size();
    Future<MvcResult> register = pool.submit(() -> postJson("/api/portal/auth/register", reg(email.toUpperCase(Locale.ROOT), code)).andReturn());
    awaitUserLockWaits(1, "注册在等邮箱锁", register);
    release.countDown();
    gate.get(30, TimeUnit.SECONDS);
    MvcResult r = register.get(30, TimeUnit.SECONDS);
    assertThat(r.getResponse().getStatus()).isEqualTo(409);
    assertThat(body(r).get("code").asString()).isEqualTo("EMAIL_TAKEN");
    assertThat(customerRows(lc) + staffRows(lc)).isOne();
    assertThat(customerRows(lc)).as("不建客户").isEqualTo(cust0);
    assertThat(audits()).as("注册被拒不记审计（闸门直接写库，也不记）").isEqualTo(audit0);
    assertThat(mailsTo(email)).as("不发信").hasSize(mail0);
  }

  @Test
  @DisplayName("Amos 12-18 邮箱全系统唯一·并发 8 × 5：每轮一个新邮箱，8 个线程同时用大小写不同的写法（4 个后台新建员工、4 个门户提交注册）——每轮员工 + 客户合起来正好 1 个，没有 500")
  void 混合并发八乘五() throws Exception {
    AdminContext ctx = sa();
    long fn = roleId("fn");
    for (int round = 0; round < 5; round++) {
      redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
        c.serverCommands().flushDb();
        return null;
      });
      String email = uniqueEmail("eu-mix" + round);
      String lc = email.toLowerCase(Locale.ROOT);
      String code = sendCode(email);
      String[] variants = {email, email.toUpperCase(Locale.ROOT), " " + lc + " ", "  " + email + "\t"};
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> fs = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        String v = variants[i];
        fs.add(pool.submit((Callable<Object>) () -> {
          start.await();
          return staffService.create(ctx, v, "Mix", fn, "并发", true);
        }));
        fs.add(pool.submit((Callable<Object>) () -> {
          start.await();
          return postJson("/api/portal/auth/register", reg(v, code)).andReturn();
        }));
      }
      start.countDown();
      List<String> results = new ArrayList<>();
      for (Future<?> f : fs) results.add(outcome(f));
      assertThat(staffRows(lc) + customerRows(lc)).as("第 %d 轮：员工 + 客户合起来只有 1 个（结果 %s）", round, results).isOne();
      assertThat(results).as("第 %d 轮：只有一个成功", round).filteredOn("OK"::equals).hasSize(1);
      assertThat(results).as("第 %d 轮：其余是已存在 / 已注册 / 验证码已被用掉，没有 500", round)
          .allMatch(x -> Set.of("OK", "EMAIL_EXISTS", "EMAIL_TAKEN", "CODE_INVALID").contains(x));
    }
  }
}
