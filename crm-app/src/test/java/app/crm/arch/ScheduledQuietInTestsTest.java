package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
 * 另加 {@link #programmatic}（#160 复审 N5、N6 后改成允许清单）：调度相关的类型（Spring 调度包、Timer、定时线程池、Executors 造定时线程池、
 * CompletableFuture.delayedExecutor / orTimeout / completeOnTimeout、JMX 和 Swing 的 Timer……，见 {@link #scheduleScope}）一律不许用、不许继承 / 实现；例外按精确调用点登记在 {@link #SCHEDULE_SITES}（夜间任务链手动拉起、调度器装任务装饰两处），每个正好匹配一处。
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
  /**
   * 生产代码里手动调度的例外：按精确调用点登记（调用方完整签名 → 目标完整签名，{@link CallSites.Access#site()}），每个必须正好匹配一处；
   * 同名重载、内部类、lambda 的签名不同，蹭不到（#160 复审 N6）。
   * 夜间任务链手动拉起（/internal/ops/nightly、crm nightly）：一次性、立刻交给调度线程跑，只有被调用时才跑，测试里不调就不跑。
   */
  static final Set<String> SCHEDULE_SITES = Set.of(
      "app.crm.nightly.internal.NightlyChainService.kick() -> org.springframework.scheduling.TaskScheduler.schedule(java.lang.Runnable, java.time.Instant)",
      // 给 Spring 的调度器装任务装饰（后台任务带 X-Crm-Origin: job），不登记任务、不调度（crm-arch-hardening#2 定）；lambda 里的调用 ArchUnit 算在外层方法上
      "app.crm.common.trace.JobOriginConfig.jobOriginDecorator() -> org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler.setTaskDecorator(org.springframework.core.task.TaskDecorator)");

  static final String SCHEDULE_WHY = "定时 / 延后执行只许用 @Scheduled + 首轮延迟占位符（测试配置管得到）；手动调度要按精确调用点登记 SCHEDULE_SITES 写理由";

  /** 归"调度"管的：Spring 调度包、Boot 的调度配置、JDK 的 Timer、定时线程池，以及 Executors 造定时线程池、CompletableFuture.delayedExecutor */
  static boolean scheduleScope(String type, String member) {
    if (type.startsWith("org.springframework.scheduling.") || type.startsWith("org.springframework.boot.task.")) return true;
    if (type.equals("java.util.Timer") || type.equals("java.util.TimerTask") || type.startsWith("java.util.concurrent.Scheduled")) return true;
    if (type.equals("java.util.concurrent.Executors")) return member.contains("Scheduled");
    // crm-arch-hardening#3（#162 复审 🟡B）：orTimeout / completeOnTimeout 内部用 JDK 的定时线程到点触发，等于按延迟调度
    if (type.equals("java.util.concurrent.CompletableFuture")) return member.equals("delayedExecutor") || member.equals("orTimeout") || member.equals("completeOnTimeout");
    // 同上：JMX 的定时器、Swing 的 Timer
    if (type.startsWith("javax.management.timer.") || type.equals("javax.swing.Timer")) return true;
    return member.isEmpty() && type.equals("java.util.concurrent.Delayed");
  }

  static final CallSites.Allowlist SCHEDULE = new CallSites.Allowlist("调度", ScheduledQuietInTestsTest::scheduleScope, java.util.Map.of(), Set.of(), SCHEDULE_WHY);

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

  /** S6 + #160 复审 N5、N6：绕开 @Scheduled 的手动调度按允许清单查（范围里一律不许），例外按精确调用点 */
  static List<String> programmatic(Iterable<JavaClass> classes, Set<String> exactSites) {
    return CallSites.outside(classes, SCHEDULE, exactSites);
  }

  static List<String> programmatic(Iterable<JavaClass> classes) {
    return programmatic(classes, SCHEDULE_SITES);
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
    // 例外一处都没匹配到会在 programmatic 里报出来（"例外 … 一处都没匹配到"），这里不用另核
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
  @DisplayName("反例 S6 + #160 复审 N5 + #162 复审 🟡B（CompletableFuture.orTimeout / completeOnTimeout、JMX Timer、Swing Timer）：实现 SchedulingConfigurer、TaskScheduler.scheduleAtFixedRate（含方法引用）、ScheduledExecutorService.schedule、java.util.Timer.schedule、CompletableFuture.delayedExecutor、Executors.newScheduledThreadPool 都红")
  void 反例_手动调度() {
    var fx = new ClassFileImporter().importPackages("archfixture.scheduled").stream().filter(c -> !c.getName().startsWith("archfixture.scheduled.Kick")).toList();
    List<String> p = programmatic(fx, Set.of());
    assertThat(p).anySatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.OwnConfigurer：继承 / 实现了 org.springframework.scheduling.annotation.SchedulingConfigurer"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.ManualSchedule：调用 org.springframework.scheduling.TaskScheduler.scheduleAtFixedRate"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.ManualSchedule：方法引用 org.springframework.scheduling.TaskScheduler.scheduleWithFixedDelay"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.ManualSchedule：调用 java.util.concurrent.ScheduledExecutorService.schedule"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.DelayedSchedule：调用 java.util.Timer.schedule"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.DelayedSchedule：调用 java.util.concurrent.CompletableFuture.delayedExecutor"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.DelayedSchedule：调用 java.util.concurrent.Executors.newScheduledThreadPool"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.TimeoutSchedule：调用 java.util.concurrent.CompletableFuture.orTimeout"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.TimeoutSchedule：调用 java.util.concurrent.CompletableFuture.completeOnTimeout"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.TimeoutSchedule：构造 javax.management.timer.Timer.<init>"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.TimeoutSchedule：调用 javax.management.timer.Timer.addNotification"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.TimeoutSchedule：构造 javax.swing.Timer.<init>"))
        .noneSatisfy(x -> assertThat(x).contains("Executors.newSingleThreadExecutor"))
        .noneSatisfy(x -> assertThat(x).contains("CompletableFuture.supplyAsync"))
        .noneSatisfy(x -> assertThat(x).startsWith("archfixture.scheduled.Jobs"));
  }

  @Test
  @DisplayName("反例 #160 复审 N6：例外按精确调用点，只放行登记的那一处；同名重载、内部类、lambda、同一方法里第二次调用都红；登记了却没匹配到也红")
  void 反例_例外蹭用() {
    var fx = new ClassFileImporter().importPackages("archfixture.scheduled").stream().filter(c -> c.getName().startsWith("archfixture.scheduled.Kick")).toList();
    String one = "archfixture.scheduled.Kick.kick() -> org.springframework.scheduling.TaskScheduler.schedule(java.lang.Runnable, java.time.Instant)";
    String twice = "archfixture.scheduled.KickTwice.kick() -> org.springframework.scheduling.TaskScheduler.schedule(java.lang.Runnable, java.time.Instant)";
    String stale = "archfixture.scheduled.Kick.gone() -> org.springframework.scheduling.TaskScheduler.schedule(java.lang.Runnable, java.time.Instant)";
    List<String> p = programmatic(fx, Set.of(one, twice, stale));
    assertThat(p).noneSatisfy(x -> assertThat(x).contains("在 archfixture.scheduled.Kick.kick()；"))
        .anySatisfy(x -> assertThat(x).contains("在 archfixture.scheduled.Kick.kick(int)；"))
        .anySatisfy(x -> assertThat(x).contains("在 archfixture.scheduled.Kick$Inner.kick()；"))
        .anySatisfy(x -> assertThat(x).contains("在 archfixture.scheduled.Kick.later()；")) // ArchUnit 把 lambda 里的调用算在外层方法上
        .anySatisfy(x -> assertThat(x).startsWith("例外 " + stale + " 一处都没匹配到"))
        .filteredOn(x -> x.contains("在 archfixture.scheduled.KickTwice.kick()；")).hasSize(2);
  }
}
