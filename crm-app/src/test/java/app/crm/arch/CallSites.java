package app.crm.arch;

import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethod;
import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import org.springframework.core.annotation.AnnotatedElementUtils;

/**
 * 机器检查的共用件。"检查形式漏看"已经出过 3 次（PR #19 MailEntryTest；#149 → #158 两轮审查），所以集中放在这里：
 * <ul>
 *   <li>{@link #uses}：找一个类里对某个方法或构造的<b>全部</b>用法。直接调用、方法引用（{@code http::send}）、构造调用（{@code new X()}）、
 *       构造引用（{@code X::new}）都算；lambda、内部类、匿名类按 {@link #top} 归到外层类。</li>
 *   <li>{@link #banned}（"禁止调用清单"）：按 {@link Ban} 列出不许用的方法或构造。调用对象是这个类型<b>或它的子类型</b>都算，所以继承一下也躲不过。</li>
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

  /**
   * 禁止调用清单里的一条：类型 type（含子类型）上名字满足 name 的方法或构造（构造的名字是 {@code <init>}）。
   * what 是报错里怎么称呼它，why 是为什么不许用、该改用什么。
   */
  record Ban(String type, Predicate<String> name, String what, String why) {
    /** 这个类型的任何方法和构造都不许用 */
    static Ban any(String type, String what, String why) {
      return new Ban(type, n -> true, what, why);
    }

    /** 只禁这几个名字（构造写 {@code <init>}） */
    static Ban only(String type, Set<String> names, String what, String why) {
      return new Ban(type, names::contains, what, why);
    }

    /** 禁名字以 prefix 开头的方法 */
    static Ban prefix(String type, String prefix, String what, String why) {
      return new Ban(type, n -> n.startsWith(prefix), what, why);
    }
  }

  /** 违反禁止调用清单的地方：每处一行"外层类：形式 名称（原因）"；allow 里的"外层类#方法名"跳过（调用方自己写明理由） */
  static List<String> banned(Iterable<JavaClass> classes, List<Ban> bans, Set<String> allow) {
    List<String> out = new ArrayList<>();
    for (JavaClass c : classes) {
      for (Ban b : bans) {
        for (Site s : uses(c, t -> t.isAssignableTo(b.type()), b.name())) {
          if (allow.contains(top(c) + "#" + s.origin().getName())) continue;
          out.add(top(c) + "：" + s.form() + " " + b.what() + "（" + b.why() + "）");
        }
      }
    }
    return out;
  }

  /** 方法上 type 注解的全部实例（直接、元注解、可重复注解的容器都算，属性按 @AliasFor 合并）；没有就是空列表 */
  static <A extends Annotation> List<A> annotations(JavaMethod m, Class<A> type) {
    return List.copyOf(AnnotatedElementUtils.getMergedRepeatableAnnotations(m.reflect(), type));
  }
}
