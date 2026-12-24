package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.testsupport.LockWaits;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * crm-rule15-legacy#1（LockOrder 规则 15 存量 #4、#10、#19，"RR 快照早于加锁"）：后台员工三处"事务里先普通读、再加锁"改成"事务外看一眼、事务第一句加锁"。
 * 每条都造"等锁期间别人提交了一笔"的场景：闸门（迁移账号另一条连接）先锁住要排队的那一行，请求排上队（{@link LockWaits#await}）后，
 * 闸门那边或另一个事务提交一笔改动，再放开；改前的写法读的是排队前定下的旧快照，结果错（每条用例的说明里写了改前的结果）。
 */
// #145 收尾（主会话 12-24 授权改别人用例，只改收尾不改断言）：类结束把本类造的、能删的客户 / 员工 / 资金单删掉，只增表挡住的留下进名单
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class StaffRule15DbTest extends ConcurrencySupport {
  @Autowired
  StaffService staffService;
  @Autowired
  InviteService invites;
  @Autowired
  AdminAuthService auth;

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
  }

  static AdminContext saCtx(Staff s) {
    return new AdminContext(s.id(), s.name(), s.email(), "sa", java.util.Set.of(), OFFICE_IP, "h", false);
  }

  /** 已邀请、设好密码的员工：{员工号, 邀请令牌}（同 StaffConcurrencyTest#pending） */
  Object[] pending(jakarta.servlet.http.Cookie by, String name, String roleCode) throws Exception {
    String email = name.toLowerCase() + System.nanoTime() + "@example.test";
    long id = body(postJson("/api/admin/staff", OFFICE_IP, req("email", email, "name", name, "roleId", roleId(roleCode)), by)
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())).get("id").asLong();
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("/invite#([A-Za-z0-9_-]{43})").matcher(decoded(mailsTo(email).getLast()));
    assertThat(m.find()).isTrue();
    String token = m.group(1);
    invites.setPassword(token, PASSWORD, OFFICE_IP);
    return new Object[] {id, token};
  }

  /** 闸门：迁移账号另开连接、开事务、锁住 sql 选中的行 */
  Connection gate(String sql, Object... args) throws Exception {
    Connection g = LockWaits.connect(env);
    g.setAutoCommit(false);
    try (PreparedStatement ps = g.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
      ps.executeQuery().close();
    }
    return g;
  }

  void await(Connection g, Future<?> f, String what) throws Exception {
    long t = LockWaits.threadId(g);
    LockWaits.await(env, t, () -> LockWaits.waitingFor(env, t), 1, List.of(f), what);
    assertThat(f.isDone()).as("闸门没放开时 " + what + " 应该还在排队").isFalse();
  }

  static Throwable cause(Future<?> f) {
    try {
      f.get();
      return null;
    } catch (java.util.concurrent.ExecutionException e) {
      return e.getCause();
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  @DisplayName("#4 改角色（改成销售要本人已有团队）排在角色行的锁后面时，另一边给他设了团队并提交：放开后改角色成功。"
      + "改前事务里先普通读员工行定了快照，锁上后读团队段还是排队前的\"没有团队\"，回 400 TEAM_REQUIRED")
  void changeRoleSeesTeamSetWhileQueued() throws Exception {
    Staff sa = staff("sa", "R15-SA");
    // 目标现在是销售主管（角色号比"销售"大）：改成销售时先锁"销售"那一行（闸门在这），他现在的角色行没被锁，设团队不用排队
    Staff s = staff("slm", "R15-S");
    long sl = roleId("sl");
    assertThat(roleId("slm")).isGreaterThan(sl);
    jdbc.update("INSERT INTO team (name, status, created_by, created_at) VALUES (?, 'ACTIVE', ?, UTC_TIMESTAMP(3))", "R15 团队 " + System.nanoTime(), sa.id());
    long team = jdbc.queryForObject("SELECT MAX(id) FROM team", Long.class);
    try (Connection g = gate("SELECT id FROM role WHERE id = ? FOR UPDATE", sl)) {
      Future<?> f = pool.submit(() -> {
        staffService.changeRole(saCtx(sa), s.id(), sl, "改成销售", true);
        return null;
      });
      await(g, f, "改角色");
      staffService.setTeam(saCtx(sa), s.id(), team, "设团队", true);
      g.rollback();
      assertThat(cause(f)).as("改角色应当成功（锁上后读到刚设的团队）").isNull();
    }
    assertThat(jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, s.id())).isEqualTo(sl);
  }

  @Test
  @DisplayName("#10 设密码排在员工行的锁后面时，重发邀请（锁员工行、作废旧链接）先提交：放开后旧链接设不了密码（404 INVITE_INVALID），密码没变。"
      + "改前事务里先读 IP 白名单、看邀请定了快照，锁上后只看员工状态，作废的旧链接照样把密码改掉")
  void setPasswordRefusesLinkRevokedWhileQueued() throws Exception {
    Staff sa = staff("sa", "R15-SA");
    Object[] p = pending(login(sa, OFFICE_IP), "R15INV", "op");
    long id = (long) p[0];
    String token = (String) p[1];
    String before = jdbc.queryForObject("SELECT password_hash FROM staff WHERE id = ?", String.class, id);
    try (Connection g = gate("SELECT id FROM staff WHERE id = ? FOR UPDATE", id)) {
      Future<?> f = pool.submit(() -> invites.setPassword(token, "NewPassw0rd", OFFICE_IP));
      await(g, f, "设密码");
      // 闸门这边做重发邀请做的事：拿着员工行的锁作废旧链接，提交
      try (PreparedStatement ps = g.prepareStatement("UPDATE staff_invite SET revoked_at = UTC_TIMESTAMP(3) WHERE staff_id = ? AND revoked_at IS NULL")) {
        ps.setLong(1, id);
        assertThat(ps.executeUpdate()).isEqualTo(1);
      }
      g.commit();
      assertThat(cause(f)).isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("INVITE_INVALID"));
    }
    assertThat(jdbc.queryForObject("SELECT password_hash FROM staff WHERE id = ?", String.class, id)).isEqualTo(before);
  }

  @Test
  @DisplayName("#19 验邮箱验证码排在员工行的锁后面时，\"重新发码\"（锁员工行、插新码）先提交：放开后用新码验得过。"
      + "改前事务里先读凭据定了快照，锁上后读\"最新的码\"还是旧码，新码回 400 BAD_EMAIL_CODE，还给旧码记一次错")
  void verifyRebindCodeSeesCodeSentWhileQueued() throws Exception {
    Staff s = staff("op", "R15-RB");
    jdbc.update("UPDATE staff SET totp_reset_at = UTC_TIMESTAMP(3) WHERE id = ?", s.id());
    JsonNode st = passwordStep(s, OFFICE_IP);
    assertThat(st.get("next").asString()).isEqualTo("REBIND");
    String ticket = st.get("ticket").asString();
    jdbc.update("INSERT INTO staff_email_code (staff_id, purpose, code_hash, created_at, expires_at)"
        + " VALUES (?, 'REBIND', ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) + INTERVAL 5 MINUTE)", s.id(), Tokens.sha256("111111"));
    try (Connection g = gate("SELECT id FROM staff WHERE id = ? FOR UPDATE", s.id())) {
      Future<?> f = pool.submit(() -> auth.verifyRebindCode(ticket, "222222", OFFICE_IP));
      await(g, f, "验邮箱验证码");
      // 闸门这边做"重新发码"做的事：拿着员工行的锁插一个新码，提交
      try (PreparedStatement ps = g.prepareStatement("INSERT INTO staff_email_code (staff_id, purpose, code_hash, created_at, expires_at)"
          + " VALUES (?, 'REBIND', ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) + INTERVAL 5 MINUTE)")) {
        ps.setLong(1, s.id());
        ps.setString(2, Tokens.sha256("222222"));
        ps.executeUpdate();
      }
      g.commit();
      assertThat(cause(f)).as("新码应当验得过").isNull();
    }
    assertThat(jdbc.queryForObject("SELECT attempts FROM staff_email_code WHERE staff_id = ? AND code_hash = ?", Integer.class, s.id(), Tokens.sha256("111111")))
        .as("旧码没被记错").isZero();
  }

  /**
   * #5（EmailOwners 查占用定快照 → 之后才锁在职超管 / 角色行 / 权限点，新建员工；crm-rule15-legacy-review#1 🔴1 定直接修）：
   * 乙（新建员工）在等邮箱锁期间，同一邮箱有客户注册提交了；乙拿到锁后必须看得到这个客户、回 409 EMAIL_EXISTS，不能建出同邮箱的员工。
   * 闸门是迁移账号的另一条连接：先拿同一把邮箱锁（模拟正在注册的事务），乙排上队后插客户、提交、放锁。
   * 变异 V5（审查给的：在 claim 之前加一句 repo.byEmail，让快照早于邮箱锁）下这条红：乙的快照里没有这个客户，建出了同邮箱员工。
   */
  @Test
  @DisplayName("#5 新建员工等邮箱锁期间，同一邮箱的客户注册提交了：拿到锁后看得到这个客户，回 409 EMAIL_EXISTS，不建出同邮箱员工")
  void createSeesCustomerRegisteredWhileWaitingEmailLock() throws Exception {
    Staff sa = staff("sa", "R15-SA");
    String email = "r15five" + System.nanoTime() + "@example.test";
    String lc = email.toLowerCase(java.util.Locale.ROOT);
    try (Connection g = LockWaits.connect(env)) {
      try (PreparedStatement ps = g.prepareStatement("SELECT GET_LOCK(" + EMAIL_LOCK_NAME + ", 0)")) {
        ps.setString(1, lc);
        try (java.sql.ResultSet rs = ps.executeQuery()) {
          rs.next();
          assertThat(rs.getInt(1)).as("闸门拿到邮箱锁").isEqualTo(1);
        }
      }
      Future<Long> b = pool.submit(() -> staffService.create(saCtx(sa), email, "R15 乙", roleId("op"), "新建", true));
      LockWaits.await(env, LockWaits.threadId(g), () -> emailLockWaits(lc), 1, List.of(b), "等邮箱锁的新建员工乙");
      assertThat(b.isDone()).as("闸门没放锁时乙应该还在等邮箱锁").isFalse();
      // 闸门这边（自动提交）插同邮箱的客户，再放锁
      try (PreparedStatement ps = g.prepareStatement("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, ref_source,"
          + " created_at, updated_at) VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', '自然流量', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))")) {
        ps.setString(1, "KH-R15-" + (System.nanoTime() % 1_000_000_000L));
        ps.setString(2, email);
        ps.setString(3, lc);
        ps.setString(4, "R15 客户");
        ps.executeUpdate();
      }
      try (PreparedStatement ps = g.prepareStatement("SELECT RELEASE_LOCK(" + EMAIL_LOCK_NAME + ")")) {
        ps.setString(1, lc);
        ps.executeQuery().close();
      }
      assertThat(cause(b)).isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("EMAIL_EXISTS"));
    } finally {
      jdbc.update("DELETE FROM customer WHERE email_lc = ? AND customer_no LIKE 'KH-R15-%'", lc);
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staff WHERE email_lc = ?", Integer.class, lc)).as("没建出同邮箱的员工").isZero();
  }


  @Test
  @DisplayName("#4 / #10 / #19 改法本身：员工不存在、链接无效、凭据无效仍在事务外直接拒（不开事务、不加锁）")
  void refusalsBeforeTx() {
    Staff sa = staff("sa", "R15-SA");
    assertThatThrownBy(() -> staffService.disable(saCtx(sa), 999_999_999L, "x", true)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("NOT_FOUND"));
    assertThatThrownBy(() -> invites.check("no-such-token", OFFICE_IP)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("INVITE_INVALID"));
    assertThatThrownBy(() -> auth.verifyRebindCode("no-such-ticket", "123456", OFFICE_IP)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("TICKET_INVALID"));
  }
}
