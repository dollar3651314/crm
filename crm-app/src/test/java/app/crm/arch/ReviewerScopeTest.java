package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.approval.api.Reviewer;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaConstructorCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（crm-scope-fix#1）：正式代码里造 {@link Reviewer} 一律带客户数据范围（8 个参数的构造）。不带范围的 7 参数构造等于"全部范围"，
 * 只留给测试——正式代码用了，审批中心的列表、角标、详情就不按数据范围过滤（第 1 批 D4-1 那个洞）。
 * <p>读编译后的类（ArchUnit），按构造调用的目标参数个数认；lambda 里的调用也算（ArchUnit 记在外层方法上）。看不到：反射造的。
 */
class ReviewerScopeTest {
  static final String RULE = "正式代码造 Reviewer 要带客户数据范围（8 个参数；7 个参数的构造等于全部范围，只给测试用）";

  /** 调了不带范围的构造的地方（类名#方法名），每条带规则原文 */
  static List<String> problems(Iterable<JavaClass> classes) {
    TreeSet<String> out = new TreeSet<>();
    for (JavaClass c : classes) {
      if (c.getName().equals(Reviewer.class.getName())) continue; // 7 参数构造自己转调 8 参数的
      for (JavaConstructorCall call : c.getConstructorCallsFromSelf()) {
        if (call.getTargetOwner().getName().equals(Reviewer.class.getName()) && call.getTarget().getRawParameterTypes().size() == 7) {
          out.add(call.getOrigin().getFullName() + "：" + RULE);
        }
      }
    }
    return List.copyOf(out);
  }

  @Test
  @DisplayName("正式代码（app.crm）里没有不带数据范围造 Reviewer 的")
  void 正式代码都带范围() {
    var classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    assertThat(problems(classes)).isEmpty();
  }

  @Test
  @DisplayName("反例：直接 new、lambda 里 new 各报一条（带规则原文），带了范围的不报")
  void 反例() {
    List<String> bad = problems(new ClassFileImporter().importPackages("archfixture.reviewerscope"));
    assertThat(bad).hasSize(2).allMatch(s -> s.endsWith(RULE));
    assertThat(bad).anyMatch(s -> s.contains("ReviewerAllScope.bare(")).anyMatch(s -> s.contains("ReviewerAllScope.viaLambda(")).noneMatch(s -> s.contains("scoped("));
  }
}
