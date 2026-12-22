package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.notify.api.TemplateKey;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（#141 审查，C165 ③：IB 门户信带别人的客户号 / 金额，同类第 3 处——E-11_FTD、E-22、E-27）：
 * 给 IB 的门户站内信、邮件模板不许带客户号和金额（说明书 36 MG-6：IB 门户看名下客户只给打码名、只说"已入金"；C162：通知不带客户号）。
 * <p>用 JDK 自带的 Java 解析器（同 {@link AuditLabelsTest}）读 crm-app/src/main/java，找每一处写客户门户站内信的调用：
 * {@code Customers.addNotice}（任何文件）、{@code PortalAuthService.customerNotice}、{@code KycService.notice}；
 * 另核写 {@code customer_notice} 表的只有这三个文件（{@link #WRITERS}），免得新开第四条路绕过。
 * <ol>
 *   <li>每一处都要在 {@link #KINDS} 登记"文件 + 事件 + 收件人"属于哪一类：{@code SELF} 客户自己；{@code IB_OWN} IB 自己的事（自己的佣金、额度）；
 *       {@code IB_OTHER} 给 IB 讲别人（名下客户、下级 IB）。新加的、登记了但代码里已经没有的，都报。</li>
 *   <li>{@code IB_OWN}、{@code IB_OTHER} 的标题、正文里不许有客户号：{@code CustomerNo.*}、{@code x.no()}、名字叫 customerNo 的变量 / 字段。</li>
 *   <li>{@code IB_OTHER} 另外不许有金额：名字里带 amount、paid、fee、balance、usdt 的变量 / 字段 / 方法，{@code toPlainString}、{@code money}。</li>
 *   <li>拼进文字的局部变量一路追到赋值（每一处赋值都查）；方法参数追到本文件里调这个方法的实参；追不到的（字段、for 循环变量）在 IB 两类里报"算不出"。
 *       作为方法调用接收者的变量（{@code e.promoCode()} 里的 {@code e}）不追，只看方法名。</li>
 *   <li>邮件模板：给 IB 讲别人的模板（{@link #IB_OTHER_TEMPLATES}）的变量里不许有客户号、金额；已停发的旧模板（{@link #RETIRED_TEMPLATES}）代码里不许再发。</li>
 * </ol>
 * <p><b>看不到的</b>（靠审查）：方法参数从别的文件传进来（只追本文件的调用点）；帮手方法里拼好客户号再返回（只看方法名，不进方法体）；
 * 收件人登记错类（例如把给 IB 的登成 SELF）——登记表改动在审查里看；员工站内信（{@code Notices.add}）不在范围，员工按 MG-8 看完整客户号。
 */
class IbNoticeNoLeakTest {
  static final Path MAIN = Path.of("src/main/java");

  enum Kind { SELF, IB_OWN, IB_OTHER }

  /** 文件名 | 事件实参原文 | 收件人实参原文 → 类别 */
  static final Map<String, Kind> KINDS = kinds(
      "TradeNotices.java|\"E-08\"|customerId", "SELF",
      "TradeNotices.java|\"E-08\"|c.parentIbId()", "IB_OTHER",
      "TradeNotices.java|\"E-09\"|customerId", "SELF",
      "TradeNotices.java|\"E-10\"|o.customerId()", "SELF",
      "TradeNotices.java|\"MT5_PASSWORD\"|customerId", "SELF",
      "AdjustmentService.java|\"E-18\"|customerId", "SELF",
      "WithdrawAddressService.java|\"E-51\"|customerId", "SELF",
      "WithdrawalPayoutService.java|\"E-14\"|row.customerId()", "SELF",
      "WithdrawalPayoutService.java|\"E-14\"|customerId", "SELF",
      "WalletOpsImpl.java|\"DEBT_REPAID\"|customerId", "SELF",
      "AccountTransferService.java|\"E-16\"|customerId", "SELF",
      "AccountTransferService.java|\"E-42\"|customerId", "SELF",
      "TransferService.java|\"E-16\"|f.customerId()", "SELF",
      "TransferReconService.java|E44|locked.customerId()", "SELF",
      "TransferReconService.java|\"E-16\"|locked.customerId()", "SELF",
      "RiskRestrictionService.java|\"E-20\"|peek.customerId()", "SELF",
      "TopUpCallbackService.java|\"E-41\"|fund.customerId()", "SELF",
      "TopUpCallbackService.java|first ? \"E-11_FTD\" : \"E-11\"|customer.id()", "SELF",
      "TopUpCallbackService.java|\"E-11_FTD\"|customer.parentIbId()", "IB_OTHER",
      "IbApplyNotices.java|\"E-22\"|c.id()", "IB_OWN",
      "IbApplyNotices.java|\"E-22\"|p.customerId()", "IB_OTHER",
      // 一处调用同时发给被搬的 IB 自己和新旧上级：按严的一类（IB_OTHER）管
      "IbMoveNotices.java|\"E-27\"|n.customerId()", "IB_OTHER",
      "RebateNotices.java|\"E-25\"|n.customerId()", "IB_OWN",
      "SettlementService.java|\"E-28\"|s.customerId()", "IB_OWN",
      "CommissionWithdrawalNotices.java|\"E-29\"|e.customerId()", "IB_OWN",
      "CommissionWithdrawalNotices.java|\"E-30\"|e.customerId()", "IB_OWN",
      "PortalAuthService.java|\"E-01\"|id", "SELF",
      "PortalAuthService.java|\"E-02\"|ibCustomerId", "IB_OTHER",
      "KycService.java|\"E-05\"|customerId", "SELF",
      "KycService.java|\"E-05\"|c.parentIbId()", "IB_OTHER",
      "KycService.java|\"E-06\"|customerId", "SELF",
      "KycService.java|\"E-07\"|customerId", "SELF");

  /** 能写 customer_notice 表的文件 → 写站内信的方法名（addNotice 是 Customers 接口，哪个文件调都算） */
  static final Map<String, String> WRITERS = Map.of("CustomerRepo.java", "addNotice", "PortalAuthService.java", "customerNotice", "KycService.java", "notice");

  static final Set<String> IB_OTHER_TEMPLATES = Set.of("CUST_IB_NEW_REFERRAL");
  static final Set<String> RETIRED_TEMPLATES = Set.of("CUST_IB_NEW_CUSTOMER");

  /** 客户号的名字：CustomerNo 类、customerNo / customer_no 变量（不分大小写）。只比名字，不用正则（ParserFirstTest） */
  static boolean noName(String n) {
    return n.equalsIgnoreCase("customerNo") || n.equalsIgnoreCase("customer_no");
  }

  /** 金额的名字：带 amount、paid、fee、balance、usdt（不分大小写），或 toPlainString、money */
  static boolean amountName(String n) {
    String l = n.toLowerCase(java.util.Locale.ROOT);
    return l.contains("amount") || l.contains("paid") || l.contains("fee") || l.contains("balance") || l.contains("usdt") || n.equals("toPlainString")
        || n.equals("money");
  }

  static Map<String, Kind> kinds(String... kv) {
    Map<String, Kind> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put(kv[i], Kind.valueOf(kv[i + 1]));
    return m;
  }

  record Result(List<String> problems, int calls) {}

  static Result check(Map<String, String> sources, Map<String, Kind> kinds, Map<String, Set<String>> templateVars) {
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    List<JavaFileObject> files = new ArrayList<>();
    sources.forEach((name, src) -> files.add(new SimpleJavaFileObject(URI.create("string:///" + name.replace('\\', '/')), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignore) {
        return src;
      }
    }));
    JavacTask task = (JavacTask) jc.getTask(null, null, d -> {}, List.of("-proc:none"), null, files);
    List<String> problems = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    int[] calls = {0};
    Iterable<? extends CompilationUnitTree> units;
    try {
      units = files.isEmpty() ? List.of() : task.parse();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    for (CompilationUnitTree unit : units) {
      String path = unit.getSourceFile().toUri().getPath();
      String file = path.substring(path.lastIndexOf('/') + 1);
      String src;
      try {
        src = String.valueOf(unit.getSourceFile().getCharContent(true));
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
      if (src.contains("INSERT INTO customer_notice") && !WRITERS.containsKey(file)) problems.add(file + "：直接写 customer_notice，不在 WRITERS 里（新开的写站内信路子要登记并纳入本检查）");
      new TreePathScanner<Void, Void>() {
        @Override
        public Void visitMethodInvocation(MethodInvocationTree mi, Void v) {
          String name = methodName(mi);
          boolean writer = name.equals("addNotice") && mi.getMethodSelect() instanceof MemberSelectTree
              || name.equals(WRITERS.get(file)) && !name.equals("addNotice") && mi.getMethodSelect() instanceof IdentifierTree;
          if (writer && mi.getArguments().size() >= 6) {
            calls[0]++;
            String key = file + "|" + mi.getArguments().get(1) + "|" + mi.getArguments().get(0);
            seen.add(key);
            Kind k = kinds.get(key);
            if (k == null) {
              problems.add(key + "：新的门户站内信，没在 KINDS 登记收件人类别（SELF / IB_OWN / IB_OTHER）");
            } else if (k != Kind.SELF) {
              MethodTree m = enclosing(getCurrentPath());
              for (int i = 2; i < 6; i++) {
                analyze(mi.getArguments().get(i), m, unit, k == Kind.IB_OTHER, key, problems, new HashSet<>(), 0);
              }
            }
          }
          if (mi.getMethodSelect() instanceof MemberSelectTree ms && ms.getIdentifier().contentEquals("send") && !mi.getArguments().isEmpty()) {
            String t = mi.getArguments().get(0).toString();
            for (String r : RETIRED_TEMPLATES) if (t.equals("TemplateKey." + r)) problems.add(file + "：还在发已停发的模板 " + r);
          }
          return super.visitMethodInvocation(mi, v);
        }
      }.scan(unit, null);
    }
    for (String key : kinds.keySet()) if (!seen.contains(key)) problems.add(key + "：KINDS 登记了，代码里已经没有这一处（改了收件人 / 事件就要改登记）");
    for (String t : IB_OTHER_TEMPLATES) {
      Set<String> vars = templateVars.get(t);
      if (vars == null) {
        problems.add("模板 " + t + " 不存在");
        continue;
      }
      for (String var : vars) {
        if (noName(var) || amountName(var)) problems.add("模板 " + t + " 的变量 " + var + "：给 IB 讲别人的模板不许带客户号、金额");
      }
    }
    return new Result(problems, calls[0]);
  }

  static String methodName(MethodInvocationTree mi) {
    ExpressionTree s = mi.getMethodSelect();
    if (s instanceof MemberSelectTree ms) return ms.getIdentifier().toString();
    if (s instanceof IdentifierTree id) return id.getName().toString();
    return "";
  }

  static MethodTree enclosing(TreePath p) {
    for (TreePath q = p; q != null; q = q.getParentPath()) if (q.getLeaf() instanceof MethodTree m) return m;
    return null;
  }

  /** 拼进文字的表达式：字面量放过；+、三目两边、括号往里看；局部变量追赋值；参数追本文件调用点；别的整棵树看名字 */
  static void analyze(ExpressionTree e, MethodTree m, CompilationUnitTree unit, boolean noAmount, String where, List<String> problems, Set<String> visiting, int depth) {
    if (depth > 8) return;
    if (e instanceof LiteralTree) return;
    if (e instanceof ParenthesizedTree p) {
      analyze(p.getExpression(), m, unit, noAmount, where, problems, visiting, depth + 1);
      return;
    }
    if (e instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) {
      analyze(b.getLeftOperand(), m, unit, noAmount, where, problems, visiting, depth + 1);
      analyze(b.getRightOperand(), m, unit, noAmount, where, problems, visiting, depth + 1);
      return;
    }
    if (e instanceof ConditionalExpressionTree c) {
      analyze(c.getTrueExpression(), m, unit, noAmount, where, problems, visiting, depth + 1);
      analyze(c.getFalseExpression(), m, unit, noAmount, where, problems, visiting, depth + 1);
      return;
    }
    if (e instanceof IdentifierTree id) {
      String n = id.getName().toString();
      banned(n, noAmount, where, problems);
      if (!visiting.add(n) || m == null) return;
      List<ExpressionTree> rhs = assignments(m, n);
      if (!rhs.isEmpty()) {
        for (ExpressionTree r : rhs) analyze(r, m, unit, noAmount, where, problems, visiting, depth + 1);
        return;
      }
      int idx = -1;
      for (int i = 0; i < m.getParameters().size(); i++) if (m.getParameters().get(i).getName().contentEquals(n)) idx = i;
      if (idx >= 0) {
        List<Site> sites = callSites(unit, m.getName().toString(), idx);
        if (sites.isEmpty()) problems.add(where + "：参数 " + n + " 在本文件找不到调用点，算不出");
        for (Site s : sites) analyze(s.arg(), s.method(), unit, noAmount, where, problems, new HashSet<>(visiting), depth + 1);
        return;
      }
      problems.add(where + "：" + n + " 追不到赋值（字段、循环变量），算不出");
      return;
    }
    // 方法调用、字段访问等：整棵树里的名字都看（作为接收者的变量本身不追）
    new TreeScanner<Void, Void>() {
      @Override
      public Void visitMemberSelect(MemberSelectTree ms, Void v) {
        String n = ms.getIdentifier().toString();
        if (n.equals("no")) problems.add(where + "：用了 " + ms + "（客户号）");
        banned(n, noAmount, where, problems);
        return super.visitMemberSelect(ms, v);
      }

      @Override
      public Void visitIdentifier(IdentifierTree id, Void v) {
        banned(id.getName().toString(), noAmount, where, problems);
        return null;
      }
    }.scan(e, null);
  }

  static void banned(String n, boolean noAmount, String where, List<String> problems) {
    if (noName(n)) problems.add(where + "：用了 " + n + "（客户号）");
    if (noAmount && amountName(n)) problems.add(where + "：用了 " + n + "（金额）");
  }

  /** 方法 m 里名字是 n 的局部变量的初值和每一处赋值 */
  static List<ExpressionTree> assignments(MethodTree m, String n) {
    List<ExpressionTree> out = new ArrayList<>();
    new TreeScanner<Void, Void>() {
      @Override
      public Void visitVariable(VariableTree vt, Void v) {
        if (vt.getName().contentEquals(n) && vt.getInitializer() != null) out.add(vt.getInitializer());
        return super.visitVariable(vt, v);
      }

      @Override
      public Void visitAssignment(AssignmentTree a, Void v) {
        if (a.getVariable() instanceof IdentifierTree id && id.getName().contentEquals(n)) out.add(a.getExpression());
        return super.visitAssignment(a, v);
      }
    }.scan(m.getBody(), null);
    return out;
  }

  record Site(ExpressionTree arg, MethodTree method) {}

  /** 本文件里调方法 name 的第 idx 个实参，连同调用所在的方法 */
  static List<Site> callSites(CompilationUnitTree unit, String name, int idx) {
    List<Site> out = new ArrayList<>();
    new TreePathScanner<Void, Void>() {
      @Override
      public Void visitMethodInvocation(MethodInvocationTree mi, Void v) {
        if (mi.getMethodSelect() instanceof IdentifierTree id && id.getName().contentEquals(name) && mi.getArguments().size() > idx) {
          MethodTree m = enclosing(getCurrentPath());
          out.add(new Site(mi.getArguments().get(idx), m));
        }
        return super.visitMethodInvocation(mi, v);
      }
    }.scan(unit, null);
    return out;
  }

  static Map<String, String> mainSources() throws IOException {
    Map<String, String> out = new TreeMap<>();
    try (Stream<Path> s = Files.walk(MAIN)) {
      for (Path p : s.filter(p -> p.toString().endsWith(".java")).toList()) out.put(MAIN.relativize(p).toString(), Files.readString(p));
    }
    return out;
  }

  static Map<String, Set<String>> templateVars() {
    Map<String, Set<String>> m = new TreeMap<>();
    for (TemplateKey k : TemplateKey.values()) m.put(k.name(), new TreeSet<>(k.vars()));
    return m;
  }

  @Test
  @DisplayName("给 IB 的门户站内信、邮件模板不带客户号和金额（MG-6、C162）；每一处门户站内信都登记了收件人类别")
  void 生产代码() throws IOException {
    Result r = check(mainSources(), KINDS, templateVars());
    assertThat(r.problems()).isEmpty();
    assertThat(r.calls()).as("确实扫到了门户站内信（不是一处都没扫到才通过）").isGreaterThanOrEqualTo(KINDS.size());
  }

  // ---- 反例：内存里的源码 ----

  static final String IB = """
      package x;
      class IbX {
        Customers customers;
        void direct(C c) {
          customers.addNotice(c.parentIbId(), "E-90", "t", "t", "客户 " + CustomerNo.display(c.no()) + " 来了", "x");
        }
        void viaLocal(C c) {
          String who = "";
          if (c != null) who = CustomerNo.display(c.no());
          customers.addNotice(c.parentIbId(), "E-91", "t", "t", "客户（" + who + "）", "x");
        }
        void amount(C c, Fund f) {
          customers.addNotice(c.parentIbId(), "E-92", "t", "t", "入金 " + f.paidAmount().toPlainString(), "x");
        }
        void amountLocal(C c, java.math.BigDecimal amt) {
          String amountText = amt.toPlainString();
          customers.addNotice(c.parentIbId(), "E-93", "t", "t", c.ok() ? "已入金" : "入金 " + amountText, "x");
        }
        void param(C c) {
          tell(c, c.no());
        }
        void tell(C c, String label) {
          customers.addNotice(c.parentIbId(), "E-94", "t", "t", "客户 " + label, "x");
        }
        void field(C c) {
          customers.addNotice(c.parentIbId(), "E-95", "t", "t", "客户 " + cached, "x");
        }
        void own(C c, java.math.BigDecimal amount) {
          customers.addNotice(c.id(), "E-96", "t", "t", "你的佣金 " + amount.toPlainString(), "你 " + c.no());
        }
        void ok(C c) {
          String masked = MaskedName.of(c.name(), c.email());
          customers.addNotice(c.parentIbId(), "E-97", "t", "t", "名下客户 " + masked + " 已入金", "x" + masked);
        }
        void unregistered(C c) {
          customers.addNotice(c.parentIbId(), "E-98", "t", "t", "x", "x");
        }
        void retired(M mailer) {
          mailer.send(TemplateKey.CUST_IB_NEW_CUSTOMER, "a@b", null);
        }
      }
      """;

  static Map<String, Kind> negKinds() {
    Map<String, Kind> k = new LinkedHashMap<>();
    for (int i = 90; i <= 95; i++) k.put("IbX.java|\"E-" + i + "\"|c.parentIbId()", Kind.IB_OTHER);
    k.put("IbX.java|\"E-96\"|c.id()", Kind.IB_OWN);
    k.put("IbX.java|\"E-97\"|c.parentIbId()", Kind.IB_OTHER);
    k.put("IbX.java|\"E-99\"|c.parentIbId()", Kind.IB_OTHER);
    return k;
  }

  @Test
  @DisplayName("反例：直接拼客户号、经局部变量（if 里另一处赋值）、经参数、金额（直接 / 局部变量 / 三目一边）、字段算不出、IB 自己的信带客户号，都报；打码名放过")
  void 反例() {
    Result r = check(Map.of("x/IbX.java", IB), negKinds(), Map.of("CUST_IB_NEW_REFERRAL", Set.of("maskedName", "promoCode")));
    String all = String.join("\n", r.problems());
    assertThat(all).contains("\"E-90\"|c.parentIbId()：用了 CustomerNo（").contains("\"E-90\"|c.parentIbId()：用了 c.no（客户号）");
    assertThat(all).contains("\"E-91\"|c.parentIbId()：用了 CustomerNo（");
    assertThat(all).contains("\"E-92\"|c.parentIbId()：用了 paidAmount（金额）").contains("\"E-92\"|c.parentIbId()：用了 toPlainString（金额）");
    assertThat(all).contains("\"E-93\"|c.parentIbId()：用了 amountText（金额）");
    assertThat(all).contains("\"E-94\"|c.parentIbId()：用了 c.no（客户号）");
    assertThat(all).contains("\"E-95\"|c.parentIbId()：cached 追不到赋值");
    assertThat(all).contains("\"E-96\"|c.id()：用了 c.no（客户号）").doesNotContain("\"E-96\"|c.id()：用了 amount");
    assertThat(all).doesNotContain("\"E-97\"");
    assertThat(all).contains("IbX.java|\"E-98\"|c.parentIbId()：新的门户站内信，没在 KINDS 登记");
    assertThat(all).contains("IbX.java|\"E-99\"|c.parentIbId()：KINDS 登记了，代码里已经没有这一处");
    assertThat(all).contains("还在发已停发的模板 CUST_IB_NEW_CUSTOMER");
  }

  @Test
  @DisplayName("反例：给 IB 讲别人的模板变量带客户号 / 金额、模板不存在；新文件直接 INSERT customer_notice，都报")
  void 反例_模板和写表() {
    String other = """
        package x;
        class Sneak {
          void w(J jdbc) {
            jdbc.update("INSERT INTO customer_notice (customer_id) VALUES (?)", 1);
          }
        }
        """;
    Result r = check(Map.of("x/Sneak.java", other), Map.of(), Map.of("CUST_IB_NEW_REFERRAL", Set.of("maskedName", "customerNo", "amount")));
    String all = String.join("\n", r.problems());
    assertThat(all).contains("模板 CUST_IB_NEW_REFERRAL 的变量 customerNo").contains("模板 CUST_IB_NEW_REFERRAL 的变量 amount");
    assertThat(all).contains("Sneak.java：直接写 customer_notice，不在 WRITERS 里");
    assertThat(String.join("\n", check(Map.of(), Map.of(), Map.of()).problems())).contains("模板 CUST_IB_NEW_REFERRAL 不存在");
  }
}
