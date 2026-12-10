package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 加锁的 SQL 一律写明锁哪张表、按全局锁顺序加锁（项目地图第 24 条：在职超管集合 → 角色行 → 员工行 → 会话 / 邀请行）。
 * 锁顺序问题同类第 2 次（第 1 次 PR #12 测试审查 🟡1 两个超管互相禁用；第 2 次 PR #12 运维安全审查 🟡2：
 * 锁员工时 JOIN 角色、裸写 FOR UPDATE，顺带锁了角色行），按 C165 ③ 改成机器检查。规则：
 * <ol>
 *   <li>加锁读必须是 {@code FOR UPDATE OF 别名} / {@code FOR SHARE OF 别名}；裸写、{@code LOCK IN SHARE MODE} 都不许；</li>
 *   <li>{@code OF} 后面多张表、多表 {@code UPDATE … JOIN} / {@code UPDATE a, b}、多表 {@code DELETE}、{@code INSERT / REPLACE … SELECT}、
 *       带子查询的 {@code UPDATE / DELETE}（都会给别的表的行加锁）只许出现在下面的白名单里，白名单每一条写明锁顺序；</li>
 *   <li>看不出锁什么的写法也不许：查询语句里 {@code FOR} 后面接变量、{@code %s}（{@code .formatted} / {@code String.format}）、方法调用；</li>
 *   <li>锁审批单（{@code FROM approval a … FOR UPDATE / SHARE OF a}）的加锁读：要么只按主键锁一行（{@code WHERE a.id = ?}），要么一次锁多行时
 *       {@code ORDER BY a.id}（从小到大，紧挨着 FOR）。凡是一次锁多张审批单的路径都按单号排，和批量领取同一顺序
 *       （锁顺序不一致第 3 次：PR #17 测试审查 🟡1，编辑角色按员工号逐个锁单、和批量领取死锁，按 C165 ③ 加这条）。
 *       Java 里逐张锁的（批量领取先把单号排序再逐张 {@code lockForUpdate}）这里看不到，靠 {@code ApprovalConcurrencyTest} 守。</li>
 * </ol>
 * 怎么认 SQL（PR #13 测试审查 🟡1，旧检查 8 种写法漏 7 种）：按字符扫源码，认得字符串、字符、文本块，注释只在代码里去掉
 * （字符串里的 {@code //}、{@code /*} 不当注释）；相邻的字符串字面量和同一个文件里的 {@code static final String} 常量用 {@code +} 拼起来再匹配，
 * 拼接中间的变量记成"?"。拼接里用了别的文件的常量、或运行时才拼出来的 SQL 认不出来（只能靠审查）。
 *
 * <p>检查不到的（提示，不是防线；PR #13 运维安全审查 🟢3，靠代码审查）：{@code StringBuilder.append} / {@code String.join} 拼出来的 SQL；
 * 源码里的 Unicode 转义（{@code \u0020FOR}）；子查询里的加锁（{@code (SELECT … FOR UPDATE)} 只要外层写了 OF 就看不出）；
 * CTE 开头的写语句（{@code WITH … UPDATE}）；别的文件里的常量；ORM / 注解（{@code @Lock}、{@code @Query}）加的锁。
 */
class LockingReadTest {
  /**
   * 白名单：会锁到别的表的多表写语句 / 多表加锁读（整条 SQL → 锁顺序说明）。按整条规范化后的 SQL（空白合成一个空格、去首尾）精确匹配，
   * 不按片段：片段匹配时在白名单那条后面再 JOIN 一张表也不报（PR #13 运维安全审查 🟢2）。新加一条要写清楚它先锁哪张表、和全局锁顺序一致。
   */
  static final Map<String, String> ALLOWED = Map.of(
      "UPDATE staff_invite i JOIN staff s ON s.id = i.staff_id SET i.revoked_at = ? WHERE s.role_id = ? AND s.status = 'INVITED' AND i.used_at IS NULL"
          + " AND i.revoked_at IS NULL",
      "首位超管 admin-init（StaffService.bootstrap）：先按 role_id 索引给\"已邀请超管\"的员工行加共享锁，再改他们的邀请行（员工行 → 邀请行，和全局顺序一致；只在没有在职超管时执行）",
      "INSERT INTO admin_session (token_hash, staff_id, created_at, expires_at, last_active_at, ip, perm_version) SELECT ?, id, ?, ?, ?, ?, perm_version"
          + " FROM staff WHERE id = ?",
      "登录建会话（AdminAuthService.startSession）：前面已 byIdForUpdate 锁住这个员工行，INSERT…SELECT 再给它加共享锁、插会话行（员工行 → 会话行，和全局顺序一致）",
      "UPDATE staff SET status = 'ACTIVE', failed_count = 0, locked_until = NULL WHERE id = ? AND status = 'DISABLED' AND EXISTS (SELECT 1 FROM staff_invite i"
          + " WHERE i.staff_id = staff.id AND i.used_at IS NOT NULL)",
      "恢复员工（StaffService.restore → StaffAuthRepo.restore）：前面 lockTarget 已锁住超管集合（目标是超管时）、角色行、员工行，子查询再给他的邀请行加共享锁（员工行 → 邀请行，和全局顺序一致）");

  private static final Pattern BARE_LOCK = Pattern.compile("\\bFOR\\s+(UPDATE|SHARE)\\b(?!\\s+OF\\s+\\w)|\\bLOCK\\s+IN\\s+SHARE\\s+MODE\\b");
  private static final Pattern MULTI_OF = Pattern.compile("\\bFOR\\s+(UPDATE|SHARE)\\s+OF\\s+\\w+\\s*,");
  private static final Pattern UNSURE_LOCK = Pattern.compile("\\bFOR\\s*(\\?|%|\\{)|\\bFOR\\s*$|\\bLOCK\\s+IN\\s*$");
  /** 规则 4：锁审批单的加锁读（大写后匹配）：第 1 组 = FROM approval 后面的别名（没写别名时是下一个关键字），第 3 组 = OF 后面的别名 */
  private static final Pattern APPROVAL_LOCK = Pattern.compile("\\bFROM\\s+APPROVAL\\s+(?:AS\\s+)?(\\w+)\\b.*\\bFOR\\s+(UPDATE|SHARE)\\s+OF\\s+(\\w+)");
  private static final Set<String> NOT_ALIAS = Set.of("WHERE", "FOR", "JOIN", "ORDER", "LIMIT", "STRAIGHT_JOIN", "INNER", "LEFT", "FORCE", "USE");

  /** 锁审批单的这条加锁读是不是"只按主键锁一行"或者"ORDER BY 单号从小到大"；不是锁审批单的返回 null */
  static String approvalLockProblem(String u) {
    java.util.regex.Matcher m = APPROVAL_LOCK.matcher(u);
    if (!m.find()) return null;
    String alias = NOT_ALIAS.contains(m.group(1)) ? "APPROVAL" : m.group(1);
    if (!alias.equals(m.group(3))) return null;
    String a = Pattern.quote(alias);
    if (u.matches("(?s).*\\bWHERE\\s+(" + a + "\\.)?ID\\s*=\\s*\\?\\s+FOR\\s+(UPDATE|SHARE)\\s+OF\\s+" + a + "\\s*$")) return null;
    if (u.matches("(?s).*\\bORDER\\s+BY\\s+(" + a + "\\.)?ID(\\s+ASC)?\\s+FOR\\s+(UPDATE|SHARE)\\s+OF\\s+" + a + "\\s*$")) return null;
    return "一次锁多张审批单要 ORDER BY " + alias.toLowerCase() + ".id（从小到大、紧挨着 FOR；或者只按主键锁一行）";
  }

  private static final Pattern MULTI_WRITE = Pattern.compile(
      "^\\(?\\s*(UPDATE\\b.*\\bJOIN\\b|UPDATE\\s+\\w+(\\s+(AS\\s+)?\\w+)?\\s*,|DELETE\\b.*\\bJOIN\\b|DELETE\\s+\\w+(\\s*,\\s*\\w+)*\\s+FROM\\b|DELETE\\s+FROM\\s+\\w+(\\s+\\w+)?\\s*,"
          + "|DELETE\\s+FROM\\s+\\w+\\b.*\\bUSING\\b|(INSERT|REPLACE)\\b.*\\bSELECT\\b|(UPDATE|DELETE)\\b.*\\(\\s*SELECT\\b)");

  // ------------------------------------------------------------------ 按字符扫源码

  /** 一个词法单元：字符串（含文本块）、标识符、加号、其他字符 */
  record Tok(char kind, String text, int line) {}

  /** 拼起来的一段 SQL（相邻字面量和同文件常量用 + 连起来；中间的变量记成 ?） */
  record Sql(String text, int line) {}

  static List<Tok> tokens(String src) {
    List<Tok> out = new ArrayList<>();
    int i = 0;
    int line = 1;
    int n = src.length();
    while (i < n) {
      char c = src.charAt(i);
      if (c == '\n') {
        line++;
        i++;
      } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
        while (i < n && src.charAt(i) != '\n') i++;
      } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
        int end = src.indexOf("*/", i + 2);
        end = end < 0 ? n : end + 2;
        for (int k = i; k < end; k++) if (src.charAt(k) == '\n') line++;
        i = end;
      } else if (src.startsWith("\"\"\"", i)) {
        int start = line;
        int end = src.indexOf("\"\"\"", i + 3);
        while (end > 0 && src.charAt(end - 1) == '\\') end = src.indexOf("\"\"\"", end + 1);
        end = end < 0 ? n : end;
        String body = src.substring(i + 3, end);
        for (int k = 0; k < body.length(); k++) if (body.charAt(k) == '\n') line++;
        out.add(new Tok('S', body, start));
        i = Math.min(n, end + 3);
      } else if (c == '"' || c == '\'') {
        StringBuilder b = new StringBuilder();
        int k = i + 1;
        while (k < n && src.charAt(k) != c && src.charAt(k) != '\n') {
          if (src.charAt(k) == '\\' && k + 1 < n) {
            char e = src.charAt(k + 1);
            b.append(e == 'n' || e == 't' ? ' ' : e);
            k += 2;
          } else {
            b.append(src.charAt(k++));
          }
        }
        if (c == '"') out.add(new Tok('S', b.toString(), line));
        else out.add(new Tok('O', "'", line));
        i = k + 1;
      } else if (Character.isJavaIdentifierStart(c)) {
        int k = i;
        while (k < n && Character.isJavaIdentifierPart(src.charAt(k))) k++;
        out.add(new Tok('I', src.substring(i, k), line));
        i = k;
      } else if (Character.isWhitespace(c)) {
        i++;
      } else {
        out.add(new Tok(c == '+' ? '+' : 'O', String.valueOf(c), line));
        i++;
      }
    }
    return out;
  }

  /** 同一个文件里的 {@code final String 名字 = 字面量 + …;}（常量里再引用常量也展开） */
  static Map<String, String> constants(List<Tok> t) {
    Map<String, List<Tok>> raw = new LinkedHashMap<>();
    for (int i = 0; i + 3 < t.size(); i++) {
      if (t.get(i).text().equals("String") && t.get(i + 1).kind() == 'I' && t.get(i + 2).text().equals("=") && i > 0 && t.get(i - 1).text().equals("final")) {
        List<Tok> expr = new ArrayList<>();
        for (int k = i + 3; k < t.size() && !t.get(k).text().equals(";"); k++) expr.add(t.get(k));
        raw.put(t.get(i + 1).text(), expr);
      }
    }
    Map<String, String> out = new HashMap<>();
    for (int round = 0; round < 5; round++) {
      for (Map.Entry<String, List<Tok>> e : raw.entrySet()) {
        StringBuilder b = new StringBuilder();
        boolean ok = true;
        for (Tok k : e.getValue()) {
          if (k.kind() == 'S') b.append(k.text());
          else if (k.kind() == 'I' && out.containsKey(k.text())) b.append(out.get(k.text()));
          else if (k.kind() != '+') ok = false;
        }
        if (ok) out.put(e.getKey(), b.toString());
      }
    }
    return out;
  }

  /** 把字面量、常量按 + 拼成一段段 SQL；中间的变量记成 ?，遇到方法调用（标识符后面跟括号）就断开 */
  static List<Sql> sqls(String src) {
    List<Tok> t = tokens(src);
    Map<String, String> consts = constants(t);
    List<Sql> out = new ArrayList<>();
    int i = 0;
    while (i < t.size()) {
      if (!isPart(t, i, consts)) {
        i++;
        continue;
      }
      StringBuilder b = new StringBuilder();
      int line = t.get(i).line();
      int k = i;
      while (true) {
        Tok x = t.get(k);
        b.append(x.kind() == 'S' ? x.text() : consts.getOrDefault(x.text(), " ? "));
        if (k + 2 < t.size() && t.get(k + 1).kind() == '+' && (t.get(k + 2).kind() == 'S' || t.get(k + 2).kind() == 'I')) {
          if (t.get(k + 2).kind() == 'I' && k + 3 < t.size() && t.get(k + 3).text().equals("(")) {
            b.append(" ? ");
            k += 2;
            break;
          }
          k += 2;
        } else {
          break;
        }
      }
      out.add(new Sql(b.toString(), line));
      i = k + 1;
    }
    return out;
  }

  private static boolean isPart(List<Tok> t, int i, Map<String, String> consts) {
    Tok x = t.get(i);
    return x.kind() == 'S' || (x.kind() == 'I' && consts.containsKey(x.text()) && !(i + 1 < t.size() && t.get(i + 1).text().equals("=")));
  }

  /** 一个文件里违反规则的地方："第几行：原因：SQL"；usedAllow 收集用到的白名单条目 */
  static List<String> violations(String src, Set<String> usedAllow) {
    List<String> out = new ArrayList<>();
    for (Sql s : sqls(src)) {
      String q = s.text().replaceAll("\\s+", " ").strip();
      String u = q.toUpperCase();
      String allow = ALLOWED.containsKey(q) ? q : null;
      String approvalProblem = approvalLockProblem(u);
      if (BARE_LOCK.matcher(u).find()) out.add(s.line() + " 行：加锁读没写 OF 哪张表：" + q);
      else if (approvalProblem != null) out.add(s.line() + " 行：" + approvalProblem + "：" + q);
      else if (u.matches("^\\(?\\s*(SELECT|WITH)\\b.*") && UNSURE_LOCK.matcher(u).find()) out.add(s.line() + " 行：FOR 后面是拼出来的，看不出锁什么：" + q);
      else if (MULTI_OF.matcher(u).find() || MULTI_WRITE.matcher(u).find()) {
        if (allow == null) out.add(s.line() + " 行：会锁到多张表，要列进白名单并写明锁顺序：" + q);
        else usedAllow.add(allow);
      }
    }
    return out;
  }

  @Test
  @DisplayName("crm-app、mt-gateway 的业务代码里，加锁读都写明 OF 哪张表；会锁多张表的写语句都在白名单里、写明了锁顺序（锁顺序同类第 2 次，C165 ③）")
  void 加锁读都写明锁哪张表() throws IOException {
    List<String> bad = new ArrayList<>();
    Set<String> used = new HashSet<>();
    int locks = 0;
    for (Path root : List.of(Path.of("src/main/java"), Path.of("../mt-gateway/src/main/java"))) {
      if (!Files.isDirectory(root)) continue;
      try (Stream<Path> files = Files.walk(root)) {
        for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
          String src = Files.readString(f);
          for (String b : violations(src, used)) bad.add(f + " 第 " + b);
          locks += (int) sqls(src).stream().filter(s -> s.text().toUpperCase().matches("(?s).*\\bFOR\\s+(UPDATE|SHARE)\\s+OF\\s+\\w.*")).count();
        }
      }
    }
    assertThat(locks).as("至少扫到了现有的加锁读（路径没写错）").isGreaterThanOrEqualTo(4);
    assertThat(bad).as("改成 FOR UPDATE OF 别名，只锁要锁的那张表；多表写语句列进 ALLOWED 并写明锁顺序").isEmpty();
    assertThat(ALLOWED.keySet()).as("白名单里没有用不到的条目（代码改了就删掉）").isEqualTo(used);
    assertThat(ALLOWED.values()).as("白名单每一条都写明锁顺序").allMatch(v -> v.contains("→"));
  }

  private static List<String> bad(String src) {
    return violations(src, new HashSet<>());
  }

  @Test
  @DisplayName("反例：裸写（JOIN 和单表都算）、FOR SHARE、LOCK IN SHARE MODE 都报；写了 OF、写在注释里的不报")
  void 反例_基本() {
    assertThat(bad("jdbc.query(\"SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ? FOR UPDATE\", m, id);")).hasSize(1);
    assertThat(bad("String q = \"SELECT id FROM staff for share\";")).hasSize(1);
    assertThat(bad("String q = \"SELECT id FROM staff LOCK IN SHARE MODE\";")).hasSize(1);
    assertThat(bad("String q = \"SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id FOR UPDATE OF s\";")).isEmpty();
    assertThat(bad("String q = \"SELECT r.id FROM role r FOR SHARE OF r\";")).isEmpty();
    assertThat(bad("// 以前这里是 \"FOR UPDATE\"\n/* \"FOR UPDATE\" */ int x = 1;")).isEmpty();
    assertThat(bad("/**\n * 两行注释\n */\nString q = \"SELECT id FROM role FOR UPDATE\";")).as("行号按源码算").singleElement().asString().startsWith("4 行：");
    assertThat(bad("char c = '\"'; String q = \"SELECT id FROM role FOR UPDATE\";")).as("字符字面量里的引号不打乱字符串").hasSize(1);
    assertThat(bad("String q = \"\"\"\n    SELECT id FROM role\n    FOR UPDATE\n    \"\"\";")).as("文本块").hasSize(1);
  }

  @Test
  @DisplayName("反例（PR #13 测试审查 🟡1 的 7 种绕过）：①拆行拼接 ②字符串里有 // ③前面字符串里有 /* ④OF 多张表 ⑤.formatted ⑥多表 UPDATE/DELETE…JOIN、INSERT…SELECT ⑧常量拼接，都报")
  void 反例_绕过() {
    // ① 字面量拆开拼
    assertThat(bad("jdbc.query(\"SELECT id FROM role WHERE id = ? FOR \"\n    + \"UPDATE\", m, id);")).hasSize(1);
    assertThat(bad("jdbc.query(\"SELECT id FROM role WHERE id = \" + id + \" FOR UPD\" + \"ATE\", m);")).as("中间夹变量").hasSize(1);
    // ② 字符串里有 " //"：不当行注释
    assertThat(bad("jdbc.query(\"SELECT id FROM t WHERE url = 'http: //x' FOR UPDATE\", m);")).hasSize(1);
    // ③ 前面的字符串里有 /*（真仓库 AdminWebConfig 就有 "/api/admin/**"），后面某处又有 */
    assertThat(bad("String p = \"/api/admin/**\";\nString q = \"SELECT id FROM role FOR UPDATE\";\nString z = \"*/\";")).hasSize(1);
    // ④ OF 后面多张表
    assertThat(bad("String q = \"SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id FOR UPDATE OF s, r\";")).singleElement().asString().contains("白名单");
    // ⑤ .formatted / String.format 拼出锁模式
    assertThat(bad("String q = \"SELECT id FROM role FOR %s\".formatted(\"UPDATE\");")).hasSize(1);
    assertThat(bad("String q = String.format(\"SELECT id FROM role FOR %s\", mode);")).hasSize(1);
    assertThat(bad("String q = \"SELECT id FROM role FOR \" + mode;")).as("FOR 后面接变量").hasSize(1);
    assertThat(bad("String q = \"SELECT id FROM role FOR \" + mode();")).as("FOR 后面接方法调用").hasSize(1);
    // ⑥ 多表写语句（takePermChanged 原来的写法）、DELETE … JOIN、INSERT … SELECT、带子查询的 UPDATE
    assertThat(bad("jdbc.update(\"UPDATE admin_session a JOIN staff s ON s.id = a.staff_id SET a.perm_version = s.perm_version WHERE a.token_hash = ?\", h);")).hasSize(1);
    assertThat(bad("jdbc.update(\"UPDATE admin_session a, staff s SET a.perm_version = s.perm_version WHERE s.id = a.staff_id\");")).hasSize(1);
    assertThat(bad("jdbc.update(\"DELETE a FROM admin_session a JOIN staff s ON s.id = a.staff_id WHERE s.status = 'DISABLED'\");")).hasSize(1);
    assertThat(bad("jdbc.update(\"INSERT INTO audit_log (actor) SELECT name FROM staff WHERE id = ?\", id);")).hasSize(1);
    assertThat(bad("jdbc.update(\"UPDATE staff SET perm_version = perm_version + 1 WHERE role_id IN (SELECT id FROM role WHERE status = 'DISABLED')\");")).hasSize(1);
    // ⑧ 同文件常量拼接
    assertThat(bad("static final String LOCK = \" FOR \" + \"UPDATE\";\nList<Long> l = jdbc.queryForList(\"SELECT id FROM role\" + LOCK, Long.class);")).isNotEmpty();
    assertThat(bad("static final String F = \"FOR \";\nstatic final String U = \"UPDATE\";\nString q = \"SELECT id FROM role \" + F + U;")).hasSize(1);
    // 单表写语句、白名单里的多表写语句不报
    assertThat(bad("jdbc.update(\"UPDATE admin_session SET perm_version = ? WHERE token_hash = ?\", v, h);")).isEmpty();
    assertThat(bad("jdbc.update(\"UPDATE staff_invite i JOIN staff s ON s.id = i.staff_id SET i.revoked_at = ? WHERE s.role_id = ? AND s.status = 'INVITED'\"\n"
        + "  + \" AND i.used_at IS NULL AND i.revoked_at IS NULL\", now, id);")).as("和白名单整条一样（拆行拼接也算）").isEmpty();
    // PR #13 运维安全审查 🟢2：白名单按整条精确匹配——白名单那条后面再 JOIN 一张表、或只是它的一段，都要报
    assertThat(bad("jdbc.update(\"INSERT INTO admin_session (token_hash, staff_id, created_at, expires_at, last_active_at, ip, perm_version)"
        + " SELECT ?, id, ?, ?, ?, ?, perm_version FROM staff WHERE id = ? JOIN role r ON r.id = staff.role_id\", h, id);")).as("白名单那条后面多 JOIN").hasSize(1);
    assertThat(bad("jdbc.update(\"UPDATE staff_invite i JOIN staff s ON s.id = i.staff_id SET i.revoked_at = ? WHERE s.role_id = ?\", now, id);"))
        .as("只是白名单那条的前一段").hasSize(1);
    // 不是 SQL 的字符串不误报
    assertThat(bad("log.info(\"已给运行账号按表授权：普通表 SELECT、INSERT、UPDATE、DELETE\");")).isEmpty();
  }

  @Test
  @DisplayName("规则 4（锁顺序不一致第 3 次，PR #17 测试审查 🟡1）：锁审批单的多行加锁读没有 ORDER BY a.id、按别的列排、倒着排都报；按主键锁一行、ORDER BY a.id 的不报；锁别的表的不管")
  void 反例_审批单多行加锁要按单号排() {
    String cols = "static final String COLS = \"a.id, a.status\";\n";
    assertThat(bad(cols + "jdbc.query(\"SELECT \" + COLS + \" FROM approval a WHERE a.claimed_by IN (\" + marks + \") AND a.status = 'CLAIMED' FOR UPDATE OF a\", m);"))
        .as("没有 ORDER BY（编辑角色以前的写法去掉排序）").singleElement().asString().contains("ORDER BY a.id");
    assertThat(bad("jdbc.query(\"SELECT a.id FROM approval a WHERE a.claimed_by = ? AND a.status = 'CLAIMED' ORDER BY a.claimed_at FOR UPDATE OF a\", m, id);"))
        .as("按别的列排").hasSize(1);
    assertThat(bad("jdbc.query(\"SELECT a.id FROM approval a WHERE a.claimed_by = ? ORDER BY a.id DESC FOR UPDATE OF a\", m, id);")).as("倒着排").hasSize(1);
    assertThat(bad("jdbc.query(\"SELECT a.id FROM approval a WHERE a.id IN (?, ?) FOR SHARE OF a\", m, x, y);")).as("FOR SHARE 也算").hasSize(1);
    assertThat(bad("jdbc.query(\"SELECT id FROM approval WHERE status = 'CLAIMED' FOR UPDATE OF approval\", m);")).as("没写别名").hasSize(1);
    assertThat(bad("jdbc.query(\"SELECT a.id FROM approval a WHERE a.id = ? AND a.status = 'CLAIMED' FOR UPDATE OF a\", m, id);"))
        .as("主键后面再加条件也按多行算（写法不是只按主键）").hasSize(1);
    // 不报
    assertThat(bad(cols + "jdbc.query(\"SELECT \" + COLS + \" FROM approval a WHERE a.id = ? FOR UPDATE OF a\", m, id);")).as("只按主键锁一行").isEmpty();
    assertThat(bad(cols + "jdbc.query(\"SELECT \" + COLS + \" FROM approval a WHERE a.claimed_by IN (\" + marks + \") AND a.status = 'CLAIMED' ORDER BY a.id\"\n"
        + "    + \" FOR UPDATE OF a\", m);")).as("ORDER BY a.id（拆行拼接）").isEmpty();
    assertThat(bad("jdbc.query(\"SELECT a.id FROM approval a WHERE a.claimed_by = ? ORDER BY a.id ASC FOR UPDATE OF a\", m, id);")).isEmpty();
    assertThat(bad("jdbc.query(\"SELECT s.id FROM approval_suspend s WHERE s.approval_id = ? ORDER BY s.id FOR UPDATE OF s\", m, id);")).as("挂起原因表不归这条管").isEmpty();
    assertThat(bad("jdbc.query(\"SELECT s.id FROM staff s WHERE s.role_id = ? FOR UPDATE OF s\", m, id);")).as("别的表不归这条管").isEmpty();
  }
}
