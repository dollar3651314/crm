package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.update.Update;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查 M2（第 1 批 D3b，D3 方案；PR #19 测试审查 🟡2、运维安全审查 🟡3 改成白名单）：读编译后的 class 文件常量池，
 * 管 {@code mail_outbox}、{@code notify_template} 两张表的 SQL 写在哪里。javac 已经把字符拼接、Unicode 转义、别的类的常量折叠成完整字符串，
 * format 传表名、局部变量、withTableName 也一定在常量池里留下表名字面量。
 * <ul>
 *   <li>范围：{@code target/classes} 里全部 class 文件（不按包前缀，B2）；</li>
 *   <li>白名单按完整类名（不按包，B1；嵌套类、匿名类是别的类，不跟着豁免），每个类只许写的语句种类见 {@link #ALLOWED}；不在白名单里的类只许 SELECT；</li>
 *   <li>一个字符串里有几条语句就逐条判（B3 "SELECT …; DELETE …"）；解析不成（单独一个表名、format 模板）一律报；</li>
 *   <li>字符串常量是表名的开头或结尾一段（3 个字以上，如 "mail"、"outbox"、"_template"）也报：B3 的 {@code String.join("_", "mail", "outbox")}。</li>
 * </ul>
 * 看不到的（故意绕过，靠代码审查）：表名从配置、数据库读出来；碎片短于 3 个字或取中间一段（{@code "ma" + "il_outb" + "ox"}）；倒着写再反转
 * （{@code new StringBuilder("etalpmet_yfiton").reverse()}）；用字符数组、{@code char} 运算拼出来；反射、MethodHandle（PR #19 第 3 轮复审 🟢3）。
 * 迁移脚本里的 notify_template、mail_outbox 由 M3 {@link TemplateSeedTest} 管（迁移里的动态 SQL 一律不许）。
 */
class OutboxSqlTest {
  static final List<String> TABLES = List.of("mail_outbox", "notify_template");

  /** 表 → 类全名 → 允许的语句种类（SELECT 对所有类都允许） */
  static final Map<String, Map<String, Set<String>>> ALLOWED = Map.of(
      "mail_outbox", Map.of(
          "app.crm.notify.internal.MailOutbox", Set.of("INSERT"),
          "app.crm.notify.mail.MailOutboxSender", Set.of("UPDATE")),
      "notify_template", Map.of(
          "app.crm.notify.internal.TemplateRepo", Set.of("INSERT")));

  /** 表 → 类全名 → 允许出现的表名碎片（理由）。碎片规则拦"运行时拼表名"，这几个是同名的普通常量 */
  static final Map<String, Map<String, Set<String>>> FRAGMENT_OK = Map.of(
      "notify_template", Map.of(
          // Templates.OBJECT_TYPE：审计日志里模板的对象类型
          "app.crm.notify.api.Templates", Set.of("template"),
          // 引用 Templates.OBJECT_TYPE，javac 把常量折叠进来
          "app.crm.notify.internal.TemplateAuditNames", Set.of("template")));

  /** class 文件常量池里的 UTF-8 串和字符串常量（CONSTANT_String 指向的那些） */
  record Pool(List<String> utf8, List<String> strings) {}

  static Pool pool(byte[] b) throws IOException {
    DataInputStream in = new DataInputStream(new ByteArrayInputStream(b));
    if (in.readInt() != 0xCAFEBABE) throw new IOException("不是 class 文件");
    in.readUnsignedShort();
    in.readUnsignedShort();
    int n = in.readUnsignedShort();
    String[] utf = new String[n];
    List<Integer> refs = new ArrayList<>();
    for (int i = 1; i < n; i++) {
      int tag = in.readUnsignedByte();
      switch (tag) {
        case 1 -> utf[i] = in.readUTF();
        case 8 -> refs.add(in.readUnsignedShort());
        case 3, 4 -> in.skipBytes(4);
        case 5, 6 -> {
          in.skipBytes(8);
          i++;
        }
        case 7, 16, 19, 20 -> in.skipBytes(2);
        case 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
        case 15 -> in.skipBytes(3);
        default -> throw new IOException("不认识的常量池标记 " + tag);
      }
    }
    List<String> u = new ArrayList<>();
    for (String s : utf) if (s != null) u.add(s);
    List<String> str = new ArrayList<>();
    for (int r : refs) str.add(utf[r]);
    return new Pool(u, str);
  }

  /** 目录下全部类：类全名 → 提到某张表的字符串、是表名碎片的字符串常量（前面加"碎片："） */
  static Map<String, Set<String>> mentions(Path root, String table) throws IOException {
    Map<String, Set<String>> out = new TreeMap<>();
    try (Stream<Path> s = Files.walk(root)) {
      for (Path p : s.filter(x -> x.toString().endsWith(".class")).toList()) {
        String name = root.relativize(p).toString().replace('\\', '/').replace(".class", "").replace('/', '.');
        Pool pl = pool(Files.readAllBytes(p));
        for (String u : pl.utf8()) if (u.toLowerCase(Locale.ROOT).contains(table)) out.computeIfAbsent(name, k -> new TreeSet<>()).add(u);
        for (String c : pl.strings()) if (fragment(c, table)) out.computeIfAbsent(name, k -> new TreeSet<>()).add("碎片：" + c);
      }
    }
    return out;
  }

  /** 是表名的开头或结尾一段（3 个字以上、比表名短；去掉反引号、点，不分大小写） */
  static boolean fragment(String s, String table) {
    String t = s.replace("`", "").replace(".", "").toLowerCase(Locale.ROOT);
    return t.length() >= 3 && t.length() < table.length() && (table.startsWith(t) || table.endsWith(t));
  }

  /** 字符串里每条语句的种类：SELECT、INSERT、REPLACE、UPDATE、DELETE、OTHER；解析不成是 UNPARSEABLE */
  static List<String> kinds(String sql) {
    List<String> out = new ArrayList<>();
    try {
      Statements sts = CCJSqlParserUtil.parseStatements(sql);
      for (Statement st : sts) {
        if (st instanceof Select) out.add("SELECT");
        else if (st instanceof Insert i) out.add(i.toString().trim().toUpperCase(Locale.ROOT).startsWith("REPLACE") ? "REPLACE" : "INSERT");
        else if (st instanceof Update) out.add("UPDATE");
        else if (st instanceof Delete) out.add("DELETE");
        else out.add("OTHER");
      }
    } catch (Exception | Error e) {
      return List.of("UNPARSEABLE");
    }
    return out.isEmpty() ? List.of("UNPARSEABLE") : out;
  }

  static List<String> problems(Map<String, Set<String>> found, String table, Map<String, Set<String>> allowed) {
    return problems(found, table, allowed, Map.of());
  }

  static List<String> problems(Map<String, Set<String>> found, String table, Map<String, Set<String>> allowed, Map<String, Set<String>> fragmentOk) {
    List<String> bad = new ArrayList<>();
    found.forEach((cls, strs) -> {
      Set<String> ok = new TreeSet<>(allowed.getOrDefault(cls, Set.of()));
      ok.add("SELECT");
      for (String s : strs) {
        if (s.startsWith("碎片：") && fragmentOk.getOrDefault(cls, Set.of()).contains(s.substring(3))) continue;
        if (s.startsWith("碎片：")) {
          bad.add(cls + "：" + s + "——像是在运行时拼表名 " + table + "（SQL 里写完整表名，才查得到）");
          continue;
        }
        for (String k : kinds(s)) {
          if (!ok.contains(k)) bad.add(cls + "：" + k + "：" + s + "——" + table + " 只许 " + ok + "（白名单见 OutboxSqlTest.ALLOWED）");
        }
      }
    });
    allowed.forEach((cls, k) -> {
      if (!found.containsKey(cls)) bad.add("ALLOWED 里的 " + cls + " 已经不提 " + table + " 了（删掉这条）");
    });
    return bad;
  }

  @Test
  @DisplayName("M2（编译后的全部类 + JSqlParser）：mail_outbox 只有 MailOutbox 能 INSERT、MailOutboxSender 能 UPDATE；notify_template 只有 TemplateRepo 能 INSERT；其余只许 SELECT，没有表名碎片")
  void 只有白名单里的类写两张表() throws IOException {
    for (String table : TABLES) {
      Map<String, Set<String>> found = mentions(AuditTableRefsTest.CLASSES, table);
      assertThat(problems(found, table, ALLOWED.get(table), FRAGMENT_OK.getOrDefault(table, Map.of()))).as(table).isEmpty();
    }
    assertThat(mentions(AuditTableRefsTest.CLASSES, "mail_outbox")).as("扫到了现有的类").containsKeys("app.crm.notify.internal.MailOutbox",
        "app.crm.notify.mail.MailOutboxSender", "app.crm.admin.auth.OpsController");
    assertThat(mentions(AuditTableRefsTest.CLASSES, "notify_template")).containsKey("app.crm.notify.internal.TemplateRepo");
  }

  @Test
  @DisplayName("M2 反例：大写表名、带库名反引号、INSERT…SELECT、REPLACE、UPDATE、DELETE、format 传表名、字符拼接、两条语句、运行时拼表名、白名单包里的别的类、同简单名的类、包名像的都报；只读 SELECT、注释、白名单里的类不报")
  void 反例() throws IOException {
    Map<String, Set<String>> found = mentions(AuditTableRefsTest.TEST_CLASSES, "mail_outbox");
    Map<String, Set<String>> allowed = Map.of("archfixture.outbox.notify.OutboxWriter", Set.of("INSERT"));
    List<String> bad = problems(found, "mail_outbox", allowed);
    for (String k : List.of("Upper", "Quoted", "InsertSelect", "Replace", "UpdateDelete", "Format", "Concat", "MultiStatement")) {
      Path p = AuditTableRefsTest.TEST_CLASSES.resolve("archfixture/outbox/OutboxWrites$" + k + ".class");
      assertThat(pool(Files.readAllBytes(p)).utf8()).as(k).anyMatch(u -> u.toLowerCase(Locale.ROOT).contains("mail_outbox"));
    }
    String w = "archfixture.outbox.OutboxWrites$";
    assertThat(bad).anyMatch(b -> b.startsWith(w + "Upper：INSERT：") && b.contains("MAIL_OUTBOX"))
        .anyMatch(b -> b.startsWith(w + "Quoted：INSERT：") && b.contains("`crm`.`mail_outbox`"))
        .anyMatch(b -> b.startsWith(w + "InsertSelect：INSERT：") && b.contains("SELECT 'X'"))
        .anyMatch(b -> b.startsWith(w + "Replace：") && b.contains("REPLACE INTO"))
        .anyMatch(b -> b.startsWith(w + "UpdateDelete：UPDATE：")).anyMatch(b -> b.startsWith(w + "UpdateDelete：DELETE："))
        .anyMatch(b -> b.startsWith(w + "Format：UNPARSEABLE：mail_outbox——"))
        .anyMatch(b -> b.startsWith(w + "Concat：INSERT：INSERT INTO mail_outbox (kind) VALUES (?)"))
        .anyMatch(b -> b.startsWith(w + "MultiStatement：DELETE：SELECT 1 FROM mail_outbox; DELETE FROM mail_outbox"))
        .anyMatch(b -> b.startsWith(w + "Join：碎片：mail——")).anyMatch(b -> b.startsWith(w + "Join：碎片：outbox——"))
        .anyMatch(b -> b.startsWith("archfixture.outbox.notifyx.LookAlike：INSERT："))
        .anyMatch(b -> b.startsWith("archfixture.outbox.notify.OtherWriter：UPDATE："))
        .anyMatch(b -> b.startsWith("archfixture.outbox2.app.crm.notify.internal.MailOutbox：INSERT："))
        .anyMatch(b -> b.startsWith("appx.OutsideBypass：DELETE："));
    // 两条语句的只报 DELETE 那条（SELECT 是允许的）
    assertThat(bad).noneMatch(b -> b.startsWith(w + "MultiStatement：SELECT"));
    assertThat(bad).noneMatch(b -> b.contains("SELECT COUNT(*)")).noneMatch(b -> b.startsWith("archfixture.outbox.notify.OutboxWriter"));
    // 白名单只许它登记的种类：OutboxWriter 只许 INSERT，换成只许 UPDATE 就报
    assertThat(problems(found, "mail_outbox", Map.of("archfixture.outbox.notify.OutboxWriter", Set.of("UPDATE"))))
        .anyMatch(b -> b.startsWith("archfixture.outbox.notify.OutboxWriter：INSERT："));
    // 白名单里不提表名的类报（防白名单越积越多）
    assertThat(problems(found, "mail_outbox", Map.of("archfixture.outbox.Nobody", Set.of("INSERT")))).contains("ALLOWED 里的 archfixture.outbox.Nobody 已经不提 mail_outbox 了（删掉这条）");
    // notify_template 同一套规则
    assertThat(problems(mentions(AuditTableRefsTest.TEST_CLASSES, "notify_template"), "notify_template", Map.of()))
        .anyMatch(b -> b.startsWith(w + "TemplateInsert：INSERT："));
    // 碎片的豁免也按全名：别的类出现同一个碎片照报
    assertThat(problems(found, "mail_outbox", allowed, Map.of("archfixture.outbox.OutboxWrites$Join", Set.of("mail"))))
        .noneMatch(b -> b.startsWith(w + "Join：碎片：mail——")).anyMatch(b -> b.startsWith(w + "Join：碎片：outbox——"));
    assertThat(kinds("SELECT COUNT(*) FROM mail_outbox WHERE kind = ?")).containsExactly("SELECT");
    assertThat(kinds("SELECT 1 FROM mail_outbox; DELETE FROM mail_outbox")).containsExactly("SELECT", "DELETE");
    assertThat(kinds("mail_outbox")).containsExactly("UNPARSEABLE");
    assertThat(fragment("mail", "mail_outbox")).isTrue();
    assertThat(fragment("`_outbox`", "mail_outbox")).isTrue();
    assertThat(fragment("ma", "mail_outbox")).isFalse();
    assertThat(fragment("l_out", "mail_outbox")).isFalse();
  }
}
