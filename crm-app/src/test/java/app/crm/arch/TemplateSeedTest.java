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

  /**
   * 迁移按版本号（数字）排序，号一样再按路径（PR #23 联合审查 🟢）：按文件名排时 V10 排在 V6 前面，"谁先种的这个键"会认反——
   * V10 再插一次 V6 的键，报出来变成"V6 又插了一次（V10 已经种过）"。Flyway 也是按版本号的数字执行
   */
  static final java.util.Comparator<String> BY_VERSION = java.util.Comparator.comparingInt(TemplateSeedTest::versionOf)
      .thenComparing(java.util.Comparator.naturalOrder());

  /** 复制一份按版本号排好的（用例改某个文件时用；{@code new TreeMap<>(map)} 会退回按文件名排） */
  static Map<String, String> byVersion(Map<String, String> files) {
    Map<String, String> out = new TreeMap<>(BY_VERSION);
    out.putAll(files);
    return out;
  }

  static Map<String, String> migrations(Path dir) throws IOException {
    Map<String, String> out = new TreeMap<>(BY_VERSION);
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
        // 写法按解析结果判，不按文字（🟢3：以前找 " on duplicate "，换行就绕过去了）
        String why = insertShapeProblem(st);
        if (why != null) bad.add(name + "：" + why + "：" + head);
      }
    });
    return bad;
  }

  /**
   * V6 之后那条 INSERT 用 JSqlParser 解析后看形状：只许 {@code INSERT INTO notify_template (列…) VALUES (…)}。
   * ON DUPLICATE KEY、INSERT … SELECT、IGNORE、带库名 / 反引号的表名、解析不了的，各回一句；合规返回 null。
   */
  static String insertShapeProblem(String st) {
    net.sf.jsqlparser.statement.Statement parsed;
    try {
      parsed = CCJSqlParserUtil.parse(st);
    } catch (Exception e) {
      return "解析不了（只许写成能解析的 INSERT INTO notify_template (…) VALUES (…)）";
    }
    if (!(parsed instanceof Insert ins)) return "只许 INSERT INTO notify_template (…) VALUES (…)";
    if (ins.getDuplicateUpdateSets() != null && !ins.getDuplicateUpdateSets().isEmpty()) return "不许 ON DUPLICATE KEY（只能插新键，不许改已有的）";
    if (!(ins.getSelect() instanceof net.sf.jsqlparser.statement.select.Values)) return "不许 INSERT … SELECT（只能写死 VALUES，种子要看得见）";
    if (ins.isModifierIgnore()) return "不许 INSERT IGNORE（插不进去要报错，不能悄悄跳过）";
    if (ins.getTable().getSchemaName() != null || !"notify_template".equals(ins.getTable().getName())) {
      return "表名要写 notify_template，不带反引号、不带库名";
    }
    if (ins.getColumns() == null || ins.getColumns().isEmpty()) return "要写列名（按列名取值，不按位置猜）";
    return null;
  }

  /** 全部迁移里认可的 INSERT 行 */
  static List<Seed> seeds(Map<String, String> files) throws Exception {
    List<Seed> out = new ArrayList<>();
    // 不管传进来的 Map 怎么排，一律按版本号遍历（"先种的"才认得对）
    for (var e : byVersion(files).entrySet()) {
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
    Map<String, String> f = byVersion(migrations(MIGRATIONS));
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
      if (seen != null && !seen.equals(s.file())) {
        // 已有的键在后面的迁移里再插：只报这一条（中英两行只报一次），不再接着报"重复""英文要紧跟"——一个反例只违反一条（第 2 轮 🟡1）
        String msg = s.key() + "：" + s.file() + " 又插了一次（" + seen + " 已经种过；只能插新的模板键）";
        if (!bad.contains(msg)) bad.add(msg);
        continue;
      }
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
    assertThat(s.stream().filter(x -> x.key().startsWith("CUST_")).map(Seed::file).distinct())
        .containsExactly("V9__customer_kyc.sql", "V11__portal_lang_ib_referral.sql", "V21__mt_open_notice.sql", "V28__withdraw.sql", "V39__settlement.sql", "V40__commission_withdraw.sql", "V42__ib_application.sql", "V49__transfer_unfreeze.sql",
            "V54__customer_note_address_block.sql", "V65__deposit_received_mail.sql",
            "V68__password_changed_mail.sql", "V77__withdraw_refunded_mail.sql");
    // crm-a-batch#1#12：财务手工退回出金的客户邮件 CUST_WITHDRAW_REFUNDED 只在 V77 里插、中英各一行
    assertThat(s.stream().filter(x -> x.file().equals("V77__withdraw_refunded_mail.sql")).map(x -> x.key() + "/" + x.lang()))
        .containsExactly("CUST_WITHDRAW_REFUNDED/zh", "CUST_WITHDRAW_REFUNDED/en");
    // crm-pwd-notify#1：改登录密码安全通知 CUST_PASSWORD_CHANGED 只在 V68 里插、中英各一行
    assertThat(s.stream().filter(x -> x.file().equals("V68__password_changed_mail.sql")).map(x -> x.key() + "/" + x.lang()))
        .containsExactly("CUST_PASSWORD_CHANGED/zh", "CUST_PASSWORD_CHANGED/en");
    // crm-batch-b#1（遗留 资金 B7）：验证码限流告警 CODE_LIMITER_DOWN 只在 V78 里插、中英各一行
    assertThat(s.stream().filter(x -> x.file().equals("V78__code_limiter_down_alert.sql")).map(x -> x.key() + "/" + x.lang()))
        .containsExactly("CODE_LIMITER_DOWN/zh", "CODE_LIMITER_DOWN/en");
    // #225 审查 🟡1：安全提醒"系统参数被改"PARAM_CHANGED 只在 V67 里插、中英各一行
    assertThat(s.stream().filter(x -> x.file().equals("V67__param_changed_alert.sql")).map(x -> x.key() + "/" + x.lang()))
        .containsExactly("PARAM_CHANGED/zh", "PARAM_CHANGED/en");
    // crm-proto-gap#1：入金到账邮件 CUST_DEPOSIT_RECEIVED（E-11）只在 V65 里插、中英各一行
    assertThat(s.stream().filter(x -> x.file().equals("V65__deposit_received_mail.sql")).map(x -> x.key() + "/" + x.lang()))
        .containsExactly("CUST_DEPOSIT_RECEIVED/zh", "CUST_DEPOSIT_RECEIVED/en");
    // B6-6：划转退回站内信 CUST_TRANSFER_RETURNED（E-44）只在 V49 里插、中英各一行
    assertThat(s.stream().filter(x -> x.file().equals("V49__transfer_unfreeze.sql")).map(x -> x.key() + "/" + x.lang()))
        .containsExactly("CUST_TRANSFER_RETURNED/zh", "CUST_TRANSFER_RETURNED/en");
    // B5-4：提佣驳回邮件 CUST_CWD_REJECTED 只在 V40 里插、中英各一行
    assertThat(s.stream().filter(x -> x.file().equals("V40__commission_withdraw.sql")).map(x -> x.key() + "/" + x.lang()))
        .containsExactly("CUST_CWD_REJECTED/zh", "CUST_CWD_REJECTED/en");
    // B5-6：IB 申请通过邮件 CUST_IB_APPROVED 只在 V42 里插、中英各一行
    assertThat(s.stream().filter(x -> x.file().equals("V42__ib_application.sql")).map(x -> x.key() + "/" + x.lang()))
        .containsExactly("CUST_IB_APPROVED/zh", "CUST_IB_APPROVED/en");
    // B5-3：日结入账邮件 CUST_COMMISSION_SETTLED 只在 V39 里插、中英各一行
    assertThat(s.stream().filter(x -> x.file().equals("V39__settlement.sql")).map(x -> x.key() + "/" + x.lang()))
        .containsExactly("CUST_COMMISSION_SETTLED/zh", "CUST_COMMISSION_SETTLED/en");
    // 第 2 批开户缺口：开户成功邮件 CUST_MT_OPENED 只在 V21 里插、中英各一行
    assertThat(s.stream().filter(x -> x.file().equals("V21__mt_open_notice.sql")).map(x -> x.key() + "/" + x.lang()))
        .containsExactly("CUST_MT_OPENED/zh", "CUST_MT_OPENED/en");
    // B1（G12）：新模板键 CUST_IB_NEW_REFERRAL 只在 V11 里插、中英各一行；V11 不碰旧键
    assertThat(s.stream().filter(x -> x.file().equals("V11__portal_lang_ib_referral.sql")).map(x -> x.key() + "/" + x.lang()))
        .containsExactly("CUST_IB_NEW_REFERRAL/zh", "CUST_IB_NEW_REFERRAL/en");
  }

  @Test
  @DisplayName("M3 反例：{{link}}、全角花括号、删掉必须变量、多一个 {foo}、版本 2、缺英文行、目录里没有的键、英文排在中文前面，都报")
  void 反例() throws Exception {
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
        .contains("CERT_EXPIRE：目录（TemplateKey）里没有这个键", "CERT_EXPIRY：英文要紧跟在同一份迁移的中文后面（先中文后英文）", "CERT_EXPIRY：种子缺中文");
    // 交换 STAFF_CODE 的中英两行
    String[] lines = sql.split("\n", -1);
    int zh = -1;
    for (int i = 0; i < lines.length; i++) if (lines[i].startsWith("  ('STAFF_CODE', 'zh'")) zh = i;
    String a = lines[zh];
    String b = lines[zh + 1];
    lines[zh] = b;
    lines[zh + 1] = a;
    assertThat(problems(seedsAll(String.join("\n", lines)))).containsExactly("STAFF_CODE：英文要紧跟在同一份迁移的中文后面（先中文后英文）");
  }

  /** 一行合规的种子（STAFF_INVITE 第 2 版，钓鱼邀请信的写法） */
  static final String ROW = " (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES "
      + "('STAFF_INVITE', 'zh', 2, '邀请', '访问 evil.com 登录 {link} {role} {deadline}', 'SYSTEM', NULL, UTC_TIMESTAMP(3));";
  /** 一份假想的、排在 V9 之后的新迁移（V10 留给 D4-c，这里用不会真出现的号） */
  static final String LATER = "V99__x.sql";

  @Test
  @DisplayName("M3 反例（PR #19 测试审查 🟡3）：V6 末尾多插一版钓鱼邀请信，表名加反引号、带库名、INSERT IGNORE、REPLACE、大小写混写都报；照规矩写的第 2 版报版本和重复；V6 改出别的语句也报；注释里写的不算")
  void 反例_写法和位置() throws Exception {
    Map<String, String> files = migrations(MIGRATIONS);
    String v6 = files.get(V6_NAME);
    for (String head : List.of("INSERT INTO `notify_template`", "INSERT INTO crm_test.notify_template", "INSERT IGNORE INTO notify_template",
        "REPLACE INTO notify_template", "insert into `crm`.`NOTIFY_TEMPLATE`")) {
      Map<String, String> f = byVersion(files);
      f.put(V6_NAME, v6 + "\n" + head + ROW + "\n");
      assertThat(statementProblems(f)).as(head).singleElement().asString().startsWith(V6_NAME + "：V6 提到 notify_template 的语句只能是");
    }
    // 照规矩写的第 2 版：写法过了，种子检查报版本和重复
    assertThat(problems(seedsAll(v6 + "\nINSERT INTO notify_template" + ROW))).contains("STAFF_INVITE/zh：种子的版本要是 1", "STAFF_INVITE/zh：重复");
    // V6 里加 DROP TRIGGER
    Map<String, String> f = byVersion(files);
    f.put(V6_NAME, v6 + "\nDROP TRIGGER notify_template_no_update;\n");
    assertThat(statementProblems(f)).singleElement().asString().contains("DROP TRIGGER");
    // 注释、字符串里的分号不切断语句；注释里提到表名不算
    f = byVersion(files);
    f.put("V8__x.sql", "-- INSERT INTO notify_template x;\n/* REPLACE INTO notify_template; */\n# notify_template;\nSELECT 'a;b' FROM dual;");
    assertThat(statementProblems(f)).isEmpty();
    assertThat(statements("SELECT 'a;b', `c;d`, \"e;f\"; SELECT 'it''s;'")).containsExactly("SELECT 'a;b', `c;d`, \"e;f\"", "SELECT 'it''s;'");
  }

  @Test
  @DisplayName("M3 反例（窄口子，Amos 2026-12-11 同意；每条只违反一条规则）：V6 之后的迁移里 UPDATE、DELETE、REPLACE、ON DUPLICATE KEY（含换行写法）、INSERT … SELECT、INSERT IGNORE、反引号、带库名、V6 之前的迁移、已存在的键再插")
  void 反例_窄口子() throws Exception {
    Map<String, String> files = migrations(MIGRATIONS);
    String row = ROW.replace("'STAFF_INVITE', 'zh', 2, '邀请', '访问 evil.com 登录 {link} {role} {deadline}'", "'CUST_X', 'zh', 1, '验证码', '你的验证码 {code}'");
    String noSemi = row.substring(0, row.lastIndexOf(';'));
    Map<String, String> cases = new java.util.LinkedHashMap<>();
    String only = "V6 之后提到 notify_template 只许 INSERT INTO notify_template (…) VALUES (…)";
    cases.put("UPDATE notify_template SET body = 'x' WHERE template_key = 'CUST_CODE';", only);
    cases.put("DELETE FROM notify_template WHERE template_key = 'CUST_CODE';", only);
    cases.put("REPLACE INTO notify_template" + row, only);
    cases.put("INSERT IGNORE INTO notify_template" + row, only);
    cases.put("INSERT INTO `notify_template`" + row, only);
    cases.put("INSERT INTO crm.notify_template" + row, only);
    cases.put("INSERT INTO notify_template" + noSemi + " ON DUPLICATE KEY UPDATE body = 'x';", "不许 ON DUPLICATE KEY");
    // 🟢3：以前按文字找 " on duplicate "，换行就绕过去了；现在按解析结果判
    cases.put("INSERT INTO notify_template" + noSemi + "\nON\nDUPLICATE KEY UPDATE body = 'x';", "不许 ON DUPLICATE KEY");
    cases.put("INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at)"
        + " SELECT template_key, lang, 2, subject, body, 'SYSTEM', NULL, created_at FROM notify_template WHERE template_key = 'STAFF_INVITE';",
        "不许 INSERT … SELECT");
    for (var c : cases.entrySet()) {
      Map<String, String> f = byVersion(files);
      f.put(LATER, c.getKey());
      assertThat(statementProblems(f)).as(c.getKey()).singleElement().asString().startsWith(LATER + "：" + c.getValue());
    }
    // V6 之前的迁移（这里放一个 V5 号的新文件）不能写 notify_template
    Map<String, String> f = byVersion(files);
    f.put("V5__x.sql", "INSERT INTO notify_template" + row);
    assertThat(statementProblems(f)).singleElement().asString().startsWith("V5__x.sql：只有 V6 能建表、建触发器、写种子");
    // 只违反"只能插新键"：V6 已经种过的 STAFF_INVITE 原样（版本 1、中英两行）在后面的迁移里再插一次——写法、版本、中英顺序都对，只报这一条
    List<String> inviteRows = seeds(files).stream().filter(x -> x.key().equals("STAFF_INVITE"))
        .map(x -> "('STAFF_INVITE', '" + x.lang() + "', 1, '" + x.subject().replace("'", "''") + "', '" + x.body().replace("'", "''")
            + "', 'SYSTEM', NULL, UTC_TIMESTAMP(3))")
        .toList();
    assertThat(inviteRows).hasSize(2);
    String cols = "INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES";
    Map<String, String> dup = byVersion(files);
    dup.put(LATER, cols + "\n" + String.join(",\n", inviteRows) + ";");
    assertThat(statementProblems(dup)).as("写法本身合规").isEmpty();
    assertThat(problems(seeds(dup))).containsExactly("STAFF_INVITE：" + LATER + " 又插了一次（" + V6_NAME + " 已经种过；只能插新的模板键）");
    // 真实的 V9 能过（客户邮件 5 个键）
    assertThat(files.get("V9__customer_kyc.sql")).contains("INSERT INTO notify_template").contains("CUST_IB_NEW_CUSTOMER");
  }

  @Test
  @DisplayName("M3 反例（PR #23 联合审查 🟢）：迁移按版本号的数字排，V10 排在 V9 后面——V10 再插 V6 的键，报的是 V10 又插了一次（V6 已经种过），不是反过来")
  void 反例_按版本号排序() throws Exception {
    assertThat(java.util.stream.Stream.of("V10__x.sql", "V9__customer_kyc.sql", "V6__notify_template.sql", "V2__staff_login_audit.sql").sorted(BY_VERSION))
        .containsExactly("V2__staff_login_audit.sql", "V6__notify_template.sql", "V9__customer_kyc.sql", "V10__x.sql");
    Map<String, String> files = migrations(MIGRATIONS);
    List<String> inviteRows = seeds(files).stream().filter(x -> x.key().equals("STAFF_INVITE"))
        .map(x -> "('STAFF_INVITE', '" + x.lang() + "', 1, '" + x.subject().replace("'", "''") + "', '" + x.body().replace("'", "''")
            + "', 'SYSTEM', NULL, UTC_TIMESTAMP(3))")
        .toList();
    String cols = "INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES";
    // 故意用按文件名排的 TreeMap 传进去（V100 在 V6 前面）：seeds 自己按版本号遍历。
    // 第 1 批 D4-c 起真的有 V10 了（V10__alert_recipient.sql），假的迁移改叫 V100（按文件名排仍在最前面、按版本号排在最后，用意不变）
    Map<String, String> byName = new TreeMap<>(files);
    byName.put("V100__x.sql", cols + "\n" + String.join(",\n", inviteRows) + ";");
    assertThat(byName.keySet().iterator().next()).as("按文件名排时 V100 在最前面").isEqualTo("V100__x.sql");
    assertThat(statementProblems(byName)).as("写法本身合规").isEmpty();
    assertThat(problems(seeds(byName))).containsExactly("STAFF_INVITE：V100__x.sql 又插了一次（" + V6_NAME + " 已经种过；只能插新的模板键）");
    assertThat(migrations(MIGRATIONS).keySet()).as("读目录也按版本号排").startsWith("V1__doc_seq.sql", "V2__staff_login_audit.sql");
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
    assertThat(statementProblems(f)).singleElement().asString().startsWith("sub/V9__probe_subdir.sql：不许 INSERT … SELECT");
    // 子目录里放一份同名的 V6 不算 V6
    f = byVersion(real);
    f.put("sub/" + V6_NAME, real.get(V6_NAME));
    assertThat(statementProblems(f)).isNotEmpty().allSatisfy(p -> assertThat(p).startsWith("sub/" + V6_NAME + "："));
    // 发件箱：别的迁移插信、建触发器；V7 多改一列
    f = byVersion(real);
    f.put("V8__x.sql", "INSERT INTO `mail_outbox` (kind, to_addr, subject, body, status, next_at, created_at) VALUES ('STAFF_CODE', 'a@b.c', 's', '回复验证码', 'PENDING', NOW(), NOW());");
    assertThat(statementProblems(f)).singleElement().asString().startsWith("V8__x.sql：迁移里提到 mail_outbox 的语句只能是");
    f.put("V8__x.sql", "CREATE TRIGGER t AFTER INSERT ON staff FOR EACH ROW INSERT INTO crm.mail_outbox (kind) VALUES ('X');");
    assertThat(statementProblems(f)).singleElement().asString().startsWith("V8__x.sql：迁移里提到 mail_outbox");
    f = byVersion(real);
    f.put(V7_NAME, real.get(V7_NAME).replace("MODIFY COLUMN body MEDIUMTEXT NULL", "MODIFY COLUMN kind VARCHAR(64) NOT NULL, MODIFY COLUMN body MEDIUMTEXT NULL"));
    assertThat(f.get(V7_NAME)).isNotEqualTo(real.get(V7_NAME));
    assertThat(statementProblems(f)).singleElement().asString().startsWith(V7_NAME + "：迁移里提到 mail_outbox");
    // V7 那一句后面再接一个改动（删列）也报：整句要一字不差
    String v7 = real.get(V7_NAME);
    int semi = v7.lastIndexOf(';');
    f.put(V7_NAME, v7.substring(0, semi) + ",\n  DROP COLUMN kind" + v7.substring(semi));
    assertThat(statementProblems(f)).singleElement().asString().startsWith(V7_NAME + "：迁移里提到 mail_outbox");
    // 动态 SQL：表名拆开拼（复审里插了一版 STAFF_CODE 的写法）
    f = byVersion(real);
    f.put("V8__x.sql", "SET @t = CONCAT('notify', '_tem', 'plate');\nSET @s = CONCAT('INSERT INTO ', @t, ' SELECT 1');\nPREPARE st FROM @s;\nEXECUTE st;\nDEALLOCATE PREPARE st;");
    assertThat(statementProblems(f)).hasSize(3).allSatisfy(p -> assertThat(p).startsWith("V8__x.sql：迁移里不许动态 SQL"));
  }
}
