package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaFieldAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（第 7 批 B7-6）：对外发请求的类都接了演练模式的闸门。读编译后的类（ArchUnit，不靠正则），用法按 {@link CallSites}（调用、方法引用、构造、构造引用都算）：
 * <ol>
 *   <li>用了 {@code java.net.http.HttpClient.send / sendAsync} 的类（按外层类算）必须也调了 {@code OutboundGate.recordOnly()}；</li>
 *   <li>X2（#158 审查 🟡2）：{@code OutboundGate.SEND}（照常发）只许在构造、字段初始化里读（当注入前的默认值），在普通方法里读就是"拿常量问闸门"，永远照常发；
 *       自己实现 {@code OutboundGate} 的类只许 OutboundGate 自己（SEND）和 RecordOnlyOutbound；</li>
 *   <li>不许绕开 HttpClient 发：{@code URL.openConnection / openStream}、自己 {@code new JavaMailSenderImpl}（邮件只经 Spring 的 JavaMailSender Bean，演练模式换成只记录的）。</li>
 * </ol>
 * <p>看不到的（靠代码审查）：类里问过闸门、但某个发请求的方法没先问（按类判，不按方法判）；问了闸门却不看结果；字段在别处被换成 SEND；反射；别的 HTTP 库（现在没有）。
 */
class OutboundGateUsedTest {
  static final String GATE = "app.crm.common.outbound.OutboundGate";
  static final Set<String> GATE_IMPLS = Set.of(GATE, "app.crm.common.outbound.RecordOnlyOutbound");

  static List<String> problems(Iterable<JavaClass> classes) {
    TreeSet<String> sends = new TreeSet<>();
    TreeSet<String> gated = new TreeSet<>();
    List<String> out = new ArrayList<>();
    for (JavaClass c : classes) {
      String top = CallSites.top(c);
      if (!CallSites.uses(c, "java.net.http.HttpClient", Set.of("send", "sendAsync")).isEmpty()) sends.add(top);
      if (!CallSites.uses(c, GATE, Set.of("recordOnly")).isEmpty()) gated.add(top);
      for (JavaFieldAccess f : c.getFieldAccessesFromSelf()) {
        if (!f.getTargetOwner().getName().equals(GATE) || !f.getName().equals("SEND") || c.getName().equals(GATE)) continue;
        String unit = f.getOrigin().getName();
        if (!unit.equals("<init>") && !unit.equals("<clinit>")) out.add(top + "：在方法 " + unit + " 里读 OutboundGate.SEND（拿\"照常发\"的常量问闸门，演练模式也会发出去；只许当字段默认值）");
      }
      if (!c.getName().startsWith(GATE + "$") && !GATE_IMPLS.contains(c.getName()) && c.getAllRawInterfaces().stream().anyMatch(i -> i.getName().equals(GATE))) {
        out.add(top + "：自己实现了 OutboundGate（" + c.getName() + "）；只许 OutboundGate.SEND 和 RecordOnlyOutbound");
      }
      for (var s : CallSites.uses(c, "java.net.URL", Set.of("openConnection", "openStream"))) out.add(top + "：" + s.form() + " URL." + "openConnection / openStream（绕开 HttpClient 和闸门；对外请求用 HttpClient 并先问闸门）");
      for (var s : CallSites.uses(c, "org.springframework.mail.javamail.JavaMailSenderImpl", Set.of("<init>"))) out.add(top + "：" + s.form() + " JavaMailSenderImpl（绕开演练模式换掉的 JavaMailSender Bean；注入 JavaMailSender）");
    }
    for (String s : sends) if (!gated.contains(s)) out.add(s + "：用了 HttpClient.send 却没先问 OutboundGate.recordOnly()（演练模式会真的发出去，见 OutboundGate 说明）");
    return out;
  }

  @Test
  @DisplayName("机器检查 B7-6：发 HTTP 的生产类都先问演练模式的闸门（TopUP、MT5 网关、外部心跳）；不拿 SEND 常量问；不绕开 HttpClient / JavaMailSender")
  void 外部客户端都接了闸门() {
    var prod = new ClassFileImporter().importPackages("app.crm").stream()
        .filter(c -> c.getSource().map(s -> s.getUri().toString().contains("/target/classes/")).orElse(false)).toList();
    TreeSet<String> senders = new TreeSet<>();
    for (JavaClass c : prod) if (!CallSites.uses(c, "java.net.http.HttpClient", Set.of("send")).isEmpty()) senders.add(CallSites.top(c));
    // 现在的三个都要被认出来（认不出说明检查本身失效了）
    assertThat(senders).contains("app.crm.payment.topup.TopUpClient", "app.crm.mtsync.api.MtGatewayClient", "app.crm.monitor.internal.HeartbeatClient");
    assertThat(problems(prod)).isEmpty();
  }

  @Test
  @DisplayName("反例（每个只违反一条）：没问闸门直接发、方法引用 http::send、拿 SEND 常量问、自己实现闸门、URL.openConnection、new JavaMailSenderImpl 都红；先问闸门再发（含 lambda）不报")
  void 反例() {
    var fx = new ClassFileImporter().importPackages("archfixture.outbound");
    List<String> p = problems(fx);
    assertThat(p).hasSize(6)
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadSender：用了 HttpClient.send"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadMethodRef：用了 HttpClient.send"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadSendConstant：在方法 go 里读 OutboundGate.SEND"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadOwnGate：自己实现了 OutboundGate"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadUrl：调用 URL."))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadMailImpl：构造 JavaMailSenderImpl"))
        .noneSatisfy(x -> assertThat(x).contains("GoodSender"));
  }
}
