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
 * 加锁读一律写明锁哪张表：{@code FOR UPDATE OF 别名} / {@code FOR SHARE OF 别名}，不许裸写 {@code FOR UPDATE}、{@code LOCK IN SHARE MODE}。
 * 锁顺序问题同类第 2 次（第 1 次 PR #12 测试审查 🟡1 两个超管互相禁用；第 2 次 PR #12 运维安全审查 🟡2：
 * 锁员工时 JOIN 角色、裸写 FOR UPDATE，顺带把角色行也锁了，和"编辑角色：角色 → 员工"顺序反了，会死锁），按 C165 ③ 改成机器检查。
 * 裸写在单表查询里也不许：以后有人往这条 SQL 里加一个 JOIN 就会悄悄多锁一张表。
 */
class LockingReadTest {
  private static final Pattern LOCK = Pattern.compile("FOR\\s+(UPDATE|SHARE)\\b(?!\\s+OF\\s+\\w)|LOCK\\s+IN\\s+SHARE\\s+MODE", Pattern.CASE_INSENSITIVE);
  private static final Pattern ANY_LOCK = Pattern.compile("FOR\\s+(UPDATE|SHARE)\\s+OF\\s+\\w", Pattern.CASE_INSENSITIVE);

  /** 去掉块注释和行注释（注释里写的 FOR UPDATE 不算）；行注释只认行首或空白后面的 //，字符串里的 jdbc:mysql:// 不误伤 */
  static String code(String src) {
    // 块注释换成同样多的换行，报出来的行号和源码对得上
    String noBlock = Pattern.compile("(?s)/\\*.*?\\*/").matcher(src).replaceAll(m -> m.group().replaceAll("[^\n]", ""));
    return noBlock.replaceAll("(?m)(^|\\s)//.*$", "$1");
  }

  /** 源码里裸写的加锁读：返回"第几行：那一行" */
  static List<String> bare(String src) {
    List<String> out = new ArrayList<>();
    String c = code(src);
    Matcher m = LOCK.matcher(c);
    while (m.find()) {
      int line = (int) c.substring(0, m.start()).chars().filter(ch -> ch == '\n').count() + 1;
      out.add(line + " 行：" + c.split("\n", -1)[line - 1].strip());
    }
    return out;
  }

  @Test
  @DisplayName("crm-app、mt-gateway 的业务代码里，加锁读都写明 OF 哪张表（锁顺序同类第 2 次，C165 ③ 机器检查）")
  void 加锁读都写明锁哪张表() throws IOException {
    List<String> bad = new ArrayList<>();
    int ok = 0;
    for (Path root : List.of(Path.of("src/main/java"), Path.of("../mt-gateway/src/main/java"))) {
      if (!Files.isDirectory(root)) continue;
      try (Stream<Path> files = Files.walk(root)) {
        for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
          String src = Files.readString(f);
          for (String b : bare(src)) bad.add(f + " 第 " + b);
          ok += (int) ANY_LOCK.matcher(code(src)).results().count();
        }
      }
    }
    assertThat(ok).as("至少扫到了现有的加锁读（路径没写错）").isPositive();
    assertThat(bad).as("裸写的加锁读：改成 FOR UPDATE OF 别名，只锁要锁的那张表").isEmpty();
  }

  @Test
  @DisplayName("反例：裸写 FOR UPDATE（JOIN 和单表都算）、FOR SHARE、LOCK IN SHARE MODE 都能报出来；写了 OF、写在注释里的不报")
  void 反例() {
    assertThat(bare("jdbc.query(\"SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ? FOR UPDATE\", m, id);")).hasSize(1);
    assertThat(bare("jdbc.query(\"SELECT id FROM role WHERE id = ?\"\n    + \" FOR UPDATE\", m, id);")).containsExactly("2 行：+ \" FOR UPDATE\", m, id);");
    assertThat(bare("String q = \"SELECT id FROM staff for share\";")).hasSize(1);
    assertThat(bare("/**\n * 两行注释\n */\nString q = \"SELECT id FROM role FOR UPDATE\";")).as("行号按源码算").containsExactly("4 行：String q = \"SELECT id FROM role FOR UPDATE\";");
    assertThat(bare("String q = \"SELECT id FROM staff LOCK IN SHARE MODE\";")).hasSize(1);
    assertThat(bare("String q = \"SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id FOR UPDATE OF s\";")).isEmpty();
    assertThat(bare("String q = \"SELECT r.id FROM role r FOR SHARE OF r\";")).isEmpty();
    assertThat(bare("// 以前这里是 FOR UPDATE，锁到了角色行\n/* FOR UPDATE */ int x = 1;")).isEmpty();
  }
}
