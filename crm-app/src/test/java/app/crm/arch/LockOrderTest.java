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
import java.util.Set;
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
    if (Boolean.getBoolean("lockorder.dump")) java.nio.file.Files.write(java.nio.file.Path.of(System.getProperty("lockorder.dumpFile", "target/lockorder-dump.txt")),
        new java.util.TreeSet<>(LockOrder.DUMP));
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
        + " void staff() { db.query(\"SELECT s.id FROM staff s WHERE s.id = ? FOR UPDATE OF s\"); }\n"
        + " void role() { db.query(\"SELECT r.id FROM role r WHERE r.id = ? FOR UPDATE OF r\"); }\n}\n";
    one(run(svc, new Registry(LockOrder.ORDER, Map.of("fx.Svc#staff", "员工行"), Map.of())), LockOrder.R_ORDER, "「员工行」", "「角色行」role");
  }

  @Test
  @DisplayName("规则 2 反例：锁了全局锁顺序里没有的表（造的表名 unlisted_demo；B3-2 起 wallet 已登记成\"钱包\"层，不再拿它当反例）")
  void 未登记的表() {
    String svc = "class Svc { Db db;\n @Transactional void entry() { db.query(\"SELECT w.id FROM unlisted_demo w WHERE w.id = ? FOR UPDATE OF w\"); }\n}\n";
    one(run(svc), LockOrder.R_TABLE, "unlisted_demo", at(svc, "unlisted_demo"));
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

  // ------------------------------------------------------------------ PR #24 联合审查 🟡1 补的四样：每样反例（只违反规则 1，正好报一条）+ 不该报的

  static final String TX = "org.springframework.transaction.support.TransactionTemplate tx;\n";

  @Test
  @DisplayName("★循环 反例：一个事务里循环逐张\"锁客户行 → 锁审批单\"，第二圈的客户行排在第一圈的审批单之后（批量领取以前的写法，ApprovalCenter.claimBatch:285）")
  void 循环第二圈() {
    String svc = "class Svc { Db db;\n @Transactional void entry(java.util.List<Long> ids) {\n for (long id : ids) {\n cust(id); // C\n appr(id); // A\n }\n }\n"
        + " void cust(long id) { " + CUSTOMER + " }\n void appr(long id) { " + APPROVAL + " }\n}\n";
    one(run(svc), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(svc, "void appr"), at(svc, "void cust"), "fx.Svc#entry");
  }

  @Test
  @DisplayName("★循环 反例：while 循环、forEach 的 lambda 也走两遍")
  void 循环第二圈_while和forEach() {
    String w = "class Svc { Db db;\n @Transactional void entry() {\n int i = 0;\n while (i++ < 3) {\n " + CUSTOMER + " // C\n " + APPROVAL + " // A\n }\n }\n}\n";
    one(run(w), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(w, "// A"), at(w, "// C"), "fx.Svc#entry");
    String f = "class Svc { Db db;\n @Transactional void entry(java.util.List<Long> ids) {\n ids.forEach(id -> {\n " + CUSTOMER + " // C\n " + APPROVAL + " // A\n });\n }\n}\n";
    one(run(f), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(f, "// A"), at(f, "// C"), "fx.Svc#entry");
  }

  @Test
  @DisplayName("★循环 不报：循环里每张单一个 tx.execute（外面没有事务，每张单一个新事务，现在的批量领取）；集合表达式、初始化只算一次；循环里只锁同一层")
  void 循环_不报() {
    String svc = "class Svc { Db db; " + TX + " void batch(java.util.List<Long> ids) {\n for (long id : ids) tx.execute(s -> { cust(id); appr(id); return 1; });\n }\n"
        + " @Transactional void entry(java.util.List<Long> ids) {\n for (long id : custs(ids)) { appr(id); }\n }\n"
        + " @Transactional void entry2() {\n for (int i = first(); i < 3; i++) { appr(i); }\n }\n"
        + " java.util.List<Long> custs(java.util.List<Long> ids) { " + CUSTOMER + " return ids; }\n int first() { " + CUSTOMER + " return 0; }\n"
        + " void cust(long id) { " + CUSTOMER + " }\n void appr(long id) { " + APPROVAL + " }\n}\n";
    assertThat(run(svc).problems()).isEmpty();
  }

  @Test
  @DisplayName("★循环 反例：外面已经在事务里时，循环里的 tx.execute 并进外层事务，照样报第二圈")
  void 循环_事务模板并进外层() {
    String svc = "class Svc { Db db; " + TX + " @Transactional void batch(java.util.List<Long> ids) {\n for (long id : ids) tx.execute(s -> { cust(id); appr(id); return 1; });\n }\n"
        + " void cust(long id) { " + CUSTOMER + " }\n void appr(long id) { " + APPROVAL + " }\n}\n";
    one(run(svc), LockOrder.R_ORDER, "「审批单」", "「客户行」", "fx.Svc#batch");
  }

  /** 审批中心的形状：reject(id, afterLocked) 先锁审批单，锁好之后才调 afterLocked */
  static final String CENTER = "class Center { Db db;\n void reject(long id, java.util.function.Consumer<Long> afterLocked) {\n " + APPROVAL + "\n afterLocked.accept(id);\n }\n"
      + " void rejectQuietly(long id) { reject(id, x -> {}); }\n"
      + " void pass(long id, java.util.function.Consumer<Long> then) { reject(id, then); }\n}\n";

  @Test
  @DisplayName("★延后执行的 lambda 反例：reject(…, afterLocked) 的 lambda 写在调用处，但在被调方锁好审批单之后才执行——里面锁客户行要报（以前按源码位置排，漏报）")
  void 延后lambda() {
    String svc = CENTER + "class Svc { Db db; Center c;\n @Transactional void entry() {\n c.reject(1L, id -> {\n " + CUSTOMER + " // C\n });\n }\n}\n";
    one(run(svc), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(svc, "// C"), "fx.Svc#entry");
  }

  @Test
  @DisplayName("★延后执行的方法引用反例：经一层转手（pass → reject）照样跟到调用点；被调方只存起来不调的，保守在被调方结束的地方展开")
  void 延后方法引用_转手和存起来() {
    String pass = CENTER + "class Svc { Db db; Center c;\n @Transactional void entry() { c.pass(1L, this::lockCustomer); }\n void lockCustomer(long id) { " + CUSTOMER + " }\n}\n";
    one(run(pass), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(pass, "void lockCustomer"));
    String kept = "class Later { Db db; java.util.function.Consumer<Long> kept;\n void later(long id, java.util.function.Consumer<Long> then) { kept = then; " + APPROVAL + " }\n}\n"
        + "class Svc { Db db; Later c;\n @Transactional void entry() { c.later(1L, id -> { " + CUSTOMER + " }); }\n}\n";
    one(run(kept), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(kept, "void later"), at(kept, "@Transactional void entry"), "fx.Svc#entry");
  }

  @Test
  @DisplayName("★延后执行的 lambda 不报：afterLocked 里只锁更后面的层（审批步骤）或不加锁；被调方调 afterLocked 之前先锁客户行再锁审批单")
  void 延后lambda_不报() {
    String svc = CENTER + "class Svc { Db db; Center c;\n @Transactional void entry() {\n " + CUSTOMER + "\n c.reject(1L, id -> db.query(\"SELECT s.id FROM approval_step s WHERE s.approval_id = ? FOR UPDATE OF s\", id));\n }\n"
        + " @Transactional void quiet() { " + CUSTOMER + " c.rejectQuietly(2L); }\n}\n";
    assertThat(run(svc).problems()).isEmpty();
  }

  static final String EVENTS = "class Ev {}\nclass OtherEv {}\n";

  @Test
  @DisplayName("★同步事件监听反例：锁审批单之后 publishEvent，同步 @EventListener 里锁客户行要报（以前当成没人调 / 从空状态走）；监听器自带 @Transactional 也一样")
  void 事件监听() {
    String plain = EVENTS + "class L { Db db;\n @org.springframework.context.event.EventListener void on(Ev e) { " + CUSTOMER + " }\n}\n"
        + "class Svc { Db db; org.springframework.context.ApplicationEventPublisher events;\n @Transactional void entry() { " + APPROVAL + " events.publishEvent(new Ev()); }\n}\n";
    one(run(plain), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(plain, "@Transactional void entry"), at(plain, "void on(Ev e)"), "fx.Svc#entry");
    String tx = EVENTS + "class L { Db db;\n @org.springframework.context.event.EventListener @Transactional void on(Ev e) { " + CUSTOMER + " }\n}\n"
        + "class Svc { Db db; org.springframework.context.ApplicationEventPublisher events;\n @Transactional void entry() { " + APPROVAL + " events.publishEvent(new Ev()); }\n}\n";
    one(run(tx), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(tx, "@Transactional void entry"), at(tx, "void on(Ev e)"), "fx.Svc#entry");
  }

  @Test
  @DisplayName("★同步事件监听不报：监听别的事件类型的不展开；监听器只锁更后面的层；@TransactionalEventListener（提交后才执行）不带发布方的锁")
  void 事件监听_不报() {
    String svc = EVENTS + "class L { Db db;\n @org.springframework.context.event.EventListener @Transactional void other(OtherEv e) { " + CUSTOMER + " }\n"
        + " @org.springframework.context.event.EventListener void on(Ev e) { db.query(\"SELECT s.id FROM approval_step s WHERE s.approval_id = 1 FOR UPDATE OF s\"); }\n"
        + " @org.springframework.transaction.event.TransactionalEventListener @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)"
        + " void after(Ev e) { " + CUSTOMER + " }\n}\n"
        + "class Svc { Db db; org.springframework.context.ApplicationEventPublisher events;\n @Transactional void entry() { " + APPROVAL + " events.publishEvent(new Ev()); }\n}\n";
    assertThat(run(svc).problems()).isEmpty();
  }

  @Test
  @DisplayName("★事务外 反例①（只违反规则 1）：controller 不在事务里，调到 @Transactional 的 run 才进事务；run 锁审批单后调回 controller 传进去的 lambda 锁客户行")
  void 事务外_调到事务方法才进事务() {
    String svc = "class Svc { Db db; Tx t;\n void controller() { t.run(id -> { " + CUSTOMER + " }); }\n}\n"
        + "class Tx { Db db; @Transactional void run(java.util.function.LongConsumer f) { " + APPROVAL + " f.accept(1L); } }\n";
    one(run(svc), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(svc, "class Tx"), at(svc, "void controller"), "fx.Svc#controller");
  }

  @Test
  @DisplayName("★事务外 反例②（只违反规则 5）：controller 在事务外先锁审批单、再调 @Transactional 锁客户行——事务外的加锁读不计层（不报规则 1），它自己走不到事务入口按规则 5 报")
  void 事务外_加锁读不计层() {
    String svc = "class Svc { Db db; Tx t;\n void controller() {\n " + APPROVAL + " // A\n t.cust(); }\n}\n"
        + "class Tx { Db db; @Transactional void cust() { " + CUSTOMER + " } }\n";
    one(run(svc), LockOrder.R_ENTRY, at(svc, "// A"), "fx.Svc#controller", "走不到任何事务入口");
  }

  // ------------------------------------------------------------------ PR #25 联合审查 🟡1、🟢2、🟢3：stream 链、局部变量里的 lambda、只执行一次的库方法

  @Test
  @DisplayName("★stream 链 反例：ids.stream().peek(锁客户行).forEach(锁审批单) 运行时按元素交错（和批量领取死锁同形），链上各段合成一个循环体走两遍；lambda 写法一样")
  void stream链_各段合成循环体() {
    String ref = "class Svc { Db db;\n @Transactional void entry(java.util.List<Long> ids) { ids.stream().peek(this::lockCustomer).forEach(this::lockApproval); }\n"
        + " void lockCustomer(long id) { " + CUSTOMER + " }\n void lockApproval(long id) { " + APPROVAL + " }\n}\n";
    one(run(ref), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(ref, "void lockApproval"), at(ref, "void lockCustomer"), "fx.Svc#entry");
    String lam = "class Svc { Db db;\n @Transactional void entry(java.util.List<Long> ids) {\n ids.stream()\n .map(id -> { " + CUSTOMER + " return id; }) // C\n"
        + " .filter(id -> id > 0)\n .forEach(id -> { " + APPROVAL + " }); // A\n }\n}\n";
    one(run(lam), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(lam, "// A"), at(lam, "// C"), "fx.Svc#entry");
  }

  @Test
  @DisplayName("★stream 链 不报：链上只锁同一层（排好序逐张锁审批单）；Optional 链（只执行一次）按顺序锁客户行 → 审批单")
  void stream链_不报() {
    String svc = "class Svc { Db db;\n @Transactional void entry(java.util.List<Long> ids) { ids.stream().sorted().distinct().forEach(this::lockApproval); }\n"
        + " @Transactional void one(java.util.Optional<Long> id) { id.map(this::lockCustomer).ifPresent(this::lockApproval); }\n"
        + " long lockCustomer(long id) { " + CUSTOMER + " return id; }\n void lockApproval(long id) { " + APPROVAL + " }\n}\n";
    assertThat(run(svc).problems()).isEmpty();
  }

  @Test
  @DisplayName("★局部变量里的 lambda 反例：Consumer f = 锁客户行; c.reject(id, f) 按直接传参处理，在 reject 锁好审批单之后展开（以前按定义的位置算，漏报）；方法引用、局部变量直接 f.accept 一样")
  void 局部变量lambda() {
    String lam = CENTER + "class Svc { Db db; Center c;\n @Transactional void entry() {\n java.util.function.Consumer<Long> f = id -> { " + CUSTOMER + " }; // C\n c.reject(1L, f);\n }\n}\n";
    one(run(lam), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(lam, "FROM approval a"), at(lam, "// C"), "fx.Svc#entry");
    String ref = CENTER + "class Svc { Db db; Center c;\n @Transactional void entry() {\n java.util.function.Consumer<Long> g = this::lockCustomer;\n c.pass(1L, g);\n }\n"
        + " void lockCustomer(long id) { " + CUSTOMER + " }\n}\n";
    one(run(ref), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(ref, "void lockCustomer"), "fx.Svc#entry");
    String direct = "class Svc { Db db;\n @Transactional void entry() {\n java.util.function.LongConsumer f = id -> { " + CUSTOMER + " }; // C\n " + APPROVAL + " // A\n f.accept(1L);\n }\n}\n";
    one(run(direct), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(direct, "// A"), at(direct, "// C"), "fx.Svc#entry");
  }

  @Test
  @DisplayName("★局部变量里的 lambda 不报：定义在锁客户行之前、交给 reject 后只锁审批步骤（以前按定义的位置算会误报）；从没用到的照旧按定义的位置算（在锁客户行之前，不报）")
  void 局部变量lambda_不报() {
    String svc = CENTER + "class Svc { Db db; Center c;\n @Transactional void entry() {\n"
        + " java.util.function.Consumer<Long> f = id -> db.query(\"SELECT s.id FROM approval_step s WHERE s.approval_id = ? FOR UPDATE OF s\", id);\n"
        + " java.util.function.Consumer<Long> unused = id -> { " + CUSTOMER + " };\n"
        + " " + CUSTOMER + "\n c.reject(1L, f);\n }\n}\n";
    assertThat(run(svc).problems()).isEmpty();
  }

  @Test
  @DisplayName("★只执行一次的库方法不报：Optional.ifPresent、OptionalInt.ifPresent、Map.computeIfAbsent、Map.merge、Objects.requireNonNullElseGet 里按顺序锁客户行 → 审批单，只走一遍（以前走两遍误报）")
  void 只执行一次的库方法_不报() {
    String svc = "class Svc { Db db;\n @Transactional void opt(java.util.Optional<Long> o) { o.ifPresent(id -> { cust(id); appr(id); }); }\n"
        + " @Transactional void map(java.util.HashMap<Long, Long> m) { m.computeIfAbsent(1L, k -> { cust(k); appr(k); return k; }); }\n"
        + " @Transactional void merge(java.util.Map<Long, Long> m) { m.merge(1L, 2L, (x, y) -> { cust(x); appr(y); return x; }); }\n"
        + " @Transactional long objs(Long v) { return java.util.Objects.requireNonNullElseGet(v, () -> { cust(1L); appr(1L); return 1L; }); }\n"
        + " @Transactional void optInt(java.util.OptionalInt o) { o.ifPresent(id -> { cust(id); appr(id); }); }\n"
        + " void cust(long id) { " + CUSTOMER + " }\n void appr(long id) { " + APPROVAL + " }\n}\n";
    assertThat(run(svc).problems()).isEmpty();
  }

  @Test
  @DisplayName("★只执行一次的库方法 反例：名单外的库方法（List.forEach）同样的 lambda 照样走两遍报第二圈")
  void 只执行一次的库方法_名单外照报() {
    String svc = "class Svc { Db db;\n @Transactional void entry(java.util.List<Long> ids) { ids.forEach(id -> { cust(id); appr(id); }); }\n"
        + " void cust(long id) { " + CUSTOMER + " }\n void appr(long id) { " + APPROVAL + " }\n}\n";
    one(run(svc), LockOrder.R_ORDER, "「审批单」", "「客户行」", at(svc, "void appr"), at(svc, "void cust"), "fx.Svc#entry");
  }

  // ------------------------------------------------------------------ 不该报的

  // ------------------------------------------------------------------ 第 4 批 Q1 A（Amos 2026-12-18）：钱包行 → 出金单 → 审批单，WalletOps 重锁同一钱包行

  static final String WALLETS = "class Wallets { Db db;\n void lock(long c) { db.query(\"SELECT w.id FROM wallet w WHERE w.customer_id = ? FOR UPDATE OF w\", c); }\n}\n";
  static final String WD = "db.query(\"SELECT f.id FROM fund_tx f WHERE f.id = ? FOR UPDATE OF f\");";
  /** 出金单、划转单两层按方法分（SITES），fx.Wallets#lock 登记 RELOCK（相当于生产的 WalletOpsImpl#lock） */
  static Registry q1a(Map<String, String> sites) {
    return new Registry(LockOrder.ORDER, sites, Map.of(), Map.of("fx.Wallets#lock", "钱包"));
  }

  /** 审批中心形状：两个处理器，出金的 lockSubject 先锁钱包再锁出金单、onRejected 里 unfreeze 再锁同一钱包行 */
  static final String HANDLERS = WALLETS
      + "interface H { default void lockSubject() {} default void onRejected() {} }\n"
      + "class WdH implements H { Db db; Wallets w;\n @Override public void lockSubject() { w.lock(1L); wd(); }\n void wd() { " + WD + " }\n"
      + " @Override public void onRejected() { w.lock(1L); } // WD-REJ\n}\n"
      + "class KycH implements H { Db db;\n @Override public void lockSubject() { " + KYC + " }\n}\n";

  @Test
  @DisplayName("Q1 A 不报：钱包 → 出金单 → 审批单 → 再锁本事务已锁的钱包（RELOCK 登记的加锁点、同一个处理器）；第 3 批划转「资金单 → 钱包」照旧")
  void 出金_同一行重锁_不报() {
    String svc = HANDLERS + "class Svc { Db db; Wallets w; H h;\n"
        + " @Transactional void reject() { w.lock(1L); wd(); " + APPROVAL + " w.lock(1L); }\n"
        + " @Transactional void center() { h.lockSubject(); " + APPROVAL + " h.onRejected(); }\n"
        + " @Transactional void transfer() { claim(); w.lock(1L); }\n"
        + " void wd() { " + WD + " }\n void claim() { " + WD + " }\n}\n";
    Result r = run(svc, q1a(Map.of("fx.Svc#wd", "出金单", "fx.WdH#wd", "出金单", "fx.Svc#claim", "资金单")));
    assertThat(r.problems()).isEmpty();
  }

  @Test
  @DisplayName("Q1 A 反例①：没先锁钱包——出金单 → 审批单 → 第一次锁钱包，RELOCK 登记的加锁点照报规则 1")
  void 出金_没先锁钱包() {
    String svc = WALLETS + "class Svc { Db db; Wallets w;\n @Transactional void entry() { wd(); " + APPROVAL + " w.lock(1L); }\n void wd() { " + WD + " }\n}\n";
    one(run(svc, q1a(Map.of("fx.Svc#wd", "出金单"))), LockOrder.R_ORDER, "「审批单」", "「钱包」wallet", "fx.Svc#entry");
  }

  @Test
  @DisplayName("Q1 A 反例②：先锁了钱包，但再锁的加锁点没登记 RELOCK——照报规则 1（例外只给登记的加锁点）")
  void 出金_重锁没登记() {
    String svc = WALLETS + "class Svc { Db db; Wallets w;\n @Transactional void entry() { w.lock(1L); wd(); " + APPROVAL + " w.lock(1L); }\n void wd() { " + WD + " }\n}\n";
    one(run(svc, new Registry(LockOrder.ORDER, Map.of("fx.Svc#wd", "出金单"), Map.of())), LockOrder.R_ORDER, "「审批单」", "「钱包」wallet");
  }

  @Test
  @DisplayName("Q1 A 反例③：别的处理器 onRejected 里第一次锁钱包——出金处理器的 lockSubject 锁过钱包不算数（分派选择不同），照报规则 1")
  void 出金_别的处理器不沾光() {
    String svc = HANDLERS + "class AdjH implements H { Wallets w;\n @Override public void onRejected() { w.lock(2L); }\n}\n"
        + "class Svc { Db db; H h;\n @Transactional void center() { h.lockSubject(); " + APPROVAL + " h.onRejected(); }\n}\n";
    one(run(svc, q1a(Map.of("fx.WdH#wd", "出金单"))), LockOrder.R_ORDER, "「审批单」", "「钱包」wallet", "fx.Svc#center");
  }

  @Test
  @DisplayName("Q1 A 反例④：fund_tx 有两层后，锁它的方法不登记 SITES 报规则 3；RELOCK 里登记的加锁点不存在报规则 6")
  void 出金_登记表() {
    String svc = "class Svc { Db db;\n @Transactional void entry() { " + WD + " }\n}\n";
    one(run(svc, new Registry(LockOrder.ORDER, Map.of(), Map.of())), LockOrder.R_SITE, "fund_tx", "资金单、出金单");
    String none = "class Svc { Db db;\n @Transactional void entry() { " + CUSTOMER + " }\n}\n";
    one(run(none, q1a(Map.of())), LockOrder.R_STALE, "RELOCK", "fx.Wallets#lock");
  }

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

  // ------------------------------------------------------------------ 规则 13（问题索引"RR 快照早于加锁"第 4 次，C165 ③）

  static final String CTE_CUSTOMER = "db.query(\"WITH RECURSIVE up (id) AS (SELECT k.customer_id FROM kyc_application k WHERE k.id = ?)"
      + " SELECT c.id FROM up u STRAIGHT_JOIN customer c ON c.id = u.id FOR UPDATE OF c\");";
  static final String SUB_CUSTOMER = "db.query(\"SELECT c.id, (SELECT COUNT(*) FROM kyc_application k WHERE k.customer_id = c.id) AS n FROM customer c WHERE c.id = ? FOR UPDATE OF c\");";
  static final String JOIN_CUSTOMER = "db.query(\"SELECT c.id FROM customer c JOIN kyc_application k ON k.customer_id = c.id WHERE k.id = ? FOR UPDATE OF c\");";

  @Test
  @DisplayName("规则 13 反例：事务第一句加锁读带递归 CTE（B5-6 以前 RebateService.apply → register 锁顶级的原样）")
  void 规则13_CTE() {
    String svc = "class Svc { Db db;\n @Transactional void entry() {\n " + CTE_CUSTOMER + " // X\n }\n}\n";
    one(run(svc), LockOrder.R_CTE_FIRST, at(svc, "// X"), "fx.Svc#entry", "WITH RECURSIVE");
  }

  @Test
  @DisplayName("规则 13 反例：经两层调用、TransactionTemplate 里，第一句加锁读带子查询（RoleService 以前 roleForUpdate 数员工的原样）")
  void 规则13_子查询() {
    String svc = "class Svc { Db db; org.springframework.transaction.support.TransactionTemplate tx;\n"
        + " void entry() { tx.executeWithoutResult(s -> a()); }\n void a() { b(); }\n void b() { " + SUB_CUSTOMER + " }\n}\n";
    one(run(svc), LockOrder.R_CTE_FIRST, at(svc, "void b()"), "fx.Svc#entry");
  }

  @Test
  @DisplayName("规则 13 反例：第一句加锁读 JOIN 别的表（OF 只点名 c，JOIN 进来的 kyc_application 是一致性读）")
  void 规则13_JOIN() {
    String svc = "class Svc { Db db;\n @Transactional void entry() { " + JOIN_CUSTOMER + " }\n}\n";
    one(run(svc), LockOrder.R_CTE_FIRST, at(svc, "JOIN kyc_application"));
  }

  @Test
  @DisplayName("规则 13 不报：先按主键锁一行（lockTop 的写法），再做带 CTE / 子查询 / JOIN 的加锁读；快照已经被普通读定下后的也不归规则 13 管（归规则 8、9）")
  void 规则13_正例() {
    String keyFirst = "class Svc { Db db;\n @Transactional void entry() {\n " + CUSTOMER + "\n " + CTE_CUSTOMER + "\n " + SUB_CUSTOMER + "\n " + JOIN_CUSTOMER + "\n }\n}\n";
    assertThat(run(keyFirst).problems()).isEmpty();
    String readFirst = "class Svc { Db db;\n @Transactional void entry() {\n db.query(\"SELECT a.id FROM approval a WHERE a.id = ?\");\n " + CTE_CUSTOMER + "\n }\n}\n";
    assertThat(run(readFirst).problems()).isEmpty();
    String outsideTx = "class Svc { Db db;\n @Transactional void entry() { " + CUSTOMER + " }\n void peek() { " + CTE_CUSTOMER + " }\n @Transactional void other() { " + CUSTOMER + " peek(); }\n}\n";
    assertThat(run(outsideTx).problems()).isEmpty();
  }

  @Test
  @DisplayName("规则 13 词法：WITH 开头、多个 SELECT、JOIN 算有一致性读；单表按键（IN 列表、ORDER BY）不算")
  void 规则13_词法() {
    assertThat(LockOrder.consistentPart("with recursive up AS (select 1) SELECT t.id FROM ib_node t FOR UPDATE OF t")).isTrue();
    assertThat(LockOrder.consistentPart("SELECT r.id FROM role r WHERE r.id = (SELECT 1) FOR UPDATE OF r")).isTrue();
    assertThat(LockOrder.consistentPart("SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id WHERE s.id = ? FOR UPDATE OF s")).isTrue();
    assertThat(LockOrder.consistentPart("SELECT t.parent_ib_id IS NULL FROM ib_node t WHERE t.id IN (?, ?) ORDER BY t.id FOR UPDATE OF t")).isFalse();
    assertThat(LockOrder.consistentPart("SELECT c.id FROM customer c WHERE c.id = ? FOR UPDATE OF c")).isFalse();
  }

  // ------------------------------------------------------------------ 规则 14（问题索引"RR 快照早于加锁"第 5 次，#99 审查 🔴，C165 ③）

  static final String HANDLER = "interface Handler { default void lockSubject(long id) {} default void onApproved(long id) {} }\n";
  static final String ATTR_READ = "db.query(\"SELECT o.id FROM account_attr_log o WHERE o.login = ? AND o.effective_to_mt5_utc IS NULL\");";
  static final String ATTR_LOCK = "db.query(\"SELECT o.id FROM account_attr_log o WHERE o.login = ? AND o.effective_to_mt5_utc IS NULL FOR UPDATE OF o\");";
  static final String ATTR_CLOSE = "db.query(\"UPDATE account_attr_log SET effective_to_mt5_utc = ? WHERE id = ?\");";

  static Registry handlerReg() {
    return new Registry(LockOrder.ORDER, Map.of(), Map.of(), Map.of(), Set.of("fx.Handler#lockSubject"), Map.of());
  }

  /** 审批处理器 onApproved 里 body，经带事务的入口调到 */
  static String approve(String body) {
    return HANDLER + "class IbHandler implements Handler { Db db; @Override public void onApproved(long id) {\n " + body + "\n } }\n"
        + "class Svc { Db db; Handler h;\n @Transactional void entry() { h.lockSubject(1L); h.onApproved(1L); }\n}\n";
  }

  @Test
  @DisplayName("规则 14 反例：审批处理器 onApproved 里普通读选出要改的归属段，再 UPDATE 同一张表（#99 IbApplyHandler 修之前的原样）")
  void 规则14_普通读选行再改() {
    String svc = approve(ATTR_READ + "\n " + ATTR_CLOSE + " // W");
    one(run(svc, handlerReg()), LockOrder.R_READ_WRITE, at(svc, "// W"), "fx.IbHandler#onApproved", "account_attr_log", "fx.Svc#entry");
  }

  @Test
  @DisplayName("规则 14 反例：普通读和写在处理器调到的两个方法里（经调用链也查）")
  void 规则14_经调用链() {
    String svc = HANDLER + "class Repo { Db db; void pick() { " + ATTR_READ + " } void close() { " + ATTR_CLOSE + " } }\n"
        + "class IbHandler implements Handler { Repo r; @Override public void onApproved(long id) { r.pick(); r.close(); } }\n"
        + "class Svc { Db db; Handler h;\n @Transactional void entry() { h.onApproved(1L); }\n}\n";
    one(run(svc, handlerReg()), LockOrder.R_READ_WRITE, at(svc, "class Repo"), "fx.Repo#pick");
  }

  @Test
  @DisplayName("规则 14 不报：先加锁读再改；带状态条件的 UPDATE；没普通读过就写；只 INSERT；不在审批处理器里")
  void 规则14_正例() {
    assertThat(run(approve(ATTR_LOCK + "\n " + ATTR_CLOSE), handlerReg()).problems()).isEmpty();
    assertThat(run(approve(ATTR_READ + "\n " + ATTR_LOCK + "\n " + ATTR_CLOSE), handlerReg()).problems()).isEmpty();
    String cond = "db.query(\"SELECT o.id, o.status FROM ib_owner_request o WHERE o.id = ?\");\n"
        + " db.query(\"UPDATE ib_owner_request SET status = 'APPROVED' WHERE id = ? AND status = 'PENDING'\");\n"
        + " db.query(\"UPDATE ib_owner_request SET finished_at = ? WHERE id = ?\");";
    assertThat(run(approve(cond), handlerReg()).problems()).isEmpty();
    // 带条件改过不算"加锁读过"：之后再普通读这张表不报规则 8（全量第一次跑时 FundTxServiceImpl、PlanRepo 等冒出来过）
    Result after = run(approve(cond + "\n db.query(\"SELECT o.finished_at FROM ib_owner_request o WHERE o.id = ?\");"), handlerReg());
    assertThat(after.problems()).isEmpty();
    assertThat(after.plainReads()).isEmpty();
    assertThat(run(approve(ATTR_CLOSE), handlerReg()).problems()).isEmpty();
    assertThat(run(approve(ATTR_READ + "\n db.query(\"INSERT INTO account_attr_log (login) VALUES (?)\");"), handlerReg()).problems()).isEmpty();
    String notHandler = "class Svc { Db db;\n @Transactional void entry() { " + ATTR_READ + " " + ATTR_CLOSE + " }\n}\n";
    assertThat(run(notHandler, handlerReg()).problems()).isEmpty();
  }

  @Test
  @DisplayName("规则 14 词法：只认改已有行的写（UPDATE / DELETE / REPLACE），WHERE 比较 status 才算带条件")
  void 规则14_词法() {
    assertThat(LockOrder.writtenTable("UPDATE account_attr_log SET x = 1 WHERE id = ?")).isEqualTo("account_attr_log");
    assertThat(LockOrder.writtenTable("DELETE FROM review_scope WHERE id = ?")).isEqualTo("review_scope");
    assertThat(LockOrder.writtenTable("REPLACE INTO sys_param (k, v) VALUES (?, ?)")).isEqualTo("sys_param");
    assertThat(LockOrder.writtenTable("INSERT INTO account_attr_log (login) VALUES (?)")).isNull();
    assertThat(LockOrder.writtenTable("SELECT 1 FROM approval")).isNull();
    assertThat(LockOrder.conditional("UPDATE fund_tx SET status=? WHERE id=? AND status=?")).isTrue();
    assertThat(LockOrder.conditional("UPDATE t SET a=1 WHERE id=? AND o.status IN ('A','B')")).isTrue();
    assertThat(LockOrder.conditional("UPDATE ib_owner_request SET status='APPROVED' WHERE id=?")).isFalse();
    assertThat(LockOrder.conditional("UPDATE account_attr_log SET effective_to_mt5_utc=? WHERE login=? AND effective_to_mt5_utc IS NULL")).isFalse();
    assertThat(LockOrder.conditional("UPDATE t SET a=1 WHERE id=? AND payout_status=?")).isFalse();
  }

  // ------------------------------------------------------------------ 规则 16（#177 审查 🔴1：UPDATE recon_diff 也按层查）

  static final String WALLET = "db.query(\"SELECT w.id FROM wallet w WHERE w.id = ? FOR UPDATE OF w\");";
  static final String DIFF_UPDATE = "db.query(\"UPDATE recon_diff SET status = 'DONE' WHERE id = ?\");";
  static final String DIFF_LOCK = "db.query(\"SELECT d.id FROM recon_diff d WHERE d.id = ? FOR UPDATE OF d\");";

  @Test
  @DisplayName("规则 16 反例（#177 🔴1 调账通过的原样）：锁了钱包之后改对账差异，本事务没先锁客户行")
  void 改差异_钱包之后没锁客户行() {
    String svc = "class Svc { Db db;\n @Transactional void entry() {\n " + WALLET + " // W\n " + DIFF_UPDATE + " // D\n }\n}\n";
    one(run(svc), LockOrder.R_WRITE, "「钱包」", "「对账差异」recon_diff", at(svc, "// W"), at(svc, "// D"), "fx.Svc#entry");
  }

  @Test
  @DisplayName("规则 16：先锁客户行（经过一层调用返回后也算锁着）、或先加锁读锁住差异行，再锁钱包、改差异 → 不报")
  void 改差异_有守护层() {
    String byCustomer = "class Svc { Db db;\n @Transactional void entry() {\n lockCustomer();\n " + WALLET + "\n " + DIFF_UPDATE + "\n }\n void lockCustomer() { " + CUSTOMER + " }\n}\n";
    assertThat(run(byCustomer).problems()).isEmpty();
    String byRow = "class Svc { Db db;\n @Transactional void entry() {\n " + DIFF_LOCK + "\n " + APPROVAL + "\n " + DIFF_UPDATE + "\n }\n}\n";
    assertThat(run(byRow).problems()).isEmpty();
  }

  @Test
  @DisplayName("规则 16 + 规则 1 反例（#177 🔴1 认领差异的原样）：先改对账差异、后锁客户行，改差异算锁过「对账差异」这一层")
  void 改差异_之后锁客户行() {
    String svc = "class Svc { Db db;\n @Transactional void entry() {\n " + DIFF_UPDATE + " // D\n " + CUSTOMER + " // C\n }\n}\n";
    one(run(svc), LockOrder.R_ORDER, "「对账差异」", "「客户行」customer", at(svc, "// D"), at(svc, "// C"));
  }

  @Test
  @DisplayName("规则 16：事务外的单句 UPDATE（自动提交，语句结束锁就放）不要求走到事务入口；别的表的 UPDATE 不参加层序")
  void 改差异_事务外和别的表() {
    String svc = "class Svc { Db db;\n void job() { " + DIFF_UPDATE + " }\n @Transactional void entry() { " + APPROVAL + " db.query(\"UPDATE customer SET status = 'X' WHERE id = ?\"); }\n}\n";
    assertThat(run(svc).problems()).isEmpty();
  }

  @Test
  @DisplayName("规则 16（#177 复审 🔴B）：INSERT … ON DUPLICATE KEY UPDATE recon_diff 撞上已有行会改它，也按层查——锁了出金单之后记差异、没锁守护层 → 报；"
      + "普通 INSERT 只插新行不算；表名解析")
  void 改差异_插入撞上已有行() {
    String odku = "db.query(\"INSERT INTO recon_diff (ref_no, customer_id, seen_count) VALUES (?, ?, 1) ON DUPLICATE KEY UPDATE seen_count = seen_count + 1\");";
    String svc = "class Svc { Db db;\n @Transactional void entry() {\n " + WALLET + " // W\n " + odku + " // D\n }\n}\n";
    Result r = run(svc);
    assertThat(r.problems()).as("改差异（规则 16）+ 插带客户外键的行（规则 17）各一条").hasSize(2);
    assertThat(r.problems()).anySatisfy(p -> assertThat(p).startsWith(LockOrder.R_WRITE).contains("「钱包」", "「对账差异」recon_diff", at(svc, "// D")));
    assertThat(r.problems()).anySatisfy(p -> assertThat(p).startsWith(LockOrder.R_FK).contains("「钱包」", "写 recon_diff", at(svc, "// D")));
    String plain = "class Svc { Db db;\n @Transactional void entry() {\n " + WALLET + "\n db.query(\"INSERT INTO recon_diff (ref_no, customer_id) VALUES (?, ?)\");\n }\n}\n";
    assertThat(run(plain).problems()).as("普通 INSERT 不算改差异（规则 16），只报外键（规则 17）").singleElement().asString().startsWith(LockOrder.R_FK);
    assertThat(LockOrder.upsertTable("INSERT IGNORE INTO crm.recon_diff (a) VALUES (?) ON DUPLICATE KEY UPDATE a = ?")).isEqualTo("recon_diff");
    assertThat(LockOrder.upsertTable("INSERT INTO recon_diff (a) VALUES (?)")).isNull();
    assertThat(LockOrder.writeLockTable("UPDATE recon_diff SET a = 1")).isEqualTo("recon_diff");
  }

  // ------------------------------------------------------------------ 规则 17（插带客户外键的行 / 改外键列 = 给客户行加共享锁）

  static final String NOTICE = "db.query(\"INSERT INTO customer_notice (customer_id, event) VALUES (?, ?)\");";

  @Test
  @DisplayName("规则 17 反例（#177 复审 E3、P1 的原样）：锁了钱包之后插站内信（外键给客户行加共享锁），本事务没先锁客户行")
  void 外键_钱包之后插子表() {
    String svc = "class Svc { Db db;\n @Transactional void entry() {\n " + WALLET + " // W\n " + NOTICE + " // N\n }\n}\n";
    one(run(svc), LockOrder.R_FK, "「钱包」", "写 customer_notice", at(svc, "// W"), at(svc, "// N"), "fx.Svc#entry");
  }

  @Test
  @DisplayName("规则 17：先锁客户行再锁钱包、插子表 → 不报；插子表是本事务第一句（在任何更低层之前）→ 不报")
  void 外键_守住() {
    String locked = "class Svc { Db db;\n @Transactional void entry() {\n " + CUSTOMER + "\n " + WALLET + "\n " + NOTICE + "\n }\n}\n";
    assertThat(run(locked).problems()).isEmpty();
    String first = "class Svc { Db db;\n @Transactional void entry() {\n " + NOTICE + "\n " + WALLET + "\n }\n}\n";
    assertThat(run(first).problems()).isEmpty();
  }

  @Test
  @DisplayName("规则 17：可证明没有客户的不算——外键列是字面量 NULL、没写外键列；改外键列成字面量 NULL 不算；客户自引用（换上级）算")
  void 外键_空值和自引用() {
    String nullCol = "class Svc { Db db;\n @Transactional void entry() {\n " + WALLET
        + "\n db.query(\"INSERT INTO recon_diff (server_day, customer_id, ref_no) VALUES (?, NULL, ?)\");\n }\n}\n";
    assertThat(run(nullCol).problems()).isEmpty();
    String noCol = "class Svc { Db db;\n @Transactional void entry() {\n " + WALLET + "\n db.query(\"INSERT INTO provider_callback (provider, event_id) VALUES (?, ?)\");\n }\n}\n";
    assertThat(run(noCol).problems()).isEmpty();
    String parent = "class Svc { Db db;\n @Transactional void entry() {\n " + WALLET + " // W\n db.query(\"UPDATE customer SET parent_ib_id = ?, updated_at = ? WHERE id = ?\"); // P\n }\n}\n";
    one(run(parent), LockOrder.R_FK, "「钱包」", "写 customer", at(parent, "// W"), at(parent, "// P"));
    String clear = "class Svc { Db db;\n @Transactional void entry() {\n " + WALLET + "\n db.query(\"UPDATE customer SET parent_ib_id = NULL WHERE id = ?\");\n }\n}\n";
    assertThat(run(clear).problems()).isEmpty();
  }

  @Test
  @DisplayName("规则 17 的解析：fkLockTable / insertValue / setValue")
  void 外键_解析() {
    assertThat(LockOrder.fkLockTable("INSERT INTO perf_event (event_type, customer_id) VALUES (?, ?)")).isEqualTo("perf_event");
    assertThat(LockOrder.fkLockTable("INSERT INTO perf_event (event_type, customer_id) VALUES (?, NULL)")).isNull();
    assertThat(LockOrder.fkLockTable("INSERT INTO perf_event (event_type, customer_id) SELECT ?, c.id FROM customer c")).isEqualTo("perf_event");
    assertThat(LockOrder.fkLockTable("INSERT INTO customer (email, parent_ib_id) VALUES (?, COALESCE(?, NULL))")).isEqualTo("customer");
    assertThat(LockOrder.fkLockTable("INSERT INTO customer (email) VALUES (?)")).isNull();
    assertThat(LockOrder.fkLockTable("UPDATE customer SET status = 'X' WHERE id = ?")).isNull();
    assertThat(LockOrder.fkLockTable("UPDATE customer c SET c.parent_ib_id = ? WHERE c.id = ?")).isEqualTo("customer");
    assertThat(LockOrder.fkLockTable("INSERT INTO fund_tx (customer_id) VALUES (?)")).as("fund_tx 没有外键").isNull();
    assertThat(LockOrder.setValue("UPDATE t SET a = f(1, 2), customer_id = ? WHERE id = ?", "customer_id")).isEqualTo("?");
    assertThat(LockOrder.insertValue("INSERT INTO t (a, b) VALUES ('x,y', ?)", "b")).isEqualTo("?");
  }
}
