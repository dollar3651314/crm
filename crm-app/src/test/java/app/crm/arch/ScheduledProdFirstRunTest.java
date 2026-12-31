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
 * 机器检查（crm-sync-stale#1，测试经理 🟡19；同类第 2 次，第 1 次是外包第 2 批 MtOpenJob 首轮 3600000，测试岗案例"定时扫描写了没接定时器"）：
 * 生产配置下（不带 test profile，只读 {@code application.yml}）每个 {@code @Scheduled} 任务启动后最多 {@link #MAX_MS}（10 分钟）就跑第一轮。
 * <p>起因：{@code MtSyncJob} 首轮延迟的占位符默认值写成 1 小时（本来是不让测试里自己跑），测试 profile 没单独设，生产也跟着用；
 * 测试服跟着 staging 频繁重启，账号同步一直等不到第一轮（12-30 21:36 UTC 起没再同步过）。测试里不自己跑请在 {@code application-test.yml} 设，见 {@link ScheduledQuietInTestsTest}。
 * <p>和 {@link ScheduledQuietInTestsTest} 用同一套认注解、换算时长的写法；cron 那边已经一律红，这里不再判。看不到：部署时用环境变量把延迟改长。
 */
class ScheduledProdFirstRunTest {
  static final long MAX_MS = 600_000L;

  /** 只读配置用的空环境的来源类（不加 @Configuration，不建业务 Bean） */
  static class NoBeans {}

  static Environment prodEnv() {
    try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(NoBeans.class).web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).logStartupInfo(false).run()) {
      return ctx.getEnvironment();
    }
  }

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
      for (Scheduled s : ss) {
        if (!s.cron().isEmpty()) continue;
        long first;
        if (!s.initialDelayString().isEmpty()) {
          String v = env.resolvePlaceholders(s.initialDelayString()).strip();
          try {
            first = ScheduledQuietInTestsTest.millis(v, s.timeUnit());
          } catch (RuntimeException e) {
            out.add(name + "：首轮延迟解析不出时长（" + v + "）");
            continue;
          }
        } else {
          first = s.initialDelay() < 0 ? 0 : s.timeUnit().toMillis(s.initialDelay());
        }
        if (first > MAX_MS) {
          out.add(name + "：生产里启动 " + first + " 毫秒后才跑第一轮（> 10 分钟；服务一重启就要空等这么久。测试里不想让它自己跑，在 application-test.yml 设，别改占位符默认值）");
        }
      }
    });
    return out;
  }

  @Test
  @DisplayName("机器检查 crm-sync-stale#1：生产配置下每个 @Scheduled 任务启动后 10 分钟内跑第一轮（MT5 账号同步以前要等 1 小时）")
  void 生产里重启后很快跑第一轮() {
    var classes = ScheduledQuietInTestsTest.prod();
    List<String> names = new ArrayList<>();
    for (JavaClass c : classes) for (JavaMethod m : c.getMethods()) if (!CallSites.annotations(m, Scheduled.class).isEmpty()) names.add(c.getSimpleName() + "#" + m.getName());
    assertThat(names).contains("MtSyncJob#run", "AlertReminderJob#run", "RebateAlertMailJob#run").hasSizeGreaterThan(20);
    assertThat(problems(classes, prodEnv())).isEmpty();
  }

  @Test
  @DisplayName("反例：占位符默认值写成 1 小时、直接写 initialDelay = 3600000、2 小时（HOURS）都红；60 秒、30 秒、没写首轮延迟（立刻）不红")
  void 反例() {
    var fx = new ClassFileImporter().importPackages("archfixture.scheduled");
    assertThat(problems(fx, prodEnv())).hasSize(3)
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#testValueAsDefault：生产里启动 3600000 毫秒后"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#repeated：生产里启动 3600000 毫秒后"))
        .anySatisfy(p -> assertThat(p).startsWith("archfixture.scheduled.Jobs#hours：生产里启动 7200000 毫秒后"));
  }
}
