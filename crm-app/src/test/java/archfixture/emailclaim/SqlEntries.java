package archfixture.emailclaim;

import app.crm.common.email.EmailOwners;
import org.springframework.jdbc.core.JdbcTemplate;

/** EmailClaimRuleTest SQL 规则的反例和正例（不运行，只给测试读字节码）。方法名就是期望：sql 开头、不带 Ok 的是反例 */
public class SqlEntries {
  JdbcTemplate jdbc;
  EmailOwners owners;

  /** 反例：改客户邮箱不拿锁 */
  void sqlNoClaim(long id, String e) {
    jdbc.update("UPDATE customer SET email = ?, email_lc = ? WHERE id = ?", e, e, id);
  }

  /** 反例：拿锁在写之后 */
  void sqlClaimAfter(long id, String e) {
    jdbc.update("UPDATE staff s SET s.email_lc = ? WHERE s.id = ?", e, id);
    owners.claim(e);
  }

  /** 反例：INSERT 不写列名 */
  void sqlInsertNoColumns() {
    jdbc.update("INSERT INTO customer VALUES (1, 'a@b.c')");
  }

  /** 反例：撞了唯一键时改邮箱 */
  void sqlOnDuplicate(String e) {
    jdbc.update("INSERT INTO staff (id, name) VALUES (1, 'x') ON DUPLICATE KEY UPDATE email_lc = ?", e);
  }

  /** 反例：REPLACE */
  void sqlReplace(String e) {
    jdbc.update("REPLACE INTO customer (id, email) VALUES (1, ?)", e);
  }

  /** 反例：反引号、库名 */
  void sqlQuoted(String e) {
    jdbc.update("UPDATE `crm`.`staff` SET `email` = ? WHERE id = 1", e);
  }

  /** 反例：解析不成，但像在写邮箱列 */
  void sqlUnparseable(String e) {
    jdbc.update("UPDATE staff SET email = ? WHERE ((( id = 1", e);
  }

  /** 反例：lambda 里写、哪里都没拿锁 */
  Runnable sqlLambdaNoClaim(String e) {
    return () -> jdbc.update("UPDATE customer SET email_lc = ? WHERE id = 1", e);
  }

  /** 正例：先拿锁 */
  void sqlOk(String e) {
    owners.claim(e);
    jdbc.update("UPDATE customer SET email = ?, email_lc = ? WHERE id = 1", e, e);
  }

  /** 正例：外层先拿锁、再创建写邮箱的 lambda */
  Runnable sqlLambdaOk(String e) {
    owners.claim(e);
    return () -> jdbc.update("UPDATE staff SET email_lc = ? WHERE id = 1", e);
  }

  /** 正例：只在 WHERE 里用邮箱、写别的表 */
  void sqlOtherOk(String e) {
    jdbc.update("UPDATE staff SET name = 'x' WHERE email_lc = ?", e);
    jdbc.update("UPDATE customer_email_code SET used_at = NOW() WHERE email_lc = ?", e);
  }

  /** 正例：登记的仓库方法（测试里把它当 REPO_WRITES 传进去） */
  void repoWrite(String e) {
    jdbc.update("INSERT INTO staff (email, email_lc) VALUES (?, ?)", e, e);
  }
}
