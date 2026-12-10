package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.web.Paging.CursorCols;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaConstructorCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（PR #18 复审 🟢5）：游标翻页用的时间列必须是 DATETIME(3)。游标写到毫秒（Paging.Cursor），列是 DATETIME(6) 时同一毫秒里的行会被跳过，
 * 是 DATETIME 时同一秒里的会重复——测试数据都在同一毫秒或相隔很久时看不出来。
 * <ol>
 *   <li>游标列只许写成 {@code static final CursorCols} 常量（在类的静态初始化里 new），方法里现拼、实例字段都报——这样才查得全；</li>
 *   <li>每个常量的表和时间列在库里要存在、类型是 {@code datetime(3)}；id 列要存在。</li>
 * </ol>
 * 查不到的：常量指的表在别的库（只看当前库）。
 */
class CursorColumnsTest extends AdminTestSupport {

  /** 规则 1：new CursorCols 只许出现在静态初始化里，而且赋给 static final 字段 */
  static List<String> declarationProblems(JavaClasses classes) {
    List<String> bad = new ArrayList<>();
    for (JavaConstructorCall call : classes.get(CursorCols.class).getConstructorCallsToSelf()) {
      if (!call.getOrigin().getName().equals("<clinit>")) bad.add(call.getOriginOwner().getName() + "." + call.getOrigin().getName() + " 里现拼了 CursorCols——写成 static final 常量");
    }
    for (var jc : classes) {
      if (jc.isEquivalentTo(CursorCols.class)) continue;
      for (var f : jc.getFields()) {
        if (!f.getRawType().isEquivalentTo(CursorCols.class)) continue;
        var mods = f.getModifiers();
        if (!mods.contains(com.tngtech.archunit.core.domain.JavaModifier.STATIC) || !mods.contains(com.tngtech.archunit.core.domain.JavaModifier.FINAL)) {
          bad.add(jc.getName() + "." + f.getName() + " 不是 static final 常量");
        }
      }
    }
    return bad;
  }

  /** 规则 2：columnType 是 information_schema.columns 的 column_type（小写，例如 datetime(3)），null = 库里没有这一列 */
  static List<String> precisionProblems(Map<String, CursorCols> cols, java.util.function.BiFunction<String, String, String> columnType) {
    List<String> bad = new ArrayList<>();
    cols.forEach((name, c) -> {
      String at = columnType.apply(c.table(), c.atCol());
      if (at == null) bad.add(name + "：" + c.table() + "." + c.atCol() + " 在库里不存在");
      else if (!at.equalsIgnoreCase("datetime(3)")) bad.add(name + "：" + c.table() + "." + c.atCol() + " 是 " + at + "，游标翻页的时间列必须是 datetime(3)");
      if (columnType.apply(c.table(), c.idCol()) == null) bad.add(name + "：" + c.table() + "." + c.idCol() + " 在库里不存在");
    });
    return bad;
  }

  /** 生产代码里所有 static final CursorCols 常量（类名.字段名 → 值） */
  static Map<String, CursorCols> constants(JavaClasses classes) throws IllegalAccessException {
    Map<String, CursorCols> out = new java.util.TreeMap<>();
    for (var jc : classes) {
      for (Field f : jc.reflect().getDeclaredFields()) {
        if (f.getType() != CursorCols.class || !Modifier.isStatic(f.getModifiers())) continue;
        f.setAccessible(true);
        out.put(jc.getSimpleName() + "." + f.getName(), (CursorCols) f.get(null));
      }
    }
    return out;
  }

  String columnType(String table, String column) {
    List<String> t = jdbc.queryForList("SELECT column_type FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?",
        String.class, table, column);
    return t.isEmpty() ? null : t.get(0);
  }

  @Test
  @DisplayName("游标翻页的时间列都是 DATETIME(3)（PR #18 复审 🟢5）：生产代码里每个 CursorCols 常量查库核对；CursorCols 只写成 static final 常量")
  void 游标列都是毫秒精度() throws Exception {
    JavaClasses classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    assertThat(declarationProblems(classes)).isEmpty();
    Map<String, CursorCols> cols = constants(classes);
    assertThat(cols).as("找到了现有的两个（包名没写错）").containsKeys("NoticeRepo.CURSOR", "AuditQuery.CURSOR");
    assertThat(precisionProblems(cols, this::columnType)).isEmpty();
  }

  @Test
  @DisplayName("反例：DATETIME(6)、DATETIME、TIMESTAMP(3)、时间列不存在、id 列不存在各报一条；方法里现拼、实例字段各报一条；正例不报")
  void 反例() {
    Map<String, String> db = Map.of("t6.at", "datetime(6)", "t0.at", "datetime", "ts.at", "timestamp(3)", "ok.at", "datetime(3)", "noid.at", "datetime(3)");
    java.util.function.BiFunction<String, String, String> type = (t, c) -> c.equals("id") ? (t.equals("noid") ? null : "bigint") : db.get(t + "." + c);
    Map<String, CursorCols> cols = new java.util.TreeMap<>(Map.of(
        "A6", new CursorCols("t6", "x", "at", "id"), "A0", new CursorCols("t0", "x", "at", "id"), "TS", new CursorCols("ts", "x", "at", "id"),
        "MISS", new CursorCols("ok", "x", "nope", "id"), "NOID", new CursorCols("noid", "x", "at", "id"), "OK", new CursorCols("ok", "x", "at", "id")));
    List<String> bad = precisionProblems(cols, type);
    assertThat(bad).hasSize(5);
    assertThat(bad).anyMatch(s -> s.startsWith("A6：") && s.contains("datetime(6)")).anyMatch(s -> s.startsWith("A0：") && s.contains("是 datetime，"))
        .anyMatch(s -> s.startsWith("TS：") && s.contains("timestamp(3)")).anyMatch(s -> s.startsWith("MISS：") && s.contains("不存在"))
        .anyMatch(s -> s.startsWith("NOID：") && s.contains("noid.id 在库里不存在")).noneMatch(s -> s.startsWith("OK："));
    JavaClasses fx = new ClassFileImporter().importPackages("archfixture.cursor", "app.crm.common.web");
    List<String> decl = declarationProblems(fx);
    assertThat(decl).hasSize(3).anyMatch(s -> s.contains("CursorFixtures.inline 里现拼了"))
        .anyMatch(s -> s.contains("CursorFixtures.field 不是 static final")).anyMatch(s -> s.contains("CursorFixtures.<init> 里现拼了"));
  }
}
