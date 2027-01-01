package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.update.Update;
import net.sf.jsqlparser.statement.update.UpdateSet;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.Handle;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.SpringAsmInfo;

/**
 * 邮箱全系统唯一（Amos 2026-12-18）的机器检查，两条规则合起来管"任何写 {@code staff.email / staff.email_lc / customer.email / customer.email_lc} 的地方都先拿邮箱锁"：
 * <ol>
 *   <li><b>SQL 规则</b>（PR #61 审查后加）：读生产代码的字节码，每个方法里的字符串常量用 JSqlParser 解析，
 *       凡是对 {@code staff} / {@code customer} 表的 INSERT / REPLACE（写了 email、email_lc 列，或没写列名）、UPDATE（SET 里有 email、email_lc 列）的，
 *       这个方法要在这条 SQL 之前调 {@code EmailOwners.claim}；SQL 在 lambda 里的，lambda 里先调、或创建这个 lambda 的方法在创建之前调都算。
 *       例外只有 {@link #REPO_WRITES} 里登记的仓库方法（它们只管写，调用方负责拿锁），由第 2 条管它们的调用方。解析不成、又像在写这两张表邮箱列的，按写算。</li>
 *   <li><b>调用规则</b>：生产代码里每个调 {@link #REPO_WRITES} 或 {@code Customers.create} 的方法，都要在同一个方法里、调之前先调 {@code EmailOwners.claim}。</li>
 * </ol>
 * 以后加"后台改客户邮箱""员工改邮箱"之类的入口，不管是直接写 SQL 还是新加仓库方法（新仓库方法没登记就被第 1 条拦），忘了调 claim 都 CI 红。
 * <p><b>看不到的</b>（靠审查）：表名、列名在运行时拼出来（{@code "UPDATE " + table}）、从配置读、用 {@code SimpleJdbcInsert.withTableName}、JPA 之类不写 SQL 的写法；
 * 先后顺序按字节码里指令的先后判，不做控制流分析（{@code if (x) claim(…)} 也算调过）；匿名类里的 SQL 只看匿名类自己的方法；
 * "claim 是事务里第一条读表的语句"字节码看不出，靠审查和 EmailUniqueTest 的闸门用例。
 */
class EmailClaimRuleTest {
  static final String CLAIM_OWNER = "app/crm/common/email/EmailOwners";

  /** 只负责写邮箱列的仓库方法（类全名#方法名）：自己不拿锁，调用方必须先 claim（调用规则管） */
  static final Set<String> REPO_WRITES = Set.of(
      "app.crm.customer.internal.CustomerRepo#create",
      "app.crm.admin.auth.StaffAuthRepo#insertStaff",
      "app.crm.admin.auth.StaffAuthRepo#releaseVoidedEmail",
      // crm-accept-fix#2：已禁用、从没激活过的旧记录腾出邮箱（登记后它的调用方同样要先 claim）
      "app.crm.admin.auth.StaffAuthRepo#releaseDisabledEmail");

  static final Set<String> TABLES = Set.of("staff", "customer");
  static final Set<String> EMAIL_COLS = Set.of("email", "email_lc");
  static final Pattern EMAIL_WORD = Pattern.compile("(?i)\\bemail(_lc)?\\b");
  static final Pattern WRITE_WORD = Pattern.compile("(?i)\\b(insert|update|replace)\\b");
  static final Pattern TABLE_WORD = Pattern.compile("(?i)\\b(staff|customer)\\b");

  // ---------------------------------------------------------------- 调用规则

  static boolean isWrite(JavaMethodCall call) {
    String key = call.getTarget().getOwner().getName() + "#" + call.getName();
    return REPO_WRITES.contains(key) || key.equals("app.crm.customer.api.Customers#create");
  }

  static List<String> violations(JavaClasses classes) {
    List<String> out = new ArrayList<>();
    for (JavaClass c : classes) {
      for (JavaCodeUnit m : c.getCodeUnits()) {
        OptionalInt write = m.getMethodCallsFromSelf().stream().filter(EmailClaimRuleTest::isWrite).mapToInt(JavaMethodCall::getLineNumber).min();
        if (write.isEmpty()) continue;
        OptionalInt claim = m.getMethodCallsFromSelf().stream()
            .filter(x -> x.getTarget().getOwner().getName().equals(CLAIM_OWNER.replace('/', '.')) && x.getName().equals("claim"))
            .mapToInt(JavaMethodCall::getLineNumber).min();
        if (claim.isEmpty() || claim.getAsInt() > write.getAsInt()) {
          out.add(m.getFullName() + "（第 " + write.getAsInt() + " 行写邮箱）：写之前要先调 EmailOwners.claim（邮箱全系统唯一，Amos 2026-12-18）");
        }
      }
    }
    return out;
  }

  // ---------------------------------------------------------------- SQL 规则

  /** 这条 SQL 是不是在写 staff / customer 的邮箱列 */
  static boolean writesEmail(String sql) {
    // 先粗筛（INSERT 不写列名也可能写邮箱，所以这里不要求出现 email）
    if (!WRITE_WORD.matcher(sql).find() || !TABLE_WORD.matcher(sql).find()) return false;
    List<Statement> sts;
    try {
      sts = CCJSqlParserUtil.parseStatements(sql);
    } catch (Exception | Error e) {
      return EMAIL_WORD.matcher(sql).find(); // 解析不成：提到了邮箱列就按写算
    }
    if (sts == null || sts.isEmpty()) return EMAIL_WORD.matcher(sql).find();
    for (Statement st : sts) {
      if (st instanceof Select) continue;
      Set<String> tables = new TreeSet<>();
      try {
        for (String t : new TablesNamesFinder<Void>().getTables(st)) tables.add(norm(t));
      } catch (Exception | Error e) {
        if (EMAIL_WORD.matcher(st.toString()).find()) return true;
        continue;
      }
      if (tables.stream().noneMatch(TABLES::contains)) continue;
      if (st instanceof Update u) {
        for (UpdateSet us : u.getUpdateSets()) {
          for (Column c : us.getColumns()) if (EMAIL_COLS.contains(norm(c.getColumnName()))) return true;
        }
        continue;
      }
      // INSERT / REPLACE / 别的写语句：写了邮箱列，或没写列名
      if (EMAIL_WORD.matcher(st.toString()).find()) return true;
      if (st instanceof net.sf.jsqlparser.statement.insert.Insert i && (i.getColumns() == null || i.getColumns().isEmpty())) return true;
    }
    return false;
  }

  static String norm(String name) {
    String s = name.replace("`", "").replace("\"", "").toLowerCase(Locale.ROOT);
    int dot = s.lastIndexOf('.');
    return dot >= 0 ? s.substring(dot + 1) : s;
  }

  /** 一个方法里按指令顺序记下的：写邮箱的 SQL、调 claim、创建 lambda */
  static final class MethodInfo {
    final List<int[]> sql = new ArrayList<>(); // 每条写邮箱 SQL 的位置
    final List<String> sqlText = new ArrayList<>();
    final List<Integer> claims = new ArrayList<>();
    final Map<String, Integer> lambdas = new HashMap<>(); // lambda 方法名 → 创建它的位置

    boolean claimBefore(int pos) {
      return claims.stream().anyMatch(c -> c < pos);
    }
  }

  static Map<String, MethodInfo> scan(byte[] bytes, String[] classNameOut) {
    Map<String, MethodInfo> methods = new HashMap<>();
    ClassReader r = new ClassReader(bytes);
    classNameOut[0] = r.getClassName();
    r.accept(new ClassVisitor(SpringAsmInfo.ASM_VERSION) {
      @Override
      public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
        MethodInfo info = methods.computeIfAbsent(name, k -> new MethodInfo());
        return new MethodVisitor(SpringAsmInfo.ASM_VERSION) {
          int pos = 0;

          @Override
          public void visitLdcInsn(Object v) {
            pos++;
            if (v instanceof String s && writesEmail(s)) {
              info.sql.add(new int[] {pos});
              info.sqlText.add(s);
            }
          }

          @Override
          public void visitMethodInsn(int op, String owner, String n, String d, boolean itf) {
            pos++;
            if (owner.equals(CLAIM_OWNER) && n.equals("claim")) info.claims.add(pos);
          }

          @Override
          public void visitInvokeDynamicInsn(String n, String d, Handle bsm, Object... args) {
            pos++;
            for (Object a : args) {
              if (a instanceof Handle h && h.getOwner().equals(classNameOut[0])) info.lambdas.putIfAbsent(h.getName(), pos);
            }
          }
        };
      }
    }, 0);
    return methods;
  }

  record SqlResult(List<String> violations, Set<String> repoWritesSeen) {}

  /** 扫一个目录下的全部 class 文件 */
  static SqlResult sqlViolations(Path root, Set<String> repoWrites) throws IOException {
    List<String> out = new ArrayList<>();
    Set<String> seen = new TreeSet<>();
    try (Stream<Path> s = Files.walk(root)) {
      for (Path p : s.filter(x -> x.toString().endsWith(".class")).sorted().toList()) {
        String[] cn = new String[1];
        Map<String, MethodInfo> ms = scan(Files.readAllBytes(p), cn);
        String cls = cn[0].replace('/', '.');
        ms.forEach((name, info) -> {
          for (int k = 0; k < info.sql.size(); k++) {
            int pos = info.sql.get(k)[0];
            if (ok(ms, name, pos, cls, repoWrites, seen, 0)) continue;
            out.add(cls + "#" + name + "：" + info.sqlText.get(k).strip() + "——写 staff / customer 的邮箱列之前要先调 EmailOwners.claim"
                + "（或者是只管写的仓库方法、登记进 EmailClaimRuleTest.REPO_WRITES，由调用方先 claim）");
          }
        });
      }
    }
    return new SqlResult(out, seen);
  }

  /** name 方法在 pos 处写邮箱：本方法之前 claim 过；或者它是 lambda，创建它的方法在创建之前 claim 过（往外几层都认）；或者最外层是登记的仓库方法 */
  static boolean ok(Map<String, MethodInfo> ms, String name, int pos, String cls, Set<String> repoWrites, Set<String> seen, int depth) {
    if (ms.get(name).claimBefore(pos)) return true;
    if (repoWrites.contains(cls + "#" + name)) {
      seen.add(cls + "#" + name);
      return true;
    }
    if (depth > 10) return false;
    for (var e : ms.entrySet()) {
      Integer at = e.getValue().lambdas.get(name);
      if (at != null && ok(ms, e.getKey(), at, cls, repoWrites, seen, depth + 1)) return true;
    }
    return false;
  }

  static Path classesRoot(Class<?> c) throws Exception {
    return Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI());
  }

  // ---------------------------------------------------------------- 用例

  @Test
  @DisplayName("Amos 12-18 邮箱全系统唯一：生产代码里建客户 / 建员工 / 腾邮箱的仓库方法，调用方都先调 EmailOwners.claim")
  void 生产代码都先拿邮箱锁() {
    JavaClasses classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    assertThat(violations(classes)).isEmpty();
    // 规则确实看到了入口（不是因为一个都没找到才"通过"）：注册、新建员工、首位超管三处
    long entries = classes.stream().flatMap(c -> c.getCodeUnits().stream())
        .filter(m -> m.getMethodCallsFromSelf().stream().anyMatch(EmailClaimRuleTest::isWrite)).count();
    assertThat(entries).isGreaterThanOrEqualTo(3);
  }

  @Test
  @DisplayName("PR #61 审查：生产代码里任何 INSERT / UPDATE staff、customer 邮箱列的 SQL，所在方法都先调 claim，或者是登记的仓库方法；登记的仓库方法都真的在写（名单不过期）")
  void 写邮箱列的SQL都先拿邮箱锁() throws Exception {
    SqlResult r = sqlViolations(classesRoot(app.crm.common.email.EmailOwners.class), REPO_WRITES);
    assertThat(r.violations()).isEmpty();
    assertThat(r.repoWritesSeen()).as("REPO_WRITES 里每个方法都扫到了写邮箱列的 SQL（扫描真的在工作、名单没有过期的）").isEqualTo(new TreeSet<>(REPO_WRITES));
  }

  @Test
  @DisplayName("Amos 12-18 邮箱全系统唯一：调用规则拦得住\"没调 claim\"和\"claim 在写之后\"，放过先 claim 的（含 lambda 里）")
  void 反例() {
    List<String> v = violations(new ClassFileImporter().importPackages("archfixture.emailclaim"));
    assertThat(v).hasSize(2);
    assertThat(v).anyMatch(x -> x.contains("noClaim")).anyMatch(x -> x.contains("claimAfter"));
  }

  @Test
  @DisplayName("PR #61 审查：SQL 规则的反例——改邮箱不拿锁、拿锁在写之后、INSERT 不写列名、ON DUPLICATE KEY 改邮箱、REPLACE、反引号加库名、解析不成、lambda 里不拿锁都拦；先拿锁的、lambda 外先拿锁的、只在 WHERE 里用邮箱的、别的表都放过")
  void SQL规则反例() throws Exception {
    Path root = classesRoot(archfixture.emailclaim.Entries.class).resolve("archfixture/emailclaim");
    SqlResult r = sqlViolations(root, Set.of("archfixture.emailclaim.SqlEntries#repoWrite"));
    List<String> names = r.violations().stream().map(x -> x.substring(x.indexOf('#') + 1, x.indexOf('：'))).sorted().toList();
    assertThat(names).containsExactlyInAnyOrder("sqlNoClaim", "sqlClaimAfter", "sqlInsertNoColumns", "sqlOnDuplicate", "sqlReplace", "sqlQuoted", "sqlUnparseable",
        "lambda$sqlLambdaNoClaim$0");
    assertThat(r.repoWritesSeen()).containsExactly("archfixture.emailclaim.SqlEntries#repoWrite");
  }

  @Test
  @DisplayName("PR #61 审查：哪些 SQL 算写邮箱列（逐条）")
  void 判写邮箱列() {
    assertThat(writesEmail("UPDATE customer SET email = ?, email_lc = ? WHERE id = ?")).isTrue();
    assertThat(writesEmail("UPDATE staff s SET s.email_lc = CONCAT('voided:', s.id) WHERE s.id = ?")).isTrue();
    assertThat(writesEmail("INSERT INTO staff (email, email_lc, name) VALUES (?,?,?)")).isTrue();
    assertThat(writesEmail("UPDATE staff SET name = ? WHERE email_lc = ?")).as("WHERE 里的邮箱不算写").isFalse();
    assertThat(writesEmail("UPDATE customer_email_code SET used_at = ? WHERE email_lc = ?")).as("别的表").isFalse();
    assertThat(writesEmail("INSERT INTO customer_login_log (email_lc, ok) VALUES (?, ?)")).as("别的表").isFalse();
    assertThat(writesEmail("SELECT email FROM customer WHERE id = ?")).isFalse();
    assertThat(writesEmail("UPDATE staff_invite i JOIN staff s ON s.id = i.staff_id SET i.revoked_at = ? WHERE s.email_lc = ?")).isFalse();
  }
}
