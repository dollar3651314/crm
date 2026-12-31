package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import javax.lang.model.element.Modifier;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 机器检查（crm-async-dispatch#3，#276 复审 🟡1）：后端抛给界面的错误码在后台英文界面要有英文。后台 {@code errorText} 按 {@code err.<码>} 取翻译，
 * 没有这个键就显示后端给的中文（英文界面整句中文）。#276 新加的 {@code WITHDRAW_SENDING} 和出金退回的另外 4 个码都是这样，审查时才看出来。
 *
 * <p>怎么认：用 JDK 自带的 Java 解析器（{@code JavacTask.parse}，不用正则，{@link ParserFirstTest}）读 {@code src/main/java} 每个文件，找
 * {@code new BizException(状态, 码, …)}（含子类构造里的 {@code super(状态, 码, …)}）的第 2 个参数：字符串字面量直接取；常量名（同文件的、
 * {@code 类名.常量} 的、全仓库同名只有一个值的）取它的字符串值；{@code 条件 ? "A" : "B"} 两边都取。码要在 {@code web/admin/src/i18n/en.json}
 * 的顶层 {@code err} 里有键（中文键和英文键一一对应由前端 vitest 管）。
 * <b>码是方法参数的</b>（crm-async-dispatch#4，#284 审查 🟡2：{@code KycService.text}、{@code Reset2faService}、审批原因校验这类辅助方法，
 * 以前算"认不出来"，以后有新的调用处传进新码看不见）：顺着找这个方法（同名、同参数个数；构造方法按类名找 {@code new}）的每个调用处，
 * 取那个位置传的实参，照上面的办法认；实参又是外层方法的参数就再往外找；{@code 参数.replace("A", "B")} 照样换。
 *
 * <p>范围：<b>文件名以 {@code Portal} 开头的类</b>里抛的、传的码不算（#284 审查 🟡3 改准说法：不只门户控制器，
 * 还有 {@code PortalAuthService}、{@code PortalSessions}、{@code PortalAuthInterceptor} 这类门户登录用的类，它们的码只到门户）；
 * 别的类（服务层两边共用）里的都算，宁可多要一个英文键。以后后台也会调到的类不要用 {@code Portal} 开头起名。
 *
 * <p>名单：{@link #MISSING} 是查出来时已经缺键的存量（只减不增，登记在 {@code scripts/check-shrink-only.mjs}）——补了键或不再抛就要删掉那一行；
 * {@link #UNRESOLVED_MAX} 是认不出来的地方的数量（实参是局部变量、拼出来的、从别的异常取的 {@code e.code()}），只许变小。
 *
 * <p>拦不了（靠审查）：
 * <ul>
 *   <li>认不出来的那几处（数量冻结，但具体是哪个码看不见），比如重新抛别的异常的 {@code e.code()}、方法返回的码（审批处理器的 {@code reviewerBlocked}）、先赋给局部变量再抛的；</li>
 *   <li>同名常量在全仓库有好几个值又不在同文件、也不是 {@code 类名.常量}；</li>
 *   <li>辅助方法按"同名、同参数个数"找调用处（不带对象直接调的只认同一个文件里定义的）：别的类里同名同个数、带对象调的也会被算进来（多要键，不会少要）；重载时参数个数相同的分不开；方法引用、反射调用找不到；</li>
 *   <li>别的异常类型带码的（不是 {@code BizException} 及其子类，比如 {@code ResponseStatusException}、自己 {@code throw} 的运行时异常）；</li>
 *   <li>控制器、过滤器不抛异常、直接回 {@code {code: …}} 的（{@code ResponseEntity}、{@code Map.of("code", …)}、写响应体的）；</li>
 *   <li>门户控制器里抛、后台也会调到的；页面自己按码写了翻译（页面里的 {@code xxx.err}）的码也要求顶层有键；英文写得对不对。</li>
 * </ul>
 */
class AdminErrorKeysTest {
  /** 认不出来的地方的数量上限（只许变小；crm-async-dispatch#4 顺着辅助方法往外找后从 12 降到 4：重新抛别的异常的 e.code() 2 处、审批处理器 reviewerBlocked 返回的码 2 处） */
  static final int UNRESOLVED_MAX = 4;

  /** 存量：#276 复审 🟡1 查出时已经没有 err 英文键的码（283 个，英文界面显示后端中文；原因同一类：当时只写了中文提示）。只减不增：补了英文键就删掉 */
  static final Set<String> MISSING = Set.of(
      "ACCOUNT_LIMIT", "ACCOUNT_TYPE_INVALID", "ADDRESS_ALREADY_BLOCKED", "ADDRESS_INVALID", "ADDRESS_NOT_FOUND", "ADDRESS_TEMPORARY",
      "ADJUSTMENT_NOT_FOUND", "ADJUSTMENT_STATE", "AGREEMENT_OUTDATED", "AGREEMENT_REQUIRED", "ALREADY_CHECKED",
      "ALREADY_CLAIMED", "ALREADY_DISABLED", "ALREADY_IB", "AMOUNT_INVALID", "AMOUNT_REQUIRED",
      "APPLY_NOT_FOUND", "APPLY_PENDING", "APPROVAL_NOT_FOUND", "AVAILABLE_INSUFFICIENT", "BAD_ACTION",
      "BAD_ALERTS", "BAD_AT", "BAD_COMMAND", "BAD_DEADLINE", "BAD_DOMAIN",
      "BAD_EMAIL", "BAD_KIND", "BAD_LEVEL", "BAD_PARAM", "BAD_PATH",
      "BAD_PERCENT", "BAD_SOURCE", "BAD_TAB", "BASELINE_NOT_NEEDED", "BASELINE_NOT_OPEN",
      "BASELINE_OPEN", "BASELINE_STALE", "BIRTHDAY_INVALID", "BIRTHDAY_REQUIRED", "BODY_REQUIRED",
      "CALLBACK_ADDRESS", "CALLBACK_ADDRESS_MISMATCH", "CALLBACK_AMOUNT", "CALLBACK_BODY", "CALLBACK_CHAIN",
      "CALLBACK_CLAIMED", "CALLBACK_CUSTOMER", "CALLBACK_NOT_CLAIMED", "CALLBACK_NOT_FOUND", "CALLBACK_NOT_PENDING",
      "CALLBACK_NO_DIFF", "CATEGORY_INVALID", "CELLS_REQUIRED", "CELL_DUPLICATE", "CELL_INVALID",
      "CELL_NOT_IN_PLAN", "CHAINS_INCOMPLETE", "CHAIN_DUPLICATE", "CHAIN_INVALID", "CHAIN_NOT_EXPECTED",
      "CHECKED_AT_FUTURE", "CHECKED_AT_INVALID", "CHECKED_AT_REQUIRED", "CHECK_TOO_EARLY", "CLAIM_EXPIRED",
      "CODE_INVALID", "COMMISSION_FROZEN", "COMMISSION_OVER_AVAILABLE", "COMMISSION_WALLET_MISMATCH", "COUNTRY_EXCLUDED",
      "COUNTRY_INVALID", "CUSTOMER_DISABLED", "CUSTOMER_HAS_DEBT", "CUSTOMER_LOCK_RETRY", "CUSTOMER_NO_REQUIRED",
      "CUSTOMER_REQUIRED", "DATA_SCOPE_INVALID", "DAY_INVALID", "DEADLINE_NOT_ALLOWED", "DEBT_OUTSTANDING",
      "DEMO_ADMIN_ACTIVE", "DEMO_ADMIN_STATE", "DIFF_REQUIRED", "DIRECTION_INVALID", "DOC_EMPTY",
      "DOC_EXPIRED", "DOC_KIND_INVALID", "DOC_MISSING", "DOC_NOT_FOUND", "DOC_NO_INVALID",
      "DOC_TOO_LARGE", "DOC_TYPE_INVALID", "DOC_TYPE_LOCKED", "DOC_TYPE_UNSUPPORTED", "DST_END_HOUR",
      "DUPLICATE", "EFFECTIVE_TIME_STALE", "EXISTS", "EXPIRY_INVALID", "EXPIRY_REQUIRED",
      "FILE_NAME_REQUIRED", "FILE_NAME_TOO_LONG", "FINISHED", "FROZEN_INSUFFICIENT", "FUND_TX_NOT_FOUND",
      "GATEWAY_ACCOUNT_QUERY", "GATEWAY_BAD_JSON", "GATEWAY_BAD_STATUS", "GATEWAY_COMMAND", "GATEWAY_DEAL_QUERY",
      "GATEWAY_TOKEN_BAD", "GATEWAY_TOKEN_MISSING", "GATEWAY_TRANSPORT", "GATEWAY_UNAVAILABLE", "GATEWAY_UNREACHABLE",
      "GATEWAY_URL_MISSING", "GROUP_REQUIRED", "GROUP_UNKNOWN", "HANDLER_REJECTED", "HTTP_404",
      "IDS_INVALID", "IDS_REQUIRED", "IMPORTER_SELF", "IMPORT_EMPTY", "IMPORT_FORMAT",
      "KEYS_FORMAT", "KYC_ALREADY_DECIDED", "KYC_ALREADY_VERIFIED", "KYC_ITEM_NOT_REJECTED", "KYC_LOCKED",
      "KYC_PENDING", "KYC_REQUIRED", "KYC_STATE", "LAST_ONE", "LAST_ROW",
      "LEVERAGE_INVALID", "LEVERAGE_PENDING", "LEVERAGE_SAME", "LEVERAGE_TIER", "LIMITER_UNAVAILABLE",
      "LOADTEST_ADMIN_ACTIVE", "MAKEUP_AMOUNT", "MAKEUP_DONE", "MAKEUP_NOT_FOUND", "MAX_EXCEEDED",
      "MOVE_NOT_FOUND", "MT5_PAUSED", "MT_ACCOUNT_NOT_FOUND", "MT_OPEN_BANNED", "MT_OPEN_PAUSED",
      "MT_SYNC_FAILED", "NAME_INVALID", "NIGHTLY_BAD_DAY", "NIGHTLY_BAD_STEP", "NIGHTLY_EARLIER_NOT_DONE",
      "NIGHTLY_NOT_DUE", "NIGHTLY_RUNNING", "NOTE_REQUIRED", "NOTE_TOO_LONG", "NOT_CLAIMED",
      "NOT_FAILED", "NOT_INITIATOR", "NOT_IN_CHAIN", "NOT_MANUAL", "NOT_OWN_ACCOUNT",
      "NOT_PENDING", "NOT_SUPPORTED", "NOT_TO_CHECK", "NOT_TRANSFER_CHILD", "NOT_VERIFIED",
      "NOT_WITHDRAWABLE", "NO_APPROVED_KYC", "NO_PERMISSION", "NO_PLAN", "OPERATOR_REQUIRED",
      "OPERATOR_TOO_LONG", "OVER_CAP", "OVER_CHAINS", "PARAM_INVALID", "PARAM_NOT_FOUND",
      "PASSWORD_CHANGE_FAILED", "PASSWORD_REJECTED", "PASSWORD_TYPE_INVALID", "PHONE_INVALID", "PLAN_CHANGED",
      "PLAN_EMPTY", "PLAN_NOT_ACTIVE", "PLAN_NOT_FOUND", "PLAN_REQUIRED", "POOL_CLAIM_CONFLICT",
      "POOL_EXHAUSTED", "POOL_STATE_CONFLICT", "RATE_DUPLICATE", "RATE_INVALID", "REJECT_ITEMS_REQUIRED",
      "REJECT_ITEM_INVALID", "REJECT_REASON_INVALID", "REJECT_REASON_REQUIRED", "REQUEST_ID_INVALID", "REQUEST_ID_USED",
      "REQUEST_INVALID", "REQUEST_STATE", "RESTORE_BLOCKED", "RESTORE_COUNT_MISMATCH", "RESTORE_LIST_CHANGED",
      "RESTORE_NONE", "RESTORE_NOT_PENDING", "RESTORE_PENDING", "RESTORE_VERIFY_ONLY", "RESTRICTION_NOT_ACTIVE",
      "RESTRICTION_NOT_FOUND", "RESTRICTION_TYPE_MISMATCH", "RESTRICTION_TYPE_UNSUPPORTED", "REVERSAL_AMBIGUOUS", "REV_REQUIRED",
      "ROLE_IN_USE", "SAME_ACCOUNT", "SELF_CUSTOMER", "SELF_INITIATED", "SOURCE_INVALID",
      "STALE", "STATUS_INVALID", "SUMMARY_INVALID", "SUPER_ADMIN_EXISTS", "SUSPENDED",
      "SUSPEND_NOT_FOUND", "SYMBOL_GROUP_UNKNOWN", "SYMBOL_UNAVAILABLE", "TEST_ADMIN_FORBIDDEN", "TEST_CHECK_FAILED",
      "TEST_ONLY", "TEST_TYPE_IN_PRODUCTION", "TOO_FREQUENT", "TOO_MANY", "TOPUP_BAD_JSON",
      "TOPUP_BAD_STATUS", "TOPUP_IDEMPOTENCY", "TOPUP_KEY_MISSING", "TOPUP_ORDER_MODE", "TOPUP_REF_REQUIRED",
      "TOPUP_REF_TOO_LONG", "TOPUP_REVIEWING", "TOPUP_SIGNATURE", "TOPUP_TRANSPORT", "TOPUP_UNAVAILABLE",
      "TOPUP_UNREACHABLE", "TOPUP_URL_MISSING", "TOP_NOT_CHAIN", "TOP_REQUIRED", "TRANSFER_DISABLED",
      "TRANSFER_FROZEN", "TRANSFER_STATE", "TRANSITION_INVALID", "TX_HASH_REQUIRED", "TX_HASH_TOO_LONG",
      "TYPE_NOT_SUPPORTED", "TYPE_UNAVAILABLE", "UNAUTHORIZED", "UNDER_18", "UPLOAD_FAILED",
      "VERDICT_INVALID", "WALLET_NOT_FOUND", "WITHDRAWAL_STATE", "WITHDRAWN", "WITHDRAW_ADDRESS_BLOCKED",
      "WITHDRAW_BELOW_MIN", "WITHDRAW_DAY_MAX_INVALID", "WITHDRAW_DEBT", "WITHDRAW_DISABLED", "WITHDRAW_EMAIL_CHANGED",
      "WITHDRAW_EMAIL_HOLD_INVALID", "WITHDRAW_HOLD_INVALID", "WITHDRAW_INSUFFICIENT", "WITHDRAW_LIMIT_PER_DAY", "WITHDRAW_LIMIT_PER_TX",
      "WITHDRAW_MAKEUP_HOLD", "WITHDRAW_MAX_INVALID", "WITHDRAW_MIN_INVALID", "WITHDRAW_OVER_AVAILABLE", "WITHDRAW_RANGE_INVALID",
      "WITHDRAW_RATE_INVALID", "WITHDRAW_RATE_LIMITED");

  record Scan(Map<String, Set<String>> codes, List<String> unresolved) {}

  /** 一个方法：名字（构造方法写类名）、参数个数 */
  record Callee(String name, int arity) {}

  /** 一个调用处或抛出处：所在文件、所在方法（可能没有）、实参 */
  /** bare：不带对象 / 类名直接调的（{@code m(…)}），只可能是本类（或外层类）的方法，只和定义在同一个文件里的对上 */
  record Site(CompilationUnitTree unit, String file, MethodTree method, boolean ctor, String owner, boolean portal, boolean bare, List<? extends ExpressionTree> args) {}

  static Scan scan(Map<String, String> sources) throws IOException {
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    List<JavaFileObject> objs = new ArrayList<>();
    sources.forEach((name, src) -> objs.add(new SimpleJavaFileObject(URI.create("string:///" + name), JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return src;
      }
    }));
    JavacTask task = (JavacTask) jc.getTask(null, null, d -> {}, List.of("-proc:none"), null, objs);
    List<CompilationUnitTree> units = new ArrayList<>();
    task.parse().forEach(units::add);

    // 第一遍：字符串常量。类名 → 常量名 → 值；文件 → 常量名 → 值；全仓库 常量名 → 值（可能多个）
    Map<String, Map<String, String>> byClass = new HashMap<>();
    Map<CompilationUnitTree, Map<String, String>> byFile = new HashMap<>();
    Map<String, Set<String>> global = new HashMap<>();
    for (CompilationUnitTree u : units) {
      Map<String, String> fileConsts = new HashMap<>();
      byFile.put(u, fileConsts);
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitClass(ClassTree c, Void v0) {
          boolean iface = c.getKind() == Tree.Kind.INTERFACE;
          for (Tree m : c.getMembers()) {
            if (!(m instanceof VariableTree v) || !(v.getInitializer() instanceof LiteralTree l) || !(l.getValue() instanceof String s)) continue;
            Set<Modifier> mods = v.getModifiers().getFlags();
            if (!iface && !(mods.contains(Modifier.STATIC) && mods.contains(Modifier.FINAL))) continue;
            String name = v.getName().toString();
            byClass.computeIfAbsent(c.getSimpleName().toString(), k -> new HashMap<>()).put(name, s);
            fileConsts.put(name, s);
            global.computeIfAbsent(name, k -> new TreeSet<>()).add(s);
          }
          return super.visitClass(c, v0);
        }
      }.scan(u, null);
    }

    // 第二遍：所有调用（方法调用、new）记下来；BizException 的抛出处是起点
    Map<Callee, List<Site>> calls = new HashMap<>();
    List<Site> throwsAt = new ArrayList<>();
    for (CompilationUnitTree u : units) {
      String file = u.getSourceFile().toUri().getPath().substring(1);
      new TreePathScanner<Void, Void>() {
        @Override
        public Void visitNewClass(NewClassTree n, Void v) {
          Site site = site(getCurrentPath(), n.getArguments(), false);
          String cls = lastName(n.getIdentifier());
          if (cls.equals("BizException")) {
            if (n.getArguments().size() >= 2) throwsAt.add(site);
          } else {
            calls.computeIfAbsent(new Callee(cls, n.getArguments().size()), k -> new ArrayList<>()).add(site);
          }
          return super.visitNewClass(n, v);
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree mi, Void v) {
          Site site = site(getCurrentPath(), mi.getArguments(), mi.getMethodSelect() instanceof IdentifierTree);
          String name = lastName(mi.getMethodSelect());
          ClassTree cls = enclosingClass(getCurrentPath());
          if (name.equals("super") && cls != null && cls.getExtendsClause() != null && lastName(cls.getExtendsClause()).equals("BizException")) {
            if (mi.getArguments().size() >= 2) throwsAt.add(site);
          } else if (!name.equals("super") && !name.equals("this")) {
            calls.computeIfAbsent(new Callee(name, mi.getArguments().size()), k -> new ArrayList<>()).add(site);
          } else if (name.equals("this") && cls != null) {
            calls.computeIfAbsent(new Callee(cls.getSimpleName().toString(), mi.getArguments().size()), k -> new ArrayList<>()).add(site);
          }
          return super.visitMethodInvocation(mi, v);
        }

        Site site(TreePath path, List<? extends ExpressionTree> args, boolean bare) {
          MethodTree m = null;
          for (TreePath p = path; p != null; p = p.getParentPath()) {
            if (p.getLeaf() instanceof MethodTree mt) {
              m = mt;
              break;
            }
            if (p.getLeaf() instanceof ClassTree) break;
          }
          ClassTree c = enclosingClass(path);
          return new Site(u, file, m, m != null && m.getName().contentEquals("<init>"), c == null ? "" : c.getSimpleName().toString(), Path.of(file).getFileName().toString().startsWith("Portal"), bare, args);
        }
      }.scan(u, null);
    }

    // 第三遍：从抛出处往外找。worklist 里是"这个方法的第 i 个参数会被当成码（再做这些 replace）"
    Map<String, Set<String>> codes = new TreeMap<>();
    List<String> unresolved = new ArrayList<>();
    record Flow(Callee callee, int index, List<String[]> replaces, String via) {}  // via：定义这个方法的文件
    Deque<Flow> work = new ArrayDeque<>();
    Set<String> seen = new HashSet<>();
    java.util.function.BiConsumer<Site, Flow> visit = new java.util.function.BiConsumer<Site, Flow>() {
      @Override
      public void accept(Site site, Flow flow) {
        if (site.portal()) return; // 文件名 Portal 开头的类里抛的 / 传的码只到门户
        if (site.bare() && flow.via() != null && !site.file().equals(flow.via())) return; // 别的类里同名方法的直接调用，不是这一个
        ExpressionTree arg = site.args().get(flow.index());
        List<String> got = new ArrayList<>();
        List<String[]> reps = new ArrayList<>(flow.replaces());
        Object r = resolve(arg, got, reps, site);
        if (r == Boolean.TRUE) {
          for (String code : got) {
            String c = code;
            for (String[] rp : flow.replaces()) c = c.replace(rp[0], rp[1]);
            codes.computeIfAbsent(c, k -> new TreeSet<>()).add(site.file());
          }
        } else if (r instanceof Integer param) {
          Callee callee = new Callee(site.ctor() ? site.owner() : site.method().getName().toString(), site.method().getParameters().size());
          String key = callee + "#" + param + "#" + reps.stream().map(x -> x[0] + ">" + x[1]).toList();
          if (seen.add(key)) work.add(new Flow(callee, param, reps, site.file()));
        } else {
          unresolved.add(site.file() + "（" + site.owner() + "）：" + arg + (flow.via() == null ? "" : "（经 " + flow.callee().name() + " 的调用处）"));
        }
      }

      /** TRUE：认出了（值放进 got）；Integer：是所在方法的第几个参数；FALSE：认不出 */
      Object resolve(ExpressionTree e, List<String> out, List<String[]> reps, Site site) {
        if (e instanceof ParenthesizedTree p) return resolve(p.getExpression(), out, reps, site);
        if (e instanceof ConditionalExpressionTree c) {
          Object a = resolve(c.getTrueExpression(), out, reps, site);
          Object b = resolve(c.getFalseExpression(), out, reps, site);
          return a == Boolean.TRUE && b == Boolean.TRUE ? Boolean.TRUE : Boolean.FALSE;
        }
        if (e instanceof LiteralTree l && l.getValue() instanceof String s) {
          out.add(s);
          return Boolean.TRUE;
        }
        if (e instanceof IdentifierTree id) {
          String name = id.getName().toString();
          if (site.method() != null) {
            List<? extends VariableTree> ps = site.method().getParameters();
            for (int i = 0; i < ps.size(); i++) if (ps.get(i).getName().contentEquals(name)) return i;
          }
          String v = byFile.get(site.unit()).get(name);
          if (v == null) v = unique(name);
          if (v == null) return Boolean.FALSE;
          out.add(v);
          return Boolean.TRUE;
        }
        if (e instanceof MemberSelectTree ms) {
          String name = ms.getIdentifier().toString();
          String v = byClass.getOrDefault(lastName(ms.getExpression()), Map.of()).get(name);
          if (v == null) v = unique(name);
          if (v == null) return Boolean.FALSE;
          out.add(v);
          return Boolean.TRUE;
        }
        // 参数.replace("A", "B")：参数照往外找，找到的码再换
        if (e instanceof MethodInvocationTree mi && mi.getMethodSelect() instanceof MemberSelectTree sel && sel.getIdentifier().contentEquals("replace")
            && mi.getArguments().size() == 2 && mi.getArguments().get(0) instanceof LiteralTree a && a.getValue() instanceof String from
            && mi.getArguments().get(1) instanceof LiteralTree b && b.getValue() instanceof String to) {
          List<String> inner = new ArrayList<>();
          List<String[]> innerReps = new ArrayList<>();
          innerReps.add(new String[] {from, to});
          innerReps.addAll(reps);
          Object r = resolve(sel.getExpression(), inner, innerReps, site);
          if (r == Boolean.TRUE) {
            for (String x : inner) out.add(x.replace(from, to));
            return Boolean.TRUE;
          }
          if (r instanceof Integer) {
            reps.clear();
            reps.addAll(innerReps);
          }
          return r;
        }
        return Boolean.FALSE;
      }

      String unique(String name) {
        Set<String> vs = global.get(name);
        return vs != null && vs.size() == 1 ? vs.iterator().next() : null;
      }
    };
    for (Site t : throwsAt) visit.accept(t, new Flow(new Callee("BizException", t.args().size()), 1, List.of(), null));
    while (!work.isEmpty()) {
      Flow f = work.poll();
      List<Site> sites = calls.getOrDefault(f.callee(), List.of());
      if (sites.isEmpty()) unresolved.add(f.via() + "：码是 " + f.callee().name() + " 的第 " + (f.index() + 1) + " 个参数，但找不到它的调用处（方法引用、反射？）");
      for (Site s : sites) visit.accept(s, f);
    }
    return new Scan(codes, unresolved);
  }

  static ClassTree enclosingClass(TreePath path) {
    for (TreePath p = path; p != null; p = p.getParentPath()) if (p.getLeaf() instanceof ClassTree c) return c;
    return null;
  }

  /** a.b.C → C；C → C */
  static String lastName(Tree t) {
    if (t instanceof MemberSelectTree ms) return ms.getIdentifier().toString();
    if (t instanceof IdentifierTree id) return id.getName().toString();
    return t.toString();
  }

  static List<String> problems(Scan s, Set<String> errKeys, Set<String> missing, int unresolvedMax) {
    List<String> out = new ArrayList<>();
    s.codes().forEach((code, files) -> {
      if (!errKeys.contains(code) && !missing.contains(code)) {
        out.add(code + "（" + String.join("、", files) + "）：后台英文界面没有英文，在 web/admin/src/i18n/en.json 和 zh-CN.json 的顶层 err 里加这个键");
      }
    });
    for (String code : new TreeSet<>(missing)) {
      if (!s.codes().containsKey(code)) out.add(code + "：名单里有，但已经没有地方抛了，从 MISSING 删掉");
      else if (errKeys.contains(code)) out.add(code + "：已经有英文键了，从 MISSING 删掉");
    }
    if (s.unresolved().size() > unresolvedMax) {
      out.add("错误码认不出来的地方从 " + unresolvedMax + " 处变成 " + s.unresolved().size()
          + " 处：码写成字面量或常量再抛（不要放进变量），这个检查才看得见；全部：" + s.unresolved());
    }
    return out;
  }

  static Set<String> adminErrKeys() throws IOException {
    JsonNode err = tools.jackson.databind.json.JsonMapper.builder().build().readTree(Files.readString(Path.of("../web/admin/src/i18n/en.json"))).get("err");
    Set<String> keys = new TreeSet<>();
    keys.addAll(err.propertyNames());
    return keys;
  }

  @Test
  @DisplayName("机器检查（整个 src/main/java）：抛给后台的错误码在后台英文界面都有 err 英文键；存量缺的在名单里，名单只减不增、每一行都还有效")
  void 错误码都有英文() throws IOException {
    Map<String, String> sources = new TreeMap<>();
    Path root = Path.of("src/main/java");
    try (Stream<Path> files = Files.walk(root)) {
      for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) sources.put(root.relativize(f).toString().replace('\\', '/'), Files.readString(f));
    }
    Scan s = scan(sources);
    // 自检：认得出这几种写法（字面量、同文件常量、类名.常量、子类 super），不然名单是空的也能过
    assertThat(s.codes()).containsKeys("WITHDRAW_SENDING", "WITHDRAWAL_NOT_FOUND", "FUND_TX_NOT_FOUND", "CLAIM_EXPIRED");
    // 顺着辅助方法往外找的（#284 审查 🟡2）：KycService.text 的调用处、审批原因校验的 replace、SessionInvalid 构造参数
    assertThat(s.codes()).containsKeys("NAME_INVALID", "ADDRESS_INVALID", "SUMMARY_TOO_LONG", "SUMMARY_BAD_CHAR", "SESSION_IDLE");
    assertThat(s.codes().size()).isGreaterThan(300);
    assertThat(problems(s, adminErrKeys(), MISSING, UNRESOLVED_MAX)).isEmpty();
  }

  @Test
  @DisplayName("机器检查的反例（每条只违反一条）：字面量、同文件常量、类名.常量、条件两边、子类 super 缺键都红；门户控制器不算；名单里已补键 / 不再抛的红；认不出来的多了红")
  void 反例() throws IOException {
    String biz = "class BizException extends RuntimeException { BizException(int s, String c, String m) {} }";
    Map<String, String> base = Map.of("a/BizException.java", biz, "a/Codes.java", "class Codes { static final String FAR = \"FAR\"; }");
    java.util.function.Function<String, List<String>> run = body -> {
      Map<String, String> src = new HashMap<>(base);
      src.put("a/A.java", body);
      try {
        return problems(scan(src), Set.of("OK"), Set.of(), 0);
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
    };
    assertThat(run.apply("class A { void f() { throw new BizException(400, \"NEW_CODE\", \"中文\"); } }")).singleElement().asString().startsWith("NEW_CODE");
    assertThat(run.apply("class A { static final String C = \"LOCAL\"; void f() { throw new BizException(400, C, \"中文\"); } }"))
        .singleElement().asString().startsWith("LOCAL");
    assertThat(run.apply("class A { void f() { throw new BizException(400, Codes.FAR, \"中文\"); } }")).singleElement().asString().startsWith("FAR");
    assertThat(run.apply("class A { void f(boolean b) { throw new BizException(400, b ? \"OK\" : \"BAD\", \"中文\"); } }"))
        .singleElement().asString().startsWith("BAD");
    assertThat(run.apply("class A extends BizException { A() { super(409, \"SUB\", \"中文\"); } }")).singleElement().asString().startsWith("SUB");
    assertThat(run.apply("class A { void f() { throw new app.crm.common.error.BizException(400, \"FQN\", \"中文\"); } }"))
        .singleElement().asString().startsWith("FQN");
    assertThat(run.apply("class A { void f() { throw new BizException(400, \"OK\", \"中文\"); } }")).isEmpty();
    assertThat(run.apply("class A { void f() { String code = \"LOCAL_VAR\"; throw new BizException(400, code, \"中文\"); } }"))
        .singleElement().asString().contains("认不出来");
    assertThat(run.apply("class A { void f(String code) { throw new BizException(400, code, \"中文\"); } }"))
        .singleElement().asString().contains("找不到它的调用处");

    // 文件名 Portal 开头的类不算（门户控制器、门户登录服务都是）；别的名字照算（#284 审查 🟡3：说法改准，按文件名）
    Map<String, String> portal = new HashMap<>(base);
    portal.put("a/PortalX.java", "class PortalX { void f() { throw new BizException(400, \"PORTAL_ONLY\", \"中文\"); } }");
    assertThat(problems(scan(portal), Set.of(), Set.of(), 0)).isEmpty();
    portal.put("a/LoginSvc.java", "class LoginSvc { void f() { throw new BizException(400, \"NOT_PORTAL_NAMED\", \"中文\"); } }");
    assertThat(problems(scan(portal), Set.of(), Set.of(), 0)).singleElement().asString().startsWith("NOT_PORTAL_NAMED");
  }

  @Test
  @DisplayName("#284 审查 🟡2 的探针做反例：码是辅助方法的参数（KycService.text 这种），新的调用处传进新码要红；往外好几层、replace、子类构造参数、this(…) 也认；调用处传的是局部变量算认不出来")
  void 辅助方法传进来的码() throws IOException {
    String biz = "class BizException extends RuntimeException { BizException(int s, String c, String m) {} }";
    // 照抄 KycService.text 的签名；审查的探针：加一处 text("a", 1, "BRAND_NEW_CODE_X", "a")，以前 2 条用例照样全过
    String kyc = "class KycService { static String text(String v, int max, String code, String what) { if (v == null) throw new BizException(400, code, \"请填\" + what); return v; }"
        + " void ok() { text(\"x\", 1, \"OK\", \"姓名\"); } %s }";
    java.util.function.Function<String, List<String>> run = extra -> {
      try {
        return problems(scan(Map.of("a/BizException.java", biz, "a/KycService.java", kyc.formatted(extra))), Set.of("OK", "OK_TOO_LONG"), Set.of(), 0);
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
    };
    assertThat(run.apply("")).isEmpty();
    assertThat(run.apply("void probe() { text(\"a\", 1, \"BRAND_NEW_CODE_X\", \"a\"); }")).singleElement().asString().startsWith("BRAND_NEW_CODE_X");
    // 往外第 2 层：outer(code) 再把参数传给 text
    assertThat(run.apply("void outer(String c) { text(\"a\", 1, c, \"a\"); } void top() { outer(\"TWO_LEVELS\"); }"))
        .singleElement().asString().startsWith("TWO_LEVELS");
    // 参数.replace（审批原因校验的写法）：REQUIRED 换成 TOO_LONG
    assertThat(run.apply("static void len(String code) { throw new BizException(400, code.replace(\"REQUIRED\", \"TOO_LONG\"), \"太长\"); }"
        + " void use() { len(\"OK\"); len(\"NOTE_REQUIRED\"); }")).singleElement().asString().startsWith("NOTE_TOO_LONG");
    // 调用处传的是局部变量：认不出来，算进上限
    assertThat(run.apply("void local() { String c = \"X\"; text(\"a\", 1, c, \"a\"); }")).singleElement().asString().contains("认不出来");

    // 别的类里碰巧也有同名同个数的方法、直接调（不带对象）：不是 KycService.text，不算
    assertThat(problems(scan(Map.of("a/BizException.java", biz, "a/KycService.java", kyc.formatted(""),
        "a/Other.java", "class Other { static String text(String a, int b, String c, String d) { return a; } void g() { text(\"a\", 1, \"NOT_A_CODE\", \"a\"); } }")),
        Set.of("OK"), Set.of(), 0)).isEmpty();

    // 子类构造参数（AdminAuthService.SessionInvalid 的写法）和 this(…)
    String sub = "class Sub extends BizException { Sub(String code) { super(401, code, \"请重新登录\"); } Sub() { this(\"VIA_THIS\"); } }"
        + " class Use { Object a() { return new Sub(\"VIA_CTOR\"); } }";
    assertThat(problems(scan(Map.of("a/BizException.java", biz, "a/Sub.java", sub)), Set.of(), Set.of(), 0))
        .extracting(x -> x.substring(0, x.indexOf('（'))).containsExactlyInAnyOrder("VIA_CTOR", "VIA_THIS");

    Map<String, String> one = new HashMap<>(Map.of("a/BizException.java", biz));
    one.put("a/A.java", "class A { void f() { throw new BizException(400, \"OLD\", \"中文\"); } }");
    assertThat(problems(scan(one), Set.of(), Set.of("OLD"), 0)).isEmpty();
    assertThat(problems(scan(one), Set.of("OLD"), Set.of("OLD"), 0)).singleElement().asString().contains("已经有英文键了");
    assertThat(problems(scan(one), Set.of(), Set.of("OLD", "GONE"), 0)).singleElement().asString().contains("已经没有地方抛了");
  }
}
