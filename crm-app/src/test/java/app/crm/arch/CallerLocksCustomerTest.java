package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * rule15-fix 第 1 个 PR（协调 12-23 要求"只写注释不够，加机器保证"）：几个"调用方必须先锁客户行"的方法不再自己锁客户行
 * （调用方锁客户行后要先锁排在后面的行——对账差异、入金单——再来，这里再锁客户行会被锁顺序检查报"后锁客户行"），
 * 所以要求每个调用点所在的方法（ArchUnit 把 lambda 里的调用算到外层方法）在<b>同一个方法里、更早的行</b>先调 {@code Customers#lockForUpdate}。
 * <ul>
 *   <li>{@code Restrictions#addBySystem / releaseBySystem}（恢复后差异限制）</li>
 *   <li>{@code ReversalSuspendOps#addReversalForCustomer}（入金冲正按客户挂起出金）</li>
 * </ul>
 * 只许直接调用（方法引用看不到先后，报红）。<b>看不到的</b>（靠审查和 DB 用例）：锁的是不是同一个客户号；经别的帮手方法间接锁。
 */
class CallerLocksCustomerTest {
  static final String LOCK_OWNER = "app.crm.customer.api.Customers";
  static final Set<String> LOCKS = Set.of("lockForUpdate", "lockAndRead", "lockWithParent", "lockAll");
  /** 受管的方法：类型（接口和实现都算）→ 方法名 */
  static final Map<String, Set<String>> GUARDED = Map.of(
      "app.crm.risk.api.Restrictions", Set.of("addBySystem", "releaseBySystem"),
      "app.crm.funds.api.ReversalSuspendOps", Set.of("addReversalForCustomer"));
  static final String RULE = "调用方必须先锁客户行：调这些方法之前，同一个方法里要先调 Customers#lockForUpdate";

  static JavaClasses production() {
    return new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
  }

  /** 返回 [问题, 扫到的调用点数] */
  static List<String> problems(Iterable<JavaClass> classes, List<int[]> seen) {
    List<String> out = new ArrayList<>();
    int n = 0;
    for (JavaClass c : classes) {
      for (Map.Entry<String, Set<String>> g : GUARDED.entrySet()) {
        for (CallSites.Site s : CallSites.uses(c, t -> t.isAssignableTo(g.getKey()), g.getValue()::contains)) {
          n++;
          JavaCodeUnit o = s.origin();
          String where = o.getFullName();
          if (!s.form().equals("调用")) {
            out.add(where + " 用" + s.form() + "调了 " + s.name() + "（看不到先后，只许直接调用）— " + RULE);
            continue;
          }
          int at = o.getMethodCallsFromSelf().stream().filter(k -> k.getName().equals(s.name()) && k.getTargetOwner().isAssignableTo(g.getKey()))
              .mapToInt(JavaCall::getLineNumber).min().orElse(Integer.MAX_VALUE);
          boolean locked = o.getMethodCallsFromSelf().stream()
              .anyMatch(k -> k.getTargetOwner().isAssignableTo(LOCK_OWNER) && LOCKS.contains(k.getName()) && k.getLineNumber() < at);
          if (!locked) out.add(where + ":" + at + " 调 " + s.name() + " 之前没有在同一个方法里调 Customers#lockForUpdate — " + RULE);
        }
      }
    }
    seen.add(new int[] {n});
    return out;
  }

  @Test
  @DisplayName("rule15-fix：系统加 / 撤限制、入金冲正挂起出金的调用方，同一方法里先锁客户行")
  void 调用方先锁客户行() {
    List<int[]> seen = new ArrayList<>();
    assertThat(problems(production(), seen)).isEmpty();
    // 扫到了：导入加限制、撤限制、入金冲正 3 处（不是因为一个都没扫到才通过）
    assertThat(seen.get(0)[0]).isGreaterThanOrEqualTo(3);
  }
}
