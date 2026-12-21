package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * B147 / B5-2 审查要求："算佣入口必须经过 calcPaused 判定"（技术方案 10.5 末段：时钟偏差太大或跳变 → 暂停算佣；Amos 12-21 定：恢复后自动从游标接着算）。
 * 读生产代码字节码（ArchUnit），两条规则：
 * <ol>
 *   <li>{@link #R_GATE}：每个 {@code CommissionCalcOps} 的实现，{@code runRound} 里要调 {@code ClockHealth.check()} 和 {@code Status.calcPaused()}，
 *       而且 calcPaused 判定要在这一轮做任何别的事（拿租约、调网关、读写库、调本类别的方法）之前——按源码行号比先后。</li>
 *   <li>{@link #R_JOB}：定时任务（{@code @Scheduled}）调算佣只能调 {@code runRound}，不能绕过判定直接调 {@code pull} / {@code calcDeal}。</li>
 * </ol>
 * <b>看不到的</b>（靠审查）：经反射、事件、别的帮手类间接调；判定结果算出来却没用（{@code if} 写反）——后者由契约 E 的 clockPaused 用例守。
 */
class CalcPauseGateTest {
  static final String OPS = "app.crm.rebate.api.CommissionCalcOps";
  static final String HEALTH = "app.crm.common.time.ClockHealth";
  static final String STATUS = "app.crm.common.time.ClockHealth$Status";
  static final String R_GATE = "规则 1：算佣一轮（CommissionCalcOps#runRound 的实现）开头先判 ClockHealth.check().calcPaused()，判定之前不许做别的事";
  static final String R_JOB = "规则 2：定时任务调算佣只能调 runRound（经过时钟判定），不能直接调 pull / calcDeal";

  static JavaClasses production() {
    return new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
  }

  static List<String> problems(JavaClasses classes) {
    List<String> out = new ArrayList<>();
    int impls = 0;
    for (JavaClass c : classes) {
      if (c.isInterface() || !c.isAssignableTo(OPS)) continue;
      impls++;
      JavaMethod run = c.getMethods().stream().filter(m -> m.getName().equals("runRound") && m.getRawParameterTypes().isEmpty()).findFirst().orElse(null);
      if (run == null) {
        out.add(c.getName() + "：没找到 runRound — " + R_GATE);
        continue;
      }
      List<JavaCall<?>> calls = new ArrayList<>(run.getCallsFromSelf());
      calls.sort(Comparator.comparingInt(JavaCall::getLineNumber));
      int check = firstLine(calls, HEALTH, "check");
      int paused = firstLine(calls, STATUS, "calcPaused");
      if (check < 0 || paused < 0) {
        out.add(c.getName() + "#runRound 没调 ClockHealth.check() / calcPaused() — " + R_GATE);
        continue;
      }
      for (JavaCall<?> k : calls) {
        String owner = k.getTargetOwner().getName();
        if (owner.equals(HEALTH) || owner.equals(STATUS) || owner.startsWith(OPS + "$")) continue;
        if (k.getLineNumber() < paused || (k.getLineNumber() == paused && !owner.equals(STATUS))) {
          out.add(c.getName() + "#runRound:" + k.getLineNumber() + " 在 calcPaused 判定之前调了 " + owner + "#" + k.getName() + " — " + R_GATE);
        }
      }
    }
    if (impls == 0) out.add("没找到 CommissionCalcOps 的实现（扫描范围不对？）— " + R_GATE);
    for (JavaClass c : classes) {
      for (JavaMethod m : c.getMethods()) {
        if (!m.isAnnotatedWith("org.springframework.scheduling.annotation.Scheduled")) continue;
        for (JavaCall<?> k : m.getCallsFromSelf()) {
          if (k.getTargetOwner().isAssignableTo(OPS) && !k.getName().equals("runRound")) {
            out.add(c.getName() + "#" + m.getName() + ":" + k.getLineNumber() + " 直接调了 " + k.getName() + " — " + R_JOB);
          }
        }
      }
    }
    return out;
  }

  private static int firstLine(List<JavaCall<?>> calls, String owner, String name) {
    for (JavaCall<?> k : calls) if (k.getTargetOwner().getName().equals(owner) && k.getName().equals(name)) return k.getLineNumber();
    return -1;
  }

  @Test
  @DisplayName("B147 / B5-2：算佣一轮开头先判 calcPaused、判定前不做别的事；定时任务只调 runRound")
  void 算佣入口经过时钟判定() {
    assertThat(problems(production())).isEmpty();
  }

  @Test
  @DisplayName("扫描范围确实扫到了算佣实现和它的定时任务（不是因为一个都没扫到才通过）")
  void 扫到了() {
    JavaClasses classes = production();
    assertThat(classes.stream().filter(c -> !c.isInterface() && c.isAssignableTo(OPS)).count()).isPositive();
    assertThat(classes.stream().flatMap(c -> c.getMethods().stream())
        .filter(m -> m.isAnnotatedWith("org.springframework.scheduling.annotation.Scheduled"))
        .anyMatch(m -> m.getCallsFromSelf().stream().anyMatch(k -> k.getTargetOwner().isAssignableTo(OPS) && k.getName().equals("runRound")))).isTrue();
  }
}
