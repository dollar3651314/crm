package app.crm.admin.auth;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 员工登录用到的表（V2 迁移）：staff、admin_session、admin_login_ticket、login_log、staff_email_code、admin_ip_allow。时间都是 UTC。 */
@Repository
class StaffAuthRepo {

  record Staff(long id, String email, String emailLc, String name, String roleCode, String status, String passwordHash, byte[] totpSecretEnc,
      byte[] totpPendingEnc, Long totpLastStep, LocalDateTime totpResetAt, int failedCount, LocalDateTime lockedUntil, long roleId) {}

  record Session(String tokenHash, long staffId, LocalDateTime createdAt, LocalDateTime expiresAt, LocalDateTime lastActiveAt,
      LocalDateTime revokedAt) {}

  record Ticket(String hash, long staffId, String purpose, LocalDateTime expiresAt, LocalDateTime usedAt, LocalDateTime emailVerifiedAt) {}

  record EmailCode(long id, String codeHash, LocalDateTime expiresAt, int attempts, LocalDateTime usedAt) {}

  private static final String STAFF_COLS = "s.id, s.email, s.email_lc, s.name, r.code AS role_code, s.status, s.password_hash, s.totp_secret_enc,"
      + " s.totp_pending_enc, s.totp_last_step, s.totp_reset_at, s.failed_count, s.locked_until, s.role_id";

  private final JdbcTemplate jdbc;

  StaffAuthRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  private static Staff staff(ResultSet rs, int i) throws SQLException {
    long step = rs.getLong("totp_last_step");
    Long lastStep = rs.wasNull() ? null : step;
    return new Staff(rs.getLong("id"), rs.getString("email"), rs.getString("email_lc"), rs.getString("name"), rs.getString("role_code"),
        rs.getString("status"), rs.getString("password_hash"), rs.getBytes("totp_secret_enc"), rs.getBytes("totp_pending_enc"),
        lastStep, rs.getObject("totp_reset_at", LocalDateTime.class), rs.getInt("failed_count"),
        rs.getObject("locked_until", LocalDateTime.class), rs.getLong("role_id"));
  }

  /**
   * 按邮箱找员工。只认带 @ 的值：作废记录腾出邮箱后 email_lc 是占位 voided:员工号（没有 @），
   * 登录、reset-2fa 输入它要和"没有这个人"一模一样（PR #14 运维安全审查 🟢3）；真邮箱都要过 EMAIL 格式（必须有 @），不受影响。
   * 放在 SQL 里：没有这个人的路径照样查一次库、算一次假密码，耗时也一样
   */
  Staff byEmail(String emailLc) {
    List<Staff> l = jdbc.query("SELECT " + STAFF_COLS + " FROM staff s JOIN role r ON r.id = s.role_id WHERE s.email_lc = ? AND LOCATE('@', s.email_lc) > 0",
        StaffAuthRepo::staff, emailLc);
    return l.isEmpty() ? null : l.get(0);
  }

  Staff byId(long id) {
    List<Staff> l = jdbc.query("SELECT " + STAFF_COLS + " FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ?", StaffAuthRepo::staff, id);
    return l.isEmpty() ? null : l.get(0);
  }

  /**
   * 加锁读（同一员工的登录、重置串行）。只锁员工这一行（{@code FOR UPDATE OF s}）：以前 JOIN 角色时顺带锁了他的角色行，
   * 变成"员工 → 角色"，和编辑角色的"角色 → 员工"反着，会死锁（PR #12 运维安全审查 🟡2）。全局锁顺序见 {@link StaffService} 的 lockTarget。
   * 先只按主键锁员工行（单表、不 JOIN）再取整行：JOIN 进来的 role 是一致性读，作为事务第一句会在等锁前就定下快照，
   * 等锁期间别人提交的改动之后的普通读都看不到（LockOrder 规则 13）；先排上队，快照就定在拿到锁之后。
   */
  Staff byIdForUpdate(long id) {
    if (jdbc.queryForList("SELECT s.id FROM staff s WHERE s.id = ? FOR UPDATE OF s", Long.class, id).isEmpty()) return null;
    List<Staff> l = jdbc.query("SELECT " + STAFF_COLS + " FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ? FOR UPDATE OF s", StaffAuthRepo::staff, id);
    return l.isEmpty() ? null : l.get(0);
  }

  void setFailed(long id, int count, LocalDateTime lockedUntil) {
    jdbc.update("UPDATE staff SET failed_count = ?, locked_until = ? WHERE id = ?", count, lockedUntil, id);
  }

  void loginOk(long id, long step, LocalDateTime now) {
    jdbc.update("UPDATE staff SET failed_count = 0, locked_until = NULL, totp_last_step = ?, last_login_at = ? WHERE id = ?", step, now, id);
  }

  void setPending(long id, byte[] enc) {
    jdbc.update("UPDATE staff SET totp_pending_enc = ? WHERE id = ?", enc, id);
  }

  /** 重新绑好：新密钥换上去、清掉重置标记 */
  void rebound(long id, byte[] enc, long step) {
    jdbc.update("UPDATE staff SET totp_secret_enc = ?, totp_pending_enc = NULL, totp_reset_at = NULL, totp_last_step = ?, failed_count = 0,"
        + " locked_until = NULL WHERE id = ?", enc, step, id);
  }

  /** 重置 2FA：清掉密钥、记重置时刻 */
  void reset2fa(long id, LocalDateTime now) {
    jdbc.update("UPDATE staff SET totp_secret_enc = NULL, totp_pending_enc = NULL, totp_last_step = NULL, totp_reset_at = ? WHERE id = ?", now, id);
  }

  void insertSession(String hash, long staffId, LocalDateTime now, LocalDateTime expires, String ip) {
    jdbc.update("INSERT INTO admin_session (token_hash, staff_id, created_at, expires_at, last_active_at, ip, perm_version)"
        + " SELECT ?, id, ?, ?, ?, ?, perm_version FROM staff WHERE id = ?", hash, now, expires, now, ip, staffId);
  }

  Session session(String hash) {
    List<Session> l = jdbc.query("SELECT token_hash, staff_id, created_at, expires_at, last_active_at, revoked_at FROM admin_session WHERE token_hash = ?",
        (rs, i) -> new Session(rs.getString(1), rs.getLong(2), rs.getObject(3, LocalDateTime.class), rs.getObject(4, LocalDateTime.class),
            rs.getObject(5, LocalDateTime.class), rs.getObject(6, LocalDateTime.class)), hash);
    return l.isEmpty() ? null : l.get(0);
  }

  void touch(String hash, LocalDateTime at) {
    jdbc.update("UPDATE admin_session SET last_active_at = ? WHERE token_hash = ? AND last_active_at < ?", at, hash, at);
  }

  void revoke(String hash, LocalDateTime now) {
    jdbc.update("UPDATE admin_session SET revoked_at = ? WHERE token_hash = ? AND revoked_at IS NULL", now, hash);
  }

  int revokeAll(long staffId, LocalDateTime now) {
    return jdbc.update("UPDATE admin_session SET revoked_at = ? WHERE staff_id = ? AND revoked_at IS NULL", now, staffId);
  }

  void insertTicket(String hash, long staffId, String purpose, LocalDateTime now, LocalDateTime expires, String ip) {
    jdbc.update("INSERT INTO admin_login_ticket (ticket_hash, staff_id, purpose, created_at, expires_at, ip) VALUES (?,?,?,?,?,?)",
        hash, staffId, purpose, now, expires, ip);
  }

  Ticket ticket(String hash) {
    List<Ticket> l = jdbc.query("SELECT ticket_hash, staff_id, purpose, expires_at, used_at, email_verified_at FROM admin_login_ticket WHERE ticket_hash = ?",
        (rs, i) -> new Ticket(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getObject(4, LocalDateTime.class), rs.getObject(5, LocalDateTime.class),
            rs.getObject(6, LocalDateTime.class)), hash);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 用掉一张登录凭据：只有还没用过、没过期的才用得掉（条件更新，并发时只有一个请求能用掉）；返回是否用掉了 */
  boolean useTicket(String hash, LocalDateTime now) {
    return jdbc.update("UPDATE admin_login_ticket SET used_at = ? WHERE ticket_hash = ? AND used_at IS NULL AND expires_at > ?", now, hash, now) == 1;
  }

  void ticketEmailVerified(String hash, LocalDateTime now) {
    jdbc.update("UPDATE admin_login_ticket SET email_verified_at = ? WHERE ticket_hash = ?", now, hash);
  }

  /** 作废这个员工还没用的全部登录凭据（重置 2FA 时） */
  void useAllTickets(long staffId, LocalDateTime now) {
    jdbc.update("UPDATE admin_login_ticket SET used_at = ? WHERE staff_id = ? AND used_at IS NULL", now, staffId);
  }

  void loginLog(Long staffId, String emailLc, LocalDateTime at, String ip, String result) {
    jdbc.update("INSERT INTO login_log (staff_id, email_lc, at, ip, result) VALUES (?,?,?,?,?)", staffId, emailLc, at, ip, result);
  }

  void insertEmailCode(long staffId, String codeHash, LocalDateTime now, LocalDateTime expires) {
    jdbc.update("INSERT INTO staff_email_code (staff_id, purpose, code_hash, created_at, expires_at) VALUES (?, 'REBIND', ?, ?, ?)",
        staffId, codeHash, now, expires);
  }

  /** 最新一个还没用过的重新绑定验证码 */
  EmailCode latestCode(long staffId) {
    List<EmailCode> l = jdbc.query("SELECT id, code_hash, expires_at, attempts, used_at FROM staff_email_code WHERE staff_id = ? AND purpose = 'REBIND'"
        + " ORDER BY id DESC LIMIT 1", (rs, i) -> new EmailCode(rs.getLong(1), rs.getString(2), rs.getObject(3, LocalDateTime.class), rs.getInt(4),
            rs.getObject(5, LocalDateTime.class)), staffId);
    return l.isEmpty() ? null : l.get(0);
  }

  void codeAttempt(long id) {
    jdbc.update("UPDATE staff_email_code SET attempts = attempts + 1 WHERE id = ?", id);
  }

  void codeUsed(long id, LocalDateTime now) {
    jdbc.update("UPDATE staff_email_code SET used_at = ? WHERE id = ?", now, id);
  }

  /** 本人角色上的数据范围（R-31-02，第 1 批 D4-a1）；角色停用了也照样给（停用的角色没有权限点，看不到任何列表）；没有这个员工返回 null（按 OWN 算） */
  String dataScopeOf(long staffId) {
    List<String> l = jdbc.queryForList("SELECT r.data_scope FROM role r JOIN staff s ON s.role_id = r.id WHERE s.id = ?", String.class, staffId);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 员工所在角色的权限点（超管不靠这里，按全部算）。角色停用了就一个都没有（PR #12 运维安全审查 🟢2：恢复也会拦，这里是第二道） */
  List<String> permsOf(long staffId) {
    return jdbc.queryForList("SELECT rp.perm_code FROM role_permission rp JOIN staff s ON s.role_id = rp.role_id JOIN role r ON r.id = s.role_id"
        + " WHERE s.id = ? AND r.status = 'ACTIVE'", String.class, staffId);
  }

  record IpRow(long id, String cidr) {}

  /** 后台 IP 白名单的每一行 */
  List<IpRow> ipAllow() {
    return jdbc.query("SELECT id, cidr FROM admin_ip_allow ORDER BY id", (rs, i) -> new IpRow(rs.getLong(1), rs.getString(2)));
  }

  // ---------------------------------------------------------------- 员工页、邀请（第 1 批 C）

  record StaffRow(long id, String email, String name, long roleId, String roleName, String roleCode, String status, boolean has2fa,
      LocalDateTime totpResetAt, LocalDateTime lastLoginAt, LocalDateTime createdAt, String roleStatus, String dataScope) {}

  record RoleRow(long id, String code, String name, String status) {}

  record Invite(String hash, long staffId, LocalDateTime expiresAt, LocalDateTime usedAt, LocalDateTime revokedAt) {}

  private static final String ROW_COLS = "s.id, s.email, s.name, s.role_id, r.name AS role_name, r.code AS role_code, s.status,"
      + " s.totp_secret_enc IS NOT NULL AS has2fa, s.totp_reset_at, s.last_login_at, s.created_at, r.status AS role_status, r.data_scope";

  private static StaffRow row(ResultSet rs, int i) throws SQLException {
    return new StaffRow(rs.getLong("id"), rs.getString("email"), rs.getString("name"), rs.getLong("role_id"), rs.getString("role_name"),
        rs.getString("role_code"), rs.getString("status"), rs.getBoolean("has2fa"), rs.getObject("totp_reset_at", LocalDateTime.class),
        rs.getObject("last_login_at", LocalDateTime.class), rs.getObject("created_at", LocalDateTime.class), rs.getString("role_status"),
        rs.getString("data_scope"));
  }

  /**
   * 还没绑 2FA 的员工（首页待办，第 1 批 D4-b）：已邀请（还没激活）的，和在职但 2FA 被重置、还没重新绑的。按 id 排。
   * inviteExpiresAt：已邀请的那条有效邀请（没用、没作废）的到期时刻，没有就是 null；totpResetAt：重置的时刻。
   */
  /**
   * 没绑 2FA 的员工（首页待办）。inviteExpiresAt = 没用过、没作废的邀请里最晚的到期时刻（过期的也算，过期了就是超时）；
   * 一条都没有（全被作废了）就是 null。roleCode 用来判看的人能不能对他重发邀请（超管只有超管能邀请）。
   */
  record No2fa(long id, String name, String status, String roleCode, LocalDateTime inviteExpiresAt, LocalDateTime totpResetAt) {}

  List<No2fa> without2fa() {
    return jdbc.query("SELECT s.id, s.name, s.status, r.code AS role_code, s.totp_reset_at,"
        + " (SELECT MAX(i.expires_at) FROM staff_invite i WHERE i.staff_id = s.id AND i.used_at IS NULL AND i.revoked_at IS NULL) AS invite_expires_at"
        + " FROM staff s JOIN role r ON r.id = s.role_id WHERE s.totp_secret_enc IS NULL AND s.status IN ('INVITED', 'ACTIVE') ORDER BY s.id",
        (rs, i) -> new No2fa(rs.getLong("id"), rs.getString("name"), rs.getString("status"), rs.getString("role_code"),
            rs.getObject("invite_expires_at", LocalDateTime.class), rs.getObject("totp_reset_at", LocalDateTime.class)));
  }

  List<StaffRow> staffList() {
    return jdbc.query("SELECT " + ROW_COLS + " FROM staff s JOIN role r ON r.id = s.role_id ORDER BY s.id", StaffAuthRepo::row);
  }

  StaffRow staffRow(long id) {
    List<StaffRow> l = jdbc.query("SELECT " + ROW_COLS + " FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ?", StaffAuthRepo::row, id);
    return l.isEmpty() ? null : l.get(0);
  }

  List<RoleRow> roles() {
    return jdbc.query("SELECT id, code, name, status FROM role ORDER BY id", (rs, i) -> new RoleRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
  }

  RoleRow role(long id) {
    List<RoleRow> l = jdbc.query("SELECT id, code, name, status FROM role WHERE id = ?", (rs, i) -> new RoleRow(rs.getLong(1), rs.getString(2), rs.getString(3),
        rs.getString(4)), id);
    return l.isEmpty() ? null : l.get(0);
  }

  RoleRow roleByCode(String code) {
    List<RoleRow> l = jdbc.query("SELECT id, code, name, status FROM role WHERE code = ?", (rs, i) -> new RoleRow(rs.getLong(1), rs.getString(2), rs.getString(3),
        rs.getString(4)), code);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 压测造数的记号域名（scripts/loadtest/seed.mjs 的 MARK_DOMAIN；用例核对两边一致） */
  static final String LOADTEST_DOMAIN = "loadtest.invalid";

  /** 在职超管里压测账号（邮箱 @loadtest.invalid）有几个：首位超管被拒时区分"压测没收尾"（crm-prod-loadtest-flow#1） */
  int activeLoadtestSuperAdmins() {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM staff s JOIN role r ON r.id = s.role_id WHERE r.code = 'sa' AND s.status = 'ACTIVE' AND s.email_lc LIKE ?",
        Integer.class, "%@" + LOADTEST_DOMAIN);
    return n == null ? 0 : n;
  }

  /** 在职超管的邮箱（按员工号）：系统参数里钱和风控相关的几项被改时一起收安全提醒（#225 审查 🟡1） */
  java.util.List<String> activeSuperAdminEmails() {
    return jdbc.queryForList("SELECT s.email FROM staff s JOIN role r ON r.id = s.role_id WHERE r.code = 'sa' AND s.status = 'ACTIVE' ORDER BY s.id", String.class);
  }

  /** 在职的超管有几个（首位超管只在一个都没有时才能用服务器命令建） */
  int activeSuperAdmins() {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM staff s JOIN role r ON r.id = s.role_id WHERE r.code = 'sa' AND s.status = 'ACTIVE'", Integer.class);
    return n == null ? 0 : n;
  }

  long insertStaff(String email, String emailLc, String name, long roleId, LocalDateTime now) {
    org.springframework.jdbc.support.GeneratedKeyHolder kh = new org.springframework.jdbc.support.GeneratedKeyHolder();
    jdbc.update(c -> {
      var ps = c.prepareStatement("INSERT INTO staff (email, email_lc, name, role_id, status, created_at) VALUES (?, ?, ?, ?, 'INVITED', ?)",
          java.sql.Statement.RETURN_GENERATED_KEYS);
      ps.setString(1, email);
      ps.setString(2, emailLc);
      ps.setString(3, name);
      ps.setLong(4, roleId);
      ps.setObject(5, now);
      return ps;
    }, kh);
    return kh.getKey().longValue();
  }

  void insertInvite(String hash, long staffId, LocalDateTime now, LocalDateTime expires) {
    jdbc.update("INSERT INTO staff_invite (token_hash, staff_id, created_at, expires_at) VALUES (?, ?, ?, ?)", hash, staffId, now, expires);
  }

  /** 作废所有"已邀请、还没激活"的超管的未用邀请链接（crm admin-init 每次执行都先作废旧链接，PR #10 运维安全复审 🟡N1） */
  int revokeInvitedSuperAdminInvites(long saRoleId, LocalDateTime now) {
    return jdbc.update("UPDATE staff_invite i JOIN staff s ON s.id = i.staff_id SET i.revoked_at = ? WHERE s.role_id = ? AND s.status = 'INVITED'"
        + " AND i.used_at IS NULL AND i.revoked_at IS NULL", now, saRoleId);
  }

  /** "超管"那一段的一行：员工号、加锁读到的状态 */
  record SaRow(long id, String status) {}

  /**
   * 接受超管邀请时锁住"超管"那一段的全部员工行（在职、已邀请、已禁用、作废的都算），返回员工号和锁住时的状态。
   * 和 {@link #lockActiveSuperAdmins} 从同一个 idx_staff_role 进去、锁同一段（那条 status 不在索引里，RR 下本来就锁整段），
   * 只是把已邀请的也返回：首位超管激活后要作废的"其余已邀请超管"直接从这里取，不再在锁住员工行之后另锁一次
   * （以前的 otherInvitedSuperAdmins 是"员工行 → 超管集合"，锁顺序机器检查初跑查出，Amos 2026-12-12 定改代码）
   */
  List<SaRow> lockSuperAdminRows(long saRoleId) {
    // "超管"角色号由调用方给（事务外看的那一眼，角色代码不变）：不带子查询，事务第一句也不会先定快照（LockOrder 规则 13 / 15 #10）
    return jdbc.query("SELECT s.id, s.status FROM staff s WHERE s.role_id = ? ORDER BY s.id FOR UPDATE OF s",
        (rs, i) -> new SaRow(rs.getLong(1), rs.getString(2)), saRoleId);
  }

  /**
   * 同一邮箱要新建员工时，把"邀请已作废"的旧记录的 email_lc 换成占位 voided:员工号，腾出唯一索引 uk_staff_email 给新记录
   *（Amos 12-10 默认②：查重不算作废的，新建生成新记录、旧记录保留）。只改 email_lc：email 列（显示用）、状态、审计都原样保留；
   * 占位里没有 @，不会和真邮箱撞。只认 VOIDED 行（条件更新）
   */
  boolean releaseVoidedEmail(long id) {
    return jdbc.update("UPDATE staff SET email_lc = CONCAT('voided:', id) WHERE id = ? AND status = 'VOIDED'", id) == 1;
  }

  /**
   * 同一邮箱要新建员工时，把"已禁用、从没激活过"的旧记录的 email_lc 换成占位 disabled:员工号，腾出唯一索引 uk_staff_email
   *（crm-accept-fix#2，Amos 定方案 A：发错的邀请禁用后能用同一邮箱重新邀请；旧记录保留、状态仍是已禁用、审计可查）。
   * 和 {@link #releaseVoidedEmail} 一样只改 email_lc、占位里没有 @（{@link #byEmail} 永远取不到它）。
   * 条件更新只认已禁用、没绑过 2FA、没登录过的行；"没用掉过邀请链接"由调用方先用 {@link #neverActivated} 判
   *（已禁用、没激活过的不会再变成激活过：接受邀请拒已禁用的，恢复要求激活过）
   */
  boolean releaseDisabledEmail(long id) {
    return jdbc.update("UPDATE staff SET email_lc = CONCAT('disabled:', id) WHERE id = ? AND status = 'DISABLED'"
        + " AND totp_secret_enc IS NULL AND last_login_at IS NULL", id) == 1;
  }

  /**
   * 从没激活过（crm-accept-fix#2 腾邮箱用）：没用掉过邀请链接，而且没绑过 2FA、没登录过——三样都要，比 {@link #everActivated} 严
   *（激活过又被禁用的绝不能被当成"没激活过"腾走邮箱，宁可不腾）
   */
  boolean neverActivated(long id) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM staff s WHERE s.id = ? AND s.totp_secret_enc IS NULL AND s.last_login_at IS NULL"
        + " AND NOT EXISTS (SELECT 1 FROM staff_invite i WHERE i.staff_id = s.id AND i.used_at IS NOT NULL)", Integer.class, id);
    return n != null && n == 1;
  }

  /** 已邀请的员工作废：改成"邀请已作废"（VOIDED，不算已禁用：不能再激活、不能重发邀请、不能恢复；Amos 12-10 按默认） */
  boolean voidInvited(long id) {
    return jdbc.update("UPDATE staff SET status = 'VOIDED' WHERE id = ? AND status = 'INVITED'", id) == 1;
  }

  /** 激活过没有：用掉过邀请链接（设好密码、绑好 2FA 才会用掉，InviteService.confirm）。只看 status 分不出"被禁用的在职员工"和"作废的邀请" */
  boolean everActivated(long id) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM staff_invite WHERE staff_id = ? AND used_at IS NOT NULL", Integer.class, id);
    return n != null && n > 0;
  }

  /** 恢复：已禁用 → 在职，SQL 里同样要求激活过（双保险，PR #11 产品复审 🟡2③） */
  boolean restore(long id) {
    return jdbc.update("UPDATE staff SET status = 'ACTIVE', failed_count = 0, locked_until = NULL WHERE id = ? AND status = 'DISABLED'"
        + " AND EXISTS (SELECT 1 FROM staff_invite i WHERE i.staff_id = staff.id AND i.used_at IS NOT NULL)", id) == 1;
  }

  /**
   * 演示管理员接着灌（crm-demo-env#3，只在测试环境，{@code StaffService#demoAdmin} 调）：在职 → 回到"已邀请"，密码、2FA 清空，
   * 之后照新邀请重新设密码、绑 2FA（原来的密码谁也没见过）。条件更新：只改这个邮箱的在职超管行。
   */
  boolean resetDemoAdminToInvited(long id, String emailLc) {
    return jdbc.update("UPDATE staff SET status = 'INVITED', password_hash = NULL, totp_secret_enc = NULL, totp_pending_enc = NULL, totp_last_step = NULL,"
        + " totp_reset_at = NULL, failed_count = 0, locked_until = NULL WHERE id = ? AND email_lc = ? AND status = 'ACTIVE'", id, emailLc) == 1;
  }

  /** 重发：这个员工以前的邀请链接全部作废 */
  int revokeInvites(long staffId, LocalDateTime now) {
    return jdbc.update("UPDATE staff_invite SET revoked_at = ? WHERE staff_id = ? AND used_at IS NULL AND revoked_at IS NULL", now, staffId);
  }

  Invite invite(String hash) {
    List<Invite> l = jdbc.query("SELECT token_hash, staff_id, expires_at, used_at, revoked_at FROM staff_invite WHERE token_hash = ?",
        (rs, i) -> new Invite(rs.getString(1), rs.getLong(2), rs.getObject(3, LocalDateTime.class), rs.getObject(4, LocalDateTime.class),
            rs.getObject(5, LocalDateTime.class)), hash);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 激活时用掉邀请：只有没用过、没作废、没过期的才用得掉（条件更新） */
  boolean useInvite(String hash, LocalDateTime now) {
    return jdbc.update("UPDATE staff_invite SET used_at = ? WHERE token_hash = ? AND used_at IS NULL AND revoked_at IS NULL AND expires_at > ?", now, hash, now) == 1;
  }

  void setPassword(long id, String hash) {
    jdbc.update("UPDATE staff SET password_hash = ? WHERE id = ?", hash, id);
  }

  /** 激活：绑好 2FA 才从"已邀请"变"在职"（R-14-06） */
  boolean activate(long id, byte[] secretEnc, long step) {
    return jdbc.update("UPDATE staff SET status = 'ACTIVE', totp_secret_enc = ?, totp_pending_enc = NULL, totp_last_step = ?, failed_count = 0,"
        + " locked_until = NULL WHERE id = ? AND status = 'INVITED'", secretEnc, step, id) == 1;
  }

  // ---------------------------------------------------------------- 禁用、改角色、角色管理（第 1 批 D1）

  /** 禁用：在职 → 已禁用（条件更新） */
  /** 在职 / 已邀请 → 已禁用（from 是锁住时读到的状态，条件更新再核一遍；已邀请的也能禁用，crm-accept-fix#1） */
  boolean disable(long id, String from) {
    return jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ? AND status = ?", id, from) == 1;
  }

  /**
   * 锁住"超管"那一段（禁用、改角色时判"最后一个超管"，两个超管同时互相禁用时串行），返回在职超管的员工号。只锁员工行（OF s），角色行按全局顺序另锁。
   * 实际锁的范围：从 idx_staff_role（只有 role_id 一列）进去，REPEATABLE READ 下会给"超管"角色的全部员工行（在职、已邀请、已禁用、作废的都算，
   * status 不在索引里，要回表才过滤）加 next-key 锁，连同这一段的间隙——别的事务这时不能往"超管"那一段插人或改进来。
   * 比"只锁在职超管"宽，但都是超管行，功能上无害（推断；PR #13 运维安全审查 🟢4 更正了原来"只锁超管这几行"的说法）
   */
  List<Long> lockActiveSuperAdmins(long saRoleId) {
    // 从"超管"角色的 role_id 索引进去（JOIN 写法会让优化器扫整张员工表、把扫过的员工行全锁上）；
    // "超管"角色号由调用方给（事务外看的那一眼，角色代码不变）：不带子查询，事务第一句也不会先定快照（LockOrder 规则 13 / 15 #4）
    return jdbc.queryForList("SELECT s.id FROM staff s WHERE s.role_id = ? AND s.status = 'ACTIVE' ORDER BY s.id FOR UPDATE OF s", Long.class, saRoleId);
  }

  /** 改员工的角色：权限版本 +1（"权限已变更"提示，技术方案 8.2） */
  void setRole(long staffId, long roleId) {
    jdbc.update("UPDATE staff SET role_id = ?, perm_version = perm_version + 1 WHERE id = ?", roleId, staffId);
  }

  /** 角色的权限点改了：用这个角色的员工权限版本 +1 */
  void bumpPermVersionOfRole(long roleId) {
    jdbc.update("UPDATE staff SET perm_version = perm_version + 1 WHERE role_id = ?", roleId);
  }

  /**
   * 会话记的权限版本和员工当前的不一样 → 同步过来并返回 true（这一次请求带"权限已变更"，下一次就不带了，只提示一次；技术方案 8.2）。
   * 条件更新：同一个会话并发的两个请求只有一个拿到 true。
   * 先用不加锁的读拿员工的权限版本，再只更新会话这一行：原来的 UPDATE … JOIN staff 会先锁会话行、再给员工行加共享锁，
   * 和禁用 / 改角色"先锁员工、再作废他的会话"顺序相反，会死锁（D1 收尾，锁顺序：员工行 → 会话行）。
   * 先读后写之间有空隙（PR #13 测试审查 🟢4）：读完员工的版本、写会话之前，别人又改了一次角色 → 会话记的是旧版本，下一次请求再提示一次
   * "权限已变更"。最坏是多提示一次，不会漏提示（会话的版本只会落后、不会超前），可以接受；权限点本身每次请求都按员工当前的角色现查，不受影响。
   */
  boolean takePermChanged(String sessionHash) {
    List<Integer> v = jdbc.queryForList("SELECT s.perm_version FROM admin_session a JOIN staff s ON s.id = a.staff_id WHERE a.token_hash = ?",
        Integer.class, sessionHash);
    return !v.isEmpty() && jdbc.update("UPDATE admin_session SET perm_version = ? WHERE token_hash = ? AND perm_version <> ?",
        v.get(0), sessionHash, v.get(0)) == 1;
  }

  /** "邀请已作废"是谁、什么时候、因为什么作废的（审计里那一条；首位超管激活时自动作废） */
  record VoidInfo(LocalDateTime at, String by, String reason) {}

  VoidInfo voidInfo(long staffId) {
    List<VoidInfo> l = jdbc.query("SELECT at_utc, actor_name, reason FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND action = ?"
        + " ORDER BY id DESC LIMIT 1", (rs, i) -> new VoidInfo(rs.getObject(1, LocalDateTime.class), rs.getString(2), rs.getString(3)),
        String.valueOf(staffId), InviteService.VOID_ACTION);
    return l.isEmpty() ? null : l.get(0);
  }

  record RoleFull(long id, String code, String name, String dataScope, boolean builtin, String status, int version, int users) {}

  private static final String ROLE_FULL = "SELECT r.id, r.code, r.name, r.data_scope, r.builtin, r.status, r.version,"
      + " (SELECT COUNT(*) FROM staff s WHERE s.role_id = r.id AND s.status IN ('INVITED', 'ACTIVE')) AS users FROM role r";

  private static RoleFull roleFull(ResultSet rs, int i) throws SQLException {
    return new RoleFull(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBoolean(5), rs.getString(6), rs.getInt(7), rs.getInt(8));
  }

  /** 角色列表（用的员工数 = 已邀请 + 在职；已禁用、邀请已作废的不算"在用"） */
  List<RoleFull> roleList() {
    return jdbc.query(ROLE_FULL + " ORDER BY r.builtin DESC, r.id", StaffAuthRepo::roleFull);
  }

  RoleFull roleFull(long id) {
    List<RoleFull> l = jdbc.query(ROLE_FULL + " WHERE r.id = ?", StaffAuthRepo::roleFull, id);
    return l.isEmpty() ? null : l.get(0);
  }

  /**
   * 加锁读角色（停用、改权限点、给员工分这个角色时串行：停用时不会有人正好被分到它）。只按主键锁角色行、不带数员工的子查询：
   * 子查询是一致性读，事务第一句带它会在等锁之前就定下快照（LockOrder 规则 13），所以这里 users 恒为 -1，要员工数在锁住之后调 {@link #roleUsers}。
   */
  RoleFull roleForUpdate(long id) {
    List<RoleFull> l = jdbc.query("SELECT r.id, r.code, r.name, r.data_scope, r.builtin, r.status, r.version, -1 AS users FROM role r WHERE r.id = ? FOR UPDATE OF r",
        StaffAuthRepo::roleFull, id);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 在用这个角色的员工数（已邀请 + 在职）；停用角色时在 {@link #roleForUpdate} 锁住角色行之后调（给员工分角色也先锁角色行，数到的是最新的） */
  int roleUsers(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM staff s WHERE s.role_id = ? AND s.status IN ('INVITED', 'ACTIVE')", Integer.class, id);
  }

  /**
   * 角色的权限点，加共享锁（新建员工、改角色、恢复时判"带不带 ★"用，Amos 12-10 默认③）。调用前已锁住角色行；
   * 编辑角色也是先锁角色行再改权限点，两边串行，读到的就是最新的（不加锁读会读到事务开始时的快照）。全局顺序：角色行 → 角色权限点
   */
  List<String> rolePermsForShare(long roleId) {
    return jdbc.queryForList("SELECT p.perm_code FROM role_permission p WHERE p.role_id = ? ORDER BY p.perm_code FOR SHARE OF p", String.class, roleId);
  }

  /** 带这些权限点（任一）的角色号：列表、详情的按钮和"能选的角色"判 ★ 用（只是显示，执行时另加锁再判） */
  java.util.Set<Long> rolesWithAny(java.util.Collection<String> codes) {
    if (codes.isEmpty()) return java.util.Set.of();
    String marks = String.join(",", java.util.Collections.nCopies(codes.size(), "?"));
    return new java.util.HashSet<>(jdbc.queryForList("SELECT DISTINCT role_id FROM role_permission WHERE perm_code IN (" + marks + ")", Long.class, codes.toArray()));
  }

  List<String> rolePerms(long roleId) {
    return jdbc.queryForList("SELECT perm_code FROM role_permission WHERE role_id = ? ORDER BY perm_code", String.class, roleId);
  }

  boolean roleNameTaken(String name, long exceptId) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM role WHERE name = ? AND id <> ?", Integer.class, name, exceptId);
    return n != null && n > 0;
  }

  long insertRole(String name, String dataScope, LocalDateTime now) {
    org.springframework.jdbc.support.GeneratedKeyHolder kh = new org.springframework.jdbc.support.GeneratedKeyHolder();
    jdbc.update(c -> {
      var ps = c.prepareStatement("INSERT INTO role (name, data_scope, builtin, status, created_at) VALUES (?, ?, 0, 'ACTIVE', ?)",
          java.sql.Statement.RETURN_GENERATED_KEYS);
      ps.setString(1, name);
      ps.setString(2, dataScope);
      ps.setObject(3, now);
      return ps;
    }, kh);
    return kh.getKey().longValue();
  }

  /** 改角色的名字、数据范围：版本对得上才改（两个超管同时改，后保存的拿到 false，AC-14-60） */
  boolean updateRole(long id, int version, String name, String dataScope) {
    return jdbc.update("UPDATE role SET name = ?, data_scope = ?, version = version + 1 WHERE id = ? AND version = ?", name, dataScope, id, version) == 1;
  }

  void setRolePerms(long roleId, java.util.Collection<String> perms) {
    jdbc.update("DELETE FROM role_permission WHERE role_id = ?", roleId);
    for (String p : perms) jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?, ?)", roleId, p);
  }

  boolean setRoleStatus(long id, int version, String status) {
    return jdbc.update("UPDATE role SET status = ?, version = version + 1 WHERE id = ? AND version = ?", status, id, version) == 1;
  }

  // ---------------------------------------------------------------- 审批中心（第 1 批 D2）：审批人按全局锁顺序加共享锁

  /** 审批人这一刻的员工行（在职、角色、关联的客户号） */
  record Reviewing(long id, String name, String emailLc, String status, long roleId, Long linkedCustomerId) {}

  private static Reviewing reviewing(ResultSet rs, int i) throws SQLException {
    long linked = rs.getLong(6);
    return new Reviewing(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.wasNull() ? null : linked);
  }

  /** 共享锁读角色行（领取、审批时：和编辑 / 停用角色、改员工角色、禁用员工串行；全局顺序：角色行 → 角色权限点 → 员工行） */
  RoleRow roleForShare(long id) {
    List<RoleRow> l = jdbc.query("SELECT r.id, r.code, r.name, r.status FROM role r WHERE r.id = ? FOR SHARE OF r",
        (rs, i) -> new RoleRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)), id);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 共享锁读审批人的员工行（只锁员工这一行；调用方已锁住他的角色行） */
  Reviewing reviewerForShare(long id) {
    List<Reviewing> l = jdbc.query("SELECT s.id, s.name, s.email_lc, s.status, s.role_id, s.linked_customer_id FROM staff s WHERE s.id = ? FOR SHARE OF s",
        StaffAuthRepo::reviewing, id);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 不加锁读（列表、详情、角标这些只读的接口） */
  Reviewing reviewer(long id) {
    List<Reviewing> l = jdbc.query("SELECT id, name, email_lc, status, role_id, linked_customer_id FROM staff WHERE id = ?", StaffAuthRepo::reviewing, id);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 用这个角色的员工（编辑角色的权限点后逐个释放手上新权限不能审的审批单；调用方已锁住这些员工行） */
  List<Long> staffIdsOfRole(long roleId) {
    return jdbc.queryForList("SELECT id FROM staff WHERE role_id = ? ORDER BY id", Long.class, roleId);
  }
}
