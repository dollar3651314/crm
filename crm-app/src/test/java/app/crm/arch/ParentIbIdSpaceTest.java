package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * B223 机器检查：两张表的 {@code parent_ib_id} 不是同一种 id——{@code customer.parent_ib_id} 是上级 IB 的<b>客户 id</b>，
 * {@code ib_node.parent_ib_id} 是上级的 <b>ib_node.id</b>。SQL 里把它们和另一种 id 连起来（{@code ib_node.id = customer.parent_ib_id}、
 * {@code customer.id = ib_node.parent_ib_id}）就会连到别人身上，B223 就是这样把数据范围外的 IB 显示成了上级。
 * 读源码里的 SQL（{@link LockingReadTest#sqls}），用 JSqlParser 解析（不用正则读 Java，见 {@link ParserFirstTest}）：
 * 认出每张表的别名，检查所有"列 = 列"（JOIN 的 ON、WHERE、子查询里的都算）。
 * 看不到的：分两句查（先取出 parent_ib_id 再用 {@code WHERE n.id = ?} 查 ib_node）——这种靠 {@code CustomerParentIbScopeTest} 的行为用例；
 * 解析不了的 SQL 片段（常量拼接的 WITH RECURSIVE 等）跳过，只数个数。
 */
class ParentIbIdSpaceTest {
  /** 拼进来的变量（{@link LockingReadTest#sqls} 记成 ?）不在值的位置上时（例如拼进来的整段 WHERE）去掉，好让解析器解析 */
  static final java.util.Set<String> VALUE_BEFORE = java.util.Set.of("=", "<", ">", "<=", ">=", "<>", "!=", "(", ",", "IN", "LIMIT", "OFFSET", "AND",
      "OR", "LIKE", "BY", "THEN", "ELSE", "WHEN", "+", "-", "*", "/", "SET", "VALUES", "SELECT", "NOT", "IS", "BETWEEN", "INTERVAL");

  static String dropStrayMarks(String sql) {
    List<String> out = new ArrayList<>();
    for (String tok : sql.split(" ")) {
      if (tok.isEmpty()) continue;
      String prev = out.isEmpty() ? "" : out.get(out.size() - 1);
      boolean valueSpot = VALUE_BEFORE.contains(prev.toUpperCase()) || prev.endsWith("(") || prev.endsWith(",");
      if (tok.equals("?") && !valueSpot) continue;
      out.add(tok);
    }
    return String.join(" ", out);
  }

  /** 在方法调用处断开的片段（例如 {@code IN ( ?} 后面是 marks(n)）补上缺的右括号 */
  static String closeParens(String sql) {
    int open = 0;
    for (char ch : sql.toCharArray()) open += ch == '(' ? 1 : ch == ')' ? -1 : 0;
    return open > 0 ? sql + " )".repeat(open) : sql;
  }

  static Statement parse(String sql) {
    for (String q : List.of(sql, dropStrayMarks(sql), closeParens(dropStrayMarks(sql)))) {
      try {
        return CCJSqlParserUtil.parse(q);
      } catch (Exception e) {
        // 再试去掉多余的 ?
      }
    }
    return null;
  }

  /** 一段 SQL 里连错的地方（没有返回空）；解析不了返回 null */
  static List<String> problems(String sql) {
    Statement st = parse(sql);
    if (st == null) return null;
    Map<String, String> table = new HashMap<>();
    List<EqualsTo> eqs = new ArrayList<>();
    new TablesNamesFinder<Void>() {
      @Override
      public <S> Void visit(Table t, S context) {
        String name = t.getName().replace("`", "").toLowerCase();
        table.put(t.getAlias() == null ? name : t.getAlias().getName().toLowerCase(), name);
        return super.visit(t, context);
      }

      @Override
      public <S> Void visit(EqualsTo e, S context) {
        eqs.add(e);
        return super.visit(e, context);
      }
    }.getTables(st);
    List<String> out = new ArrayList<>();
    for (EqualsTo e : eqs) {
      if (!(e.getLeftExpression() instanceof Column l) || !(e.getRightExpression() instanceof Column r)) continue;
      String bad = wrong(table, l, r);
      if (bad == null) bad = wrong(table, r, l);
      if (bad != null) out.add(bad + "：" + e);
    }
    return out;
  }

  private static String wrong(Map<String, String> table, Column a, Column b) {
    if (!a.getColumnName().equalsIgnoreCase("parent_ib_id") || !b.getColumnName().equalsIgnoreCase("id")) return null;
    if (a.getTable() == null || b.getTable() == null) return null;
    String ta = table.get(a.getTable().getName().toLowerCase());
    String tb = table.get(b.getTable().getName().toLowerCase());
    if ("customer".equals(ta) && "ib_node".equals(tb)) return "customer.parent_ib_id 是客户 id，不能连 ib_node.id（连 customer.id，或连 ib_node.customer_id）";
    if ("ib_node".equals(ta) && "customer".equals(tb)) return "ib_node.parent_ib_id 是 ib_node.id，不能连 customer.id（先连 ib_node 再连 customer）";
    return null;
  }

  @Test
  @DisplayName("B223：crm-app 里没有把 customer.parent_ib_id 连 ib_node.id、或把 ib_node.parent_ib_id 连 customer.id 的 SQL")
  void parentIbId不串() throws IOException {
    Path root = Path.of("src/main/java/app/crm");
    List<String> bad = new ArrayList<>();
    int seen = 0;
    try (Stream<Path> files = Files.walk(root)) {
      for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) {
        String rel = root.relativize(f).toString().replace('\\', '/');
        for (LockingReadTest.Sql s : LockingReadTest.sqls(Files.readString(f))) {
          String q = s.text().replaceAll("\\s+", " ").strip();
          if (!q.toLowerCase().contains("parent_ib_id")) continue;
          List<String> ps = problems(q);
          if (ps == null) continue;
          seen++;
          for (String p : ps) bad.add(rel + " 第 " + s.line() + " 行：" + p);
        }
      }
    }
    assertThat(seen).as("解析到了现有用 parent_ib_id 的 SQL（路径没写错、解析器没全失败）").isGreaterThanOrEqualTo(5);
    assertThat(bad).isEmpty();
  }

  @Test
  @DisplayName("反例：B223 原来的写法（ib_node.id = customer.parent_ib_id）、反过来写、customer.id = ib_node.parent_ib_id、子查询里、WHERE 里、反引号、不写别名都报；对的写法不报")
  void 反例() {
    assertThat(problems("SELECT pc.name FROM customer c LEFT JOIN ib_node pn ON pn.id = c.parent_ib_id LEFT JOIN customer pc ON pc.id = pn.customer_id"))
        .hasSize(1);
    assertThat(problems("SELECT 1 FROM customer AS c JOIN ib_node n ON c.parent_ib_id = n.id")).hasSize(1);
    assertThat(problems("SELECT 1 FROM ib_node n JOIN customer pc ON pc.id = n.parent_ib_id")).hasSize(1);
    assertThat(problems("SELECT pc.name FROM customer c LEFT JOIN customer pc ON pc.id = c.parent_ib_id")).isEmpty();
    assertThat(problems("SELECT 1 FROM ib_node n LEFT JOIN ib_node pn ON pn.id = n.parent_ib_id LEFT JOIN customer pc ON pc.id = pn.customer_id")).isEmpty();
    assertThat(problems("SELECT 1 FROM customer d JOIN ib_node n ON d.parent_ib_id = n.customer_id")).isEmpty();
    assertThat(problems("SELECT 1 FROM ib_application x LEFT JOIN ib_node pn ON pn.id = x.parent_ib_id")).isEmpty();
    // 源码里拼进来的整段 WHERE（扫描器记成 ?）不影响解析
    assertThat(problems("SELECT pc.name FROM customer c LEFT JOIN ib_node pn ON pn.id = c.parent_ib_id LEFT JOIN customer pc ON pc.id = pn.customer_id"
        + " ? ORDER BY c.id DESC LIMIT ?")).hasSize(1);
    assertThat(problems("SELECT 1 FROM ib_application x LEFT JOIN ib_node pn ON pn.id = x.parent_ib_id ? ? ORDER BY x.id LIMIT ?")).isEmpty();
    assertThat(problems("SELECT n.id FROM ib_node n JOIN customer c ON c.id = n.parent_ib_id WHERE n.id IN ( ?")).hasSize(1);
    // 子查询里、WHERE 里、带反引号、不写别名也认
    assertThat(problems("SELECT 1 FROM customer c WHERE EXISTS (SELECT 1 FROM ib_node n WHERE n.id = c.parent_ib_id)")).hasSize(1);
    assertThat(problems("SELECT 1 FROM `customer` c, ib_node n WHERE c.parent_ib_id = n.id")).hasSize(1);
    assertThat(problems("SELECT 1 FROM customer JOIN ib_node ON ib_node.id = customer.parent_ib_id")).hasSize(1);
  }
}
