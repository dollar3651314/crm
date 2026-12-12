package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.arch.LockOrder.Registry;
import app.crm.arch.LockOrder.Result;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 锁顺序机器检查（项目地图第 4 节第 34 条；锁顺序不一致同类第 4 次，Amos 2026-12-12 同意改成机器检查）。分析器和规则原文在 {@link LockOrder}。
 * 先对生产代码跑一遍（必须没有问题），再用反例核对每条规则：每个反例只违反一条规则，断言正好报一条、带规则原文和"文件:行"。
 */
class LockOrderTest {
  static final Path MAIN = Path.of("src/main/java");
  static final Path GATEWAY = Path.of("../mt-gateway/src/main/java");

  static String classpath() {
    return System.getProperty("java.class.path");
  }

  static Map<String, String> read(Path root) throws IOException {
    Map<String, String> out = new TreeMap<>();
    try (Stream<Path> files = Files.walk(root)) {
      for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
        out.put(root.relativize(f).toString().replace('\\', '/'), Files.readString(f));
      }
    }
    return out;
  }

  @Test
  @DisplayName("crm-app 生产代码：每个事务入口按全局锁顺序加锁，加锁读都登记了层、都走得到入口（锁顺序同类第 4 次，C165 ③）")
  void 生产代码按全局锁顺序加锁() throws IOException {
    Result r = LockOrder.analyze(read(MAIN), classpath(), Registry.production());
    assertThat(r.problems()).as("锁顺序检查（全局锁顺序：" + Registry.production().orderText() + "）").isEmpty();
    assertThat(r.lockSites()).as("至少扫到了现有的加锁读（路径没写错）").isGreaterThanOrEqualTo(12);
    assertThat(r.entries()).as("至少认出了现有的事务入口").isGreaterThanOrEqualTo(30);
  }

  @Test
  @DisplayName("mt-gateway 不连数据库：源码里不许出现加锁读（出现了要把它纳入这条检查）")
  void 网关没有加锁读() throws IOException {
    assertThat(Files.isDirectory(GATEWAY)).as("mt-gateway 源码路径").isTrue();
    assertThat(lockLiterals(read(GATEWAY))).isEmpty();
  }

  /** 只解析（不编译）：找出含加锁关键字的字符串字面量 */
  static List<String> lockLiterals(Map<String, String> sources) throws IOException {
    List<JavaFileObject> objs = new ArrayList<>();
    sources.forEach((name, src) -> objs.add(new SimpleJavaFileObject(URI.create("string:///" + name), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return src;
      }
    }));
    JavacTask task = (JavacTask) ToolProvider.getSystemJavaCompiler().getTask(null, null, d -> {}, List.of("-proc:none"), null, objs);
    List<String> out = new ArrayList<>();
    for (CompilationUnitTree u : task.parse()) {
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitLiteral(LiteralTree l, Void v) {
          if (l.getValue() instanceof String s && LockOrder.isLock(s)) out.add(u.getSourceFile().getName() + "：" + s);
          return null;
        }
      }.scan(u, null);
    }
    return out;
  }

  // ------------------------------------------------------------------ 反例

  static final String DB = "package fx;\nclass Db { java.util.List<Object> query(String sql, Object... a) { return java.util.List.of(); } }\n";
  static final String HEAD = "package fx;\nimport org.springframework.transaction.annotation.Transactional;\n";
  static final String CUSTOMER = "db.query(\"SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c\");";
  static final String KYC = "db.query(\"SELECT a.id FROM kyc_application a WHERE a.id = ? FOR UPDATE OF a\");";
  static final String APPROVAL = "db.query(\"SELECT a.id FROM approval a WHERE a.id = ? FOR UPDATE OF a\");";

  static Result run(String svc, Registry reg) {
    Map<String, String> src = new LinkedHashMap<>();
    src.put("fx/Db.java", DB);
    src.put("fx/Svc.java", HEAD + svc);
    return LockOrder.analyze(src, classpath(), reg);
  }

  static Result run(String svc) {
    return run(svc, new Registry(LockOrder.ORDER, Map.of(), Map.of()));
  }

  /** fixture 里第一处含 marker 的行号（算上 HEAD 两行） */
  static String at(String svc, String marker) {
    String[] lines = (HEAD + svc).split("\n", -1);
    for (int i = 0; i < lines.length; i++) if (lines[i].contains(marker)) return "fx/Svc.java:" + (i + 1);
    throw new AssertionError("fixture 里没有 " + marker);
  }

  static void one(Result r, String rule, String... parts) {
    assertThat(r.problems()).singleElement().asString().contains(rule).contains(parts);
  }

  @Test
  @DisplayName("规则 1 反例：同一方法里先锁审批单、后锁客户行")
  void 逆序_同一方法() {
    String svc = "class Svc { Db db;\n @Transactional void entry() {\n " + APPROVAL + " // A\n " + CUSTOMER + " // C\n }\n}\n";
    one(run(svc), LockOrder.R_ORDER, "「审批单」", "「客户行」customer", at(svc, "// A"), at(svc, "// C"), "fx.Svc#entry");
  }

  @Test
  @DisplayName("规则 1 反例：经两层调用，认证单之后才锁客户行")
  void 逆序_调用链() {
    String svc = "class Svc { Db db;\n @Transactional void entry() { a(); b(); }\n void a() { " + KYC + " }\n void b() { c(); }\n private void c() { " + CUSTOMER + " }\n}\n";
    one(run(svc), LockOrder.R_ORDER, "「认证单」", "「客户行」", at(svc, "void a()"), at(svc, "void c()"));
  }

  @Test
  @DisplayName("规则 1 反例（第 4 次的原样）：审批中心先锁审批单，再调接口 lockSubject，实现类去锁客户行")
  void 逆序_接口实现() {
    String svc = "interface Handler { default void lockSubject(long id) {} }\n"
        + "class KycHandler implements Handler { Db db; @Override public void lockSubject(long id) { " + CUSTOMER + " } }\n"
        + "class OtherHandler implements Handler { }\n"
        + "class Svc { Db db; Handler h;\n @Transactional void entry() { " + APPROVAL + " h.lockSubject(1L); }\n}\n";
    one(run(svc), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(svc, "class KycHandler"));
  }

  @Test
  @DisplayName("规则 1 反例：没有 @Transactional、在 TransactionTemplate 的 lambda 里逆序")
  void 逆序_事务模板() {
    String svc = "class Svc { Db db; org.springframework.transaction.support.TransactionTemplate tx;\n"
        + " void entry() { tx.executeWithoutResult(s -> {\n " + APPROVAL + "\n " + CUSTOMER + "\n }); }\n}\n";
    one(run(svc), LockOrder.R_ORDER, "「审批单」", "「客户行」", "fx.Svc#entry");
  }

  @Test
  @DisplayName("规则 1 反例：方法引用（ids.forEach(this::lockCustomer)）也算调用")
  void 逆序_方法引用() {
    String svc = "class Svc { Db db;\n @Transactional void entry(java.util.List<Long> ids) { " + APPROVAL + " ids.forEach(this::lockCustomer); }\n"
        + " void lockCustomer(long id) { " + CUSTOMER + " }\n}\n";
    one(run(svc), LockOrder.R_ORDER, "「客户行」", at(svc, "void lockCustomer"));
  }

  @Test
  @DisplayName("规则 1 反例：参数先执行——lockCustomer(lockApproval()) 是先锁审批单")
  void 逆序_参数先执行() {
    String svc = "class Svc { Db db;\n @Transactional void entry() { lockCustomer(lockApproval()); }\n"
        + " long lockApproval() { " + APPROVAL + " return 1L; }\n void lockCustomer(long id) { " + CUSTOMER + " }\n}\n";
    one(run(svc), LockOrder.R_ORDER, "「审批单」", "「客户行」");
  }

  @Test
  @DisplayName("规则 1 反例：同表多层——先锁员工行、后锁角色行（PR #12 第 2 次的原样）")
  void 逆序_同表多层() {
    String svc = "class Svc { Db db;\n @Transactional void entry() { staff(); role(); }\n"
        + " void staff() { db.query(\"SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ? FOR UPDATE OF s\"); }\n"
        + " void role() { db.query(\"SELECT r.id FROM role r WHERE r.id = ? FOR UPDATE OF r\"); }\n}\n";
    one(run(svc, new Registry(LockOrder.ORDER, Map.of("fx.Svc#staff", "员工行"), Map.of())), LockOrder.R_ORDER, "「员工行」", "「角色行」role");
  }

  @Test
  @DisplayName("规则 2 反例：锁了全局锁顺序里没有的表（wallet）")
  void 未登记的表() {
    String svc = "class Svc { Db db;\n @Transactional void entry() { db.query(\"SELECT w.id FROM wallet w WHERE w.id = ? FOR UPDATE OF w\"); }\n}\n";
    one(run(svc), LockOrder.R_TABLE, "wallet", at(svc, "wallet"));
  }

  @Test
  @DisplayName("规则 3 反例：staff 在全局锁顺序里有两层，锁它的方法没在 SITES 登记")
  void 同表多层没登记() {
    String svc = "class Svc { Db db;\n @Transactional void entry() { db.query(\"SELECT s.id FROM staff s WHERE s.id = ? FOR UPDATE OF s\"); }\n}\n";
    one(run(svc), LockOrder.R_SITE, "staff", "超管集合、员工行", at(svc, "FROM staff"), "fx.Svc#entry");
  }

  @Test
  @DisplayName("规则 4 反例：OF 后面的别名不在 FROM / JOIN 里，看不出锁哪张表")
  void 看不出锁哪张表() {
    String svc = "class Svc { Db db;\n @Transactional void entry() { db.query(\"SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF x\"); }\n}\n";
    one(run(svc), LockOrder.R_PARSE, at(svc, "FOR UPDATE OF x"));
  }

  @Test
  @DisplayName("规则 5 反例：加锁读只从没有事务的方法调到（走不到任何事务入口）")
  void 未声明的入口() {
    String svc = "class Svc { Db db;\n void notTx() { lock(); }\n void lock() { " + CUSTOMER + " }\n}\n";
    one(run(svc), LockOrder.R_ENTRY, at(svc, "void lock()"), "走不到任何事务入口");
  }

  @Test
  @DisplayName("规则 5 反例：加锁 SQL 放在非常量字段里，看不出在哪儿执行")
  void 非常量字段() {
    String svc = "class Svc { Db db; final String q = \"SELECT c.id FROM customer c WHERE c.id = \" + System.nanoTime() + \" FOR UPDATE OF c\";\n"
        + " @Transactional void entry() { db.query(q); }\n}\n";
    one(run(svc), LockOrder.R_ENTRY, "不在任何方法里", at(svc, "final String q"));
  }

  @Test
  @DisplayName("规则 6 反例：SITES 里登记了不存在的加锁点；EXTRA_ENTRIES 里登记了不存在的方法；层名写错")
  void 登记表过期() {
    String svc = "class Svc { Db db;\n @Transactional void entry() { " + CUSTOMER + " }\n}\n";
    one(run(svc, new Registry(LockOrder.ORDER, Map.of("fx.Svc#gone", "员工行"), Map.of())), LockOrder.R_STALE, "fx.Svc#gone");
    one(run(svc, new Registry(LockOrder.ORDER, Map.of(), Map.of("fx.Svc#gone", "原因"))), LockOrder.R_STALE, "fx.Svc#gone");
    String staff = "class Svc { Db db;\n @Transactional void entry() { db.query(\"SELECT s.id FROM staff s WHERE s.id = ? FOR UPDATE OF s\"); }\n}\n";
    assertThat(run(staff, new Registry(LockOrder.ORDER, Map.of("fx.Svc#entry", "员工航"), Map.of())).problems())
        .as("层名写错：既报登记表无效，也报这处没登记对").hasSize(2).anyMatch(p -> p.contains(LockOrder.R_STALE) && p.contains("员工航"));
  }

  @Test
  @DisplayName("规则 7 反例：编译不过（类路径不全、写错）直接报，不当作没问题")
  void 编译不过() {
    String svc = "class Svc { Db db;\n @Transactional void entry() { NoSuchClass.lock(); }\n}\n";
    one(run(svc), LockOrder.R_COMPILE, at(svc, "NoSuchClass"));
  }

  // ------------------------------------------------------------------ 不该报的

  @Test
  @DisplayName("不报：客户行 → 认证单 → 审批单（经调用链和接口实现，和 KYC 审核同一形状）")
  void 正确顺序() {
    String svc = "interface Handler { default void lockSubject(long id) {} }\n"
        + "class KycHandler implements Handler { Db db; @Override public void lockSubject(long id) { " + CUSTOMER + " " + KYC + " } }\n"
        + "class Svc { Db db; Handler h;\n @Transactional void entry() { h.lockSubject(1L); " + APPROVAL + " " + APPROVAL + " }\n}\n";
    Result r = run(svc);
    assertThat(r.problems()).isEmpty();
    assertThat(r.lockSites()).isEqualTo(4);
    assertThat(r.entries()).isEqualTo(1);
  }

  @Test
  @DisplayName("不报：超管集合 → 角色行 → 角色权限点 → 员工行（同表两层按 SITES 分开），编译期常量拼出来的 SQL 也认")
  void 正确顺序_同表多层() {
    String svc = "class Svc { Db db; static final String COLS = \"s.id, s.name\";\n"
        + " @Transactional void entry() { supers(); role(); perms(); staff(); }\n"
        + " void supers() { db.query(\"SELECT \" + COLS + \" FROM staff s WHERE s.role_id = 1 ORDER BY s.id FOR UPDATE OF s\"); }\n"
        + " void role() { db.query(\"SELECT r.id FROM role r WHERE r.id = ? FOR SHARE OF r\"); }\n"
        + " void perms() { db.query(\"SELECT p.perm_code FROM role_permission p WHERE p.role_id = ? FOR SHARE OF p\"); }\n"
        + " void staff() { db.query(\"SELECT \" + COLS + \" FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ? FOR UPDATE OF s\"); }\n}\n";
    assertThat(run(svc, new Registry(LockOrder.ORDER, Map.of("fx.Svc#supers", "超管集合", "fx.Svc#staff", "员工行"), Map.of())).problems()).isEmpty();
  }

  @Test
  @DisplayName("不报：框架调起来的方法登记在 EXTRA_ENTRIES 里就算入口")
  void 登记的入口() {
    String svc = "class Svc { Db db;\n void onEvent() { " + CUSTOMER + " }\n}\n";
    assertThat(run(svc, new Registry(LockOrder.ORDER, Map.of(), Map.of("fx.Svc#onEvent", "Spring 事件"))).problems()).isEmpty();
  }

  @Test
  @DisplayName("词法：注释、ON DUPLICATE KEY UPDATE、BEFORE UPDATE 不算加锁读；FOR SHARE、LOCK IN SHARE MODE 算")
  void 认加锁读() {
    assertThat(LockOrder.isLock("INSERT INTO t (a) VALUES (?) ON DUPLICATE KEY UPDATE a = ?")).isFalse();
    assertThat(LockOrder.isLock("CREATE TRIGGER x BEFORE UPDATE ON t")).isFalse();
    assertThat(LockOrder.isLock("SELECT r.id FROM role r FOR\n SHARE OF r")).isTrue();
    assertThat(LockOrder.isLock("select id from role lock in share mode")).isTrue();
    assertThat(LockOrder.lockedTable("SELECT a.id FROM `approval` `a` WHERE a.id = ? FOR UPDATE OF a")).isEqualTo("approval");
    assertThat(LockOrder.lockedTable("SELECT id FROM customer WHERE id = ? FOR UPDATE")).as("单表裸写也认得出（裸写由 LockingReadTest 拦）").isEqualTo("customer");
    assertThat(LockOrder.lockedTable("SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id FOR UPDATE")).as("多表裸写认不出").isNull();
  }
}
