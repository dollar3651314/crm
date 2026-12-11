package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查 M1（第 1 批 D3b，D3 方案）：发邮件只能经过 {@code notify.api.TemplateMailer}。用 ArchUnit 读编译后的类（不靠正则扫源码）：
 * <ol>
 *   <li>除了 TemplateMailer 自己（按全名，不含它的嵌套类、匿名类），没有任何类依赖 {@code notify.internal.MailOutbox}——
 *       调用、方法引用、字段、参数、构造、继承都是"依赖"，lambda 的方法体编进外层类、匿名类是单独的类，都算到写它的那个类头上；</li>
 *   <li>TemplateMailer、MailOutbox 都是 final（不能靠子类加一个发自定义正文的方法）；</li>
 *   <li>TemplateMailer 的公开方法只有 {@link #MAILER_API} 这几个（新加一个"发自定义正文"的公开方法就报）。</li>
 * </ol>
 * 看不到的：反射调 enqueueRaw、在 SQL 里直接写 mail_outbox（那是 M2 {@link OutboxSqlTest} 管）。
 */
class MailEntryTest {
  static final String OUTBOX = "app.crm.notify.internal.MailOutbox";
  static final String MAILER = "app.crm.notify.api.TemplateMailer";
  static final Set<String> MAILER_API = Set.of("send", "alert", "templateChanged", "securityAlertEmails");

  /** 依赖 MailOutbox 的地方（mailer 是唯一允许的类的全名） */
  static List<String> dependents(Iterable<JavaClass> classes, String mailer) {
    List<String> out = new ArrayList<>();
    for (JavaClass c : classes) {
      if (c.getName().equals(mailer) || c.getName().equals(OUTBOX)) continue;
      for (Dependency d : c.getDirectDependenciesFromSelf()) {
        if (d.getTargetClass().getName().equals(OUTBOX)) {
          out.add(c.getName() + "：" + d.getDescription());
        }
      }
    }
    return out;
  }

  /** 公开方法名（不含从 Object 继承的） */
  static Set<String> publicMethods(JavaClass c) {
    Set<String> out = new TreeSet<>();
    for (JavaMethod m : c.getMethods()) if (m.getModifiers().contains(JavaModifier.PUBLIC)) out.add(m.getName());
    return out;
  }

  static List<String> apiProblems(JavaClass mailer, Set<String> allowed) {
    List<String> out = new ArrayList<>();
    if (!mailer.getModifiers().contains(JavaModifier.FINAL)) out.add(mailer.getName() + " 要是 final");
    for (String m : publicMethods(mailer)) if (!allowed.contains(m)) out.add(mailer.getName() + " 多了公开方法 " + m + "（发信只能按模板键）");
    return out;
  }

  @Test
  @DisplayName("M1：只有 TemplateMailer 依赖 MailOutbox；两个类都是 final；TemplateMailer 的公开方法只有 send、alert、templateChanged、securityAlertEmails")
  void 只有模板发信器能写发件箱() {
    JavaClasses classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    assertThat(classes.contain(MAILER)).isTrue();
    assertThat(dependents(classes, MAILER)).isEmpty();
    assertThat(classes.get(OUTBOX).getModifiers()).contains(JavaModifier.FINAL);
    assertThat(apiProblems(classes.get(MAILER), MAILER_API)).isEmpty();
    // TemplateMailer 自己确实在用 MailOutbox（检查不是空转）
    assertThat(classes.get(MAILER).getDirectDependenciesFromSelf()).anyMatch(d -> d.getTargetClass().getName().equals(OUTBOX));
  }

  @Test
  @DisplayName("M1 反例：直接调用、方法引用、包一层、匿名内部类、lambda、别的包里同名的 TemplateMailer 都报；只用 TemplateMailer 的不报；多出来的公开方法、不是 final 也报")
  void 反例() {
    JavaClasses fx = new ClassFileImporter().importPackages("archfixture.mail");
    List<String> bad = dependents(fx, MAILER);
    Set<String> who = new TreeSet<>();
    for (String b : bad) who.add(b.substring(0, b.indexOf('：')));
    assertThat(who).containsExactlyInAnyOrder("archfixture.mail.MailBypasses$Direct", "archfixture.mail.MailBypasses$MethodRef",
        "archfixture.mail.MailBypasses$Wrapper", "archfixture.mail.MailBypasses$Anonymous", "archfixture.mail.MailBypasses$Anonymous$1",
        "archfixture.mail.MailBypasses$Lambda",
        "archfixture.mail.TemplateMailer", "archfixture.mail.TemplateMailer$Leak");
    // 把同名类当成"发信入口"再查一遍：它自己豁免，它的嵌套类 Leak 照样报（豁免只按全名，不按前缀）
    assertThat(dependents(fx, "archfixture.mail.TemplateMailer")).anyMatch(b -> b.startsWith("archfixture.mail.TemplateMailer$Leak："))
        .noneMatch(b -> b.startsWith("archfixture.mail.TemplateMailer："));
    // 匿名类自己（$1）单独被认出来：真正调用 enqueueRaw 的是它，不只是外层方法的参数类型
    assertThat(bad).anyMatch(b -> b.startsWith("archfixture.mail.MailBypasses$Anonymous$1：") && b.contains("enqueueRaw"));
    // 方法引用单独核对：确实是从方法引用认出来的
    assertThat(bad).anyMatch(b -> b.startsWith("archfixture.mail.MailBypasses$MethodRef") && b.contains("enqueueRaw"));
    // 同名不同包的 TemplateMailer：多出来的 sendRaw 报
    assertThat(apiProblems(fx.get("archfixture.mail.TemplateMailer"), MAILER_API)).containsExactly("archfixture.mail.TemplateMailer 多了公开方法 sendRaw（发信只能按模板键）");
    // 不是 final 的报（Quad 接口拿来当"不是 final 的类"）
    assertThat(apiProblems(fx.get("archfixture.mail.MailBypasses$Quad"), Set.of("go"))).containsExactly("archfixture.mail.MailBypasses$Quad 要是 final");
  }
}
