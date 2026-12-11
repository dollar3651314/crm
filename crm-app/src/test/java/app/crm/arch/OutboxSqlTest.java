package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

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
import net.sf.jsqlparser.statement.select.Select;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查 M2（第 1 批 D3b，D3 方案）：写发件箱 {@code mail_outbox}（INSERT、REPLACE、UPDATE、DELETE）的 SQL 只能在 notify 包里。
 * 照 M5 第二道（{@link AuditTableRefsTest}）读编译后的 class 文件常量池：javac 已经把字符拼接、Unicode 转义、别的类的常量折叠成完整字符串，
 * format 传表名、局部变量、withTableName 也一定在常量池里留下表名字面量。规则：notify 包（{@code app.crm.notify.} 开头，嵌套类、lambda 算外层类）
 * 以外，每个含 mail_outbox（不分大小写）的字符串都要能用 JSqlParser 解析成只读的 SELECT；解析不成（单独一个表名、format 模板）或者是写语句，一律报。
 * 看不到的：表名在运行时从几段非常量拼出来、从配置或数据库读出来。
 */
class OutboxSqlTest {
  static final String TABLE = "mail_outbox";

  /** 目录下提到表名的类（外层类全名 → 提到的那些字符串） */
  static Map<String, Set<String>> mentions(Path root, String prefix) throws IOException {
    Map<String, Set<String>> out = new TreeMap<>();
    try (Stream<Path> s = Files.walk(root)) {
      for (Path p : s.filter(x -> x.toString().endsWith(".class")).toList()) {
        String name = root.relativize(p).toString().replace('\\', '/').replace(".class", "").replace('/', '.');
        if (!name.startsWith(prefix)) continue;
        String outer = name.contains("$") ? name.substring(0, name.indexOf('$')) : name;
        for (String u : AuditTableRefsTest.utf8(Files.readAllBytes(p))) {
          if (u.toLowerCase(Locale.ROOT).contains(TABLE)) out.computeIfAbsent(outer, k -> new TreeSet<>()).add(u);
        }
      }
    }
    return out;
  }

  /** 能解析成 SELECT 的算只读 */
  static boolean readOnly(String sql) {
    try {
      Statement st = CCJSqlParserUtil.parse(sql);
      return st instanceof Select;
    } catch (Exception | Error e) {
      return false;
    }
  }

  /** allowedPackage 是允许写的包（带结尾的点） */
  static List<String> problems(Map<String, Set<String>> found, String allowedPackage) {
    List<String> bad = new ArrayList<>();
    found.forEach((cls, strs) -> {
      if (cls.startsWith(allowedPackage)) return;
      for (String s : strs) if (!readOnly(s)) bad.add(cls + "：" + s + "——写 mail_outbox 只能在 notify 包（发信用 TemplateMailer）");
    });
    return bad;
  }

  @Test
  @DisplayName("M2（编译后的类 + JSqlParser）：notify 包以外提到 mail_outbox 的字符串都是只读的 SELECT")
  void 只有notify写发件箱() throws IOException {
    Map<String, Set<String>> found = mentions(AuditTableRefsTest.CLASSES, "app.crm.");
    assertThat(found).as("扫到了现有的类").containsKeys("app.crm.notify.internal.MailOutbox", "app.crm.notify.mail.MailOutboxSender",
        "app.crm.admin.auth.OpsController");
    assertThat(problems(found, "app.crm.notify.")).isEmpty();
  }

  @Test
  @DisplayName("M2 反例：大写表名、带库名反引号、INSERT…SELECT、REPLACE、UPDATE、DELETE、format 传表名、字符拼接、包名只是前缀像的都报；只读 SELECT、注释、允许的包里不报")
  void 反例() throws IOException {
    Map<String, Set<String>> found = mentions(AuditTableRefsTest.TEST_CLASSES, "archfixture.outbox.");
    List<String> bad = problems(found, "archfixture.outbox.notify.");
    for (String k : List.of("Upper", "Quoted", "InsertSelect", "Replace", "UpdateDelete", "Format", "Concat")) {
      Path p = AuditTableRefsTest.TEST_CLASSES.resolve("archfixture/outbox/OutboxWrites$" + k + ".class");
      assertThat(AuditTableRefsTest.utf8(Files.readAllBytes(p))).as(k).anyMatch(u -> u.toLowerCase(Locale.ROOT).contains(TABLE));
    }
    assertThat(bad).as("每种写法各报一条（UPDATE、DELETE 两条）+ 包名前缀像的一条").hasSize(9);
    assertThat(bad).anyMatch(b -> b.contains("MAIL_OUTBOX")).anyMatch(b -> b.contains("`crm`.`mail_outbox`")).anyMatch(b -> b.contains("SELECT 'X'"))
        .anyMatch(b -> b.startsWith("archfixture.outbox.OutboxWrites：REPLACE")).anyMatch(b -> b.contains("UPDATE mail_outbox")).anyMatch(b -> b.contains("DELETE FROM"))
        .anyMatch(b -> b.endsWith("：mail_outbox——写 mail_outbox 只能在 notify 包（发信用 TemplateMailer）"))
        .anyMatch(b -> b.contains("INSERT INTO mail_outbox (kind) VALUES (?)")).anyMatch(b -> b.startsWith("archfixture.outbox.notifyx.LookAlike"));
    assertThat(bad).noneMatch(b -> b.contains("SELECT COUNT(*)")).noneMatch(b -> b.startsWith("archfixture.outbox.notify.OutboxWriter"));
    assertThat(readOnly("SELECT COUNT(*) FROM mail_outbox WHERE kind = ?")).isTrue();
    assertThat(readOnly("INSERT INTO mail_outbox (kind) VALUES (?)")).isFalse();
  }
}
