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
import java.util.Map;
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
 * 机器检查 M3（第 1 批 D3b，D3 方案）：V6 的种子模板和代码里的目录 {@link TemplateKey} 对得上。
 * 用 JSqlParser 解析 V6 里插 notify_template 的 INSERT（按列名取值，不按位置猜），每个模板键中文、英文各一行、版本 1、先中文后英文，
 * 每一对都用线上保存时同一个检查（{@link TemplateText#check}）过一遍：写法对、没有目录以外的变量、必须的变量都在、没有网址和坏字符。
 * 目录里有、种子里没有的键也报（发信时会因为缺模板失败）。
 */
class TemplateSeedTest {
  static final Path V6 = Path.of("src/main/resources/db/migration/V6__notify_template.sql");

  /** 种子里的一行 */
  record Seed(String key, String lang, long version, String subject, String body) {}

  /** 从迁移脚本里切出 INSERT INTO notify_template 语句（跳过字符串里的分号），用 JSqlParser 解析 */
  static List<Seed> seeds(String sql) throws Exception {
    List<Seed> out = new ArrayList<>();
    int from = 0;
    while (true) {
      int i = indexOfIgnoreCase(sql, "INSERT INTO notify_template", from);
      if (i < 0) return out;
      int end = i;
      boolean q = false;
      for (; end < sql.length(); end++) {
        char c = sql.charAt(end);
        if (c == '\'') q = !q;
        else if (c == ';' && !q) break;
      }
      Insert ins = (Insert) CCJSqlParserUtil.parse(sql.substring(i, end));
      List<String> cols = ins.getColumns().stream().map(Column::getColumnName).toList();
      ExpressionList<?> rows = ins.getValues().getExpressions();
      for (Expression row : rows) {
        List<?> vals = (List<?>) row;
        Map<String, Object> m = new LinkedHashMap<>();
        for (int c = 0; c < cols.size(); c++) m.put(cols.get(c), vals.get(c));
        out.add(new Seed(str(m.get("template_key")), str(m.get("lang")), ((LongValue) m.get("version")).getValue(), str(m.get("subject")), str(m.get("body"))));
      }
      from = end;
    }
  }

  private static int indexOfIgnoreCase(String s, String what, int from) {
    return s.toLowerCase(java.util.Locale.ROOT).indexOf(what.toLowerCase(java.util.Locale.ROOT), from);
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
  @DisplayName("M3：V6 种子 = 目录的 10 个键 × 中英，版本 1，先中文后英文，每份都过保存时的检查（必须变量都在、没有别的变量）")
  void 种子和目录一致() throws Exception {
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
}
