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
 * 机器检查 M3（第 1 批 D3b；第 2 批 PR-③ 返工按 Amos 2026-12-11 裁决开了"第三个窄口子"）。
 *
 * <p><b>规则</b>：
 * <ol>
 *   <li>V6 只许三项：CREATE TABLE notify_template、两个拦改删的触发器、{@code INSERT INTO notify_template (…) VALUES …}；</li>
 *   <li>V6 <b>之后</b>的迁移只许 {@code INSERT INTO notify_template (…) VALUES …}，而且只能插<b>新的模板键</b>（V6 已经种过的键再插、
 *       UPDATE / DELETE / REPLACE / ON DUPLICATE KEY / INSERT … SELECT / INSERT IGNORE / 反引号或带库名的表名，一律拒绝）；</li>
 *   <li>插进去的每一对中英都过线上保存时同一个检查（{@link TemplateText#check}）；目录里每个键都要有，且只能出现一次。</li>
 * </ol>
 * <p>每条被拒写法各有一个只违反一条规则的反例（{@link #反例_写法()}）。约定写进项目地图"不能破坏的约定"第 9 条，注明"Amos 2026-12-11 同意"。
 * <p>看不到的（靠代码审查）：迁移以外直接连库写的行；Java 代码绕过归 M1、M2。库里的另一道是启动时的 {@code TemplateStartupCheck}。
 */
class TemplateSeedTest {
  static final Path MIGRATIONS = Path.of("src/main/resources/db/migration");
  static final Path V6 = MIGRATIONS.resolve("V6__notify_template.sql");
  static final String V6_NAME = "V6__notify_template.sql";

  /** 种子里的一行（file：哪个迁移写的，用来判"只能插新键"） */
  record Seed(String file, String key, String lang, long version, String subject, String body) {}

  /** 按分号切语句（字符串、反引号、双引号里的分号不算），去掉行注释和块注释 */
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

  static boolean mentions(String st, String table) {
    return st.replace("`", "").toLowerCase(Locale.ROOT).contains(table);
  }

  static boolean mentions(String st) {
    return mentions(st, "notify_template");
  }

  static final Pattern CREATE = Pattern.compile("CREATE TABLE notify_template \\(.*", Pattern.DOTALL);
  static final Pattern TRIGGER = Pattern.compile(
      "CREATE TRIGGER notify_template_no_(update|delete) BEFORE (UPDATE|DELETE) ON notify_template FOR EACH ROW\\s+"
          + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'notify_template is append-only'");
  /** 窄口子认的写法：INSERT INTO notify_template (列…) VALUES …（不带 IGNORE、不带库名或反引号） */
  static final Pattern INSERT = Pattern.compile("INSERT INTO notify_template \\(.*", Pattern.DOTALL);
  static final Pattern OUTBOX_CREATE = Pattern.compile("CREATE TABLE mail_outbox \\(.*", Pattern.DOTALL);
  static final Pattern OUTBOX_V7 = Pattern.compile(
      "ALTER TABLE mail_outbox\\s+MODIFY COLUMN subject VARCHAR\\(2100\\) NOT NULL COMMENT '[^']*',\\s+MODIFY COLUMN body MEDIUMTEXT NULL COMMENT '[^']*'");
  static final Pattern DYNAMIC = Pattern.compile("(?i)^\\s*(PREPARE|EXECUTE|DEALLOCATE)\\b");
  static final String V2_NAME = "V2__staff_login_audit.sql";
  static final String V7_NAME = "V7__mail_outbox_long.sql";

  static Map<String, String> migrations(Path dir) throws IOException {
    Map<String, String> out = new TreeMap<>();
    try (Stream<Path> s = Files.walk(dir)) {
      for (Path p : s.filter(x -> Files.isRegularFile(x) && x.toString().endsWith(".sql")).toList()) {
        out.put(dir.relativize(p).toString().replace('\\', '/'), Files.readString(p));
      }
    }
    return out;
  }

  /** 迁移文件号（V12__x.sql → 12）；认不出返回 -1 */
  static int versionOf(String name) {
    String base = name.substring(name.lastIndexOf('/') + 1);
    java.util.regex.Matcher m = Pattern.compile("^V(\\d+)__").matcher(base);
    return m.find() ? Integer.parseInt(m.group(1)) : -1;
  }

  /** 提到 notify_template 但不符合"V6 三项 / 之后的迁移只插新键的 VALUES"的语句 */
  static List<String> statementProblems(Map<String, String> files) {
    List<String> bad = new ArrayList<>();
    files.forEach((name, sql) -> {
      for (String st : statements(sql)) {
        String head = st.length() > 80 ? st.substring(0, 80) + "…" : st;
        if (DYNAMIC.matcher(st).find()) bad.add(name + "：迁移里不许动态 SQL（表名可以拼出来，检查看不见）：" + head);
        if (mentions(st, "mail_outbox")
            && !(name.equals(V2_NAME) && OUTBOX_CREATE.matcher(st).matches() || name.equals(V7_NAME) && OUTBOX_V7.matcher(st).matches())) {
          bad.add(name + "：迁移里提到 mail_outbox 的语句只能是 V2 的建表和 V7 放宽两列（发信只能经 TemplateMailer）：" + head);
        }
        if (!mentions(st)) continue;
        if (name.equals(V6_NAME)) {
          if (!(CREATE.matcher(st).matches() || TRIGGER.matcher(st).matches() || INSERT.matcher(st).matches())) {
            bad.add(name + "：V6 提到 notify_template 的语句只能是建表、两个触发器、INSERT INTO notify_template (…)：" + head);
            continue;
          }
          continue;
        } else if (versionOf(name) <= 6) {
          bad.add(name + "：只有 V6 能建表、建触发器、写种子；之后的迁移只能插新的模板键：" + head);
          continue;
        }
        if (!INSERT.matcher(st).matches()) {
          bad.add(name + "：V6 之后提到 notify_template 只许 INSERT INTO notify_template (…) VALUES (…)："
              + "UPDATE / DELETE / REPLACE / ON DUPLICATE KEY / INSERT … SELECT / INSERT IGNORE 都不行：" + head);
          continue;
        }
        String low = st.toLowerCase(Locale.ROOT);
        if (low.contains(" on duplicate ")) bad.add(name + "：不许 ON DUPLICATE KEY（只能插新键，不许改已有的）：" + head);
        if (low.contains("select")) bad.add(name + "：不许 INSERT … SELECT（只能写死 VALUES，种子要看得见）：" + head);
        if (low.contains("insert ignore")) bad.add(name + "：不许 INSERT IGNORE（插不进去要报错，不能悄悄跳过）：" + head);
        if (smokeTestTableName(st) && !name.equals(V6_NAME)) bad.add(name + "：表名要写 notify_template，不带反引号、不带库名：" + head);
      }
    });
    return bad;
  }

  /** 表名带反引号或库名（`notify_template`、crm.notify_template）：INSERT 模式就不匹配了，这里单独认一下，报得更清楚 */
  static boolean smokeTestTableName(String st) {
    return st.replace(" ", "").toLowerCase(Locale.ROOT).startsWith("insertinto") && (st.contains("`") || st.matches("(?s).*INSERT INTO [A-Za-z0-9_]+\\..*"));
  }

  /** 全部迁移里认可的 INSERT 行 */
  static List<Seed> seeds(Map<String, String> files) throws Exception {
    List<Seed> out = new ArrayList<>();
    for (var e : files.entrySet()) {
      for (String st : statements(e.getValue())) {
        if (!mentions(st) || !INSERT.matcher(st).matches()) continue;
        Insert ins = (Insert) CCJSqlParserUtil.parse(st);
        List<String> cols = ins.getColumns().stream().map(Column::getColumnName).toList();
        ExpressionList<?> rows = ins.getValues().getExpressions();
        List<?> all = !rows.isEmpty() && !(rows.get(0) instanceof List<?>) ? List.of(rows) : rows;
        for (Object row : all) {
          List<?> vals = (List<?>) row;
          Map<String, Object> m = new LinkedHashMap<>();
          for (int c = 0; c < cols.size(); c++) m.put(cols.get(c), vals.get(c));
          out.add(new Seed(e.getKey(), str(m.get("template_key")), str(m.get("lang")), ((LongValue) m.get("version")).getValue(), str(m.get("subject")),
              str(m.get("body"))));
        }
      }
    }
    return out;
  }

  static List<Seed> seeds(String v6Sql) throws Exception {
    return seeds(Map.of(V6_NAME, v6Sql));
  }

  /** 改 V6 的内容、保留后面迁移（客户模板）的种子，用来做只违反一条内容规则的反例 */
  static List<Seed> seedsAll(String v6Sql) throws Exception {
    Map<String, String> f = new TreeMap<>(migrations(MIGRATIONS));
    f.put(V6_NAME, v6Sql);
    return seeds(f);
  }

  private static String str(Object e) {
    if (!(e instanceof StringValue s)) throw new IllegalArgumentException("不是字符串常量：" + e);
    return s.getValue().replace("''", "'");
  }

  static List<String> problems(List<Seed> seeds) {
    List<String> bad = new ArrayList<>();
    Map<String, Map<String, Seed>> byKey = new LinkedHashMap<>();
    Map<String, String> firstFile = new LinkedHashMap<>();
    String prevKey = null;
    String prevFile = null;
    for (Seed s : seeds) {
      if (TemplateKey.of(s.key()) == null) bad.add(s.key() + "：目录（TemplateKey）里没有这个键");
      if (!List.of("zh", "en").contains(s.lang())) bad.add(s.key() + "：语言只能是 zh、en，现在是 " + s.lang());
      if (s.version() != 1) bad.add(s.key() + "/" + s.lang() + "：种子的版本要是 1");
      String seen = firstFile.get(s.key());
      if (seen != null && !seen.equals(s.file())) bad.add(s.key() + "：" + s.file() + " 又插了一次（" + seen + " 已经种过；只能插新的模板键）");
      firstFile.putIfAbsent(s.key(), s.file());
      if (byKey.computeIfAbsent(s.key(), k -> new LinkedHashMap<>()).put(s.lang(), s) != null) bad.add(s.key() + "/" + s.lang() + "：重复");
      if ("en".equals(s.lang()) && !(s.key().equals(prevKey) && s.file().equals(prevFile) && byKey.get(s.key()).containsKey("zh"))) {
        bad.add(s.key() + "：英文要紧跟在同一份迁移的中文后面（先中文后英文）");
      }
      prevKey = s.key();
      prevFile = s.file();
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
  @DisplayName("M3：V6 只有建表、触发器、种子；V6 之后的迁移只插新键的 VALUES；全部种子 = 目录每个键 × 中英，版本 1，先中文后英文，都过保存时的检查")
  void 种子和目录一致() throws Exception {
    Map<String, String> files = migrations(MIGRATIONS);
    assertThat(files).as("读的是整个目录").containsKeys("V1__doc_seq.sql", V6_NAME).hasSizeGreaterThanOrEqualTo(7);
    assertThat(statementProblems(files)).isEmpty();
    assertThat(statements(files.get(V6_NAME)).stream().filter(TemplateSeedTest::mentions)).as("V6：建表、两个触发器、一条种子").hasSize(4);
    List<Seed> s = seeds(files);
    assertThat(s).hasSize(TemplateKey.values().length * 2);
    assertThat(problems(s)).isEmpty();
    // 客户邮件模板确实在 V6 之后的迁移里（不是又塞回 V6）
    assertThat(s.stream().filter(x -> x.key().startsWith("CUST_")).map(Seed::file).distinct()).containsExactly("V9__customer_kyc.sql");
  }

  @Test
  @DisplayName("M3 反例（每条只违反一条规则）：{{link}}、全角括号、删必须变量、多一个变量、版本 2、缺英文、目录外键、英文在前")
  void 反例_内容() throws Exception {
    String sql = Files.readString(V6);
    assertThat(problems(seedsAll(sql.replaceFirst("\\{link\\}", "{{link}}")))).singleElement().asString().startsWith("STAFF_INVITE/zh.body：VAR_SYNTAX {{link}}");
    assertThat(problems(seedsAll(sql.replaceFirst("\\{code\\}", "｛code｝")))).singleElement().asString().startsWith("STAFF_CODE/zh.body：VAR_SYNTAX");
    assertThat(problems(seedsAll(sql.replaceFirst("原因：\\{reason\\}'", "'")))).containsExactly("E49_ALERT/zh.body：MISSING_VAR reason");
    assertThat(problems(seedsAll(sql.replaceFirst("\\{domain\\}", "{domain}{foo}")))).containsExactly("CERT_EXPIRY/zh.body：UNKNOWN_VAR foo");
    assertThat(problems(seedsAll(sql.replace("('E49_REBOUND', 'zh', 1,", "('E49_REBOUND', 'zh', 2,")))).containsExactly("E49_REBOUND/zh：种子的版本要是 1");
    String noEn = sql.replaceFirst(",\n  \\('CERT_EXPIRY', 'en'[^\n]*\\)", "");
    assertThat(noEn).isNotEqualTo(sql);
    assertThat(problems(seedsAll(noEn))).containsExactly("CERT_EXPIRY：种子缺英文");
    assertThat(problems(seedsAll(sql.replace("('CERT_EXPIRY', 'zh'", "('CERT_EXPIRE', 'zh'"))))
        .contains("CERT_EXPIRE：目录（TemplateKey）里没有这个键", "CERT_EXPIRY：种子缺中文");
    String[] lines = sql.split("\n", -1);
    int zh = -1;
    for (int i = 0; i < lines.length; i++) if (lines[i].startsWith("  ('STAFF_CODE', 'zh'")) zh = i;
    String a = lines[zh];
    lines[zh] = lines[zh + 1];
    lines[zh + 1] = a;
    assertThat(problems(seedsAll(String.join("\n", lines)))).containsExactly("STAFF_CODE：英文要紧跟在同一份迁移的中文后面（先中文后英文）");
  }

  @Test
  @DisplayName("M3 反例（窄口子，每条只违反一条）：V6 之后的迁移里 UPDATE / DELETE / REPLACE / ON DUPLICATE / INSERT…SELECT / INSERT IGNORE / 反引号 / 已存在的键")
  void 反例_写法() throws Exception {
    Map<String, String> files = migrations(MIGRATIONS);
    String v9 = files.get("V9__customer_kyc.sql");
    String row = " (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES "
        + "('CUST_CODE', 'zh', 1, '验证码', '你的验证码 {code}，{minutes} 分钟内有效。', 'SYSTEM', NULL, UTC_TIMESTAMP(3));";
    // 只违反"只能插新键"：V6 的整条种子（10 个键）又在 V9 插一次
    String invite = statements(files.get(V6_NAME)).stream().filter(st -> INSERT.matcher(st).matches()).findFirst().orElseThrow();
    Map<String, String> dup = new TreeMap<>(files);
    dup.put("V9__x.sql", invite + ";");
    assertThat(problems(seeds(dup))).anySatisfy(p -> assertThat(p).contains("又插了一次"));
    // 只违反"写法"的几种
    for (String st : List.of("UPDATE notify_template SET body = 'x' WHERE template_key = 'CUST_CODE'",
        "DELETE FROM notify_template WHERE template_key = 'CUST_CODE'",
        "REPLACE INTO notify_template" + row,
        "INSERT INTO notify_template" + row.replaceAll(";\\s*$", "") + " ON DUPLICATE KEY UPDATE body = 'x'",
        "INSERT INTO notify_template" + row.replace("VALUES", "SELECT"),
        "INSERT IGNORE INTO notify_template" + row,
        "INSERT INTO `notify_template`" + row,
        "INSERT INTO crm.notify_template" + row)) {
      Map<String, String> f = new TreeMap<>(files);
      f.put("V9__x.sql", st);
      assertThat(statementProblems(f)).as(st).isNotEmpty();
    }
    // V6 里加 DROP TRIGGER
    Map<String, String> f = new TreeMap<>(files);
    f.put(V6_NAME, files.get(V6_NAME) + "\nDROP TRIGGER notify_template_no_update;\n");
    assertThat(statementProblems(f)).singleElement().asString().contains("DROP TRIGGER");
    // 注释、字符串里的分号不切断语句；注释里提到表名不算
    f = new TreeMap<>(files);
    f.put("V9__x.sql", "-- INSERT INTO notify_template x;\n/* REPLACE INTO notify_template; */\n# notify_template;\nSELECT 'a;b' FROM dual;");
    assertThat(statementProblems(f)).isEmpty();
    assertThat(statements("SELECT 'a;b', `c;d`, \"e;f\"; SELECT 'it''s;'")).containsExactly("SELECT 'a;b', `c;d`, \"e;f\"", "SELECT 'it''s;'");
    // 真实的 V9 能过（客户邮件 5 个键）
    assertThat(v9).contains("INSERT INTO notify_template").contains("CUST_IB_NEW_CUSTOMER");
  }

  @Test
  @DisplayName("M3 反例：子目录里的迁移也读到；迁移里往 mail_outbox 插信、拼表名的动态 SQL 都报")
  void 反例_子目录_发件箱_动态SQL(@org.junit.jupiter.api.io.TempDir Path tmp) throws Exception {
    Map<String, String> real = migrations(MIGRATIONS);
    for (var e : real.entrySet()) Files.writeString(tmp.resolve(e.getKey()), e.getValue());
    Files.createDirectories(tmp.resolve("sub"));
    Files.writeString(tmp.resolve("sub/V9__probe_subdir.sql"), "INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_at) "
        + "SELECT template_key, lang, 3, subject, body, 'SYSTEM', created_at FROM notify_template WHERE template_key = 'E49_REBOUND';");
    Map<String, String> f = migrations(tmp);
    assertThat(f).containsKey("sub/V9__probe_subdir.sql").doesNotContainKey("V9__probe_subdir.sql");
    assertThat(statementProblems(f)).singleElement().asString().contains("不许 INSERT … SELECT");
    // 发件箱：别的迁移插信
    f = new TreeMap<>(real);
    f.put("V9__x.sql", "INSERT INTO `mail_outbox` (kind, to_addr, subject, body, status, next_at, created_at) VALUES ('STAFF_CODE', 'a@b.c', 's', 'x', "
        + "'PENDING', NOW(), NOW());");
    assertThat(statementProblems(f)).singleElement().asString().startsWith("V9__x.sql：迁移里提到 mail_outbox 的语句只能是");
    // 动态 SQL
    f.put("V9__x.sql", "PREPARE s FROM @q;");
    assertThat(statementProblems(f)).singleElement().asString().contains("不许动态 SQL");
  }
}
