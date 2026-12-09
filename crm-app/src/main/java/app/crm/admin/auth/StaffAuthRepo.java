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

  record IpRow(long id, String cidr) {}

  /** 后台 IP 白名单的每一行 */
  List<IpRow> ipAllow() {
    return jdbc.query("SELECT id, cidr FROM admin_ip_allow ORDER BY id", (rs, i) -> new IpRow(rs.getLong(1), rs.getString(2)));
  }
}
