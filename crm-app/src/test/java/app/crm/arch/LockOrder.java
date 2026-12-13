package app.crm.arch;

import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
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
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.util.Elements;
import javax.tools.Diagnostic;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/**
 * 锁顺序机器检查（项目地图第 4 节第 34 条；锁顺序不一致同类第 4 次，Amos 2026-12-12 同意按 C165 ③ 改成机器检查）。
 *
 * <p><b>做什么</b>：用 JDK 的 Java 编译器把生产代码完整解析、做类型归属（不用正则，ParserFirstTest），对每个<b>事务入口</b>
 * （带 {@code @Transactional} 的方法、类上带 {@code @Transactional} 的类的方法、调了 {@code TransactionTemplate.execute / executeWithoutResult} 的方法，
 * 以及 {@link Registry#extraEntries} 里登记的）沿调用链按代码先后走一遍，记下每一处<b>加锁读</b>（字符串常量 / 拼接里有 {@code FOR UPDATE}、
 * {@code FOR SHARE}、{@code LOCK IN SHARE MODE}）锁的是哪一层，后锁的层排在已经锁过的层前面就报。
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
 * <p><b>怎么走调用链</b>：方法体里的调用、{@code new}、方法引用（{@code repo::lock}）、lambda 体都按在源码里<b>结束的位置</b>排先后
 * （参数先于调用本身，{@code a().b()} 里 a 先于 b）；调到生产代码里的方法就进去接着走（层层展开，递归的跳过）。
 * 调的是接口 / 可以被覆盖的方法时，生产代码里每一个覆盖它的实现都算可能（例如 {@code ApprovalTypeHandler.lockSubject} 的各类型实现），
 * 各自从当前状态走一遍、取锁到的最高层。{@code REQUIRES_NEW} 的方法也照样展开（外层拿着的锁这时没放，照样要守顺序），同时它自己也是入口。
 *
 * <p><b>拦不住的（靠审查和真并发用例）</b>：只按"层"比，不按行比——同一层里先锁哪一行（多张审批单按单号排）由 {@code LockingReadTest} 规则 4 管；
 * 分支（if / else、try / catch）按源码先后都算走到（宁可多报）；循环只走一遍（第二圈回头锁低层看不出来）；
 * {@code UPDATE / INSERT / DELETE} 本身加的行锁、外键检查加的共享锁不算（只看加锁读）；反射、Spring 事件、{@code @Async} 之类框架调起来的
 * 调用链看不到——这种加锁读走不到任何入口，会按规则 5 报，要在 {@link Registry#extraEntries} 登记；
 * 同一事务里锁过某一行、后面又锁"更低层"但其实是已经锁着的同一行也会报（要么改代码顺序，要么交 Amos 定，不在这里开例外）。
 */
final class LockOrder {
  static final String R_ORDER = "规则 1（锁顺序）：同一事务里按全局锁顺序加锁，后锁的层不能排在已经锁过的层前面";
  static final String R_TABLE = "规则 2（登记表）：加锁读锁的表必须登记在全局锁顺序里（LockOrder.ORDER，和项目地图第 4 节第 34 条同一张表）";
  static final String R_SITE = "规则 3（同表多层）：一张表在全局锁顺序里有几层时，锁它的每个方法都要在 SITES 里登记属于哪一层";
  static final String R_PARSE = "规则 4（看得出锁哪张表）：加锁读要能被 SQL 解析器解析，并写明 FOR UPDATE / SHARE OF 别名、别名在 FROM / JOIN 里";
  static final String R_ENTRY = "规则 5（事务入口）：每一处加锁读都要能从事务入口（@Transactional 方法、调 TransactionTemplate 的方法）沿调用链走到；"
      + "框架调起来、看不到调用链的，在 EXTRA_ENTRIES 登记入口";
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
      new Level("认证单", Set.of("kyc_application")),
      new Level("MT5 改杠杆单", Set.of("mt_leverage_order")),
      new Level("审批单", Set.of("approval")),
      new Level("审批步骤 / 挂起原因", Set.of("approval_step", "approval_suspend")),
      new Level("MT5 登录号池", Set.of("mt_login_pool")));

  /** 同表多层的加锁点：方法（类的二进制名#方法名）→ 层名 */
  static final Map<String, String> SITES = Map.of(
      "app.crm.admin.auth.StaffAuthRepo#lockActiveSuperAdmins", "超管集合",
      "app.crm.admin.auth.StaffAuthRepo#lockSuperAdminRows", "超管集合",
      "app.crm.admin.auth.StaffAuthRepo#byIdForUpdate", "员工行",
      "app.crm.admin.auth.StaffAuthRepo#reviewerForShare", "员工行");

  /** 看不到调用链的事务入口：方法（类的二进制名#方法名）→ 原因。现在没有 */
  static final Map<String, String> EXTRA_ENTRIES = Map.of();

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

  /** 方法体里的一件事：加锁读（sql != null）或调用（target != null），pos 是结束位置 */
  private record Event(long pos, String where, String sql, ExecutableElement target) {}

  private static final class MInfo {
    final ExecutableElement el;
    final String key;
    final String where;
    final List<Event> events = new ArrayList<>();
    boolean entry;

    MInfo(ExecutableElement el, String key, String where) {
      this.el = el;
      this.key = key;
      this.where = where;
    }
  }

  /** 加锁点：所在方法、位置、SQL；解析出的层（-1 = 有问题，problem 写原因） */
  private record Site(String method, String where, String sql, int level, String table) {}

  /** 走到某处时锁到的最高层，以及在哪儿锁的 */
  private record State(int level, String where) {}

  private static final Set<String> TX_TEMPLATES = Set.of(
      "org.springframework.transaction.support.TransactionTemplate", "org.springframework.transaction.support.TransactionOperations");
  private static final Set<String> TX_ANNOTATIONS = Set.of(
      "org.springframework.transaction.annotation.Transactional", "jakarta.transaction.Transactional");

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
    Map<ExecutableElement, MInfo> methods = new LinkedHashMap<>();
    Map<String, List<MInfo>> byName = new HashMap<>();
    List<String> orphans = new ArrayList<>();
    for (CompilationUnitTree cu : units) {
      String file = cu.getSourceFile().toUri().getPath().substring(1);
      new Collector(cu, file, trees, elements, methods, orphans).scan(cu, null);
    }
    for (MInfo m : methods.values()) {
      byName.computeIfAbsent(m.el.getSimpleName().toString(), k -> new ArrayList<>()).add(m);
      m.events.sort(Comparator.comparingLong(Event::pos));
    }

    // 加锁点 → 层
    Set<String> usedSites = new HashSet<>();
    Map<Event, Site> sites = new LinkedHashMap<>();
    for (MInfo m : methods.values()) {
      for (Event e : m.events) {
        if (e.sql() == null) continue;
        Site s = site(m.key, e, reg, problems, usedSites);
        sites.put(e, s);
      }
    }
    for (String o : orphans) problems.add(R_ENTRY + "：" + o);

    // 入口
    Set<String> usedExtra = new HashSet<>();
    List<MInfo> entries = new ArrayList<>();
    for (MInfo m : methods.values()) {
      if (reg.extraEntries().containsKey(m.key)) {
        m.entry = true;
        usedExtra.add(m.key);
      }
      if (m.entry) entries.add(m);
    }

    // 沿调用链走
    Walker w = new Walker(methods, byName, elements, sites, reg, problems);
    for (MInfo m : entries) w.walk(m, null, new ArrayDeque<>(), m);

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
    return new Result(problems, sites.size(), entries.size());
  }

  /** 一处加锁读属于哪一层；有问题的写进 problems，返回 level = -1 */
  private static Site site(String method, Event e, Registry reg, List<String> problems, Set<String> usedSites) {
    String table = lockedTable(e.sql());
    if (table == null) {
      problems.add(R_PARSE + "：" + e.where() + "（" + method + "）：" + e.sql());
      return new Site(method, e.where(), e.sql(), -1, null);
    }
    List<Integer> idx = new ArrayList<>();
    for (int i = 0; i < reg.order().size(); i++) if (reg.order().get(i).tables().contains(table)) idx.add(i);
    if (idx.isEmpty()) {
      problems.add(R_TABLE + "：" + e.where() + "（" + method + "）锁了 " + table + "，全局锁顺序里没有这张表");
      return new Site(method, e.where(), e.sql(), -1, table);
    }
    if (idx.size() == 1) return new Site(method, e.where(), e.sql(), idx.get(0), table);
    String lv = reg.sites().get(method);
    if (lv != null) {
      usedSites.add(method);
      for (int i : idx) if (reg.order().get(i).name().equals(lv)) return new Site(method, e.where(), e.sql(), i, table);
    }
    StringBuilder names = new StringBuilder();
    for (int i : idx) names.append(names.isEmpty() ? "" : "、").append(reg.order().get(i).name());
    problems.add(R_SITE + "：" + e.where() + "（" + method + "）锁了 " + table + "，它在全局锁顺序里有 " + names + " 几层，SITES 里没登记这个方法属于哪一层"
        + (lv == null ? "" : "（登记的「" + lv + "」不是锁这张表的层）"));
    return new Site(method, e.where(), e.sql(), -1, table);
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
    private final List<String> orphans;
    /** 当前所在的方法（类体里为 null） */
    private final Deque<MInfo> cur = new ArrayDeque<>();
    /** 当前类是不是整个类带 @Transactional */
    private final Deque<Boolean> classTx = new ArrayDeque<>();

    Collector(CompilationUnitTree cu, String file, Trees trees, Elements elements, Map<ExecutableElement, MInfo> methods, List<String> orphans) {
      this.cu = cu;
      this.file = file;
      this.trees = trees;
      this.elements = elements;
      this.pos = trees.getSourcePositions();
      this.methods = methods;
      this.orphans = orphans;
    }

    private String where(Tree t) {
      return file + ":" + cu.getLineMap().getLineNumber(pos.getStartPosition(cu, t));
    }

    private MInfo method() {
      return cur.peek();
    }

    @Override
    public Void visitClass(ClassTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      cur.push(NONE);
      classTx.push(e != null && txAnnotation(e) != null);
      try {
        return super.visitClass(node, v);
      } finally {
        cur.pop();
        classTx.pop();
      }
    }

    @Override
    public Void visitMethod(MethodTree node, Void v) {
      Element e = trees.getElement(getCurrentPath());
      if (!(e instanceof ExecutableElement x)) return super.visitMethod(node, v);
      MInfo m = new MInfo(x, key(elements, x), where(node));
      m.entry = txAnnotation(x) != null || (Boolean.TRUE.equals(classTx.peek()) && x.getKind() == ElementKind.METHOD);
      methods.put(x, m);
      cur.push(m);
      try {
        return super.visitMethod(node, v);
      } finally {
        cur.pop();
      }
    }

    private void call(Tree node, Element e) {
      MInfo m = method();
      if (m == NONE || m == null || !(e instanceof ExecutableElement x)) return;
      m.events.add(new Event(pos.getEndPosition(cu, node), where(node), null, x));
      if (e.getEnclosingElement() instanceof TypeElement t && TX_TEMPLATES.contains(t.getQualifiedName().toString())
          && (x.getSimpleName().contentEquals("execute") || x.getSimpleName().contentEquals("executeWithoutResult"))) {
        m.entry = true;
      }
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree node, Void v) {
      call(node, trees.getElement(getCurrentPath()));
      return super.visitMethodInvocation(node, v);
    }

    @Override
    public Void visitNewClass(NewClassTree node, Void v) {
      call(node, trees.getElement(getCurrentPath()));
      return super.visitNewClass(node, v);
    }

    @Override
    public Void visitMemberReference(MemberReferenceTree node, Void v) {
      call(node, trees.getElement(getCurrentPath()));
      return super.visitMemberReference(node, v);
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
      m.events.add(new Event(pos.getEndPosition(cu, node), where(node), sql, null));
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
    public Void visitIdentifier(IdentifierTree node, Void v) {
      if (trees.getElement(getCurrentPath()) instanceof VariableElement ve && ve.getConstantValue() instanceof String) string(node);
      return super.visitIdentifier(node, v);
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
  private static final MInfo NONE = new MInfo(null, "", "");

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

  // ------------------------------------------------------------------ 沿调用链走

  private static final class Walker {
    final Map<ExecutableElement, MInfo> methods;
    final Map<String, List<MInfo>> byName;
    final Elements elements;
    final Map<Event, Site> sites;
    final Registry reg;
    final List<String> problems;
    final Set<Event> reached = new HashSet<>();
    final Map<String, State> memo = new HashMap<>();
    final Set<String> reported = new LinkedHashSet<>();
    final Map<ExecutableElement, List<MInfo>> targets = new HashMap<>();

    Walker(Map<ExecutableElement, MInfo> methods, Map<String, List<MInfo>> byName, Elements elements, Map<Event, Site> sites, Registry reg,
        List<String> problems) {
      this.methods = methods;
      this.byName = byName;
      this.elements = elements;
      this.sites = sites;
      this.reg = reg;
      this.problems = problems;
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

    State walk(MInfo m, State in, Deque<MInfo> stack, MInfo entry) {
      String mk = m.key + "@" + System.identityHashCode(m.el) + "@" + (in == null ? -1 : in.level()) + "@" + (in == null ? "" : in.where());
      State cached = memo.get(mk);
      if (cached != null || memo.containsKey(mk)) return cached;
      stack.push(m);
      State s = in;
      for (Event e : m.events) {
        if (e.sql() != null) {
          Site site = sites.get(e);
          reached.add(e);
          if (site == null || site.level() < 0) continue;
          if (s != null && site.level() < s.level()) {
            String k = s.where() + "|" + site.where();
            if (reported.add(k)) {
              Level hi = reg.order().get(s.level());
              Level lo = reg.order().get(site.level());
              problems.add(R_ORDER + "（" + reg.orderText() + "）：入口 " + entry.key + "（" + entry.where + "）里先锁「" + hi.name() + "」（" + s.where()
                  + "），后锁「" + lo.name() + "」" + site.table() + "（" + site.where() + "）");
            }
          }
          if (s == null || site.level() > s.level()) s = new State(site.level(), site.where());
        } else {
          State best = s;
          for (MInfo t : targets(e.target())) {
            if (stack.contains(t)) continue;
            State r = walk(t, s, stack, entry);
            if (r != null && (best == null || r.level() > best.level())) best = r;
          }
          s = best;
        }
      }
      stack.pop();
      memo.put(mk, s);
      return s;
    }
  }
}
