package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.JdbcParameter;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.PlainSelect;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查 M5（第 1 批 D3a）：审计日志的数据范围绕不过去（SJ-8：不是超管只看"资金"类）。读源码里的 SQL（{@link LockingReadTest#sqls} 拼字面量和常量），
 * 用 JSqlParser 解析，不靠正则认表名。规则：
 * <ol>
 *   <li>审计日志页的通用查询只在 {@code common/audit/AuditQuery.java}（数据范围在那里强制加，{@code AuditPageTest} 用随机筛选组合查验）；</li>
 *   <li>写审计只在 {@code common/audit/Audit.java}，而且只能是 {@code INSERT INTO audit_log}；</li>
 *   <li>别处读 audit_log 只许"看某一个对象的记录"：单表（不 JOIN、不子查询、不 UNION）、WHERE 是 AND 连起来的、里面有
 *       {@code object_type = '常量'} 和 {@code object_id = ?}（员工详情的作废记录、审批单详情的历史；能不能看这个对象由那个接口的权限管）；</li>
 *   <li>提到 audit_log、又解析不了的也报（改成解析得了的写法）。</li>
 * </ol>
 * 看不到的（和 {@link LockingReadTest} 一样）：StringBuilder 拼出来的、别的文件里的常量、视图和存储过程。
 */
class AuditScopeTest {
  static final String QUERY_FILE = "common/audit/AuditQuery.java";
  static final String WRITE_FILE = "common/audit/Audit.java";
  private static final Pattern MENTION = Pattern.compile("\\bAUDIT_LOG\\b");
  private static final Pattern SQLISH = Pattern.compile("\\b(SELECT|INSERT|UPDATE|DELETE|REPLACE|FROM|JOIN|INTO)\\b");

  /** 一段 SQL 的问题（没问题 null）；file 是相对 app/crm 的路径 */
  static String problem(String file, String sql) {
    String u = sql.replace("`", "").toUpperCase();
    Matcher m = MENTION.matcher(u);
    if (!m.find() || !SQLISH.matcher(u).find()) return null;
    if (file.equals(QUERY_FILE)) return null;
    Statement st;
    try {
      st = CCJSqlParserUtil.parse(sql);
    } catch (Exception e) {
      return "提到 audit_log 但解析不了";
    }
    if (file.equals(WRITE_FILE)) {
      return st instanceof Insert i && name(i.getTable()).equals("audit_log") ? null : "Audit.java 里只许 INSERT INTO audit_log";
    }
    if (!(st instanceof PlainSelect p)) return "只有 AuditQuery 能这样读写 audit_log（这里只许按对象读：SELECT … FROM audit_log WHERE object_type = '常量' AND object_id = ?）";
    int mentions = 0;
    for (Matcher k = MENTION.matcher(u); k.find(); ) mentions++;
    if (mentions != 1) return "audit_log 出现了不止一次（子查询、JOIN 自己）";
    if (!(p.getFromItem() instanceof Table t) || !name(t).equals("audit_log")) return "audit_log 不在 FROM 的位置（JOIN、子查询进来的）";
    if (p.getJoins() != null && !p.getJoins().isEmpty()) return "读 audit_log 不许 JOIN";
    List<Expression> and = new ArrayList<>();
    flatten(p.getWhere(), and);
    boolean type = and.stream().anyMatch(e -> e instanceof EqualsTo eq && col(eq.getLeftExpression(), "object_type") && eq.getRightExpression() instanceof StringValue);
    boolean id = and.stream().anyMatch(e -> e instanceof EqualsTo eq && col(eq.getLeftExpression(), "object_id") && eq.getRightExpression() instanceof JdbcParameter);
    if (!type || !id) return "别处读 audit_log 只许按对象读：WHERE 里要有 object_type = '常量' AND object_id = ?（通用查询写在 AuditQuery）";
    return null;
  }

  private static void flatten(Expression e, List<Expression> out) {
    if (e instanceof AndExpression a) {
      flatten(a.getLeftExpression(), out);
      flatten(a.getRightExpression(), out);
    } else if (e != null) {
      out.add(e);
    }
  }

  private static boolean col(Expression e, String name) {
    return e instanceof Column c && c.getColumnName().replace("`", "").equalsIgnoreCase(name);
  }

  private static String name(Table t) {
    return t.getName().replace("`", "").toLowerCase();
  }

  @Test
  @DisplayName("M5：crm-app 里读写 audit_log 的 SQL 都守规矩（通用查询只在 AuditQuery、写只在 Audit、别处只按对象读）")
  void 审计的读写都在该在的地方() throws IOException {
    Path root = Path.of("src/main/java/app/crm");
    List<String> bad = new ArrayList<>();
    int seen = 0;
    try (Stream<Path> files = Files.walk(root)) {
      for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) {
        String rel = root.relativize(f).toString().replace('\\', '/');
        for (LockingReadTest.Sql s : LockingReadTest.sqls(Files.readString(f))) {
          String q = s.text().replaceAll("\\s+", " ").strip();
          if (MENTION.matcher(q.replace("`", "").toUpperCase()).find() && SQLISH.matcher(q.toUpperCase()).find()) seen++;
          String p = problem(rel, q);
          if (p != null) bad.add(rel + " 第 " + s.line() + " 行：" + p + "：" + q);
        }
      }
    }
    assertThat(seen).as("扫到了现有读写审计的 SQL（路径没写错）").isGreaterThanOrEqualTo(3);
    assertThat(bad).isEmpty();
  }

  @Test
  @DisplayName("M5 反例：别处不按对象读、object_type 用参数、OR 1=1、少了 object_id、带库名反引号、JOIN 进来、子查询里读、UNION、别处写审计、解析不了，都报；按对象读的不报")
  void 反例() {
    String f = "admin/auth/X.java";
    assertThat(problem(f, "SELECT at_utc, actor_name FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND action = ? ORDER BY id DESC")).isNull();
    assertThat(problem(f, "SELECT * FROM audit_log a WHERE a.object_type = 'approval' AND a.object_id = ?")).isNull();
    assertThat(problem(f, "SELECT a.reason FROM ledger a WHERE a.id = ?")).as("不提 audit_log 的不管").isNull();
    assertThat(problem(f, "audit_log")).as("只是个表名字符串（例如授权名单）").isNull();
    List<String> bad = List.of(
        "SELECT * FROM audit_log WHERE at_utc > ?",
        "SELECT * FROM audit_log WHERE object_type = ? AND object_id = ?",
        "SELECT * FROM audit_log WHERE object_type = 'staff' OR 1 = 1",
        "SELECT * FROM audit_log WHERE object_type = 'staff'",
        "SELECT * FROM `crm`.`audit_log` a WHERE a.category = '审批'",
        "SELECT s.id FROM staff s JOIN audit_log a ON a.object_id = s.id WHERE a.object_type = 'staff' AND a.object_id = ?",
        "SELECT id FROM staff WHERE id IN (SELECT object_id FROM audit_log WHERE category = '审批')",
        "SELECT * FROM audit_log WHERE object_type = 'staff' AND object_id = ? UNION SELECT * FROM audit_log WHERE 1 = 1",
        "SELECT * FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND id IN (SELECT id FROM audit_log)",
        "INSERT INTO audit_log (action) VALUES (?)",
        "SELECT * FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND (((");
    for (String q : bad) assertThat(problem(f, q)).as(q).isNotNull();
    assertThat(problem(WRITE_FILE, "INSERT INTO audit_log (action) VALUES (?)")).isNull();
    assertThat(problem(WRITE_FILE, "SELECT * FROM audit_log WHERE id = ?")).isNotNull();
    assertThat(problem(QUERY_FILE, "SELECT * FROM audit_log a WHERE 1 = 1")).as("AuditQuery 由接口测试守数据范围").isNull();
  }
}
