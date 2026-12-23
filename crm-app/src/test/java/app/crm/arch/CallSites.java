package app.crm.arch;

import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 机器检查的共用件（第 7 批 B7-6 #158 审查 🟡2："调用形式漏看"第 2 次，抽成一处）：找一个类里对某个方法 / 构造的<b>全部</b>用法——
 * 直接调用、方法引用（{@code http::send}）、构造调用（{@code new X()}）、构造引用（{@code X::new}）都算。lambda、内部类、匿名类按 {@link #top} 归到外层类。
 * 以后写"谁调了 X"的检查一律用这里，不要只看 {@code getMethodCallsFromSelf}（第 1 次：PR #19 MailEntryTest 把方法引用、构造都当依赖才补齐）。
 */
final class CallSites {
  private CallSites() {}

  /** 一处用法：在哪个方法 / 构造里、用的是哪种形式 */
  record Site(JavaCodeUnit origin, String form) {}

  /** 外层类全名（去掉 $ 后面的部分） */
  static String top(JavaClass c) {
    String n = c.getName();
    int i = n.indexOf('$');
    return i < 0 ? n : n.substring(0, i);
  }

  /** 这个类里对 owner 的 names（构造写 {@code <init>}）的全部用法 */
  static List<Site> uses(JavaClass c, String owner, Set<String> names) {
    List<Site> out = new ArrayList<>();
    add(out, c.getMethodCallsFromSelf(), owner, names, "调用");
    add(out, c.getMethodReferencesFromSelf(), owner, names, "方法引用");
    add(out, c.getConstructorCallsFromSelf(), owner, names, "构造");
    add(out, c.getConstructorReferencesFromSelf(), owner, names, "构造引用");
    return out;
  }

  private static void add(List<Site> out, Set<? extends JavaAccess<?>> accesses, String owner, Set<String> names, String form) {
    for (JavaAccess<?> a : accesses) {
      if (a.getTargetOwner().getName().equals(owner) && names.contains(a.getName())) out.add(new Site(a.getOrigin(), form));
    }
  }
}
