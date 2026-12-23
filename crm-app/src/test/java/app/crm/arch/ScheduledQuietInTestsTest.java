package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 机器检查（第 7 批 B7-6 #158 审查 🟡1）：测试 profile 下，每个 {@code @Scheduled} 定时任务的首轮都推到 1 小时以后，用例要跑就手动调。
 * <p>起因：划转的两个定时任务（TransferJobs）首轮默认 60 秒，{@code application-test.yml} 没覆盖，测试上下文起来 60 秒后会自己去查库里残留的状态不明划转单，
 * 往网关发请求，让 VerifyOnlyModeTest 偶发多记一笔（同类：PR #15 发件任务首轮写死 5 秒抢信，问题索引）。
 * <p>怎么认：ArchUnit 读编译后的类找 {@code @Scheduled} 方法；只起一个空的 Spring 环境（不建 Bean），按 profile {@code test} 读
 * {@code application.yml} + {@code application-test.yml}，把 {@code initialDelayString} 的占位符解析成测试里实际的值，必须 ≥ {@link #MIN_MS}；
 * 没写首轮延迟（{@code initialDelay} 默认 = 立刻跑）、用 cron（随时会到点）一律红，除非登记在 {@link #ALLOW} 写明理由（现在是空的）。
 * <p>看不到的：用例自己在 {@code @SpringBootTest(properties=…)} 里把延迟改短；不经 {@code @Scheduled} 自己建的线程、{@code TaskScheduler.schedule…} 调用。
 */
class ScheduledQuietInTestsTest {
  static final long MIN_MS = 3_600_000L;
  static final java.util.Map<String, String> ALLOW = java.util.Map.of();

  @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
  static class Empty {}

  /** 只读配置的 Spring 环境（profile test，不建任何业务 Bean） */
  static Environment testEnv() {
    try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(Empty.class).profiles("test").web(WebApplicationType.NONE)
        .bannerMode(Banner.Mode.OFF).logStartupInfo(false).run()) {
      return ctx.getEnvironment();
    }
  }

  /** 每个 @Scheduled 方法 → 问题（空 = 没问题） */
  static List<String> problems(Iterable<JavaClass> classes, Environment env) {
    List<String> out = new ArrayList<>();
    TreeMap<String, Scheduled> found = new TreeMap<>();
    for (JavaClass c : classes) {
      for (JavaMethod m : c.getMethods()) {
        if (!m.isAnnotatedWith(Scheduled.class)) continue;
        found.put(c.getName() + "#" + m.getName(), m.reflect().getAnnotation(Scheduled.class));
      }
    }
    found.forEach((name, s) -> {
      if (ALLOW.containsKey(name)) return;
      if (!s.cron().isEmpty()) {
        out.add(name + "：用 cron，测试里随时会到点自己跑（改成 fixedDelayString + initialDelayString 占位符，或登记 ALLOW 写理由）");
        return;
      }
      long first;
      if (!s.initialDelayString().isEmpty()) {
        String v = env.resolvePlaceholders(s.initialDelayString()).strip();
        try {
          first = Long.parseLong(v);
        } catch (NumberFormatException e) {
          out.add(name + "：首轮延迟解析不出毫秒数（" + v + "）");
          return;
        }
      } else {
        first = s.initialDelay();
      }
      if (first < MIN_MS) {
        out.add(name + "：测试里首轮 " + (first < 0 ? "立刻" : first + " 毫秒后") + "就自己跑（在 application-test.yml 把它的首轮延迟设成 3600000，用例手动调）");
      }
    });
    return out;
  }

  @Test
  @DisplayName("机器检查 B7-6：测试 profile 下每个 @Scheduled 任务首轮都在 1 小时以后（划转两个任务、入金补漏扫描以前没覆盖）")
  void 定时任务在测试里不自己跑() {
    var classes = new ClassFileImporter().importPackages("app.crm").stream()
        .filter(c -> c.getSource().map(s -> s.getUri().toString().contains("/target/classes/")).orElse(false)).toList();
    Environment env = testEnv();
    // 认得出现有的任务（认不出说明检查失效）
    List<String> names = new ArrayList<>();
    for (JavaClass c : classes) for (JavaMethod m : c.getMethods()) if (m.isAnnotatedWith(Scheduled.class)) names.add(c.getSimpleName() + "#" + m.getName());
    assertThat(names).contains("TransferJobs#markStale", "TransferJobs#queryUnknown", "MailOutboxSender#scheduled", "TopUpReconScan#run").hasSizeGreaterThan(20);
    assertThat(problems(classes, env)).isEmpty();
  }

  @Test
  @DisplayName("反例：没覆盖的占位符默认值（60 秒、0）、没写首轮延迟、cron 都红；覆盖成 1 小时不红")
  void 反例() {
    var fx = new ClassFileImporter().importPackages("archfixture.scheduled");
    Environment env = testEnv();
    assertThat(problems(fx, env)).hasSize(4)
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#sixtySeconds：测试里首轮 60000 毫秒后"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#zero：测试里首轮 0 毫秒后"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#noInitial：测试里首轮 立刻"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#byCron：用 cron"))
        .noneSatisfy(p -> assertThat(p).contains("#overridden"));
  }
}
