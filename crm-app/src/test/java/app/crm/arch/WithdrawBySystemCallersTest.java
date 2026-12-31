package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（crm-a-batch#3，crm-sync-baseline 第 3 次复审 🟡1 / 遗留 ⑪）：审批中心的系统撤回 {@code ApprovalCenter.withdrawBySystem}
 * 不调处理器、不看发起人和可撤回状态，直接把单子撤掉——只许 MT5 新基线作废 / 取消后的 {@code MtBaselineService.closeStaleApprovals} 调。
 * 别处要撤单走 {@code withdraw}（核发起人、调处理器）。读编译后的类（ArchUnit，{@link CallSites}：调用、方法引用都算），白名单按方法签名。
 */
class WithdrawBySystemCallersTest {
  static final String OWNER = "app.crm.approval.api.ApprovalCenter";
  static final Set<String> ALLOWED = Set.of("app.crm.mtsync.internal.MtBaselineService.closeStaleApprovals()");

  static Set<String> callers(Iterable<JavaClass> classes) {
    TreeSet<String> out = new TreeSet<>();
    for (JavaClass c : classes) {
      for (CallSites.Site s : CallSites.uses(c, t -> OWNER.equals(t.getName()), "withdrawBySystem"::equals)) {
        String where = s.origin().getFullName();
        if (!ALLOWED.contains(where)) out.add(where + "（" + s.form() + " " + s.owner() + ".withdrawBySystem）");
      }
    }
    return out;
  }

  @Test
  @DisplayName("withdrawBySystem（系统撤回审批单）只许 MtBaselineService.closeStaleApprovals 调")
  void 只许新基线调() {
    var prod = new ClassFileImporter().importPackages("app.crm").stream()
        .filter(c -> c.getSource().map(s -> s.getUri().toString().contains("/target/classes/")).orElse(false)).toList();
    assertThat(prod).as("读到了生产类").hasSizeGreaterThan(100);
    assertThat(callers(prod)).as("系统撤回不核发起人、不调处理器，只给新基线作废 / 取消用").isEmpty();
  }

  @Test
  @DisplayName("反例：测试类自己调 withdrawBySystem 会被认出来（检查本身不是空转）")
  void 认得出别的调用方() {
    var mine = new ClassFileImporter().importClasses(Probe.class);
    assertThat(callers(mine)).singleElement().asString().contains("Probe.call(").contains("withdrawBySystem");
  }

  /** 反例：别处调系统撤回 */
  static class Probe {
    @SuppressWarnings("unused")
    boolean call(app.crm.approval.api.ApprovalCenter c) {
      return c.withdrawBySystem(null, "x");
    }
  }
}
