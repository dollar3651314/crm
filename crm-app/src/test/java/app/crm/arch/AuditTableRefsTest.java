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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查 M5 的第二道：看编译后的 class 文件（PR #18 运维安全审查 🟡2：源码检查 {@link AuditScopeTest} 被 5 种写法骗过——
 * String.format 传表名、表名放局部变量、Unicode 转义、SimpleJdbcInsert.withTableName、字符拼接，加上早就写明看不到的"别的文件里的常量"）。
 *
 * <p>javac 会把编译期常量折叠好：字符拼接、Unicode 转义、别的类的 static final 常量，在 class 文件里都已经是完整的表名；format、局部变量、
 * withTableName 这几种，常量池里也一定有表名字面量。所以这里读 target/classes 下每个 class 文件的常量池（按 JVM 规范自己读，不加依赖），
 * 凡是含 audit_log（不分大小写）的字符串，只许出现在 {@link #ALLOWED} 登记的类里（嵌套类、lambda 算外层类）。登记的类里 SQL 怎么写，仍由源码检查管。
 *
 * <p>看不到的：表名在运行时从几段非常量拼出来（例如两个局部变量 "audit" 和 "_log" 拼）、从配置或数据库读出来；视图、存储过程。
 */
class AuditTableRefsTest {
  static final Path CLASSES = Path.of("target/classes");
  static final Path TEST_CLASSES = Path.of("target/test-classes");
  static final String TABLE = "audit_log";

  /** 可以提到 audit_log 的类（外层类的全名 → 理由） */
  static final Map<String, String> ALLOWED = Map.of(
      "app.crm.common.audit.Audit", "唯一写审计的地方（INSERT INTO audit_log）",
      "app.crm.common.audit.AuditQuery", "审计日志页的通用查询，数据范围在这里强制加",
      "app.crm.admin.auth.StaffAuthRepo", "按对象读：员工详情的邀请作废记录（object_type = 'staff' AND object_id = ?）",
      "app.crm.approval.internal.ApprovalRepo", "按对象读：审批单详情的历史（object_type = 'approval' AND object_id = ?）");

  /** 一个 class 文件常量池里所有的 UTF-8 字符串（字符串常量、类名、方法名……都在这里） */
  static List<String> utf8(byte[] b) throws IOException {
    DataInputStream in = new DataInputStream(new ByteArrayInputStream(b));
    if (in.readInt() != 0xCAFEBABE) throw new IOException("不是 class 文件");
    in.readUnsignedShort();
    in.readUnsignedShort();
    int n = in.readUnsignedShort();
    List<String> out = new ArrayList<>();
    for (int i = 1; i < n; i++) {
      int tag = in.readUnsignedByte();
      switch (tag) {
        case 1 -> out.add(in.readUTF());
        case 3, 4 -> in.skipBytes(4);
        case 5, 6 -> {
          in.skipBytes(8);
          i++;
        }
        case 7, 8, 16, 19, 20 -> in.skipBytes(2);
        case 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
        case 15 -> in.skipBytes(3);
        default -> throw new IOException("不认识的常量池标记 " + tag);
      }
    }
    return out;
  }

  /** 目录下提到表名的类（外层类全名 → 提到的那些字符串） */
  static Map<String, Set<String>> mentions(Path root, String prefix) throws IOException {
    Map<String, Set<String>> out = new TreeMap<>();
    try (Stream<Path> s = Files.walk(root)) {
      for (Path p : s.filter(x -> x.toString().endsWith(".class")).toList()) {
        String name = root.relativize(p).toString().replace('\\', '/').replace(".class", "").replace('/', '.');
        if (!name.startsWith(prefix)) continue;
        String outer = name.contains("$") ? name.substring(0, name.indexOf('$')) : name;
        for (String u : utf8(Files.readAllBytes(p))) {
          if (u.toLowerCase(Locale.ROOT).contains(TABLE)) out.computeIfAbsent(outer, k -> new TreeSet<>()).add(u);
        }
      }
    }
    return out;
  }

  static List<String> problems(Map<String, Set<String>> found, Map<String, String> allowed) {
    List<String> bad = new ArrayList<>();
    found.forEach((cls, strs) -> {
      if (!allowed.containsKey(cls)) bad.add(cls + " 提到了 audit_log：" + strs + "——读审计写在 AuditQuery（或按对象读并登记进 ALLOWED 写理由），写审计只用 Audit");
    });
    allowed.forEach((cls, why) -> {
      if (!found.containsKey(cls)) bad.add("ALLOWED 里的 " + cls + " 已经不提 audit_log 了（删掉这条）");
      if (why.isBlank()) bad.add("ALLOWED 里的 " + cls + " 没写理由");
    });
    return bad;
  }

  @Test
  @DisplayName("M5 第二道（编译后的类）：crm-app 里提到 audit_log 的字符串只在 Audit、AuditQuery 和登记过的按对象读的类里")
  void 只有登记的类提到审计表() throws IOException {
    Map<String, Set<String>> found = mentions(CLASSES, "app.crm.");
    assertThat(found).as("扫到了现有的类（target/classes 编译过）").containsKeys("app.crm.common.audit.Audit", "app.crm.common.audit.AuditQuery");
    assertThat(problems(found, ALLOWED)).isEmpty();
  }

  @Test
  @DisplayName("M5 第二道反例（运维安全审查 🟡2 的 5 种绕过 + 别的文件里的常量）：String.format、局部变量、Unicode 转义、SimpleJdbcInsert.withTableName、字符拼接、引用别的类的常量，都报；注释里写、只写 audit 的不报")
  void 反例() throws IOException {
    Map<String, Set<String>> found = mentions(TEST_CLASSES, "archfixture.auditscope.");
    List<String> bad = problems(found, Map.of());
    assertThat(found.keySet()).containsExactlyInAnyOrder("archfixture.auditscope.AuditTableBypasses", "archfixture.auditscope.TableNames");
    // 按嵌套类分别看：每一种写法各自留下了表名
    for (String k : List.of("Format", "LocalVar", "Unicode", "Insert", "CharConcat", "CrossFile")) {
      Path p = TEST_CLASSES.resolve("archfixture/auditscope/AuditTableBypasses$" + k + ".class");
      assertThat(utf8(Files.readAllBytes(p))).as(k).anyMatch(u -> u.contains(TABLE));
    }
    assertThat(utf8(Files.readAllBytes(TEST_CLASSES.resolve("archfixture/auditscope/AuditTableBypasses$Fine.class")))).as("注释不进 class 文件")
        .noneMatch(u -> u.contains(TABLE));
    assertThat(bad).hasSize(2);
    assertThat(problems(found, Map.of("archfixture.auditscope.AuditTableBypasses", "x", "archfixture.auditscope.TableNames", "x"))).isEmpty();
    assertThat(problems(found, Map.of("archfixture.auditscope.AuditTableBypasses", "x", "archfixture.auditscope.TableNames", " ", "archfixture.auditscope.Gone", "x")))
        .containsExactlyInAnyOrder("ALLOWED 里的 archfixture.auditscope.TableNames 没写理由", "ALLOWED 里的 archfixture.auditscope.Gone 已经不提 audit_log 了（删掉这条）");
  }
}
