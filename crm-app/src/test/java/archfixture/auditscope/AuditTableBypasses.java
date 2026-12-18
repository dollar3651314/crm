package archfixture.auditscope;

import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.SimpleJdbcInsert;

/**
 * AuditTableRefsTest 的反例（只在测试代码里）：PR #18 运维安全审查 🟡2 试出来骗过 M5 源码检查的 5 种写法，加上"别的文件里的常量"。
 * 编译后的 class 文件常量池里都有完整的表名，所以看 class 文件的检查都能抓到。
 */
public final class AuditTableBypasses {
  private AuditTableBypasses() {}

  /** ① String.format：表名当参数传进去 */
  public static final class Format {
    public static String sql() {
      return String.format("SELECT * FROM %s WHERE category = ?", "audit_log");
    }
  }

  /** ② 表名放在局部变量里再拼 */
  public static final class LocalVar {
    public static String sql(String cat) {
      String t = "audit_log";
      return "SELECT * FROM " + t + " WHERE category = '" + cat + "'";
    }
  }

  /** ③ Unicode 转义（源码里读到的是 audit 反斜杠 u005f log，编译后就是表名） */
  public static final class Unicode {
    public static String sql() {
      return "SELECT * FROM audit_log WHERE category = ?";
    }
  }

  /** ④ SimpleJdbcInsert.withTableName：不写 SQL 就能写审计表 */
  public static final class Insert {
    public static SimpleJdbcInsert insert(DataSource ds) {
      return new SimpleJdbcInsert(ds).withTableName("audit_log");
    }
  }

  /** ⑤ 字符拼接："audit" + '_' + "log"（编译期常量，javac 折叠成一个字符串） */
  public static final class CharConcat {
    public static String sql() {
      return "SELECT * FROM " + "audit" + '_' + "log";
    }
  }

  /** ⑥ 别的文件里的常量（编译期常量会被内联到用的地方） */
  public static final class CrossFile {
    public static String sql() {
      return "SELECT * FROM " + TableNames.AUDIT + " WHERE 1 = 1";
    }
  }

  /** 正例：注释里写 audit_log、只用 "audit" 这样的词，不算 */
  public static final class Fine {
    /** 读 audit_log 的事交给 AuditQuery */
    public static String word() {
      return "audit";
    }
  }
}
