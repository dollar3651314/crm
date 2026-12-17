package app.crm.arch;

import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.DoWhileLoopTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.ForLoopTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.WhileLoopTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/**
 * 锁顺序机器检查（项目地图第 4 节第 34 条；锁顺序不一致同类第 4 次，Amos 2026-12-12 同意按 C165 ③ 改成机器检查）。
 *
 * <p><b>做什么</b>：用 JDK 的 Java 编译器把生产代码完整解析、做类型归属（不用正则，ParserFirstTest），从每个方法出发沿调用链按代码先后走，
 * 在<b>事务里</b>记下每一处<b>加锁读</b>（字符串常量 / 拼接里有 {@code FOR UPDATE}、{@code FOR SHARE}、{@code LOCK IN SHARE MODE}）锁的是哪一层，
 * 后锁的层排在同一事务里已经锁过的层前面就报。<b>事务入口</b>：带 {@code @Transactional} 的方法、类上带 {@code @Transactional} 的类的方法、
 * {@code TransactionTemplate.execute / executeWithoutResult} 的 lambda，以及 {@link Registry#extraEntries} 里登记的。
 *
 * <p><b>规则</b>（报错带规则原文和"文件:行"）：
 * <ol>
 *   <li>{@link #R_ORDER}</li>
 *   <li>{@link #R_TABLE}</li>
 *   <li>{@link #R_SITE}</li>
 *   <li>{@link #R_PARSE}</li>
 *   <li>{@link #R_ENTRY}</li>
 *   <li>{@link #R_STALE}</li>
 *   <li>{@link #R_COMPILE}</li>
 * </ol>
 *
 * <p><b>怎么走调用链</b>（PR #24 联合审查 🟡1 后补的四样、PR #25 联合审查 🟡1 / 🟢2 / 🟢3 补的三样标了 ★，每样有只违反一条规则的反例和不该报的用例，LockOrderTest）：
 * <ul>
 *   <li>方法体里的调用、{@code new}、加锁读按在源码里<b>结束的位置</b>排先后（参数先于调用本身，{@code a().b()} 里 a 先于 b）；
 *       调到生产代码里的方法就进去接着走（递归的跳过）。调接口 / 可以被覆盖的方法时，生产代码里每一个覆盖它的实现都算可能，各自走一遍、取锁到的最高层。
 *       {@code REQUIRES_NEW} 的方法在事务里被调时照样展开（外层拿着的锁这时没放，照样要守顺序）。</li>
 *   <li>★ <b>循环走两遍</b>（for、增强 for、while、do-while）：第二遍带着第一遍锁到的最高层，"第二圈回头锁低层"会报。
 *       增强 for 的集合表达式、普通 for 的初始化只算一次（在循环外）。</li>
 *   <li>★ <b>lambda、方法引用按真正执行的地方算</b>：
 *       <ul>
 *         <li>作为参数交给<b>生产代码</b>里的方法：记成被调方法那个参数的值，被调方法里调这个参数（{@code afterLocked.accept(a)}）的地方才展开，
 *             带着被调方法当时已经锁到的层；被调方法把它再传给别的方法照样跟着走。被调方法既没调它、也没把它传出去（存进字段、只调它的 default 方法等）
 *             看不出什么时候执行：保守处理，在被调方法<b>结束的地方</b>展开，带着被调方法锁到的层。</li>
 *         <li>作为参数交给<b>库方法</b>（{@code forEach}、stream、{@code jdbc.query} 等）：在这次调用的地方展开，<b>走两遍</b>（可能被调多次）。
 *             ★ <b>同一条调用链</b>（{@code ids.stream().peek(this::lockCustomer).forEach(this::lockApproval)}，后一段的接收者就是前一段的调用）上
 *             每一段库方法的 lambda / 方法引用按段的先后合成一个循环体，在链尾展开、走两遍（stream 运行时按元素交错执行，和批量领取死锁同形）；</li>
 *         <li>★ <b>只执行一次的库方法走一遍</b>：{@link #ONCE_TYPES}（{@code Optional}、{@code OptionalInt / Long / Double}、{@code Objects} 的全部方法）、
 *             {@code Map} 及其子类型的 {@link #ONCE_MAP_METHODS}（{@code computeIfAbsent / computeIfPresent / compute / merge}）。
 *             一条链上有一段不在名单里就整条走两遍（{@code list.stream().filter(f).findFirst().ifPresent(g)} 按两遍算，宁可多报）。名单外的库方法一律走两遍。</li>
 *         <li>交给 {@code TransactionTemplate.execute / executeWithoutResult}：只走一遍；外面没有事务时这是一个新事务（从空状态走、走完锁都放了），
 *             外面已经在事务里时并进外层事务（带着外层的锁）。所以"循环里每张单一个 {@code tx.execute}"不算一个事务锁多张。</li>
 *         <li>★ <b>有效 final 的局部变量</b>里的 lambda / 方法引用（{@code Consumer<Long> f = id -> ...; c.reject(id, f);}）：按直接传参处理；
 *             直接调它（{@code f.accept(x)}）按调用的地方展开。这个变量被重新赋值、有别的用法（作为返回值、存进字段、调它的 default 方法如 {@code andThen}），
 *             或者一次都没用到的，退回下一条。</li>
 *         <li>不是直接作为参数（赋给字段、作为返回值、上面退回的局部变量）：按它在源码里出现的位置算（看不出什么时候执行）。</li>
 *       </ul></li>
 *   <li>★ <b>同步事件监听</b>：{@code publishEvent(x)} 的地方，把参数类型对得上的 {@code @EventListener} 方法（不含 {@code @TransactionalEventListener}、
 *       {@code @Async} 的）当作在这里调用展开，带着发布方已经持有的锁；监听器自己带 {@code @Transactional}（并进发布方的事务）也一样。
 *       监听器同时也照常作为入口（如果它是）从空状态走一遍。</li>
 *   <li>★ <b>事务外的加锁读不算</b>：从不在事务里的方法（例如 controller）出发也走，调到带 {@code @Transactional} 的方法、{@code tx.execute} 才算进了事务；
 *       事务外执行的加锁读不计层（autocommit，语句结束锁就放），只在事务外走到的按规则 5 报。</li>
 * </ul>
 *
 * <p><b>查不到的（靠审查和真并发用例）</b>：
 * <ul>
 *   <li>只按"层"比，不按行比——同一层里先锁哪一行（多张审批单按单号排）由 {@code LockingReadTest} 规则 4 管；</li>
 *   <li>分支（if / else、try / catch）按源码先后都算走到（宁可多报）；</li>
 *   <li>同一条调用链里中间有终结操作再接着调的（{@code ids.stream().map(f).toList().forEach(g)}：运行时 f 全部执行完才执行 g）也按交错算（宁可多报）；
 *       链拆成几个语句、中间用局部变量接着的（{@code Stream<Long> s = ids.stream().peek(f); s.forEach(g);}）不合并，各段各自走两遍（会漏报）；</li>
 *   <li>{@code UPDATE / INSERT / DELETE} 本身加的行锁、外键检查加的共享锁不算（只看加锁读）；</li>
 *   <li><b>反射</b>（{@code Method.invoke}、按名字找 bean）调起来的链看不到；{@code @Async}、{@code @TransactionalEventListener}、定时任务、
 *       MQ 之类框架调起来的也看不到入口——这种加锁读走不到任何事务入口，会按规则 5 报，要在 {@link Registry#extraEntries} 登记（登记后从空状态走）；</li>
 *   <li>lambda / 方法引用先存进<b>字段</b>（包括构造参数存进字段、在另一个方法里调）、被重新赋值的局部变量、作为返回值传出去以后再调：
 *       按出现的位置或被调方法结束的地方算，不一定是真正执行的时刻；
 *       {@code @EventListener} 用 {@code classes} 属性指定事件类型（方法没有参数）的、发布 {@code PayloadApplicationEvent} 的不认；</li>
 *   <li>同一个类里自己调自己带 {@code @Transactional} 的方法（不经过 Spring 代理，运行时不开事务）这里按开了事务算；</li>
 *   <li>同一事务里锁过某一行、后面又锁"更低层"但其实是已经锁着的同一行也会报（要么改代码顺序，要么交 Amos 定，不在这里开例外）。</li>
 * </ul>
 */
final class LockOrder {
  static final String R_ORDER = "规则 1（锁顺序）：同一事务里按全局锁顺序加锁，后锁的层不能排在已经锁过的层前面";
  static final String R_TABLE = "规则 2（登记表）：加锁读锁的表必须登记在全局锁顺序里（LockOrder.ORDER，和项目地图第 4 节第 34 条同一张表）";
  static final String R_SITE = "规则 3（同表多层）：一张表在全局锁顺序里有几层时，锁它的每个方法都要在 SITES 里登记属于哪一层";
  static final String R_PARSE = "规则 4（看得出锁哪张表）：加锁读要能被 SQL 解析器解析，并写明 FOR UPDATE / SHARE OF 别名、别名在 FROM / JOIN 里";
  static final String R_ENTRY = "规则 5（事务入口）：每一处加锁读都要能从事务入口（@Transactional 方法、TransactionTemplate 的 lambda）沿调用链走到、在事务里执行；"
      + "框架调起来、看不到调用链的（反射、@Async、定时任务……），在 EXTRA_ENTRIES 登记入口";
  static final String R_STALE = "规则 6（登记表有效）：SITES、EXTRA_ENTRIES 每一条都要用得到，层名要在全局锁顺序里";
  static final String R_COMPILE = "规则 7（解析完整）：被检代码要能完整编译解析（类路径不全时检查会漏，宁可报错）";

  /** 全局锁顺序的一层：名字、这一层锁的表 */
  record Level(String name, Set<String> tables) {}

  /**
   * 全局锁顺序（从先到后；和项目地图第 4 节第 34 条一字不差地对应，改一边要改另一边）。
   * 同一张表出现在两层（staff：超管集合、员工行）的，锁它的方法要在 {@link #SITES} 登记。没有加锁读的层（会话行、审批步骤）也列出来，
   * 以后加了加锁读不用再改这张表。
   */
  static final List<Level> ORDER = List.of(
      new Level("超管集合", Set.of("staff")),
      new Level("角色行", Set.of("role")),
      new Level("角色权限点", Set.of("role_permission")),
      new Level("员工行", Set.of("staff")),
      new Level("会话行", Set.of("admin_session")),
      new Level("客户行", Set.of("customer")),
      // 第 3 批 B3-2 登记（项目地图第 34 条外包 85f9114 已按这个位置写）：技术方案 5.5 续"钱包行 → 出金单 → 审批单 → 挂起原因行"，5.7 第一次入金"先锁客户行"，所以在客户行之后、审批单之前
      new Level("钱包", Set.of("wallet")),
      new Level("认证单", Set.of("kyc_application")),
      new Level("审批单", Set.of("approval")),
      new Level("审批步骤 / 挂起原因", Set.of("approval_step", "approval_suspend")),
      new Level("提醒邮箱", Set.of("alert_recipient")),
      new Level("MT5 登录号池", Set.of("mt_login_pool")));

  /** 同表多层的加锁点：方法（类的二进制名#方法名）→ 层名 */
  static final Map<String, String> SITES = Map.of(
      "app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins", "超管集合",
      "app.crm.admin.auth.StaffAuthRepo#lockSuperAdminRows", "超管集合",
      "app.crm.admin.auth.StaffAuthRepo#byIdForUpdate", "员工行",
      "app.crm.admin.auth.StaffAuthRepo#reviewerForShare", "员工行");

  /** WalletOpsImpl 六个记账函数登记成事务入口的原因：契约 A 要求必须在调用方事务里调（requireTx 强制）；B3-2 时生产代码还没有调用方；Amos 2026-12-17 同意；B3-3 回调合并后删掉这 6 条 */
  static final String WALLET_OPS_NO_CALLER = "契约 A 要求必须在调用方事务里调（requireTx 强制）；B3-2 时生产代码还没有调用方；Amos 2026-12-17 同意；B3-3 回调合并后删掉这 6 条";

  /**
   * 看不到调用链的事务入口：方法（类的二进制名#方法名）→ 原因。
   * 现在只有契约 A 的六个记账函数（契约 A 要求必须在调用方事务里调（requireTx 强制）；B3-2 时生产代码还没有调用方；Amos 2026-12-17 同意；B3-3 回调合并后删掉这 6 条）。
   */
  static final Map<String, String> EXTRA_ENTRIES = Map.of(
      "app.crm.funds.internal.WalletOpsImpl#credit", WALLET_OPS_NO_CALLER,
      "app.crm.funds.internal.WalletOpsImpl#freeze", WALLET_OPS_NO_CALLER,
      "app.crm.funds.internal.WalletOpsImpl#unfreeze", WALLET_OPS_NO_CALLER,
      "app.crm.funds.internal.WalletOpsImpl#settleFrozen", WALLET_OPS_NO_CALLER,
      "app.crm.funds.internal.WalletOpsImpl#claw", WALLET_OPS_NO_CALLER,
      "app.crm.funds.internal.WalletOpsImpl#debit", WALLET_OPS_NO_CALLER);

  record Registry(List<Level> order, Map<String, String> sites, Map<String, String> extraEntries) {
    static Registry production() {
      return new Registry(ORDER, SITES, EXTRA_ENTRIES);
    }

    String orderText() {
      StringBuilder b = new StringBuilder();
      for (Level l : order) b.append(b.isEmpty() ? "" : " → ").append(l.name());
      return b.toString();
    }
  }

  /** 分析结果：违规（每条一行）、扫到的加锁点数、入口数 */
  record Result(List<String> problems, int lockSites, int entries) {}

  // ------------------------------------------------------------------ 内部结构

  private enum Kind {
    /** 加锁读 */
    LOCK,
    /** 调用（方法、构造器、不是参数的方法引用） */
    CALL,
    /** 调函数式参数（{@code afterLocked.accept(a)}） */
    PARAM,
    /** 循环体（走两遍） */
    LOOP,
    /** 不是参数的 lambda：按出现的位置执行一次 */
    INLINE
  }

  /**
   * 方法体 / lambda 体 / 循环体里的一件事，pos 是结束位置。CALL 的 args 每个位置是：lambda（{@link MInfo}）、方法引用（{@link ExecutableElement}）、
   * 函数式参数（{@link VariableElement}）或 null。
   */
  private static final class Event {
    final Kind kind;
    final long pos;
    final String where;
    String sql;
    ExecutableElement target;
    List<Object> args = List.of();
    boolean txTemplate;
    TypeMirror published;
    VariableElement param;
    MInfo body;
    /** 同一条调用链（{@code a.stream().peek(f).forEach(g)}）里排在它前面的调用；chained = 它后面还接着调用（库方法的 lambda 留到链尾一起展开） */
    List<Event> chain = List.of();
    boolean chained;

    Event(Kind kind, long pos, String where) {
      this.kind = kind;
      this.pos = pos;
      this.where = where;
    }
  }

  /** 一个方法（或 lambda 体、循环体：lambda = true / loop = true，el、key 用所在的方法） */
  private static final class MInfo {
    final ExecutableElement el;
    final String key;
    final String where;
    final List<Event> events = new ArrayList<>();
    /** 带 @Transactional（方法或类上） */
    boolean tx;
    /** 调了 TransactionTemplate.execute / executeWithoutResult */
    boolean template;
    boolean extra;
    /** 同步 @EventListener 监听的事件类型（不是监听器为 null） */
    TypeMirror listens;
    final boolean lambda;

    MInfo(ExecutableElement el, String key, String where, boolean lambda) {
      this.el = el;
      this.key = key;
      this.where = where;
      this.lambda = lambda;
    }

    boolean entry() {
      return tx || template || extra;
    }
  }

  /** 加锁点：所在方法、位置、SQL；解析出的层（-1 = 有问题，problem 写原因） */
  private record Site(String method, String where, String sql, int level, String table) {}

  /** 走到某处时锁到的最高层，以及在哪儿锁的 */
  private record State(int level, String where) {}

  /** 走的时候一个函数式参数的值：lambda（MInfo，带它定义时所在方法的参数值 env）或方法引用（ExecutableElement） */
  private record Bound(Object fn, Map<VariableElement, List<Bound>> env) {}

  private static final Set<String> TX_TEMPLATES = Set.of(
      "org.springframework.transaction.support.TransactionTemplate", "org.springframework.transaction.support.TransactionOperations");
  private static final Set<String> TX_ANNOTATIONS = Set.of(
      "org.springframework.transaction.annotation.Transactional", "jakarta.transaction.Transactional");
  /** 只执行一次的库方法（见 {@link Walker#once}；文件头"怎么走调用链"） */
  static final Set<String> ONCE_TYPES = Set.of("java.util.Optional", "java.util.OptionalInt", "java.util.OptionalLong", "java.util.OptionalDouble", "java.util.Objects");
  static final Set<String> ONCE_MAP_METHODS = Set.of("computeIfAbsent", "computeIfPresent", "compute", "merge");
  private static final String EVENT_LISTENER = "org.springframework.context.event.EventListener";
  private static final String ASYNC = "org.springframework.scheduling.annotation.Async";
  private static final Set<String> PUBLISHERS = Set.of("org.springframework.context.ApplicationEventPublisher", "org.springframework.context.ApplicationContext",
      "org.springframework.context.ConfigurableApplicationContext", "org.springframework.context.support.AbstractApplicationContext");

  // ------------------------------------------------------------------ 入口

  /**
   * 分析一组源码（相对路径 → 内容，例如 {@code app/crm/kyc/internal/KycService.java}）。classpath 给编译用（Spring 等依赖）。
   */
  static Result analyze(Map<String, String> sources, String classpath, Registry reg) {
    List<String> problems = new ArrayList<>();
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    List<JavaFileObject> objs = new ArrayList<>();
    sources.forEach((name, src) -> objs.add(new SimpleJavaFileObject(URI.create("string:///" + name), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return src;
      }
    }));
    List<String> errors = new ArrayList<>();
    JavacTask task = (JavacTask) jc.getTask(null, null, d -> {
      if (d.getKind() == Diagnostic.Kind.ERROR) {
        String src = d.getSource() == null ? "?" : d.getSource().toUri().getPath().substring(1);
        errors.add(src + ":" + d.getLineNumber() + " " + d.getMessage(Locale.ROOT));
      }
    }, List.of("-proc:none", "-implicit:none", "-Xlint:none", "-classpath", classpath), null, objs);
    Iterable<? extends CompilationUnitTree> units;
    try {
      units = task.parse();
      task.analyze();
    } catch (java.io.IOException e) {
      return new Result(List.of(R_COMPILE + "：" + e), 0, 0);
    }
    for (String e : errors) problems.add(R_COMPILE + "：" + e);
    if (!errors.isEmpty()) return new Result(problems, 0, 0);

    Trees trees = Trees.instance(task);
    Elements elements = task.getElements();
    Types types = task.getTypes();
    Map<ExecutableElement, MInfo> methods = new LinkedHashMap<>();
    List<MInfo> bodies = new ArrayList<>();
    Set<VariableElement> usedParams = new HashSet<>();
    List<String> orphans = new ArrayList<>();
    Map<VariableElement, Object> localFns = new HashMap<>();
    for (CompilationUnitTree cu : units) {
      String file = cu.getSourceFile().toUri().getPath().substring(1);
      Collector c = new Collector(cu, file, trees, elements, methods, bodies, usedParams, orphans, localFns);
      c.scan(cu, null);
      c.finish();
    }
    Map<String, List<MInfo>> byName = new HashMap<>();
    for (MInfo m : methods.values()) byName.computeIfAbsent(m.el.getSimpleName().toString(), k -> new ArrayList<>()).add(m);
    for (MInfo m : bodies) m.events.sort(Comparator.comparingLong(e -> e.pos));

    // 加锁点 → 层
    Set<String> usedSites = new HashSet<>();
    Map<Event, Site> sites = new LinkedHashMap<>();
    for (MInfo m : bodies) {
      for (Event e : m.events) {
        if (e.kind != Kind.LOCK) continue;
        sites.put(e, site(m.key, e, reg, problems, usedSites));
      }
    }
    for (String o : orphans) problems.add(R_ENTRY + "：" + o);

    // 入口
    Set<String> usedExtra = new HashSet<>();
    int entries = 0;
    for (MInfo m : methods.values()) {
      if (reg.extraEntries().containsKey(m.key)) {
        m.extra = true;
        usedExtra.add(m.key);
      }
      if (m.entry()) entries++;
    }

    // 沿调用链走：先从事务入口（报错里的"入口"写它），再从其余每个方法（不在事务里，调到 @Transactional / tx.execute 才进事务）
    Walker w = new Walker(methods, byName, elements, types, sites, reg, problems, usedParams, localFns);
    for (MInfo m : methods.values()) if (m.entry()) w.walk(m, null, m.tx || m.extra, Map.of(), new ArrayDeque<>(), m);
    for (MInfo m : methods.values()) if (!m.entry()) w.walk(m, null, false, Map.of(), new ArrayDeque<>(), m);

    for (Map.Entry<Event, Site> s : sites.entrySet()) {
      if (s.getValue().level() >= 0 && !w.reached.contains(s.getKey())) {
        problems.add(R_ENTRY + "：" + s.getValue().where() + " 的加锁读（" + s.getValue().method() + "）走不到任何事务入口");
      }
    }
    for (String k : reg.sites().keySet()) {
      if (!usedSites.contains(k)) problems.add(R_STALE + "：SITES 里的 " + k + " 没有对应的加锁读");
    }
    for (Map.Entry<String, String> k : reg.sites().entrySet()) {
      if (reg.order().stream().noneMatch(l -> l.name().equals(k.getValue()))) problems.add(R_STALE + "：SITES 里 " + k.getKey() + " 的层名「" + k.getValue() + "」不在全局锁顺序里");
    }
    for (String k : reg.extraEntries().keySet()) {
      if (!usedExtra.contains(k)) problems.add(R_STALE + "：EXTRA_ENTRIES 里的 " + k + " 不是生产代码里的方法");
    }
    return new Result(problems, sites.size(), entries);
  }

  /** 一处加锁读属于哪一层；有问题的写进 problems，返回 level = -1 */
  private static Site site(String method, Event e, Registry reg, List<String> problems, Set<String> usedSites) {
    String table = lockedTable(e.sql);
    if (table == null) {
      problems.add(R_PARSE + "：" + e.where + "（" + method + "）：" + e.sql);
      return new Site(method, e.where, e.sql, -1, null);
    }
    List<Integer> idx = new ArrayList<>();
    for (int i = 0; i < reg.order().size(); i++) if (reg.order().get(i).tables().contains(table)) idx.add(i);
    if (idx.isEmpty()) {
      problems.add(R_TABLE + "：" + e.where + "（" + method + "）锁了 " + table + "，全局锁顺序里没有这张表");
      return new Site(method, e.where, e.sql, -1, table);
    }
    if (idx.size() == 1) return new Site(method, e.where, e.sql, idx.get(0), table);
    String lv = reg.sites().get(method);
    if (lv != null) {
      usedSites.add(method);
      for (int i : idx) if (reg.order().get(i).name().equals(lv)) return new Site(method, e.where, e.sql, i, table);
    }
    StringBuilder names = new StringBuilder();
    for (int i : idx) names.append(names.isEmpty() ? "" : "、").append(reg.order().get(i).name());
    problems.add(R_SITE + "：" + e.where + "（" + method + "）锁了 " + table + "，它在全局锁顺序里有 " + names + " 几层，SITES 里没登记这个方法属于哪一层"
        + (lv == null ? "" : "（登记的「" + lv + "」不是锁这张表的层）"));
    return new Site(method, e.where, e.sql, -1, table);
  }

  // ------------------------------------------------------------------ SQL

  /** 规范化空白（不用正则） */
  static String squash(String s) {
    StringBuilder b = new StringBuilder();
    boolean space = false;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (Character.isWhitespace(c)) {
        space = !b.isEmpty();
      } else {
        if (space) b.append(' ');
        space = false;
        b.append(c);
      }
    }
    return b.toString();
  }

  /** 按标识符切词（大写），不用正则 */
  static List<String> words(String s) {
    List<String> out = new ArrayList<>();
    StringBuilder b = new StringBuilder();
    for (int i = 0; i <= s.length(); i++) {
      char c = i < s.length() ? s.charAt(i) : ' ';
      if (Character.isLetterOrDigit(c) || c == '_') {
        b.append(Character.toUpperCase(c));
      } else if (!b.isEmpty()) {
        out.add(b.toString());
        b.setLength(0);
      }
    }
    return out;
  }

  /** 是不是加锁读：词序列里有 FOR UPDATE、FOR SHARE、LOCK IN SHARE MODE */
  static boolean isLock(String s) {
    List<String> w = words(s);
    for (int i = 0; i + 1 < w.size(); i++) {
      if (w.get(i).equals("FOR") && (w.get(i + 1).equals("UPDATE") || w.get(i + 1).equals("SHARE"))) return true;
      if (i + 3 < w.size() && w.get(i).equals("LOCK") && w.get(i + 1).equals("IN") && w.get(i + 2).equals("SHARE") && w.get(i + 3).equals("MODE")) return true;
    }
    return false;
  }

  private static String unquote(String n) {
    return n == null ? null : n.replace("`", "").replace("\"", "");
  }

  /** 用 JSqlParser 认这条加锁读锁的是哪张表（小写、去反引号和库名）；认不出返回 null */
  static String lockedTable(String sql) {
    net.sf.jsqlparser.statement.Statement st;
    try {
      st = net.sf.jsqlparser.parser.CCJSqlParserUtil.parse(sql);
    } catch (net.sf.jsqlparser.JSQLParserException | RuntimeException e) {
      return null;
    }
    if (!(st instanceof net.sf.jsqlparser.statement.select.PlainSelect p) || p.getForMode() == null) return null;
    List<net.sf.jsqlparser.schema.Table> tables = new ArrayList<>();
    List<net.sf.jsqlparser.statement.select.FromItem> items = new ArrayList<>();
    if (p.getFromItem() != null) items.add(p.getFromItem());
    if (p.getJoins() != null) for (var j : p.getJoins()) items.add(j.getFromItem());
    for (var f : items) {
      if (!(f instanceof net.sf.jsqlparser.schema.Table t)) return null;
      tables.add(t);
    }
    var of = p.getForUpdateTable();
    if (of == null) return tables.size() == 1 ? unquote(tables.get(0).getName()).toLowerCase(Locale.ROOT) : null;
    if (of.getSchemaName() != null) return null;
    String alias = unquote(of.getName());
    String hit = null;
    for (var t : tables) {
      String name = t.getAlias() == null ? unquote(t.getName()) : unquote(t.getAlias().getName());
      if (name.equalsIgnoreCase(alias)) {
        if (hit != null) return null;
        hit = unquote(t.getName()).toLowerCase(Locale.ROOT);
      }
    }
    return hit;
  }

  // ------------------------------------------------------------------ 收集方法体里的事件

  private static final class Collector extends TreePathScanner<Void, Void> {
    private final CompilationUnitTree cu;
    private final String file;
    private final Trees trees;
    private final Elements elements;
    private final SourcePositions pos;
    private final Map<ExecutableElement, MInfo> methods;
    private final List<MInfo> bodies;
    private final Set<VariableElement> usedParams;
    private final List<String> orphans;
    /** 当前收事件的地方：方法体、lambda 体、循环体（类体里为 NONE） */
    private final Deque<MInfo> cur = new ArrayDeque<>();
    /** 当前所在的方法（类体里为 NONE） */
    private final Deque<MInfo> real = new ArrayDeque<>();
    /** 当前类是不是整个类带 @Transactional */
    private final Deque<Boolean> classTx = new ArrayDeque<>();
    /** 直接作为参数的 lambda（→ 它的体）、方法引用（→ 引用的方法） */
    private final Map<Tree, Object> fnArgs = new HashMap<>();
    /** 指向方法参数的标识符 */
    private final Map<Tree, VariableElement> paramIds = new HashMap<>();
    /** 局部变量 = lambda / 方法引用（{@code Consumer<Long> f = id -> ...;}）：变量 → lambda 体（MInfo）或引用的方法；没被重新赋值、只被直接传参或调用时才留着 */
    private final Map<VariableElement, Object> localFns;
    /** 留不住时（被重新赋值、作为返回值 / 存进字段等别的用法）退回"按定义的位置执行一次"的事件，以及它所在的体 */
    private final Map<VariableElement, Event> fallback = new LinkedHashMap<>();
    private final Map<VariableElement, MInfo> fallbackIn = new HashMap<>();
    private final Set<VariableElement> reassigned = new HashSet<>();
    /** 指向上面那种局部变量的标识符；handled = 直接传参或调抽象方法的用法 */
    private final Map<Tree, VariableElement> localIds = new HashMap<>();
    private final Set<Tree> handled = new HashSet<>();
    /** 调用 → 事件（认同一条调用链用） */
    private final Map<Tree, Event> invEvents = new HashMap<>();

    Collector(CompilationUnitTree cu, String file, Trees trees, Elements elements, Map<ExecutableElement, MInfo> methods, List<MInfo> bodies,
        Set<VariableElement> usedParams, List<String> orphans, Map<VariableElement, Object> localFns) {
      this.localFns = localFns;
      this.cu = cu;
      this.file = file;
      this.trees = trees;
      this.elements = elements;
      this.pos = trees.getSourcePositions();
      this.methods = methods;
      this.bodies = bodies;
      this.usedParams = usedParams;
      this.orphans = orphans;
    }

    private String where(Tree t) {
      return file + ":" + cu.getLineMap().getLineNumber(pos.getStartPosition(cu, t));
    }

    private long end(Tree t) {
      return pos.getEndPosition(cu, t);
    }

    private MInfo method() {
      return cur.peek();
    }

    private boolean inMethod() {
      MInfo m = cur.peek();
      return m != null && m != NONE;
    }

    /** 新开一段体（lambda 体、循环体），属于当前方法 */
    private MInfo body(Tree n, boolean lambda) {
      MInfo r = real.peek();
      MInfo b = new MInfo(r.el, r.key, where(n), lambda);
      bodies.add(b);
      return b;
    }

    @Override
    public Void visitClass(ClassTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      cur.push(NONE);
      real.push(NONE);
      classTx.push(e != null && txAnnotation(e) != null);
      try {
        return super.visitClass(node, v);
      } finally {
        cur.pop();
        real.pop();
        classTx.pop();
      }
    }

    @Override
    public Void visitMethod(MethodTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      if (!(e instanceof ExecutableElement x)) return super.visitMethod(node, v);
      MInfo m = new MInfo(x, key(elements, x), where(node), false);
      m.tx = txAnnotation(x) != null || (Boolean.TRUE.equals(classTx.peek()) && x.getKind() == ElementKind.METHOD);
      if (annotation(x, EVENT_LISTENER) && !annotation(x, ASYNC) && !annotation(x.getEnclosingElement(), ASYNC) && !x.getParameters().isEmpty()) {
        m.listens = x.getParameters().get(0).asType();
      }
      methods.put(x, m);
      bodies.add(m);
      cur.push(m);
      real.push(m);
      try {
        return super.visitMethod(node, v);
      } finally {
        cur.pop();
        real.pop();
      }
    }

    // ---------------------------------------------------------------- 循环：体单独收，走两遍

    private MInfo enterLoop(Tree n) {
      MInfo b = body(n, false);
      cur.push(b);
      return b;
    }

    private void leaveLoop(Tree n, MInfo b) {
      cur.pop();
      Event e = new Event(Kind.LOOP, end(n), where(n));
      e.body = b;
      method().events.add(e);
    }

    @Override
    public Void visitForLoop(ForLoopTree n, Void v) {
      if (!inMethod()) return super.visitForLoop(n, v);
      scan(n.getInitializer(), v);
      MInfo b = enterLoop(n);
      try {
        scan(n.getCondition(), v);
        scan(n.getUpdate(), v);
        scan(n.getStatement(), v);
      } finally {
        leaveLoop(n, b);
      }
      return null;
    }

    @Override
    public Void visitEnhancedForLoop(EnhancedForLoopTree n, Void v) {
      if (!inMethod()) return super.visitEnhancedForLoop(n, v);
      scan(n.getExpression(), v);
      MInfo b = enterLoop(n);
      try {
        scan(n.getVariable(), v);
        scan(n.getStatement(), v);
      } finally {
        leaveLoop(n, b);
      }
      return null;
    }

    @Override
    public Void visitWhileLoop(WhileLoopTree n, Void v) {
      if (!inMethod()) return super.visitWhileLoop(n, v);
      MInfo b = enterLoop(n);
      try {
        return super.visitWhileLoop(n, v);
      } finally {
        leaveLoop(n, b);
      }
    }

    @Override
    public Void visitDoWhileLoop(DoWhileLoopTree n, Void v) {
      if (!inMethod()) return super.visitDoWhileLoop(n, v);
      MInfo b = enterLoop(n);
      try {
        return super.visitDoWhileLoop(n, v);
      } finally {
        leaveLoop(n, b);
      }
    }

    // ---------------------------------------------------------------- lambda、方法引用、调用

    /** 这个表达式是不是直接作为某次调用 / new 的参数 */
    private boolean isArg(Tree n) {
      TreePath parent = getCurrentPath().getParentPath();
      Tree p = parent == null ? null : parent.getLeaf();
      List<? extends ExpressionTree> as = p instanceof MethodInvocationTree mi ? mi.getArguments() : p instanceof NewClassTree nc ? nc.getArguments() : List.of();
      for (ExpressionTree a : as) if (a == n) return true;
      return false;
    }

    @Override
    public Void visitLambdaExpression(LambdaExpressionTree n, Void v) {
      if (!inMethod()) return super.visitLambdaExpression(n, v);
      MInfo b = body(n, true);
      cur.push(b);
      try {
        super.visitLambdaExpression(n, v);
      } finally {
        cur.pop();
      }
      Event e = new Event(Kind.INLINE, end(n), where(n));
      e.body = b;
      VariableElement local = localInit(n);
      if (isArg(n)) {
        fnArgs.put(n, b);
      } else if (local != null) {
        localFns.put(local, b);
        fallback.put(local, e);
        fallbackIn.put(local, method());
      } else {
        method().events.add(e);
      }
      return null;
    }

    /** 这个 lambda / 方法引用是不是局部变量的初始值（{@code Consumer<Long> f = ...;}）；是就返回那个变量 */
    private VariableElement localInit(Tree n) {
      TreePath parent = getCurrentPath().getParentPath();
      if (parent == null || !(parent.getLeaf() instanceof VariableTree vt) || vt.getInitializer() != n) return null;
      return trees.getElement(parent) instanceof VariableElement ve && ve.getKind() == ElementKind.LOCAL_VARIABLE ? ve : null;
    }

    /** 一个文件收完：留不住的局部 lambda / 方法引用退回按定义的位置执行一次 */
    void finish() {
      for (Map.Entry<VariableElement, Event> f : fallback.entrySet()) {
        VariableElement ve = f.getKey();
        // 被重新赋值、有别的用法（返回、存进字段、调 default 方法……），或者一次都没用到（保守：照旧当作在定义处执行，免得里面的加锁读变成"走不到入口"）
        boolean escapes = reassigned.contains(ve);
        boolean used = false;
        for (Map.Entry<Tree, VariableElement> id : localIds.entrySet()) {
          if (id.getValue() != ve) continue;
          used = true;
          if (!handled.contains(id.getKey())) escapes = true;
        }
        if (!used) escapes = true;
        if (escapes) {
          localFns.remove(ve);
          fallbackIn.get(ve).events.add(f.getValue());
        }
      }
    }

    @Override
    public Void visitAssignment(com.sun.source.tree.AssignmentTree node, Void v) {
      if (trees.getElement(new TreePath(getCurrentPath(), node.getVariable())) instanceof VariableElement ve && ve.getKind() == ElementKind.LOCAL_VARIABLE) reassigned.add(ve);
      return super.visitAssignment(node, v);
    }

    @Override
    public Void visitMemberReference(MemberReferenceTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      VariableElement local = inMethod() && e instanceof ExecutableElement ? localInit(node) : null;
      if (inMethod() && isArg(node) && e instanceof ExecutableElement x) {
        fnArgs.put(node, x);
      } else if (local != null) {
        Event ev = call(node, e, List.of());
        method().events.remove(ev);
        localFns.put(local, e);
        fallback.put(local, ev);
        fallbackIn.put(local, method());
      } else {
        call(node, e, List.of());
      }
      return super.visitMemberReference(node, v);
    }

    @Override
    public Void visitIdentifier(IdentifierTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      if (e instanceof VariableElement ve && ve.getKind() == ElementKind.PARAMETER) paramIds.put(node, ve);
      if (e instanceof VariableElement ve && localFns.containsKey(ve) && fallback.containsKey(ve)) localIds.put(node, ve);
      if (e instanceof VariableElement ve && ve.getConstantValue() instanceof String) string(node);
      return super.visitIdentifier(node, v);
    }

    private static ExpressionTree strip(ExpressionTree t) {
      while (t instanceof ParenthesizedTree p) t = p.getExpression();
      return t;
    }

    private Event call(Tree node, Element e, List<? extends ExpressionTree> args) {
      MInfo m = method();
      if (m == NONE || m == null || !(e instanceof ExecutableElement x)) return null;
      Event ev = new Event(Kind.CALL, end(node), where(node));
      ev.target = x;
      List<Object> as = new ArrayList<>();
      for (ExpressionTree a : args) {
        ExpressionTree t = strip(a);
        Object f = fnArgs.get(t);
        if (f == null && paramIds.get(t) != null) {
          f = paramIds.get(t);
          usedParams.add((VariableElement) f);
        }
        if (f == null && localIds.get(t) != null) {
          f = localIds.get(t);
          handled.add(t);
        }
        as.add(f);
      }
      ev.args = as;
      if (e.getEnclosingElement() instanceof TypeElement t) {
        String type = t.getQualifiedName().toString();
        if (TX_TEMPLATES.contains(type) && (x.getSimpleName().contentEquals("execute") || x.getSimpleName().contentEquals("executeWithoutResult"))) {
          ev.txTemplate = true;
          real.peek().template = true;
        }
        if (PUBLISHERS.contains(type) && x.getSimpleName().contentEquals("publishEvent") && !args.isEmpty()) {
          ev.published = trees.getTypeMirror(new TreePath(getCurrentPath(), args.get(0)));
        }
      }
      m.events.add(ev);
      return ev;
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      super.visitMethodInvocation(node, v);
      Event self = call(node, e, node.getArguments());
      if (self != null) {
        invEvents.put(node, self);
        // 同一条调用链：a.stream().peek(f).forEach(g) 的 forEach 记下前面的 stream、peek
        if (node.getMethodSelect() instanceof MemberSelectTree ms && invEvents.get(strip(ms.getExpression())) instanceof Event inner) {
          List<Event> ch = new ArrayList<>(inner.chain);
          ch.add(inner);
          self.chain = ch;
          inner.chained = true;
        }
      }
      // 调函数式参数：afterLocked.accept(a)（接口的抽象方法；default 方法看不出调没调它，不算用到，按"被调方法结束的地方"展开）
      if (inMethod() && e instanceof ExecutableElement x && x.getModifiers().contains(Modifier.ABSTRACT) && node.getMethodSelect() instanceof MemberSelectTree ms) {
        ExpressionTree recv = strip(ms.getExpression());
        VariableElement p = paramIds.get(recv);
        if (p != null) usedParams.add(p);
        if (p == null && localIds.get(recv) != null) {
          p = localIds.get(recv);
          handled.add(recv);
        }
        if (p != null) {
          Event ev = new Event(Kind.PARAM, end(node), where(node));
          ev.param = p;
          method().events.add(ev);
        }
      }
      return null;
    }

    @Override
    public Void visitNewClass(NewClassTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      super.visitNewClass(node, v);
      call(node, e, node.getArguments());
      return null;
    }

    /** 字符串表达式（字面量、拼接、常量）只在最外层认一次：父节点是 + 的不认 */
    private void string(Tree node) {
      TreePath parent = getCurrentPath().getParentPath();
      Tree p = parent == null ? null : parent.getLeaf();
      if (p instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) return;
      if (p instanceof ParenthesizedTree) return;
      String text = eval((ExpressionTree) node);
      if (text == null || !isLock(text)) return;
      String sql = squash(text);
      MInfo m = method();
      if (m == NONE || m == null) {
        // 字段初始值：编译期常量在用到它的地方按常量算，这里不重复；不是常量的看不出在哪儿执行
        if (p instanceof VariableTree vt && trees.getElement(parent) instanceof VariableElement ve && ve.getConstantValue() != null) return;
        orphans.add(where(node) + " 的加锁 SQL 不在任何方法里（放在非常量字段、初始化块里，看不出在哪儿执行）：" + sql);
        return;
      }
      Event ev = new Event(Kind.LOCK, end(node), where(node));
      ev.sql = sql;
      m.events.add(ev);
    }

    @Override
    public Void visitBinary(BinaryTree node, Void v) {
      if (node.getKind() == Tree.Kind.PLUS) string(node);
      return super.visitBinary(node, v);
    }

    @Override
    public Void visitParenthesized(ParenthesizedTree node, Void v) {
      string(node);
      return super.visitParenthesized(node, v);
    }

    @Override
    public Void visitLiteral(LiteralTree node, Void v) {
      if (node.getValue() instanceof String) string(node);
      return super.visitLiteral(node, v);
    }

    @Override
    public Void visitMemberSelect(MemberSelectTree node, Void v) {
      if (trees.getElement(getCurrentPath()) instanceof VariableElement ve && ve.getConstantValue() instanceof String) string(node);
      return super.visitMemberSelect(node, v);
    }

    /** 字符串表达式的值：字面量、+ 拼接、编译期常量照抄，别的（变量、方法调用）记成 ?；不是字符串返回 null */
    private String eval(ExpressionTree t) {
      if (t instanceof LiteralTree l) return l.getValue() == null ? null : String.valueOf(l.getValue());
      if (t instanceof ParenthesizedTree p) return eval(p.getExpression());
      if (t instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) {
        String l = eval(b.getLeftOperand());
        String r = eval(b.getRightOperand());
        if (l == null && r == null) return null;
        return (l == null ? " ? " : l) + (r == null ? " ? " : r);
      }
      if (t instanceof IdentifierTree || t instanceof MemberSelectTree) {
        Element e = trees.getElement(TreePath.getPath(cu, t));
        if (e instanceof VariableElement ve && ve.getConstantValue() != null) return String.valueOf(ve.getConstantValue());
      }
      return null;
    }
  }

  /** 类体里（不在方法里）的占位 */
  private static final MInfo NONE = new MInfo(null, "", "", false);

  static String key(Elements elements, ExecutableElement x) {
    TypeElement t = (TypeElement) x.getEnclosingElement();
    return elements.getBinaryName(t) + "#" + x.getSimpleName();
  }

  /** {@code @Transactional}（Spring 或 jakarta）；没有返回 null */
  static AnnotationMirror txAnnotation(Element e) {
    for (AnnotationMirror a : e.getAnnotationMirrors()) {
      Element t = a.getAnnotationType().asElement();
      if (t instanceof TypeElement te && TX_ANNOTATIONS.contains(te.getQualifiedName().toString())) return a;
    }
    return null;
  }

  /** 直接带着这个注解（不看元注解：@TransactionalEventListener 不算 @EventListener） */
  static boolean annotation(Element e, String type) {
    for (AnnotationMirror a : e.getAnnotationMirrors()) {
      if (a.getAnnotationType().asElement() instanceof TypeElement te && te.getQualifiedName().contentEquals(type)) return true;
    }
    return false;
  }

  // ------------------------------------------------------------------ 沿调用链走

  private static final class Walker {
    final Map<ExecutableElement, MInfo> methods;
    final Map<String, List<MInfo>> byName;
    final Elements elements;
    final Types types;
    final Map<Event, Site> sites;
    final Registry reg;
    final List<String> problems;
    final Set<VariableElement> usedParams;
    final List<MInfo> listeners = new ArrayList<>();
    final Set<Event> reached = new HashSet<>();
    final Map<String, State> memo = new HashMap<>();
    final Set<String> reported = new LinkedHashSet<>();
    final Map<ExecutableElement, List<MInfo>> targets = new HashMap<>();
    final Map<Object, Integer> ids = new IdentityHashMap<>();
    final Map<VariableElement, Object> localFns;
    final TypeMirror mapType;

    Walker(Map<ExecutableElement, MInfo> methods, Map<String, List<MInfo>> byName, Elements elements, Types types, Map<Event, Site> sites, Registry reg,
        List<String> problems, Set<VariableElement> usedParams, Map<VariableElement, Object> localFns) {
      this.localFns = localFns;
      TypeElement map = elements.getTypeElement("java.util.Map");
      this.mapType = map == null ? null : types.erasure(map.asType());
      this.methods = methods;
      this.byName = byName;
      this.elements = elements;
      this.types = types;
      this.sites = sites;
      this.reg = reg;
      this.problems = problems;
      this.usedParams = usedParams;
      for (MInfo m : methods.values()) if (m.listens != null) listeners.add(m);
    }

    /** 调这个方法可能执行到的生产代码：它本身（有方法体时）+ 生产代码里所有覆盖它的方法 */
    List<MInfo> targets(ExecutableElement t) {
      return targets.computeIfAbsent(t, x -> {
        List<MInfo> out = new ArrayList<>();
        MInfo self = methods.get(x);
        if (self != null) out.add(self);
        for (MInfo m : byName.getOrDefault(x.getSimpleName().toString(), List.of())) {
          if (m.el != x && m.el.getEnclosingElement() instanceof TypeElement te && elements.overrides(m.el, x, te)) out.add(m);
        }
        return out;
      });
    }

    int id(Object o) {
      return ids.computeIfAbsent(o, k -> ids.size() + 1);
    }

    String sig(Map<VariableElement, List<Bound>> env) {
      if (env.isEmpty()) return "";
      List<String> parts = new ArrayList<>();
      for (Map.Entry<VariableElement, List<Bound>> e : env.entrySet()) {
        StringBuilder b = new StringBuilder().append(id(e.getKey())).append('=');
        for (Bound x : e.getValue()) b.append(id(x.fn())).append('{').append(sig(x.env())).append('}');
        parts.add(b.toString());
      }
      parts.sort(null);
      return String.join(",", parts);
    }

    static State max(State a, State b) {
      if (a == null) return b;
      if (b == null) return a;
      return b.level() > a.level() ? b : a;
    }

    /** 走一个方法 / lambda 体 / 循环体：in 是进来时锁到的最高层，inTx 是不是在事务里，env 是函数式参数的值 */
    State walk(MInfo m, State in, boolean inTx, Map<VariableElement, List<Bound>> env, Deque<MInfo> stack, MInfo entry) {
      if (stack.contains(m)) return in;
      String mk = id(m) + "@" + (in == null ? "-" : in.level() + "|" + in.where()) + "@" + inTx + "@" + sig(env);
      if (memo.containsKey(mk)) return memo.get(mk);
      stack.push(m);
      State s = in;
      for (Event e : m.events) {
        switch (e.kind) {
          case LOCK -> s = lock(e, s, inTx, entry);
          case CALL -> s = call(e, s, inTx, env, stack, entry);
          case PARAM -> {
            State best = s;
            for (Bound b : resolve(e.param, env)) best = max(best, expand(b, s, inTx, stack, entry));
            s = best;
          }
          case LOOP -> {
            State first = walk(e.body, s, inTx, env, stack, entry);
            s = walk(e.body, first, inTx, env, stack, entry);
          }
          case INLINE -> s = expand(new Bound(e.body, env), s, inTx, stack, entry);
        }
      }
      stack.pop();
      memo.put(mk, s);
      return s;
    }

    State lock(Event e, State s, boolean inTx, MInfo entry) {
      // 事务外的加锁读：语句结束锁就放，不计层、不算走到入口
      if (!inTx) return s;
      Site site = sites.get(e);
      reached.add(e);
      if (site == null || site.level() < 0) return s;
      if (s != null && site.level() < s.level()) {
        String k = s.where() + "|" + site.where();
        if (reported.add(k)) {
          Level hi = reg.order().get(s.level());
          Level lo = reg.order().get(site.level());
          problems.add(R_ORDER + "（" + reg.orderText() + "）：入口 " + entry.key + "（" + entry.where + "）里先锁「" + hi.name() + "」（" + s.where()
              + "），后锁「" + lo.name() + "」" + site.table() + "（" + site.where() + "）");
        }
      }
      return s == null || site.level() > s.level() ? new State(site.level(), site.where()) : s;
    }

    /** 调生产代码里的一个方法：不在事务里调带 @Transactional 的 → 新事务（从空状态走，走完锁都放了）；没用到的函数式参数在它结束的地方展开 */
    State enter(MInfo t, State s, boolean inTx, Map<VariableElement, List<Bound>> tenv, Deque<MInfo> stack, MInfo entry) {
      boolean newTx = !inTx && t.tx;
      boolean tx = inTx || t.tx;
      State r = walk(t, newTx ? null : s, tx, tenv, stack, entry);
      for (Map.Entry<VariableElement, List<Bound>> be : tenv.entrySet()) {
        if (usedParams.contains(be.getKey())) continue;
        State at = r;
        for (Bound b : be.getValue()) r = max(r, expand(b, at, tx, stack, entry));
      }
      return newTx ? s : r;
    }

    State expand(Bound b, State s, boolean inTx, Deque<MInfo> stack, MInfo entry) {
      if (b.fn() instanceof MInfo body) return walk(body, s, inTx, b.env(), stack, entry);
      State r = s;
      if (b.fn() instanceof ExecutableElement x) for (MInfo t : targets(x)) r = max(r, enter(t, s, inTx, Map.of(), stack, entry));
      return r;
    }

    List<Bound> resolve(Object a, Map<VariableElement, List<Bound>> env) {
      if (a instanceof MInfo body) return List.of(new Bound(body, env));
      if (a instanceof ExecutableElement x) return List.of(new Bound(x, Map.of()));
      if (a instanceof VariableElement p && localFns.get(p) instanceof Object f) return resolve(f, env);
      if (a instanceof VariableElement p) return env.getOrDefault(p, List.of());
      return List.of();
    }

    /** 只执行一次（最多一次）的库方法：Optional / OptionalInt / OptionalLong / OptionalDouble 的全部方法、Objects 的全部方法，
     * Map 及其子类型的 computeIfAbsent / computeIfPresent / compute / merge */
    boolean once(ExecutableElement x) {
      if (!(x.getEnclosingElement() instanceof TypeElement t)) return false;
      if (ONCE_TYPES.contains(t.getQualifiedName().toString())) return true;
      return ONCE_MAP_METHODS.contains(x.getSimpleName().toString()) && mapType != null && types.isSubtype(types.erasure(t.asType()), mapType);
    }

    State call(Event e, State s, boolean inTx, Map<VariableElement, List<Bound>> env, Deque<MInfo> stack, MInfo entry) {
      State best = s;
      List<MInfo> ts = targets(e.target);
      for (MInfo t : ts) {
        // 实参里的 lambda / 方法引用 / 函数式参数 → 被调方法对应参数的值
        Map<VariableElement, List<Bound>> tenv = new LinkedHashMap<>();
        List<? extends VariableElement> params = t.el.getParameters();
        for (int i = 0; i < e.args.size(); i++) {
          if (e.args.get(i) == null || params.isEmpty()) continue;
          VariableElement p = i < params.size() ? params.get(i) : t.el.isVarArgs() ? params.get(params.size() - 1) : null;
          if (p == null) continue;
          List<Bound> bs = resolve(e.args.get(i), env);
          if (!bs.isEmpty()) tenv.computeIfAbsent(p, k -> new ArrayList<>()).addAll(bs);
        }
        best = max(best, enter(t, s, inTx, tenv, stack, entry));
      }
      if (ts.isEmpty() && e.txTemplate) {
        // TransactionTemplate：只执行一次；外面没有事务 → 新事务（从空状态走、走完锁都放了），有 → 并进外层
        List<Bound> fns = new ArrayList<>();
        for (Object a : e.args) if (a != null) fns.addAll(resolve(a, env));
        if (!fns.isEmpty()) {
          State start = inTx ? s : null;
          State r = start;
          for (Bound b : fns) r = max(r, expand(b, start, true, stack, entry));
          best = inTx ? max(best, r) : s;
        }
      } else if (!e.chained) {
        // 交给库方法的 lambda / 方法引用：在这次调用的地方执行。同一条调用链（a.stream().peek(f).forEach(g)）上每一段库方法的
        // lambda / 方法引用合成一个循环体（按段的先后），运行时按元素交错执行；链上有一段可能调多次就走两遍，全是只执行一次的库方法（ONCE）走一遍
        List<Event> segs = new ArrayList<>(e.chain);
        segs.add(e);
        List<List<Bound>> body = new ArrayList<>();
        boolean once = true;
        for (Event g : segs) {
          if (g.txTemplate || !targets(g.target).isEmpty()) continue;
          List<Bound> fns = new ArrayList<>();
          for (Object a : g.args) if (a != null) fns.addAll(resolve(a, env));
          if (fns.isEmpty()) continue;
          body.add(fns);
          if (!once(g.target)) once = false;
        }
        if (!body.isEmpty()) {
          State r = s;
          for (int pass = 0; pass < (once ? 1 : 2); pass++) {
            for (List<Bound> fns : body) {
              State next = r;
              for (Bound b : fns) next = max(next, expand(b, r, inTx, stack, entry));
              r = next;
            }
          }
          best = max(best, r);
        }
      }
      if (e.published != null) {
        // 同步 @EventListener：在发布的地方执行，带着发布方持有的锁
        TypeMirror ev = types.erasure(e.published);
        for (MInfo l : listeners) {
          TypeMirror lt = types.erasure(l.listens);
          if (types.isAssignable(ev, lt) || types.isAssignable(lt, ev)) best = max(best, enter(l, s, inTx, Map.of(), stack, entry));
        }
      }
      return best;
    }
  }
}
