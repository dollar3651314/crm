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
 * <p>crm-arch-hardening（#158 复审第 2 轮 S1～S3、S6，"检查形式漏看"第 3 次）：注解按 {@link CallSites#annotations} 找（直接、元注解、{@code @Schedules} 容器都算）；
 * 首轮延迟按 Spring 自己的方式换算成毫秒（数字按 {@code timeUnit}，字符串也可以写 {@code PT30S}、{@code 30s}）；
 * 另加 {@link #programmatic}：生产代码不许实现 {@code SchedulingConfigurer}、不许调 {@code TaskScheduler / ScheduledExecutorService} 的 schedule…（绕开注解、这条检查看不到），
 * 例外登记在 {@link #ALLOW_PROGRAMMATIC} 写明理由。
 * <p>看不到的：用例自己在 {@code @SpringBootTest(properties=…)} 里把延迟改短；自己 {@code new Thread} 循环；反射。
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
  /** 生产代码里手动调度的例外："外层类#方法" → 理由 */
  static final java.util.Map<String, String> ALLOW_PROGRAMMATIC = java.util.Map.of(
      "app.crm.nightly.internal.NightlyChainService#kick", "夜间任务链手动拉起（/internal/ops/nightly、crm nightly）：一次性、立刻交给调度线程跑，只有被调用时才跑，测试里不调就不跑");

  /** Spring 的写法：数字按 timeUnit，字符串可以是 ISO-8601（PT30S）或简写（30s），没带单位的按 timeUnit */
  static long millis(String v, java.util.concurrent.TimeUnit unit) {
    return org.springframework.format.datetime.standard.DurationFormatterUtils
        .detectAndParse(v, org.springframework.format.annotation.DurationFormat.Unit.fromChronoUnit(unit.toChronoUnit())).toMillis();
  }

  /** 每个 @Scheduled（含元注解、@Schedules 里的每一个）→ 问题（空 = 没问题） */
  static List<String> problems(Iterable<JavaClass> classes, Environment env) {
    List<String> out = new ArrayList<>();
    TreeMap<String, List<Scheduled>> found = new TreeMap<>();
    for (JavaClass c : classes) {
      for (JavaMethod m : c.getMethods()) {
        List<Scheduled> ss = CallSites.annotations(m, Scheduled.class);
        if (!ss.isEmpty()) found.put(c.getName() + "#" + m.getName(), ss);
      }
    }
    found.forEach((name, ss) -> {
      if (ALLOW.containsKey(name)) return;
      for (Scheduled s : ss) {
        if (!s.cron().isEmpty()) {
          out.add(name + "：用 cron，测试里随时会到点自己跑（改成 fixedDelayString + initialDelayString 占位符，或登记 ALLOW 写理由）");
          continue;
        }
        long first;
        if (!s.initialDelayString().isEmpty()) {
          String v = env.resolvePlaceholders(s.initialDelayString()).strip();
          try {
            first = millis(v, s.timeUnit());
          } catch (RuntimeException e) {
            out.add(name + "：首轮延迟解析不出时长（" + v + "）");
            continue;
          }
        } else {
          first = s.initialDelay() < 0 ? -1 : s.timeUnit().toMillis(s.initialDelay());
        }
        if (first < MIN_MS) {
          out.add(name + "：测试里首轮 " + (first < 0 ? "立刻" : first + " 毫秒后") + "就自己跑（在 application-test.yml 把它的首轮延迟设成 3600000，用例手动调）");
        }
      }
    });
    return out;
  }

  /** S6：绕开 @Scheduled 的手动调度（实现 SchedulingConfigurer、调 schedule…）；这条检查看不到它们的首轮，所以一律不许，例外登记理由 */
  static List<String> programmatic(Iterable<JavaClass> classes) {
    List<String> out = new ArrayList<>();
    for (JavaClass c : classes) {
      if (!c.isInterface() && c.isAssignableTo("org.springframework.scheduling.annotation.SchedulingConfigurer")) {
        out.add(CallSites.top(c) + "：实现了 SchedulingConfigurer（在代码里登记定时任务，测试配置管不到；改用 @Scheduled + 首轮延迟占位符）");
      }
    }
    out.addAll(CallSites.banned(classes, List.of(
        CallSites.Ban.prefix("org.springframework.scheduling.TaskScheduler", "schedule", "TaskScheduler.schedule…", "手动调度，测试配置管不到首轮；改用 @Scheduled + 首轮延迟占位符，或登记 ALLOW_PROGRAMMATIC 写理由"),
        CallSites.Ban.prefix("java.util.concurrent.ScheduledExecutorService", "schedule", "ScheduledExecutorService.schedule…", "同上")),
        ALLOW_PROGRAMMATIC.keySet()));
    return out;
  }

  static List<JavaClass> prod() {
    return new ClassFileImporter().importPackages("app.crm").stream()
        .filter(c -> c.getSource().map(s -> s.getUri().toString().contains("/target/classes/")).orElse(false)).toList();
  }

  @Test
  @DisplayName("机器检查 B7-6：测试 profile 下每个 @Scheduled 任务首轮都在 1 小时以后（直接注解、元注解、@Schedules 都算，按 timeUnit 换算）；生产代码不手动调度")
  void 定时任务在测试里不自己跑() {
    var classes = prod();
    Environment env = testEnv();
    // 认得出现有的任务（认不出说明检查失效）
    List<String> names = new ArrayList<>();
    for (JavaClass c : classes) for (JavaMethod m : c.getMethods()) if (!CallSites.annotations(m, Scheduled.class).isEmpty()) names.add(c.getSimpleName() + "#" + m.getName());
    assertThat(names).contains("TransferJobs#markStale", "TransferJobs#queryUnknown", "MailOutboxSender#scheduled", "TopUpReconScan#run").hasSizeGreaterThan(20);
    assertThat(problems(classes, env)).isEmpty();
    assertThat(programmatic(classes)).isEmpty();
    // 例外真的还在（删掉了就把登记也删掉）
    assertThat(CallSites.uses(classes.stream().filter(c -> c.getName().equals("app.crm.nightly.internal.NightlyChainService")).findFirst().orElseThrow(),
        t -> t.isAssignableTo("org.springframework.scheduling.TaskScheduler"), n -> n.startsWith("schedule"))).isNotEmpty();
  }

  @Test
  @DisplayName("反例：没覆盖的默认值（60 秒、0）、没写首轮延迟、cron、@Schedules 里的第二个（S1）、元注解（S2）、timeUnit 秒 / PT30S / 30s（S3）都红；覆盖成 1 小时、2 小时（HOURS）不红")
  void 反例() {
    var fx = new ClassFileImporter().importPackages("archfixture.scheduled");
    Environment env = testEnv();
    assertThat(problems(fx, env)).hasSize(10)
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#sixtySeconds：测试里首轮 60000 毫秒后"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#zero：测试里首轮 0 毫秒后"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#noInitial：测试里首轮 立刻"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#byCron：用 cron"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#repeated：测试里首轮 立刻"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#meta：测试里首轮 0 毫秒后"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#seconds：测试里首轮 30000 毫秒后"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#secondsString：测试里首轮 30000 毫秒后"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#isoString：测试里首轮 30000 毫秒后"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#simpleString：测试里首轮 30000 毫秒后"))
        .noneSatisfy(p -> assertThat(p).contains("#overridden"))
        .noneSatisfy(p -> assertThat(p).contains("#hours"));
  }

  @Test
  @DisplayName("反例 S6：实现 SchedulingConfigurer、TaskScheduler.scheduleAtFixedRate（含方法引用）、ScheduledExecutorService.schedule 都红")
  void 反例_手动调度() {
    var fx = new ClassFileImporter().importPackages("archfixture.scheduled");
    assertThat(programmatic(fx)).hasSize(4)
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.OwnConfigurer：实现了 SchedulingConfigurer"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.ManualSchedule：调用 TaskScheduler.schedule…"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.ManualSchedule：方法引用 TaskScheduler.schedule…"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.ManualSchedule：调用 ScheduledExecutorService.schedule…"));
  }
}
