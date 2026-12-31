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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（crm-gate-clean#1）：测试清 {@code monitor_count} 里某一类的计数行时，必须连同它的邮件名额行（{@code GATE:} 前缀，
 * {@code app.crm.common.monitor.MonitorCounts#GATE}）一起清。
 * <p>起因：问题索引《CI与测试设施》#113 —— {@code StaffPageTest.磁盘用量上报} 只删了 {@code MON_DISK:…}，名额行是 {@code GATE:MON_DISK:…}，
 * 同一 UTC 小时在同一个库里第二次跑，上次留下的名额挡住了信（0 封）；第 2 次是 crm-a-batch#3#7 的 {@code DeployOpsTest}（{@code MON_SERVER}）。
 * CI 每次新库、单独跑隔了整点都看不出。同类第 2 次，按 C165 ③ 改成机器检查。
 * <p>怎么认（扫 {@code src/test/java} 下所有 .java，先去掉注释）：分两步，<b>先宽松找全、再严格判断</b>（crm-gate-clean#2，#303 审查 🟡1）——
 * <ol>
 *   <li>宽松找：字符串字面量和文本块（{@code """…"""}）里，不分大小写同时出现 {@code DELETE} 和 {@code monitor_count} 这两个词的
 *       （反引号、库名 {@code crm.monitor_count}、别名 {@code DELETE mc FROM monitor_count mc} 都算），或 {@code DELETE} 那段后面用 {@code +}
 *       接上的字面量里有 {@code monitor_count} 的，都算"清 monitor_count 的句子"；</li>
 *   <li>严格判：这些句子必须正好是 {@code DELETE FROM monitor_count [WHERE kind LIKE / = …]} 这种写法，不是的一律报"认不出"
 *       （认不出就报，不是认不出就放过）；能认出的再按条件分：</li>
 * </ol>
 * <ul>
 *   <li>没有 WHERE（整表清）：算清了两者；</li>
 *   <li>{@code kind LIKE / = '<模式>'}：模式以 {@code %} 开头（也匹配 {@code GATE:} 那一行）或本身以 {@code GATE:} 开头的，可以；
 *       别的（例如 {@code 'MON_SERVER:%'}）要求<b>同一个文件</b>里清 {@code 'GATE:' + 同一个模式}（反斜杠转义不计）的句子不少于清计数行的句子
 *       （开头清一次、finally 里再清一次的，两处都要配；按条数比，不核位置）；</li>
 *   <li>{@code kind LIKE / = ?}：取这句后面 300 个字符里第一个字符串字面量，它前面是逗号或左括号（是参数的开头，不是 {@code X + "%"} 的后半）时
 *       当参数的开头（{@code "%" + …}、{@code "GATE:" + …}），
 *       以 {@code %} 或 {@code GATE:} 开头的可以；参数写成 {@code MonitorCounts.GATE + "<模式>"}（或静态导入的 {@code GATE + …}）的，
 *       当作 {@code "GATE:<模式>"}；别的（变量、常量拼出来的）认不出 → 报；</li>
 *   <li>别的条件（{@code IN (…)}、{@code hour_utc} 之类）、DELETE 语句被 {@code +} 拼成几段的：认不出 → 报，改成上面的写法。</li>
 * </ul>
 * <p>名额行的种类是 {@code MonitorCounts.cut(GATE + 原种类)}，超过 {@link app.crm.common.monitor.MonitorCounts#KIND_MAX}（96）个字符会被截断；
 * 原种类很长时，名额行不一定等于 {@code "GATE:" + 原种类}，这里只按模式文字比对，不模拟截断——用 {@code LIKE 'GATE:前缀%'} 清就不受影响。
 * <p>看不到的：经变量、方法参数传进来的整句 SQL；表名放在常量里拼（{@code "DELETE FROM " + TABLE}）；在别的文件里清名额行；按小时只清了一部分。
 */
class MonitorCountCleanupTest {
  static final Path TEST_SRC = Path.of("src/test/java");
  static final Pattern DELETE = Pattern.compile("(?is)^\\s*DELETE\\s+FROM\\s+monitor_count\\b(.*)$");
  /** 宽松：一个字面量里同时有 DELETE 和 monitor_count 两个词（不分大小写；反引号、库名、别名、换行都不影响） */
  static final Pattern LOOSE = Pattern.compile("(?is)\\bDELETE\\b.*\\bmonitor_count\\b");
  static final Pattern LOOSE_DELETE = Pattern.compile("(?is)\\bDELETE\\b");
  static final Pattern LOOSE_TABLE = Pattern.compile("(?i)\\bmonitor_count\\b");
  static final Pattern KIND = Pattern.compile("(?is)^\\s*WHERE\\s+kind\\s+(?:LIKE|=)\\s+(?:'([^']*)'|(\\?))\\s*$");

  /** 一个字符串字面量：值（已去掉 Java 转义）、开始和结束位置（在去掉注释后的源码里） */
  record Lit(String value, int start, int end) {}

  /** 去掉 // 和 /* *\/ 注释（字符串、字符、文本块里的不算），换成空格、保留换行，位置和行号不变 */
  static String stripComments(String src) {
    StringBuilder out = new StringBuilder(src.length());
    int i = 0;
    int n = src.length();
    while (i < n) {
      char c = src.charAt(i);
      if (src.startsWith("\"\"\"", i)) {
        int e = src.indexOf("\"\"\"", i + 3);
        e = e < 0 ? n : e + 3;
        out.append(src, i, e);
        i = e;
      } else if (c == '"' || c == '\'') {
        int j = i + 1;
        while (j < n && src.charAt(j) != c && src.charAt(j) != '\n') j += src.charAt(j) == '\\' ? 2 : 1;
        j = Math.min(n, j + 1);
        out.append(src, i, j);
        i = j;
      } else if (src.startsWith("//", i)) {
        while (i < n && src.charAt(i) != '\n') {
          out.append(' ');
          i++;
        }
      } else if (src.startsWith("/*", i)) {
        int e = src.indexOf("*/", i + 2);
        e = e < 0 ? n : e + 2;
        for (; i < e; i++) out.append(src.charAt(i) == '\n' ? '\n' : ' ');
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }

  /** 去掉注释后的源码里所有字符串字面量：普通的 "…" 和文本块 """…"""（文本块的值取开头那行之后的内容，缩进不去，SQL 里空白不影响判断） */
  static List<Lit> literals(String code) {
    List<Lit> out = new ArrayList<>();
    int i = 0;
    int n = code.length();
    while (i < n) {
      char c = code.charAt(i);
      if (code.startsWith("\"\"\"", i)) {
        int e = code.indexOf("\"\"\"", i + 3);
        int end = e < 0 ? n : e + 3;
        int nl = code.indexOf('\n', i + 3);
        String body = nl < 0 || nl > end - 3 ? "" : code.substring(nl + 1, Math.max(nl + 1, end - 3));
        out.add(new Lit(unescape(body), i, end));
        i = end;
      } else if (c == '\'') {
        int j = i + 1;
        while (j < n && code.charAt(j) != '\'' && code.charAt(j) != '\n') j += code.charAt(j) == '\\' ? 2 : 1;
        i = j + 1;
      } else if (c == '"') {
        StringBuilder v = new StringBuilder();
        int j = i + 1;
        while (j < n && code.charAt(j) != '"' && code.charAt(j) != '\n') {
          if (code.charAt(j) == '\\' && j + 1 < n) {
            char x = code.charAt(j + 1);
            v.append(switch (x) {
              case 'n' -> '\n';
              case 't' -> '\t';
              default -> x;
            });
            j += 2;
          } else {
            v.append(code.charAt(j++));
          }
        }
        out.add(new Lit(v.toString(), i, Math.min(n, j + 1)));
        i = j + 1;
      } else {
        i++;
      }
    }
    return out;
  }

  /** Java 转义：\\n、\\t 换成换行、制表，别的去掉反斜杠（文本块行末的 \\ 续行也去掉） */
  static String unescape(String raw) {
    StringBuilder v = new StringBuilder();
    for (int j = 0; j < raw.length(); j++) {
      char c = raw.charAt(j);
      if (c == '\\' && j + 1 < raw.length()) {
        char x = raw.charAt(++j);
        if (x == 'n') v.append('\n');
        else if (x == 't') v.append('\t');
        else if (x != '\n') v.append(x);
      } else {
        v.append(c);
      }
    }
    return v.toString();
  }

  /** 宽松找：这个字面量是不是"清 monitor_count 的句子"（本身有两个词，或 DELETE 那段后面用 + 接上的字面量里有表名） */
  static boolean mentionsDelete(String code, List<Lit> lits, int k) {
    Lit lit = lits.get(k);
    if (LOOSE.matcher(lit.value()).find()) return true;
    if (!LOOSE_DELETE.matcher(lit.value()).find()) return false;
    int end = lit.end();
    for (int q = k + 1; q < lits.size(); q++) {
      String between = code.substring(end, lits.get(q).start());
      if (!between.contains("+") || between.contains(";") || between.contains(",") || between.contains(")")) return false;
      if (LOOSE_TABLE.matcher(lits.get(q).value()).find()) return true;
      end = lits.get(q).end();
    }
    return false;
  }

  /** 参数字面量前面（跳过空白）是 GATE 常量加号（MonitorCounts.GATE + 或静态导入的 GATE +），再前面是逗号或左括号 → true */
  static boolean afterGateConst(String code, int start) {
    int b = start - 1;
    while (b >= 0 && Character.isWhitespace(code.charAt(b))) b--;
    if (b < 0 || code.charAt(b) != '+') return false;
    b--;
    while (b >= 0 && Character.isWhitespace(code.charAt(b))) b--;
    int e = b + 1;
    while (b >= 0 && (Character.isJavaIdentifierPart(code.charAt(b)) || code.charAt(b) == '.')) b--;
    String id = code.substring(b + 1, e);
    if (!id.equals("GATE") && !id.equals("MonitorCounts.GATE") && !id.equals("app.crm.common.monitor.MonitorCounts.GATE")) return false;
    while (b >= 0 && Character.isWhitespace(code.charAt(b))) b--;
    return b >= 0 && (code.charAt(b) == ',' || code.charAt(b) == '(');
  }

  static int line(String code, int pos) {
    int l = 1;
    for (int k = 0; k < pos && k < code.length(); k++) if (code.charAt(k) == '\n') l++;
    return l;
  }

  /** SQL 里的 LIKE 模式去掉反斜杠转义，便于"GATE: + 同一个模式"比对 */
  static String norm(String pattern) {
    return pattern.replace("\\", "");
  }

  /** 一个文件的源码 → 问题（"第 N 行：…"），空 = 没问题 */
  static List<String> problems(String src) {
    String code = stripComments(src);
    List<Lit> lits = literals(code);
    record Need(String pattern, int line, String sql) {}
    List<Need> needs = new ArrayList<>();
    java.util.Map<String, Integer> gates = new java.util.HashMap<>();
    List<String> out = new ArrayList<>();
    for (int k = 0; k < lits.size(); k++) {
      Lit lit = lits.get(k);
      if (!mentionsDelete(code, lits, k)) continue; // 第一步：宽松找全
      int ln = line(code, lit.start());
      String after = code.substring(lit.end(), Math.min(code.length(), lit.end() + 300));
      if (after.stripLeading().startsWith("+")) {
        out.add("第 " + ln + " 行：DELETE FROM monitor_count 被 + 拼成几段，认不出清了哪些行——写成一个字面量");
        continue;
      }
      Matcher m = DELETE.matcher(lit.value()); // 第二步：严格判断，认不出就报
      if (!m.matches()) {
        out.add("第 " + ln + " 行：认不出的 DELETE 写法（" + lit.value().strip().replaceAll("\\s+", " ")
            + "）——只用 DELETE FROM monitor_count [WHERE kind LIKE / = …]，不加反引号、库名、别名，并连同 GATE: 名额行一起清");
        continue;
      }
      String rest = m.group(1);
      if (rest.isBlank()) continue; // 整表清
      Matcher km = KIND.matcher(rest);
      if (!km.matches()) {
        out.add("第 " + ln + " 行：认不出的清理条件（" + rest.strip() + "）——只用 kind LIKE / = '<模式>' 或 ?，并连同 GATE: 名额行一起清");
        continue;
      }
      String pattern;
      if (km.group(1) != null) {
        pattern = norm(km.group(1));
      } else {
        Lit arg = null;
        for (int q = k + 1; q < lits.size() && lits.get(q).start() < lit.end() + 300; q++) {
          arg = lits.get(q);
          break;
        }
        // 参数要以这个字面量开头：它前面（跳过空白）是逗号或左括号，不是 + （MonitorCounts.X + "%" 不算 % 开头）；
        // 例外：MonitorCounts.GATE + "<模式>" 就是 "GATE:<模式>"
        boolean argStart = false;
        boolean gateConst = arg != null && afterGateConst(code, arg.start());
        if (arg != null) {
          int b = arg.start() - 1;
          while (b >= 0 && Character.isWhitespace(code.charAt(b))) b--;
          argStart = b >= 0 && (code.charAt(b) == ',' || code.charAt(b) == '(');
        }
        if (gateConst) {
          gates.merge("GATE:" + norm(arg.value()), 1, Integer::sum);
          continue;
        }
        if (!argStart || !(arg.value().startsWith("%") || arg.value().startsWith("GATE:"))) {
          out.add("第 " + ln + " 行：kind 的参数认不出开头（不是 \"%\" + … 或 \"GATE:\" + …）——看不出连同 GATE: 名额行一起清了");
          continue;
        }
        pattern = norm(arg.value());
      }
      if (pattern.startsWith("%")) continue;
      if (pattern.startsWith("GATE:")) {
        gates.merge(pattern, 1, Integer::sum);
        continue;
      }
      needs.add(new Need(pattern, ln, lit.value().strip()));
    }
    // 每清一次计数行都要配一次清名额行（开头清、finally 里再清的，两处都要配；按条数比，不按位置）
    java.util.Map<String, Integer> used = new java.util.HashMap<>();
    for (Need nd : needs) {
      int have = gates.getOrDefault("GATE:" + nd.pattern(), 0);
      int k = used.merge(nd.pattern(), 1, Integer::sum);
      if (k > have) {
        out.add("第 " + nd.line() + " 行：清了 monitor_count 的 '" + nd.pattern() + "'，同一个文件里清名额行 'GATE:" + nd.pattern()
            + "' 的地方比清计数行的少（" + have + " 处），每处都要配一句（同一 UTC 小时在同一个库里再跑，名额挡住了信，问题索引 #113）");
      }
    }
    return out;
  }

  @Test
  @DisplayName("真仓库：测试清 monitor_count 的计数行都连同 GATE: 名额行一起清")
  void realTests() throws IOException {
    List<String> all = new ArrayList<>();
    int deletes = 0;
    try (Stream<Path> files = Files.walk(TEST_SRC)) {
      for (Path f : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
        String src = Files.readString(f);
        if (f.endsWith("MonitorCountCleanupTest.java")) continue; // 本文件的反例
        String code = stripComments(src);
        List<Lit> ls = literals(code);
        for (int k = 0; k < ls.size(); k++) if (mentionsDelete(code, ls, k)) deletes++;
        for (String p : problems(src)) all.add(TEST_SRC.relativize(f) + " " + p);
      }
    }
    assertThat(all).as(String.join("\n", all)).isEmpty();
    assertThat(deletes).as("宽松找到的清 monitor_count 句子条数（扫不到 = 检查失效）").isGreaterThanOrEqualTo(8);
  }

  @Test
  @DisplayName("反例：只清计数行不清名额行 → 报；同一个文件补了 GATE: 那句（转义写法不同也算）→ 不报")
  void pairRequired() {
    String bad = "class A { void c() { jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'MON_SERVER:%'\"); } }";
    assertThat(problems(bad)).singleElement().asString().contains("第 1 行").contains("'GATE:MON_SERVER:%'");
    String ok = "class A { void c() {\n jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'MON_SERVER:%'\");\n"
        + " jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'GATE:MON\\\\_SERVER:%'\"); } }";
    assertThat(problems(ok)).isEmpty();
    String otherGate = bad.replace("} }", "jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'GATE:MON_DISK:%'\"); } }");
    assertThat(problems(otherGate)).as("清的是别一类的名额行不算").hasSize(1);
    String eq = "class A { void c() { jdbc.update(\"DELETE FROM monitor_count WHERE kind = 'MON_X:2026-12-31'\"); } }";
    assertThat(problems(eq)).hasSize(1);
    String twice = "class A { void c() {\n jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'MON_D%'\");\n"
        + " jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'GATE:MON_D%'\");\n try { } finally {\n"
        + "  jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'MON_D%'\"); } } }";
    assertThat(problems(twice)).as("finally 里又清了计数行、没再清名额行").singleElement().asString().contains("第 5 行").contains("（1 处）");
    assertThat(problems(twice.replace("} } }", "jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'GATE:MON_D%'\"); } } }"))).isEmpty();
  }

  @Test
  @DisplayName("正例：整表清、% 开头的模式、只清名额行、参数以 \"%\" / \"GATE:\" 开头 → 不报")
  void coveredForms() {
    assertThat(problems("class A { void c() { jdbc.update(\"DELETE FROM monitor_count\"); } }")).isEmpty();
    assertThat(problems("class A { void c() { jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE '%MON_DOC_KEY%'\"); } }")).isEmpty();
    assertThat(problems("class A { void c() { jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'GATE:MON\\\\_RESTORE%'\"); } }")).isEmpty();
    assertThat(problems("class A { void c() { jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE ?\", \"%\" + T + \"%\"); } }")).isEmpty();
    assertThat(problems("class A { void c() { try (var ps = c.prepareStatement(\"DELETE FROM monitor_count WHERE kind = ?\")) {\n"
        + "  ps.setString(1, \"GATE:\" + type + \":\" + d); } } }")).isEmpty();
  }

  @Test
  @DisplayName("反例（#303 审查 🟡1）：文本块、反引号、库名、别名、小写、DELETE 和表名拆开拼 → 先宽松找到、再严格判认不出 → 报；不提表名的 DELETE 不管")
  void looseThenStrict() {
    String tb = "class A { void c() { jdbc.update(\"\"\"\n    DELETE FROM monitor_count\n    WHERE kind LIKE 'MON_SERVER:%'\n    \"\"\"); } }";
    assertThat(problems(tb)).as("文本块：能认出 → 要求配名额行").singleElement().asString().contains("'GATE:MON_SERVER:%'");
    assertThat(problems(tb.replace("} }", "jdbc.update(\"\"\"\n DELETE FROM monitor_count WHERE kind LIKE 'GATE:MON_SERVER:%'\n \"\"\"); } }")))
        .as("文本块里补的名额行也算").isEmpty();
    for (String sql : List.of("DELETE FROM `monitor_count` WHERE kind LIKE 'MON_X%'", "DELETE FROM crm.monitor_count WHERE kind LIKE 'MON_X%'",
        "DELETE FROM `crm`.`monitor_count` WHERE kind LIKE 'MON_X%'", "DELETE mc FROM monitor_count mc WHERE mc.kind LIKE 'MON_X%'",
        "DELETE FROM monitor_count AS mc WHERE mc.kind LIKE 'MON_X%'", "DELETE LOW_PRIORITY FROM monitor_count WHERE kind LIKE 'MON_X%'",
        "delete from monitor_count where kind like 'MON_X%' limit 5", "DELETE FROM monitor_count WHERE kind LIKE 'MON_X%'; DELETE FROM x")) {
      assertThat(problems("class A { void c() { jdbc.update(\"" + sql + "\"); } }")).as(sql).singleElement().asString().contains("认不出");
    }
    assertThat(problems("class A { void c() { jdbc.update(\"\"\"\n  DELETE mc FROM `monitor_count` mc\n  \"\"\"); } }"))
        .as("文本块 + 别名 + 反引号").singleElement().asString().contains("认不出的 DELETE 写法");
    assertThat(problems("class A { void c() { jdbc.update(\"DELETE FROM \" + \"monitor_count WHERE kind LIKE 'MON_X%'\"); } }"))
        .as("DELETE 和表名拆在两段").singleElement().asString().contains("拼成几段");
    assertThat(problems("class A { void c() { jdbc.update(\"DELETE FROM \" + T + \"monitor_count\"); } }")).as("中间夹变量也算接上").hasSize(1);
    assertThat(problems("class A { void c() { jdbc.update(\"DELETE FROM staff WHERE id = ?\", 1); log(\"monitor_count\"); } }"))
        .as("DELETE 别的表，表名出现在别的句子里").isEmpty();
    assertThat(problems("class A { void c() { jdbc.update(\"UPDATE monitor_count SET n = 0 WHERE kind = 'DELETED'\"); } }"))
        .as("DELETED 不是 DELETE 这个词").isEmpty();
  }

  @Test
  @DisplayName("🟢1：参数写成 MonitorCounts.GATE + \"<模式>\"（或静态导入的 GATE + …）当作 GATE: 开头，也算配上了名额行")
  void gateConstant() {
    String gateArg = "class A { void c() { jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE ?\", MonitorCounts.GATE + \"MON_X%\"); } }";
    assertThat(problems(gateArg)).isEmpty();
    assertThat(problems(gateArg.replace("MonitorCounts.GATE", "GATE"))).isEmpty();
    String pair = "class A { void c() {\n jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'MON_X%'\");\n"
        + " jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE ?\", MonitorCounts.GATE + \"MON_X%\"); } }";
    assertThat(problems(pair)).as("配对：常量写法也算清了名额行").isEmpty();
    assertThat(problems(pair.replace("+ \"MON_X%\"", "+ \"MON_Y%\""))).as("常量后面是别的模式不算").hasSize(1);
    assertThat(problems(pair.replace("MonitorCounts.GATE", "MonitorCounts.RL429"))).as("别的常量不算 GATE").hasSize(2);
    assertThat(problems(pair.replace("MonitorCounts.GATE +", "x + MonitorCounts.GATE +"))).as("GATE 前面还拼了东西不算开头").hasSize(2);
  }

  @Test
  @DisplayName("反例：参数认不出、条件认不出、整句被 + 拼开 → 报；写在注释里的不算清理，也不算补了名额行")
  void unrecognized() {
    assertThat(problems("class A { void c() { jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE ?\", MonitorCounts.RL429 + \"%\"); } }"))
        .singleElement().asString().contains("参数认不出");
    assertThat(problems("class A { void c() { jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE ?\", k); } }")).hasSize(1);
    assertThat(problems("class A { void c() { jdbc.update(\"DELETE FROM monitor_count WHERE hour_utc < ?\", h); } }"))
        .singleElement().asString().contains("认不出的清理条件");
    assertThat(problems("class A { void c() { jdbc.update(\"DELETE FROM monitor_count WHERE kind IN ('A', 'B')\"); } }")).hasSize(1);
    assertThat(problems("class A { void c() { jdbc.update(\"DELETE FROM monitor_count \" + \"WHERE kind LIKE 'MON_X%'\"); } }"))
        .singleElement().asString().contains("拼成几段");
    String commented = "class A { void c() {\n jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'MON_SERVER:%'\");\n"
        + " // jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'GATE:MON_SERVER:%'\");\n"
        + " /* jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'GATE:MON_SERVER:%'\"); */ } }";
    assertThat(problems(commented)).as("注释里的 GATE: 那句不算").hasSize(1);
    assertThat(problems("class A { String u = \"http://x\"; // jdbc.update(\"DELETE FROM monitor_count WHERE kind LIKE 'MON_Y%'\");\n}"))
        .as("注释里的清理不算（字符串里的 // 不当注释）").isEmpty();
    assertThat(problems("class A { void c() { jdbc.update(\"UPDATE monitor_count SET n = 1 WHERE kind = 'MON_X'\"); } }")).as("只管 DELETE").isEmpty();
  }
}
