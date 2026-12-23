package app.crm.arch;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.lang.EvaluationResult;
import java.util.List;

/**
 * 模块边界规则（技术方案 1.4，照 Trading 的 ModuleRules）：模块 A 的代码不能依赖模块 B 里 {@code api} 包以外的类；
 * {@code common} 不能依赖任何业务模块。规则按根包名生成，正式代码和测试里的反例共用同一套规则。
 */
final class ModuleRules {
  static final List<String> MODULES = List.of("identity", "customer", "tradeacct", "funds", "payment", "mtsync", "ib", "rebate", "sales",
      "approval", "recon", "risk", "notify", "admin", "kyc", "alert", "home", "nightly", "monitor", "restore");

  private ModuleRules() {}

  static EvaluationResult check(String root, JavaClasses classes) {
    EvaluationResult result = null;
    for (String from : MODULES) {
      for (String to : MODULES) {
        if (from.equals(to)) continue;
        EvaluationResult r = noClasses().that().resideInAPackage(root + "." + from + "..")
            .should().dependOnClassesThat(internalOf(root, to))
            .because(from + " 模块只能调用 " + to + " 模块的 api 包")
            .allowEmptyShould(true)
            .evaluate(classes);
        if (result == null) result = r;
        else result.add(r);
      }
    }
    EvaluationResult common = noClasses().that().resideInAPackage(root + ".common..")
        .should().dependOnClassesThat(DescribedPredicate.describe("业务模块的类", c -> MODULES.stream().anyMatch(m -> inModule(root, m, c))))
        .because("common 是公共代码，不能反过来依赖业务模块")
        .allowEmptyShould(true)
        .evaluate(classes);
    result.add(common);
    return result;
  }

  private static boolean inModule(String root, String module, JavaClass c) {
    String base = root + "." + module;
    String p = c.getPackageName();
    return p.equals(base) || p.startsWith(base + ".");
  }

  private static DescribedPredicate<JavaClass> internalOf(String root, String module) {
    String api = root + "." + module + ".api";
    return DescribedPredicate.describe(module + " 模块 api 包以外的类", c -> {
      String p = c.getPackageName();
      return inModule(root, module, c) && !(p.equals(api) || p.startsWith(api + "."));
    });
  }
}
