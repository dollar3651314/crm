package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

/** 模块之间只通过对方的 api 包调用；common 不依赖业务模块。违反就 CI 失败。 */
class ModuleBoundaryTest {

  @Test
  void 正式代码遵守模块边界() {
    var classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    var result = ModuleRules.check("app.crm", classes);
    assertThat(result.hasViolation()).as(result.getFailureReport().toString()).isFalse();
  }

  @Test
  void 规则能拦住跨模块直接调用内部类() {
    var result = ModuleRules.check("archfixture.bad", new ClassFileImporter().importPackages("archfixture.bad"));
    assertThat(result.hasViolation()).isTrue();
    assertThat(result.getFailureReport().toString()).contains("archfixture.bad.funds.Transfer").contains("archfixture.bad.customer.internal.CustomerRepo");
  }

  @Test
  void 通过对方的api包调用是允许的() {
    assertThat(ModuleRules.check("archfixture.good", new ClassFileImporter().importPackages("archfixture.good")).hasViolation()).isFalse();
  }

  @Test
  void 规则能拦住common依赖业务模块() {
    var result = ModuleRules.check("archfixture.commonbad", new ClassFileImporter().importPackages("archfixture.commonbad"));
    assertThat(result.hasViolation()).isTrue();
    assertThat(result.getFailureReport().toString()).contains("archfixture.commonbad.common.Helper");
  }

  @Test
  void 替身不进正式代码() {
    var classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    assertThat(classes.stream().map(c -> c.getName()).filter(n -> n.contains(".fake.") || n.contains("Fake")).toList())
        .as("假 TopUP、SMTP 模拟这类替身只许放在测试代码里（运维安全审查 🟡6）").isEmpty();
  }
}
