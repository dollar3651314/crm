package archfixture.outbox;

/**
 * OutboxSqlTest（机器检查 M2）的反例：notify 包以外写 mail_outbox 的各种写法（只在测试代码里，不进生产 jar）。每个嵌套类一种，都要报。
 */
public final class OutboxWrites {
  private OutboxWrites() {}

  /** ① 大写表名 */
  public static final class Upper {
    public static final String SQL = "INSERT INTO MAIL_OUTBOX (kind, to_addr) VALUES (?, ?)";
  }

  /** ② 带库名和反引号 */
  public static final class Quoted {
    public static final String SQL = "INSERT INTO `crm`.`mail_outbox` (kind, to_addr) VALUES (?, ?)";
  }

  /** ③ INSERT … SELECT */
  public static final class InsertSelect {
    public static final String SQL = "INSERT INTO mail_outbox (kind, to_addr) SELECT 'X', email FROM staff";
  }

  /** ④ REPLACE INTO */
  public static final class Replace {
    public static final String SQL = "REPLACE INTO mail_outbox (kind, to_addr) VALUES (?, ?)";
  }

  /** ⑤ UPDATE、DELETE */
  public static final class UpdateDelete {
    public static final String UPDATE = "UPDATE mail_outbox SET status = 'SENT'";
    public static final String DELETE = "DELETE FROM mail_outbox WHERE id = ?";
  }

  /** ⑥ String.format 传表名：常量池里有一个单独的表名（解析不成只读的 SELECT，报） */
  public static final class Format {
    public String sql() {
      return String.format("INSERT INTO %s (kind) VALUES (?)", "mail_outbox");
    }
  }

  /** ⑦ 字符拼接（javac 折叠成一个完整的常量） */
  public static final class Concat {
    public static final String SQL = "INSERT INTO mail" + '_' + "outbox (kind) VALUES (?)";
  }

  /** 正例：只读（和 OpsController 查 24 小时内发过没有一样） */
  public static final class Read {
    public static final String SQL = "SELECT COUNT(*) FROM mail_outbox WHERE kind = ? AND created_at > ?";
  }

  /** 正例：注释里写 INSERT INTO mail_outbox 不进 class 文件 */
  public static final class Comment {
    public int x() {
      return 1;
    }
  }
}
