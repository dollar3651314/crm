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
      byte[] totpPendingEnc, Long totpLastStep, LocalDateTime totpResetAt, int failedCount, LocalDateTime lockedUntil) {}

  record Session(String tokenHash, long staffId, LocalDateTime createdAt, LocalDateTime expiresAt, LocalDateTime lastActiveAt,
      LocalDateTime revokedAt) {}

  record Ticket(String hash, long staffId, String purpose, LocalDateTime expiresAt, LocalDateTime usedAt, LocalDateTime emailVerifiedAt) {}

  record EmailCode(long id, String codeHash, LocalDateTime expiresAt, int attempts, LocalDateTime usedAt) {}

  private static final String STAFF_COLS = "s.id, s.email, s.email_lc, s.name, r.code AS role_code, s.status, s.password_hash, s.totp_secret_enc,"
      + " s.totp_pending_enc, s.totp_last_step, s.totp_reset_at, s.failed_count, s.locked_until";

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
        rs.getObject("locked_until", LocalDateTime.class));
  }

  Staff byEmail(String emailLc) {
    List<Staff> l = jdbc.query("SELECT " + STAFF_COLS + " FROM staff s JOIN role r ON r.id = s.role_id WHERE s.email_lc = ?", StaffAuthRepo::staff, emailLc);
    return l.isEmpty() ? null : l.get(0);
  }

  Staff byId(long id) {
    List<Staff> l = jdbc.query("SELECT " + STAFF_COLS + " FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ?", StaffAuthRepo::staff, id);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 加锁读（同一员工的登录、重置串行） */
  Staff byIdForUpdate(long id) {
    List<Staff> l = jdbc.query("SELECT " + STAFF_COLS + " FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ? FOR UPDATE", StaffAuthRepo::staff, id);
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

  /** 员工所在角色的权限点（超管不靠这里，按全部算） */
  List<String> permsOf(long staffId) {
    return jdbc.queryForList("SELECT rp.perm_code FROM role_permission rp JOIN staff s ON s.role_id = rp.role_id WHERE s.id = ?", String.class, staffId);
  }

  record IpRow(long id, String cidr) {}

  /** 后台 IP 白名单的每一行 */
  List<IpRow> ipAllow() {
    return jdbc.query("SELECT id, cidr FROM admin_ip_allow ORDER BY id", (rs, i) -> new IpRow(rs.getLong(1), rs.getString(2)));
  }

  // ---------------------------------------------------------------- 员工页、邀请（第 1 批 C）

  record StaffRow(long id, String email, String name, long roleId, String roleName, String roleCode, String status, boolean has2fa,
      LocalDateTime totpResetAt, LocalDateTime lastLoginAt, LocalDateTime createdAt) {}

  record RoleRow(long id, String code, String name, String status) {}

  record Invite(String hash, long staffId, LocalDateTime expiresAt, LocalDateTime usedAt, LocalDateTime revokedAt) {}

  private static final String ROW_COLS = "s.id, s.email, s.name, s.role_id, r.name AS role_name, r.code AS role_code, s.status,"
      + " s.totp_secret_enc IS NOT NULL AS has2fa, s.totp_reset_at, s.last_login_at, s.created_at";

  private static StaffRow row(ResultSet rs, int i) throws SQLException {
    return new StaffRow(rs.getLong("id"), rs.getString("email"), rs.getString("name"), rs.getLong("role_id"), rs.getString("role_name"),
        rs.getString("role_code"), rs.getString("status"), rs.getBoolean("has2fa"), rs.getObject("totp_reset_at", LocalDateTime.class),
        rs.getObject("last_login_at", LocalDateTime.class), rs.getObject("created_at", LocalDateTime.class));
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

  /** 除了 keepId 以外，"已邀请、还没激活"的超管（返回员工号，并锁住这些行） */
  List<Long> otherInvitedSuperAdmins(long keepId) {
    return jdbc.queryForList("SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id WHERE r.code = 'sa' AND s.status = 'INVITED' AND s.id <> ? ORDER BY s.id FOR UPDATE",
        Long.class, keepId);
  }

  /** 已邀请的员工作废：改成已停用（不能再激活，重发邀请也不行） */
  boolean disableInvited(long id) {
    return jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ? AND status = 'INVITED'", id) == 1;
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
}
