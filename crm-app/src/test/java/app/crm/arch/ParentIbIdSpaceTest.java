package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * B223 机器检查：两张表的 {@code parent_ib_id} 不是同一种 id——{@code customer.parent_ib_id} 是上级 IB 的<b>客户 id</b>，
 * {@code ib_node.parent_ib_id} 是上级的 <b>ib_node.id</b>。SQL 里把它们和另一种 id 连起来（{@code ib_node.id = customer.parent_ib_id}、
 * {@code customer.id = ib_node.parent_ib_id}）就会连到别人身上，B223 就是这样把数据范围外的 IB 显示成了上级。
 * 读源码里的 SQL（{@link LockingReadTest#sqls}），按 FROM / JOIN 认别名，检查每个"别名.列 = 别名.列"。
 * 看不到的：分两句查（先取出 parent_ib_id 再用 {@code WHERE n.id = ?} 查 ib_node）——这种靠 {@code CustomerParentIbScopeTest} 的行为用例。
 */
class ParentIbIdSpaceTest {
  private static final Pattern ALIAS = Pattern.compile("\\b(?:FROM|JOIN)\\s+(customer|ib_node)\\s+(?:AS\\s+)?(\\w+)", Pattern.CASE_INSENSITIVE);
  private static final Pattern EQ = Pattern.compile("\\b(\\w+)\\.(\\w+)\\s*=\\s*(\\w+)\\.(\\w+)\\b");
  private static final java.util.Set<String> KEYWORDS = java.util.Set.of("WHERE", "ON", "LEFT", "JOIN", "INNER", "STRAIGHT_JOIN", "ORDER", "GROUP",
      "LIMIT", "FOR", "AND", "OR", "UNION", "SET");

  /** 一段 SQL 里连错的地方（没有返回空） */
  static List<String> problems(String sql) {
    Map<String, String> table = new HashMap<>();
    for (Matcher m = ALIAS.matcher(sql); m.find(); ) {
      if (!KEYWORDS.contains(m.group(2).toUpperCase())) table.put(m.group(2), m.group(1).toLowerCase());
    }
    List<String> out = new ArrayList<>();
    for (Matcher m = EQ.matcher(sql); m.find(); ) {
      String bad = wrong(table, m.group(1), m.group(2), m.group(3), m.group(4));
      if (bad == null) bad = wrong(table, m.group(3), m.group(4), m.group(1), m.group(2));
      if (bad != null) out.add(bad + "：" + m.group());
    }
    return out;
  }

  private static String wrong(Map<String, String> table, String a, String aCol, String b, String bCol) {
    if (!aCol.equalsIgnoreCase("parent_ib_id") || !bCol.equalsIgnoreCase("id")) return null;
    String ta = table.get(a);
    String tb = table.get(b);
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
          if (q.toLowerCase().contains(".parent_ib_id")) seen++;
          for (String p : problems(q)) bad.add(rel + " 第 " + s.line() + " 行：" + p);
        }
      }
    }
    assertThat(seen).as("扫到了现有用 parent_ib_id 连表的 SQL（路径没写错）").isGreaterThanOrEqualTo(5);
    assertThat(bad).isEmpty();
  }

  @Test
  @DisplayName("反例：B223 原来的写法（ib_node.id = customer.parent_ib_id）、反过来写、customer.id = ib_node.parent_ib_id 都报；对的写法不报")
  void 反例() {
    assertThat(problems("SELECT pc.name FROM customer c LEFT JOIN ib_node pn ON pn.id = c.parent_ib_id LEFT JOIN customer pc ON pc.id = pn.customer_id"))
        .hasSize(1);
    assertThat(problems("SELECT 1 FROM customer AS c JOIN ib_node n ON c.parent_ib_id = n.id")).hasSize(1);
    assertThat(problems("SELECT 1 FROM ib_node n JOIN customer pc ON pc.id = n.parent_ib_id")).hasSize(1);
    assertThat(problems("SELECT pc.name FROM customer c LEFT JOIN customer pc ON pc.id = c.parent_ib_id")).isEmpty();
    assertThat(problems("SELECT 1 FROM ib_node n LEFT JOIN ib_node pn ON pn.id = n.parent_ib_id LEFT JOIN customer pc ON pc.id = pn.customer_id")).isEmpty();
    assertThat(problems("SELECT 1 FROM customer d JOIN ib_node n ON d.parent_ib_id = n.customer_id")).isEmpty();
    assertThat(problems("SELECT 1 FROM ib_application x LEFT JOIN ib_node pn ON pn.id = x.parent_ib_id")).isEmpty();
  }
}
