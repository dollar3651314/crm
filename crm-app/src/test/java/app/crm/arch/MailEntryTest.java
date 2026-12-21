package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.AccessTarget;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查 M1（第 1 批 D3b，D3 方案）：发邮件只能经过 {@code notify.api.TemplateMailer}。用 ArchUnit 读编译后的类（不靠正则扫源码）。
 * 检查范围是 {@code target/classes} 整个目录（不按包名导入，PR #19 测试审查 🟡2 的 B2：放在 app.crm 以外的类以前看不到），并核对导入的类数 = 目录里的 class 文件数。
 * <ol>
 *   <li>除了 TemplateMailer 自己（按全名，不含它的嵌套类、匿名类），没有任何类依赖 {@code notify.internal.MailOutbox}——
 *       调用、方法引用、字段、参数、构造、继承都是"依赖"，lambda 的方法体编进外层类、匿名类是单独的类，都算到写它的那个类头上；</li>
 *   <li>TemplateMailer、MailOutbox 都是 final（不能靠子类加一个发自定义正文的方法）；</li>
 *   <li>TemplateMailer 的非 private 方法按"名字 + 参数类型"和 {@link #MAILER_API} 逐个比（B4 同名重载、B5 包内可见的方法以前都放行）；</li>
 *   <li>只有 {@code notify.api.Templates}（按全名）能调或引用 {@code TemplateRepo.insert}，也没有类继承 TemplateRepo（PR #19 运维安全审查 🟡3：
 *       插模板新版本必须经过保存，才有审计和"模板被改"提醒）。</li>
 * </ol>
 * 看不到的（故意绕过，靠代码审查）：反射、{@code MethodHandles.lookup().findVirtual(TemplateRepo.class, "ins" + "ert", …)} 调 enqueueRaw、insert
 * （方法名拼出来的这里看不见，PR #19 第 3 轮复审 🟢3）；在 SQL 里直接写 mail_outbox、notify_template（那是 M2 {@link OutboxSqlTest} 管）。
 */
class MailEntryTest {
  static final String OUTBOX = "app.crm.notify.internal.MailOutbox";
  static final String MAILER = "app.crm.notify.api.TemplateMailer";
  static final String REPO = "app.crm.notify.internal.TemplateRepo";
  static final String TEMPLATES = "app.crm.notify.api.Templates";
  private static final String K = "app.crm.notify.api.TemplateKey";
  private static final String V = "app.crm.notify.api.MailVars";
  private static final String S = "java.lang.String";

  /** TemplateMailer 允许的非 private 方法（名字 + 参数类型全名 → 理由）。都不能带自定义主题、正文进发件箱 */
  static final Map<String, String> MAILER_API = Map.ofEntries(
      Map.entry("send(" + K + "," + S + "," + V + ")", "按模板发给一个人"),
      Map.entry("alert(" + K + "," + V + ")", "按模板发给安全告警邮箱"),
      Map.entry("sendTracked(" + K + "," + S + "," + V + ")", "按模板发给指定的一个地址、返回发件箱 id（只许 TRACKED 里的只读模板：提醒邮箱的测试邮件，第 1 批 D4-c）"),
      Map.entry("alertAlso(" + K + ",java.util.Collection," + V + ")", "按模板发给安全告警邮箱 + 给的几个地址（只许 ALSO 里的只读模板：提醒收件人被改，第 1 批 D4-c）"),
      Map.entry("templateChanged(" + S + "," + K + ",int," + S + ",java.util.List)", "模板被改提醒（正文是固定格式 + 截短的改前改后）"),
      Map.entry("alertList(" + K + ",java.util.Collection," + V + ")", "按模板发给提醒邮箱某一类的收件人（只许 LIST 里的只读模板：时钟告警，B147 / E-40）"),
      Map.entry("securityAlertEmails()", "只读配置"),
      Map.entry("templateCheckWarning(java.util.List)", "启动检查发现模板有不影响发信的问题时的提醒（固定正文，只写键、字段、代码）"),
      Map.entry("render(" + K + "," + V + ")", "包内：按当前版本渲染，不写发件箱"),
      Map.entry("compose(" + K + "," + S + "," + S + "," + S + "," + S + "," + V + ")", "包内：预览和真发信共用的渲染，不写发件箱"),
      Map.entry("fieldName(" + S + ",int)", "包内：字段的中英文名"),
      Map.entry("cut(" + S + ",int)", "包内：提醒里改前改后截短"),
      Map.entry("section(" + K + "," + S + "," + V + "," + S + ")", "包内：一种语言那一段（渲染 + 固定结尾），预览算固定结尾的位置，不写发件箱"));

  /** 整个目录导入（不按包名） */
  static JavaClasses importAll(Path root) {
    return new ClassFileImporter().importPath(root);
  }

  static long classFiles(Path root) throws IOException {
    try (Stream<Path> s = Files.walk(root)) {
      return s.filter(p -> p.toString().endsWith(".class")).count();
    }
  }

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

  /** 非 private 方法的"名字(参数类型全名,…)"（不含从父类继承的） */
  static Set<String> api(JavaClass c) {
    Set<String> out = new TreeSet<>();
    for (JavaMethod m : c.getMethods()) {
      if (m.getModifiers().contains(JavaModifier.PRIVATE)) continue;
      out.add(m.getName() + "(" + m.getRawParameterTypes().stream().map(JavaClass::getName).collect(Collectors.joining(",")) + ")");
    }
    return out;
  }

  static List<String> apiProblems(JavaClass mailer, Set<String> allowed) {
    List<String> out = new ArrayList<>();
    if (!mailer.getModifiers().contains(JavaModifier.FINAL)) out.add(mailer.getName() + " 要是 final");
    for (String m : api(mailer)) if (!allowed.contains(m)) out.add(mailer.getName() + " 多了非 private 方法 " + m + "（发信只能按模板键）");
    return out;
  }

  /** 调用或引用 TemplateRepo.insert、继承 TemplateRepo 的地方（templates 是唯一允许调 insert 的类的全名） */
  static List<String> repoInserts(Iterable<JavaClass> classes, String templates) {
    List<String> out = new ArrayList<>();
    for (JavaClass c : classes) {
      if (c.getName().equals(REPO)) continue;
      if (c.getRawSuperclass().map(s -> s.getName().equals(REPO)).orElse(false)) out.add(c.getName() + "：继承了 TemplateRepo");
      if (c.getName().equals(templates)) continue;
      List<JavaAccess<?>> acc = new ArrayList<>(c.getMethodCallsFromSelf());
      acc.addAll(c.getMethodReferencesFromSelf());
      for (JavaAccess<?> a : acc) {
        AccessTarget t = a.getTarget();
        if (t.getOwner().getName().equals(REPO) && t.getName().equals("insert")) out.add(c.getName() + "：" + a.getDescription());
      }
    }
    return out;
  }

  private static Set<String> who(List<String> bad) {
    Set<String> out = new TreeSet<>();
    for (String b : bad) out.add(b.substring(0, b.indexOf('：')));
    return out;
  }

  @Test
  @DisplayName("M1：target/classes 全部类里只有 TemplateMailer 依赖 MailOutbox；两个类都是 final；TemplateMailer 的非 private 方法按名字 + 参数类型对得上；只有 Templates 调 TemplateRepo.insert")
  void 只有模板发信器能写发件箱() throws IOException {
    JavaClasses classes = importAll(AuditTableRefsTest.CLASSES);
    assertThat(classes).as("导入了目录里的全部类（范围不按包名）").hasSize((int) classFiles(AuditTableRefsTest.CLASSES));
    assertThat(classes.contain(MAILER)).isTrue();
    assertThat(dependents(classes, MAILER)).isEmpty();
    assertThat(classes.get(OUTBOX).getModifiers()).contains(JavaModifier.FINAL);
    assertThat(apiProblems(classes.get(MAILER), MAILER_API.keySet())).isEmpty();
    assertThat(MAILER_API.keySet()).as("白名单里的方法都还在（删掉的要从白名单里去掉）").isSubsetOf(api(classes.get(MAILER)));
    // TemplateMailer 自己确实在用 MailOutbox（检查不是空转）
    assertThat(classes.get(MAILER).getDirectDependenciesFromSelf()).anyMatch(d -> d.getTargetClass().getName().equals(OUTBOX));
    assertThat(repoInserts(classes, TEMPLATES)).isEmpty();
    // Templates 确实在调 insert（检查不是空转）
    assertThat(repoInserts(classes, "没有这个类")).anyMatch(b -> b.startsWith(TEMPLATES + "："));
  }

  @Test
  @DisplayName("M1 反例：直接调用、方法引用、包一层、匿名内部类、lambda、别的包里同名的 TemplateMailer 都报；只用 TemplateMailer 的不报；多出来的公开方法、同名重载、包内可见的方法、不是 final 也报")
  void 反例() {
    JavaClasses fx = new ClassFileImporter().importPackages("archfixture.mail");
    List<String> bad = dependents(fx, MAILER);
    assertThat(who(bad)).containsExactlyInAnyOrder("archfixture.mail.MailBypasses$Direct", "archfixture.mail.MailBypasses$MethodRef",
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
    // 同名不同包的 TemplateMailer：sendRaw、B4 同名重载 send(String,String,String,String)、B5 包内可见的 raw 都报；允许的 send、private 的不报
    assertThat(apiProblems(fx.get("archfixture.mail.TemplateMailer"), MAILER_API.keySet())).containsExactlyInAnyOrder(
        "archfixture.mail.TemplateMailer 多了非 private 方法 raw(java.lang.String,java.lang.String)（发信只能按模板键）",
        "archfixture.mail.TemplateMailer 多了非 private 方法 send(java.lang.String,java.lang.String,java.lang.String,java.lang.String)（发信只能按模板键）",
        "archfixture.mail.TemplateMailer 多了非 private 方法 sendRaw(java.lang.String,java.lang.String,java.lang.String)（发信只能按模板键）");
    // 不是 final 的报（Quad 接口拿来当"不是 final 的类"）
    assertThat(apiProblems(fx.get("archfixture.mail.MailBypasses$Quad"), Set.of("go(java.lang.String,java.lang.String,java.lang.String,java.lang.String)")))
        .containsExactly("archfixture.mail.MailBypasses$Quad 要是 final");
  }

  @Test
  @DisplayName("M1 反例（B2，范围从哪来）：整个目录导入时，app.crm 以外的包（appx）里绕过 TemplateMailer、绕过 Templates 的类都被认出来；按包名导入时看不到")
  void 反例_范围() throws IOException {
    JavaClasses all = importAll(AuditTableRefsTest.TEST_CLASSES);
    assertThat(all).hasSize((int) classFiles(AuditTableRefsTest.TEST_CLASSES));
    assertThat(dependents(all, MAILER)).anyMatch(b -> b.startsWith("appx.OutsideBypass：") && b.contains("enqueueRaw"));
    assertThat(repoInserts(all, TEMPLATES)).anyMatch(b -> b.startsWith("appx.OutsideBypass：") && b.contains("insert"));
    // 以前的写法（只导入 app.crm）看不到它
    assertThat(dependents(new ClassFileImporter().importPackages("app.crm"), MAILER)).noneMatch(b -> b.startsWith("appx."));
  }

  @Test
  @DisplayName("运维安全审查 🟡3 反例：直接调 TemplateRepo.insert、方法引用、子类里 super.insert、别的包里同名的 Templates 都报；只读的不报")
  void 反例_模板只能经过保存() {
    JavaClasses fx = new ClassFileImporter().importPackages("archfixture.tpl");
    List<String> bad = repoInserts(fx, TEMPLATES);
    assertThat(who(bad)).containsExactlyInAnyOrder("archfixture.tpl.TemplateInserts$Direct", "archfixture.tpl.TemplateInserts$MethodRef",
        "archfixture.tpl.TemplateInserts$Sub", "archfixture.tpl.Templates");
    assertThat(bad).contains("archfixture.tpl.TemplateInserts$Sub：继承了 TemplateRepo")
        .anyMatch(b -> b.startsWith("archfixture.tpl.TemplateInserts$MethodRef：") && b.contains("insert"))
        .anyMatch(b -> b.startsWith("archfixture.tpl.TemplateInserts$Sub：") && b.contains("insert"));
    // 把同名类当成允许的类：它自己不报，别的照报
    assertThat(who(repoInserts(fx, "archfixture.tpl.Templates"))).doesNotContain("archfixture.tpl.Templates").contains("archfixture.tpl.TemplateInserts$Direct");
  }
}
