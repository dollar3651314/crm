package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 邮箱全系统唯一（Amos 2026-12-18）的机器检查：生产代码里每个建客户（{@code Customers.create}）、建员工（{@code StaffAuthRepo.insertStaff}）的方法，
 * 都要在同一个方法里、写入之前调 {@code EmailOwners.claim}（拿邮箱锁再查员工、客户两张表）。以后加"后台代客注册""改邮箱"之类的新入口忘了调就 CI 红。
 * "claim 是事务里第一条读表的语句"这一点字节码看不出，靠审查和 EmailUniqueTest 的闸门用例。
 */
class EmailClaimRuleTest {
  static final String CLAIM_OWNER = "app.crm.common.email.EmailOwners";

  static boolean isWrite(JavaMethodCall call) {
    String owner = call.getTarget().getOwner().getName();
    String name = call.getName();
    return owner.equals("app.crm.customer.api.Customers") && name.equals("create") || owner.equals("app.crm.admin.auth.StaffAuthRepo") && name.equals("insertStaff");
  }

  static List<String> violations(JavaClasses classes) {
    List<String> out = new ArrayList<>();
    for (JavaClass c : classes) {
      for (JavaCodeUnit m : c.getCodeUnits()) {
        OptionalInt write = m.getMethodCallsFromSelf().stream().filter(EmailClaimRuleTest::isWrite).mapToInt(JavaMethodCall::getLineNumber).min();
        if (write.isEmpty()) continue;
        OptionalInt claim = m.getMethodCallsFromSelf().stream()
            .filter(x -> x.getTarget().getOwner().getName().equals(CLAIM_OWNER) && x.getName().equals("claim")).mapToInt(JavaMethodCall::getLineNumber).min();
        if (claim.isEmpty() || claim.getAsInt() > write.getAsInt()) {
          out.add(m.getFullName() + "（第 " + write.getAsInt() + " 行写邮箱）：写之前要先调 EmailOwners.claim（邮箱全系统唯一，Amos 2026-12-18）");
        }
      }
    }
    return out;
  }

  @Test
  @DisplayName("Amos 12-18 邮箱全系统唯一：生产代码里建客户 / 建员工的方法都先调 EmailOwners.claim")
  void 生产代码都先拿邮箱锁() {
    JavaClasses classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    assertThat(violations(classes)).isEmpty();
    // 规则确实看到了入口（不是因为一个都没找到才"通过"）：注册、新建员工、首位超管三处
    long entries = classes.stream().flatMap(c -> c.getCodeUnits().stream())
        .filter(m -> m.getMethodCallsFromSelf().stream().anyMatch(EmailClaimRuleTest::isWrite)).count();
    assertThat(entries).isGreaterThanOrEqualTo(3);
  }

  @Test
  @DisplayName("Amos 12-18 邮箱全系统唯一：规则拦得住\"没调 claim\"和\"claim 在写之后\"，放过先 claim 的（含 lambda 里）")
  void 反例() {
    List<String> v = violations(new ClassFileImporter().importPackages("archfixture.emailclaim"));
    assertThat(v).hasSize(2);
    assertThat(v).anyMatch(x -> x.contains("noClaim")).anyMatch(x -> x.contains("claimAfter"));
  }
}
