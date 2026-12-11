package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateText;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.insert.Insert;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查 M3（第 1 批 D3b，D3 方案；PR #19 测试审查 🟡3 改成扫全部迁移）：通知模板只能由 V6 的种子写进库，种子和代码里的目录 {@link TemplateKey} 对得上。
 * <ol>
 *   <li>读 db/migration 下全部 .sql（不只读 V6），按语句切开（跳过字符串、反引号、注释里的分号）；去掉注释、反引号后提到 notify_template
 *       （不分大小写，带库名也算）的语句，只能在 V6 里，而且只能是三种：CREATE TABLE notify_template、两个拦改删的触发器、
 *       {@code INSERT INTO notify_template (…) VALUES …}（不带 IGNORE、库名、反引号；REPLACE 不行），其余一律报；</li>
 *   <li>INSERT 用 JSqlParser 解析（按列名取值，不按位置猜），每个模板键中文、英文各一行、版本 1、先中文后英文，
 *       每一对都用线上保存时同一个检查（{@link TemplateText#check}）过一遍；目录里有、种子里没有的键也报。</li>
 * </ol>
 * <p>PR #19 第 3 轮复审：🟡2 Flyway 会扫 db/migration 的子目录，这里也用 {@code Files.walk} 往下扫（文件名记相对路径，{@code sub/V9__x.sql}
 * 不会被当成 V6）；🟢4 迁移里提到 mail_outbox 的语句只能是 V2 的建表和 V7 那一句放宽两列；迁移里不许动态 SQL（PREPARE / EXECUTE / DEALLOCATE），
 * 表名拼出来的语句这里看不见，干脆不许。
 * <p>看不到的（故意绕过，靠代码审查）：迁移以外的地方（root 直接连库）写的行；Java 代码里的绕过归 M1、M2，见那两个检查的说明。
 * 库里的另一道：应用启动时 {@code TemplateStartupCheck} 核对每个模板键当前版本的中英两行都在、都过 TemplateText.check（不管是哪个迁移写的），
 * {@code TemplateStartupCheckTest} 在 Flyway 跑完的库上跑它。
 */
class TemplateSeedTest {
  static final Path MIGRATIONS = Path.of("src/main/resources/db/migration");
  static final Path V6 = MIGRATIONS.resolve("V6__notify_template.sql");
  static final String V6_NAME = "V6__notify_template.sql";

  /** 种子里的一行 */
  record Seed(String key, String lang, long version, String subject, String body) {}

  /** 按分号切语句（字符串、反引号、双引号里的分号不算），去掉行注释（两个减号、井号）和块注释 */
  static List<String> statements(String sql) {
    List<String> out = new ArrayList<>();
    StringBuilder cur = new StringBuilder();
    int n = sql.length();
    for (int i = 0; i < n; i++) {
      char c = sql.charAt(i);
      if (c == '\'' || c == '"' || c == '`') {
        cur.append(c);
        for (i++; i < n; i++) {
          char d = sql.charAt(i);
          cur.append(d);
          if (d == '\\' && c != '`' && i + 1 < n) cur.append(sql.charAt(++i));
          else if (d == c) {
            if (i + 1 < n && sql.charAt(i + 1) == c) cur.append(sql.charAt(++i));
            else break;
          }
        }
      } else if ((c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') || c == '#') {
        while (i < n && sql.charAt(i) != '\n') i++;
        cur.append('\n');
      } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
        int e = sql.indexOf("*/", i + 2);
        i = e < 0 ? n : e + 1;
        cur.append(' ');
      } else if (c == ';') {
        if (!cur.toString().isBlank()) out.add(cur.toString().strip());
        cur.setLength(0);
      } else {
        cur.append(c);
      }
    }
    if (!cur.toString().isBlank()) out.add(cur.toString().strip());
    return out;
  }

  /** 去掉反引号后提到 notify_template（带库名也算） */
  static boolean mentions(String st) {
    return mentions(st, "notify_template");
  }

  static boolean mentions(String st, String table) {
    return st.replace("`", "").toLowerCase(Locale.ROOT).contains(table);
  }

  static final Pattern CREATE = Pattern.compile("CREATE TABLE notify_template \\(.*", Pattern.DOTALL);
  static final Pattern TRIGGER = Pattern.compile(
      "CREATE TRIGGER notify_template_no_(update|delete) BEFORE (UPDATE|DELETE) ON notify_template FOR EACH ROW\\s+"
          + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'notify_template is append-only'");
  static final Pattern INSERT = Pattern.compile("INSERT INTO notify_template \\(.*", Pattern.DOTALL);
  static final String V2_NAME = "V2__staff_login_audit.sql";
  static final String V7_NAME = "V7__mail_outbox_long.sql";
  static final Pattern OUTBOX_CREATE = Pattern.compile("CREATE TABLE mail_outbox \\(.*", Pattern.DOTALL);
  static final Pattern OUTBOX_V7 = Pattern.compile(
      "ALTER TABLE mail_outbox\\s+MODIFY COLUMN subject VARCHAR\\(2100\\) NOT NULL COMMENT '[^']*',\\s+MODIFY COLUMN body MEDIUMTEXT NULL COMMENT '[^']*'");
  static final Pattern DYNAMIC = Pattern.compile("(?i)^\\s*(PREPARE|EXECUTE|DEALLOCATE)\\b");

  /** 迁移文件（相对 dir 的路径，子目录里的写成 sub/V9__x.sql）→ 内容；和 Flyway 一样往下扫子目录（PR #19 第 3 轮复审 🟡2） */
  static Map<String, String> migrations(Path dir) throws IOException {
    Map<String, String> out = new TreeMap<>();
    try (Stream<Path> s = Files.walk(dir)) {
      for (Path p : s.filter(x -> Files.isRegularFile(x) && x.toString().endsWith(".sql")).toList()) {
        out.put(dir.relativize(p).toString().replace('\\', '/'), Files.readString(p));
      }
    }
    return out;
  }

  /** 全部迁移里提到 notify_template 但不是 V6 那三种写法的语句 */
  static List<String> statementProblems(Map<String, String> files) {
    List<String> bad = new ArrayList<>();
    files.forEach((name, sql) -> {
      for (String st : statements(sql)) {
        String head = st.length() > 80 ? st.substring(0, 80) + "…" : st;
        if (DYNAMIC.matcher(st).find()) bad.add(name + "：迁移里不许动态 SQL（表名可以拼出来，检查看不见）：" + head);
        if (mentions(st, "mail_outbox") && !(name.equals(V2_NAME) && OUTBOX_CREATE.matcher(st).matches() || name.equals(V7_NAME) && OUTBOX_V7.matcher(st).matches())) {
          bad.add(name + "：迁移里提到 mail_outbox 的语句只能是 V2 的建表和 V7 放宽两列（发信只能经 TemplateMailer）：" + head);
        }
        if (!mentions(st)) continue;
        if (!name.equals(V6_NAME)) {
          bad.add(name + "：只有 V6 能写 notify_template（新版本只能从后台保存，才有审计和提醒）：" + head);
        } else if (!(CREATE.matcher(st).matches() || TRIGGER.matcher(st).matches() || INSERT.matcher(st).matches())) {
          bad.add(name + "：提到 notify_template 的语句只能是建表、两个触发器、INSERT INTO notify_template (…)：" + head);
        }
      }
    });
    return bad;
  }

  /** V6 里的种子行（只取上面认可的 INSERT） */
  static List<Seed> seeds(String sql) throws Exception {
    List<Seed> out = new ArrayList<>();
    for (String st : statements(sql)) {
      if (!INSERT.matcher(st).matches()) continue;
      Insert ins = (Insert) CCJSqlParserUtil.parse(st);
      List<String> cols = ins.getColumns().stream().map(Column::getColumnName).toList();
      ExpressionList<?> rows = ins.getValues().getExpressions();
      // 只有一行时 JSqlParser 直接给这一行的值，不套一层
      List<?> all = !rows.isEmpty() && !(rows.get(0) instanceof List<?>) ? List.of(rows) : rows;
      for (Object row : all) {
        List<?> vals = (List<?>) row;
        Map<String, Object> m = new LinkedHashMap<>();
        for (int c = 0; c < cols.size(); c++) m.put(cols.get(c), vals.get(c));
        out.add(new Seed(str(m.get("template_key")), str(m.get("lang")), ((LongValue) m.get("version")).getValue(), str(m.get("subject")), str(m.get("body"))));
      }
    }
    return out;
  }

  private static String str(Object e) {
    if (!(e instanceof StringValue s)) throw new IllegalArgumentException("不是字符串常量：" + e);
    return s.getValue().replace("''", "'");
  }

  static List<String> problems(List<Seed> seeds) {
    List<String> bad = new ArrayList<>();
    Map<String, Map<String, Seed>> byKey = new LinkedHashMap<>();
    String prevKey = null;
    for (Seed s : seeds) {
      if (TemplateKey.of(s.key()) == null) bad.add(s.key() + "：目录（TemplateKey）里没有这个键");
      if (!List.of("zh", "en").contains(s.lang())) bad.add(s.key() + "：语言只能是 zh、en，现在是 " + s.lang());
      if (s.version() != 1) bad.add(s.key() + "/" + s.lang() + "：种子的版本要是 1");
      if (byKey.computeIfAbsent(s.key(), k -> new LinkedHashMap<>()).put(s.lang(), s) != null) bad.add(s.key() + "/" + s.lang() + "：重复");
      if ("en".equals(s.lang()) && !(s.key().equals(prevKey) && byKey.get(s.key()).containsKey("zh"))) bad.add(s.key() + "：英文要紧跟在中文后面（先中文后英文）");
      prevKey = s.key();
    }
    for (TemplateKey k : TemplateKey.values()) {
      Map<String, Seed> m = byKey.getOrDefault(k.name(), Map.of());
      if (!m.containsKey("zh") || !m.containsKey("en")) {
        bad.add(k + "：种子缺" + (m.containsKey("zh") ? "" : "中文") + (m.containsKey("en") ? "" : "英文"));
        continue;
      }
      Seed zh = m.get("zh");
      Seed en = m.get("en");
      TemplateText.check(k, new TemplateText.Draft(zh.subject(), zh.body()), new TemplateText.Draft(en.subject(), en.body()))
          .forEach((f, p) -> bad.add(k + "/" + f + "：" + p.code() + (p.detail() == null ? "" : " " + p.detail())));
    }
    return bad;
  }

  @Test
  @DisplayName("M3：全部迁移里只有 V6 提到 notify_template（建表、触发器、种子）；V6 种子 = 目录的 10 个键 × 中英，版本 1，先中文后英文，每份都过保存时的检查")
  void 种子和目录一致() throws Exception {
    Map<String, String> files = migrations(MIGRATIONS);
    assertThat(files).as("读的是整个目录").containsKeys("V1__doc_seq.sql", V6_NAME).hasSizeGreaterThanOrEqualTo(7);
    assertThat(statementProblems(files)).isEmpty();
    assertThat(statements(files.get(V6_NAME)).stream().filter(TemplateSeedTest::mentions)).as("V6：建表、两个触发器、一条种子").hasSize(4);
    List<Seed> s = seeds(Files.readString(V6));
    assertThat(s).hasSize(TemplateKey.values().length * 2);
    assertThat(problems(s)).isEmpty();
  }

  @Test
  @DisplayName("M3 反例：{{link}}、全角花括号、删掉必须变量、多一个 {foo}、缺英文行、目录里没有的键、英文排在中文前面，都报")
  void 反例() throws Exception {
    String sql = Files.readString(V6);
    assertThat(problems(seeds(sql.replaceFirst("\\{link\\}", "{{link}}")))).singleElement().asString().startsWith("STAFF_INVITE/zh.body：VAR_SYNTAX {{link}}");
    assertThat(problems(seeds(sql.replaceFirst("\\{code\\}", "｛code｝")))).singleElement().asString().startsWith("STAFF_CODE/zh.body：VAR_SYNTAX");
    assertThat(problems(seeds(sql.replaceFirst("原因：\\{reason\\}'", "'")))).containsExactly("E49_ALERT/zh.body：MISSING_VAR reason");
    assertThat(problems(seeds(sql.replaceFirst("\\{domain\\}", "{domain}{foo}")))).containsExactly("CERT_EXPIRY/zh.body：UNKNOWN_VAR foo");
    assertThat(problems(seeds(sql.replace("('E49_REBOUND', 'zh', 1,", "('E49_REBOUND', 'zh', 2,")))).containsExactly("E49_REBOUND/zh：种子的版本要是 1");
    String noEn = sql.replaceFirst(",\n  \\('CERT_EXPIRY', 'en'[^\n]*\\)", "");
    assertThat(noEn).isNotEqualTo(sql);
    assertThat(problems(seeds(noEn))).containsExactly("CERT_EXPIRY：种子缺英文");
    assertThat(problems(seeds(sql.replace("('CERT_EXPIRY', 'zh'", "('CERT_EXPIRE', 'zh'"))))
        .contains("CERT_EXPIRE：目录（TemplateKey）里没有这个键", "CERT_EXPIRY：英文要紧跟在中文后面（先中文后英文）", "CERT_EXPIRY：种子缺中文");
    // 交换 STAFF_CODE 的中英两行
    String[] lines = sql.split("\n", -1);
    int zh = -1;
    for (int i = 0; i < lines.length; i++) if (lines[i].startsWith("  ('STAFF_CODE', 'zh'")) zh = i;
    String a = lines[zh];
    String b = lines[zh + 1];
    lines[zh] = b;
    lines[zh + 1] = a;
    assertThat(problems(seeds(String.join("\n", lines)))).containsExactly("STAFF_CODE：英文要紧跟在中文后面（先中文后英文）");
  }

  @Test
  @DisplayName("M3 反例（PR #19 测试审查 🟡3）：V6 末尾多插一版钓鱼邀请信，表名加反引号、带库名、INSERT IGNORE、REPLACE、放进新的 V7 都报；V6 改出别的语句也报；注释里写的不算")
  void 反例_写法和位置() throws Exception {
    Map<String, String> files = migrations(MIGRATIONS);
    String v6 = files.get(V6_NAME);
    String row = " (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES "
        + "('STAFF_INVITE', 'zh', 2, '邀请', '访问 evil.com 登录 {link} {role} {deadline}', 'SYSTEM', NULL, UTC_TIMESTAMP(3));";
    for (String head : List.of("INSERT INTO `notify_template`", "INSERT INTO crm_test.notify_template", "INSERT IGNORE INTO notify_template",
        "REPLACE INTO notify_template", "insert into `crm`.`NOTIFY_TEMPLATE`")) {
      Map<String, String> f = new TreeMap<>(files);
      f.put(V6_NAME, v6 + "\n" + head + row + "\n");
      assertThat(statementProblems(f)).as(head).singleElement().asString().startsWith(V6_NAME + "：提到 notify_template 的语句只能是");
    }
    // 照规矩写的第 2 版：写法过了，种子检查报版本
    assertThat(problems(seeds(v6 + "\nINSERT INTO notify_template" + row))).contains("STAFF_INVITE/zh：种子的版本要是 1", "STAFF_INVITE/zh：重复");
    // 放进新的迁移文件
    Map<String, String> f = new TreeMap<>(files);
    f.put("V8__x.sql", "INSERT INTO notify_template" + row);
    assertThat(statementProblems(f)).singleElement().asString().startsWith("V8__x.sql：只有 V6 能写 notify_template");
    f.put("V8__x.sql", "UPDATE notify_template SET body = 'x';");
    assertThat(statementProblems(f)).singleElement().asString().startsWith("V8__x.sql：");
    // V6 里加 DROP TRIGGER
    f = new TreeMap<>(files);
    f.put(V6_NAME, v6 + "\nDROP TRIGGER notify_template_no_update;\n");
    assertThat(statementProblems(f)).singleElement().asString().contains("DROP TRIGGER");
    // 注释、字符串里的分号不切断语句；注释里提到表名不算
    f = new TreeMap<>(files);
    f.put("V8__x.sql", "-- INSERT INTO notify_template x;\n/* REPLACE INTO notify_template; */\n# notify_template;\nSELECT 'a;b' FROM dual;");
    assertThat(statementProblems(f)).isEmpty();
    assertThat(statements("SELECT 'a;b', `c;d`, \"e;f\"; SELECT 'it''s;'")).containsExactly("SELECT 'a;b', `c;d`, \"e;f\"", "SELECT 'it''s;'");
  }

  @Test
  @DisplayName("M3 反例（PR #19 第 3 轮复审 🟡2、🟢3、🟢4）：子目录里的迁移也读到（Flyway 会扫）；迁移里往 mail_outbox 插信、改 V7、拼表名的动态 SQL 都报")
  void 反例_子目录_发件箱_动态SQL(@org.junit.jupiter.api.io.TempDir Path tmp) throws Exception {
    Map<String, String> real = migrations(MIGRATIONS);
    for (var e : real.entrySet()) Files.writeString(tmp.resolve(e.getKey()), e.getValue());
    Files.createDirectories(tmp.resolve("sub"));
    Files.writeString(tmp.resolve("sub/V9__probe_subdir.sql"), "INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_at) "
        + "SELECT template_key, lang, 3, subject, body, 'SYSTEM', created_at FROM notify_template WHERE template_key = 'E49_REBOUND';");
    Map<String, String> f = migrations(tmp);
    assertThat(f).containsKey("sub/V9__probe_subdir.sql").doesNotContainKey("V9__probe_subdir.sql");
    assertThat(statementProblems(f)).singleElement().asString().startsWith("sub/V9__probe_subdir.sql：只有 V6 能写 notify_template");
    // 子目录里放一份同名的 V6 不算 V6
    f = new TreeMap<>(real);
    f.put("sub/" + V6_NAME, real.get(V6_NAME));
    assertThat(statementProblems(f)).isNotEmpty().allSatisfy(p -> assertThat(p).startsWith("sub/" + V6_NAME + "："));
    // 发件箱：别的迁移插信、建触发器；V7 多改一列
    f = new TreeMap<>(real);
    f.put("V8__x.sql", "INSERT INTO `mail_outbox` (kind, to_addr, subject, body, status, next_at, created_at) VALUES ('STAFF_CODE', 'a@b.c', 's', '回复验证码', 'PENDING', NOW(), NOW());");
    assertThat(statementProblems(f)).singleElement().asString().startsWith("V8__x.sql：迁移里提到 mail_outbox 的语句只能是");
    f.put("V8__x.sql", "CREATE TRIGGER t AFTER INSERT ON staff FOR EACH ROW INSERT INTO crm.mail_outbox (kind) VALUES ('X');");
    assertThat(statementProblems(f)).singleElement().asString().startsWith("V8__x.sql：迁移里提到 mail_outbox");
    f = new TreeMap<>(real);
    f.put(V7_NAME, real.get(V7_NAME).replace("MODIFY COLUMN body MEDIUMTEXT NULL", "MODIFY COLUMN kind VARCHAR(64) NOT NULL, MODIFY COLUMN body MEDIUMTEXT NULL"));
    assertThat(f.get(V7_NAME)).isNotEqualTo(real.get(V7_NAME));
    assertThat(statementProblems(f)).singleElement().asString().startsWith(V7_NAME + "：迁移里提到 mail_outbox");
    // V7 那一句后面再接一个改动（删列）也报：整句要一字不差
    String v7 = real.get(V7_NAME);
    int semi = v7.lastIndexOf(';');
    f.put(V7_NAME, v7.substring(0, semi) + ",\n  DROP COLUMN kind" + v7.substring(semi));
    assertThat(statementProblems(f)).singleElement().asString().startsWith(V7_NAME + "：迁移里提到 mail_outbox");
    // 动态 SQL：表名拆开拼（复审里插了一版 STAFF_CODE 的写法）
    f = new TreeMap<>(real);
    f.put("V8__x.sql", "SET @t = CONCAT('notify', '_tem', 'plate');\nSET @s = CONCAT('INSERT INTO ', @t, ' SELECT 1');\nPREPARE st FROM @s;\nEXECUTE st;\nDEALLOCATE PREPARE st;");
    assertThat(statementProblems(f)).hasSize(3).allSatisfy(p -> assertThat(p).startsWith("V8__x.sql：迁移里不许动态 SQL"));
  }
}
