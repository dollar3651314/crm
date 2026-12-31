package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.Handle;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.SpringAsmInfo;

/**
 * 业绩事件的时刻和销售分配段同一把时钟（crm-a-batch#2#4，#294 审查 🟡4；技术方案 7.7、10.3）：
 * 分配段起止是 MT5 时钟（{@code EffectiveTime}），业绩事件按事件时刻找段。"现在"发生的事件（入金回调入账、冲正、出金完成、恢复核对补记……）
 * 要用 {@code PerfEvents.recordNow}（时刻由 sales 按 MT5 时钟取）；crm 时钟记下的过去时刻用 {@code recordAtCrmTime}；
 * {@code PerfEvents.record(…, Instant eventAt, …)} 只给本来就是外部时钟的时刻（MT5 成交时刻、事后补单的 TopUP 到账时刻）。
 *
 * <p>机器检查：整个 crm-app 的正式代码里，<b>同一个方法</b>（lambda、匿名类各算一个方法）里既调 {@code PerfEvents.record}、
 * 又自己取 crm 时钟（Clock 调用、{@code xxx.now()}、{@code System.currentTimeMillis}、{@code ClockConfig.*}、{@code new Date()}，
 * 判断和 {@link EffectiveTimeOnlyTest#timeCall} 同一个）就报。改动前出金完成（{@code clock.instant()}）、恢复核对补记、重判、
 * 首个真实账号（没有发出时刻时 {@code ClockConfig.utc}）都是这样写的。没有例外名单。
 * <b>拦不了</b>（靠审查）：在别的方法里取了 crm 时钟、当参数传进来再交给 {@code record}（例：回调把 TopUP 时间缺省成 crm 时钟传给 {@code book}）。
 */
class PerfEventTimeTest {
  static final String PERF_EVENTS = "app/crm/sales/api/PerfEvents";

  record Result(Set<String> recordCallers, List<String> violations) {}

  static Result check(Path root, String prefix) throws IOException {
    Set<String> callers = new TreeSet<>();
    List<String> out = new ArrayList<>();
    try (Stream<Path> s = Files.walk(root)) {
      for (Path p : s.filter(x -> x.toString().endsWith(".class")).sorted().toList()) {
        ClassReader r = new ClassReader(Files.readAllBytes(p));
        String cls = r.getClassName();
        if (!cls.startsWith(prefix)) continue;
        r.accept(new ClassVisitor(SpringAsmInfo.ASM_VERSION) {
          @Override
          public MethodVisitor visitMethod(int access, String mn, String desc, String sig, String[] ex) {
            Set<String> time = new LinkedHashSet<>();
            boolean[] records = {false};
            return new MethodVisitor(SpringAsmInfo.ASM_VERSION) {
              void call(String owner, String n, String d) {
                String how = EffectiveTimeOnlyTest.timeCall(owner, n, d);
                if (how != null) time.add(how);
                if (owner.equals(PERF_EVENTS) && n.equals("record")) records[0] = true;
              }

              @Override
              public void visitMethodInsn(int op, String owner, String n, String d, boolean itf) {
                call(owner, n, d);
              }

              @Override
              public void visitInvokeDynamicInsn(String in, String id, Handle bsm, Object... args) {
                for (Object a : args) if (a instanceof Handle h) call(h.getOwner(), h.getName(), h.getDesc());
              }

              @Override
              public void visitEnd() {
                if (!records[0]) return;
                callers.add(EffectiveTimeOnlyTest.topLevel(cls));
                if (!time.isEmpty()) {
                  out.add(cls.replace('/', '.') + "#" + mn + "：同一个方法里自己取 crm 时钟 " + time + " 又调 PerfEvents.record——业绩事件的时刻要和销售分配段同一把 MT5 时钟："
                      + "现在发生的用 PerfEvents.recordNow，crm 时钟记下的过去时刻用 recordAtCrmTime，record 只给 MT5 成交时刻、TopUP 到账时刻这类外部时刻（crm-a-batch#2#4）");
                }
              }
            };
          }
        }, 0);
      }
    }
    return new Result(callers, out);
  }

  @Test
  @DisplayName("crm-a-batch#2#4：正式代码里没有“同一个方法自己取 crm 时钟、又交给 PerfEvents.record”的写法")
  void 生产代码() throws Exception {
    Result r = check(EffectiveTimeOnlyTest.classesRoot(app.crm.common.time.EffectiveTime.class), "app/crm/");
    assertThat(r.violations()).isEmpty();
    assertThat(r.recordCallers()).as("真的扫到了传外部时刻的调用方（不是一个都没扫到才通过）")
        .contains("app/crm/rebate/internal/CommissionCalcService", "app/crm/payment/deposit/TopUpCallbackService");
  }

  @Test
  @DisplayName("crm-a-batch#2#4 反例：Clock 调用、ClockConfig（写在 lambda 里）、Instant.now() 交给 record 都拦；recordNow、recordAtCrmTime、外部时刻照传、别的方法里用时钟都放过")
  void 反例() throws Exception {
    Result r = check(EffectiveTimeOnlyTest.classesRoot(archfixture.perfeventtime.GoodCallers.class), "archfixture/perfeventtime/");
    List<String> names = r.violations().stream().map(x -> x.substring("archfixture.perfeventtime.".length(), x.indexOf('#'))).toList();
    assertThat(names).containsExactlyInAnyOrder("ClockNowCaller", "ConfigUtcCaller", "InstantNowCaller");
    assertThat(r.recordCallers()).contains("archfixture/perfeventtime/GoodCallers");
  }
}
