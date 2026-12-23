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
   * #5 误报的证据（EmailOwners#staffUses → 锁 lockActiveSuperAdmins / roleForUpdate / rolePermsForShare，新建员工）：快照由邮箱锁之后的第一句普通读定下，
   * 之后锁上的角色行、权限点、在职超管都是加锁读（读最新）；锁后剩下的普通读只有两类：① 按邮箱查员工（byEmail）——写这个邮箱的都要先拿同一把邮箱锁
   *（EmailClaimRuleTest 机器检查），这把锁在快照之前就拿到了，快照之后不会有人改这个邮箱：下面实测同邮箱的另一笔新建在等邮箱锁，放开后它回"邮箱已存在"；
   * ② 团队（checkTeam）——生产代码没有改 team 行的语句（下面源码扫描守着，以后加了"停用团队"这条证据就不成立，要重判）。
   * 注册那一条（staffUses → 锁 CustomerRepo#clashedOnCustomerNo）的证据是 CustomerNoClashTest#快照之后别人提交的撞号：撞号判断本身用当前读。
   */
  @Test
  @DisplayName("#5 误报证据：新建员工（邮箱锁之后定快照）排在角色行的锁后面时，同邮箱的另一笔新建在等邮箱锁、做不完；放开后先来的成功，后来的 409 EMAIL_EXISTS。"
      + "生产代码没有改 team 行的语句（团队状态不会在快照之后变）")
  void createSnapshotAfterEmailLock() throws Exception {
    Staff sa = staff("sa", "R15-SA");
    String email = "r15five" + System.nanoTime() + "@example.test";
    long op = roleId("op");
    try (Connection g = gate("SELECT id FROM role WHERE id = ? FOR UPDATE", op)) {
      Future<Long> a = pool.submit(() -> staffService.create(saCtx(sa), email, "R15 甲", op, "新建", true));
      await(g, a, "新建员工甲");
      Future<Long> b = pool.submit(() -> staffService.create(saCtx(sa), email, "R15 乙", roleId("cs"), "新建", true));
      long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
      while (userLockWaits() < 1 && !b.isDone() && System.nanoTime() < end) Thread.sleep(20);
      assertThat(b.isDone()).as("同邮箱的另一笔新建应当在等邮箱锁").isFalse();
      assertThat(userLockWaits()).as("在等邮箱锁的连接").isEqualTo(1);
      g.rollback();
      assertThat(a.get()).isPositive();
      assertThat(cause(b)).isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("EMAIL_EXISTS"));
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staff WHERE email_lc = ?", Integer.class, email)).isEqualTo(1);
    // 团队状态不会变：生产代码里没有 UPDATE team
    java.util.regex.Pattern upd = java.util.regex.Pattern.compile("UPDATE\\s+team\\b", java.util.regex.Pattern.CASE_INSENSITIVE);
    try (var files = java.nio.file.Files.walk(java.nio.file.Path.of("src/main/java"))) {
      List<String> hits = files.filter(f -> f.toString().endsWith(".java")).filter(f -> {
        try {
          return upd.matcher(java.nio.file.Files.readString(f)).find();
        } catch (java.io.IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
      }).map(Object::toString).toList();
      assertThat(hits).as("有了改 team 行的语句：#5 的误报证据②不再成立，重判 PlainReadFirstBaseline #5").isEmpty();
    }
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
