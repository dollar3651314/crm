package app.crm.arch;

import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethod;
import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import org.springframework.core.annotation.AnnotatedElementUtils;

/**
 * 机器检查的共用件。"检查形式漏看"已经出过 4 次（PR #19 MailEntryTest；#149 → #158 两轮审查；#160 复审），所以集中放在这里：
 * <ul>
 *   <li>{@link #uses}：找一个类里对某个方法或构造的<b>全部</b>用法。直接调用、方法引用（{@code http::send}）、构造调用（{@code new X()}）、
 *       构造引用（{@code X::new}）都算；lambda、内部类、匿名类按 {@link #top} 归到外层类。</li>
 *   <li>{@link #outside}（允许清单，#160 复审后从"禁止调用清单"改来）：圈一个范围（例如整个 {@code java.net.}），范围里只许清单上的成员；
 *       例外按精确调用点（{@link Access#site()}：调用方完整签名 → 目标完整签名）登记，同名重载、内部类、lambda 蹭不到。</li>
 *   <li>{@link #annotations}：取方法上某个注解的<b>全部</b>实例。直接注解、元注解（自定义注解上又标了它）、{@code @Repeatable} 的容器注解
 *       （如 {@code @Schedules}）都算，属性按 {@code @AliasFor} 合并，和 Spring 自己找注解的方式一样（{@code AnnotatedElementUtils.getMergedRepeatableAnnotations}）。</li>
 * </ul>
 * 以后写"谁调了 X""谁标了 @X"的检查一律用这里，不要只看 {@code getMethodCallsFromSelf} 或 {@code isAnnotatedWith}。
 * <p>看不到的：反射、动态代理、字符串拼出来的类名；通过接口变量调到实现里的方法（调用对象记的是接口）。
 */
final class CallSites {
  private CallSites() {}

  /** 一处用法：在哪个方法 / 构造里、用的是哪种形式、调的是哪个类型的哪个成员 */
  record Site(JavaCodeUnit origin, String form, String owner, String name) {}

  /** 外层类全名（去掉 $ 后面的部分） */
  static String top(JavaClass c) {
    String n = c.getName();
    int i = n.indexOf('$');
    return i < 0 ? n : n.substring(0, i);
  }

  /** 这个类里对 owner（只认这个类型本身）的 names（构造写 {@code <init>}）的全部用法 */
  static List<Site> uses(JavaClass c, String owner, Set<String> names) {
    return uses(c, t -> t.getName().equals(owner), names::contains);
  }

  /** 这个类里调用对象满足 owner、成员名满足 name 的全部用法 */
  static List<Site> uses(JavaClass c, Predicate<JavaClass> owner, Predicate<String> name) {
    List<Site> out = new ArrayList<>();
    add(out, c.getMethodCallsFromSelf(), owner, name, "调用");
    add(out, c.getMethodReferencesFromSelf(), owner, name, "方法引用");
    add(out, c.getConstructorCallsFromSelf(), owner, name, "构造");
    add(out, c.getConstructorReferencesFromSelf(), owner, name, "构造引用");
    return out;
  }

  private static void add(List<Site> out, Set<? extends JavaAccess<?>> accesses, Predicate<JavaClass> owner, Predicate<String> name, String form) {
    for (JavaAccess<?> a : accesses) {
      if (owner.test(a.getTargetOwner()) && name.test(a.getName())) out.add(new Site(a.getOrigin(), form, a.getTargetOwner().getName(), a.getName()));
    }
  }

  /** 一处访问（调用 / 方法引用 / 构造 / 构造引用）：在哪（origin，完整签名区分重载、内部类、lambda）、调用对象类型、成员名、目标完整签名 */
  record Access(JavaCodeUnit origin, String form, JavaClass owner, String name, String target) {
    /** 精确的"调用点"：调用方完整签名 → 目标完整签名（例外按它登记，同名重载、内部类、lambda 的签名都不一样，蹭不到） */
    String site() {
      return origin.getFullName() + " -> " + target;
    }
  }

  /** 这个类里的全部访问 */
  static List<Access> accesses(JavaClass c) {
    List<Access> out = new ArrayList<>();
    for (var a : c.getMethodCallsFromSelf()) out.add(new Access(a.getOrigin(), "调用", a.getTargetOwner(), a.getName(), a.getTarget().getFullName()));
    for (var a : c.getMethodReferencesFromSelf()) out.add(new Access(a.getOrigin(), "方法引用", a.getTargetOwner(), a.getName(), a.getTarget().getFullName()));
    for (var a : c.getConstructorCallsFromSelf()) out.add(new Access(a.getOrigin(), "构造", a.getTargetOwner(), a.getName(), a.getTarget().getFullName()));
    for (var a : c.getConstructorReferencesFromSelf()) out.add(new Access(a.getOrigin(), "构造引用", a.getTargetOwner(), a.getName(), a.getTarget().getFullName()));
    return out;
  }

  /**
   * 允许清单式的规则（#160 复审 N1～N6，"检查形式漏看"第 4 次后改的思路：不再逐个补禁止项，而是圈一个范围、范围里只许清单上的）：
   * <ul>
   *   <li>{@code scope}：哪些"类型 + 成员"归这条规则管（按调用对象的类型名和成员名判，例如整个 {@code java.net.} 包）；</li>
   *   <li>{@code allowed}：范围里允许的，类型全名 → 成员名（构造写 {@code <init>}；{@code "*"} = 这个类型的都行）。异常类型（Throwable 子类）一律允许，不做 I/O；</li>
   *   <li>{@code allowedSupertypes}：生产类可以继承 / 实现的范围内类型（其余的继承、实现一律红，免得调用落在自家子类上看不见）。</li>
   * </ul>
   */
  record Allowlist(String what, BiPredicate<String, String> scope, Map<String, Set<String>> allowed, Set<String> allowedSupertypes, String why) {
    boolean permits(JavaClass owner, String name) {
      if (owner.isAssignableTo(Throwable.class)) return true;
      Set<String> ms = allowed.get(owner.getName());
      return ms != null && (ms.contains("*") || ms.contains(name));
    }
  }

  /**
   * 不在允许清单里的地方（每处一行）。exactSites 是逐个登记的例外调用点（{@link Access#site()}），每个必须<b>正好匹配一处</b>：
   * 一处都没有 → 报"例外已经没用了"；多于一处 → 只放行不了，全报。
   */
  static List<String> outside(Iterable<JavaClass> classes, Allowlist rule, Set<String> exactSites) {
    List<String> out = new ArrayList<>();
    Map<String, List<String>> hits = new TreeMap<>();
    for (String s : exactSites) hits.put(s, new ArrayList<>());
    for (JavaClass c : classes) {
      for (JavaClass sup : supertypes(c)) {
        if (rule.scope().test(sup.getName(), "") && !rule.allowedSupertypes().contains(sup.getName()) && !sup.isAssignableTo(Throwable.class)) {
          out.add(c.getName() + "：继承 / 实现了 " + sup.getName() + "（不在" + rule.what() + "允许清单里：" + rule.why() + "）");
        }
      }
      for (Access a : accesses(c)) {
        if (!rule.scope().test(a.owner().getName(), a.name()) || rule.permits(a.owner(), a.name())) continue;
        String line = top(c) + "：" + a.form() + " " + a.owner().getName() + "." + a.name() + "（在 " + a.origin().getFullName() + "；不在" + rule.what() + "允许清单里：" + rule.why() + "）";
        if (hits.containsKey(a.site())) hits.get(a.site()).add(line);
        else out.add(line);
      }
    }
    hits.forEach((site, lines) -> {
      if (lines.isEmpty()) out.add("例外 " + site + " 一处都没匹配到（代码改了就把登记删掉）");
      else if (lines.size() > 1) out.addAll(lines);
    });
    return out;
  }

  private static List<JavaClass> supertypes(JavaClass c) {
    List<JavaClass> out = new ArrayList<>(c.getAllRawSuperclasses());
    out.addAll(c.getAllRawInterfaces());
    return out;
  }

  /** 方法上 type 注解的全部实例（直接、元注解、可重复注解的容器都算，属性按 @AliasFor 合并）；没有就是空列表 */
  static <A extends Annotation> List<A> annotations(JavaMethod m, Class<A> type) {
    return List.copyOf(AnnotatedElementUtils.getMergedRepeatableAnnotations(m.reflect(), type));
  }
}
