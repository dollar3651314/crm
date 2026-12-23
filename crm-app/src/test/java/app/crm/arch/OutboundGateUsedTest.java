package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（第 7 批 B7-6）：对外发 HTTP 的类都接了演练模式的闸门。读编译后的类（ArchUnit，不靠正则）：
 * 调了 {@code java.net.http.HttpClient.send / sendAsync} 的类（按外层类算，lambda、匿名类、内部类都算到外层头上），
 * 必须也调了 {@code OutboundGate.recordOnly()}——新加一个外部客户端忘了接闸门，演练模式（crm restore --verify-only）就会真的发出去，这里红。
 * <p>看不到的（靠代码审查）：类里调了 recordOnly 但某个发请求的方法没先问（只按类判，不按方法判）；用别的 HTTP 库（现在没有）；反射。
 */
class OutboundGateUsedTest {
  static final String GATE = "app.crm.common.outbound.OutboundGate";

  static String top(JavaClass c) {
    String n = c.getName();
    int i = n.indexOf('$');
    return i < 0 ? n : n.substring(0, i);
  }

  static List<String> problems(JavaClasses classes) {
    TreeSet<String> sends = new TreeSet<>();
    TreeSet<String> gated = new TreeSet<>();
    for (JavaClass c : classes) {
      for (JavaMethodCall call : c.getMethodCallsFromSelf()) {
        String owner = call.getTargetOwner().getName();
        String name = call.getName();
        if (owner.equals("java.net.http.HttpClient") && (name.equals("send") || name.equals("sendAsync"))) sends.add(top(c));
        if (owner.startsWith(GATE) && name.equals("recordOnly")) gated.add(top(c));
      }
    }
    List<String> out = new ArrayList<>();
    for (String s : sends) if (!gated.contains(s)) out.add(s + "：调了 HttpClient.send 却没先问 OutboundGate.recordOnly()（演练模式会真的发出去，见 OutboundGate 说明）");
    return out;
  }

  @Test
  @DisplayName("机器检查 B7-6：调 HttpClient.send 的生产类都先问演练模式的闸门（TopUP、MT5 网关、外部心跳）")
  void 外部客户端都接了闸门() {
    JavaClasses main = new ClassFileImporter().importPackages("app.crm");
    JavaClasses prod = main.that(com.tngtech.archunit.base.DescribedPredicate.describe("生产代码",
        (JavaClass c) -> c.getSource().map(s -> s.getUri().toString().contains("/target/classes/")).orElse(false)));
    TreeSet<String> senders = new TreeSet<>();
    for (JavaClass c : prod) for (JavaMethodCall call : c.getMethodCallsFromSelf()) {
      if (call.getTargetOwner().getName().equals("java.net.http.HttpClient") && call.getName().equals("send")) senders.add(top(c));
    }
    // 现在的三个都要被认出来（认不出说明检查本身失效了）
    assertThat(senders).contains("app.crm.payment.topup.TopUpClient", "app.crm.mtsync.api.MtGatewayClient", "app.crm.monitor.internal.HeartbeatClient");
    assertThat(problems(prod)).isEmpty();
  }

  @Test
  @DisplayName("反例：发 HTTP 却没问闸门的类被认出来；问了的（lambda 里发也算）不报")
  void 反例() {
    JavaClasses fx = new ClassFileImporter().importPackages("archfixture.outbound");
    assertThat(problems(fx)).singleElement().asString().startsWith("archfixture.outbound.BadSender：");
  }
}
