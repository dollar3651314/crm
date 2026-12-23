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
 *   <li>X2（#158 审查 🟡2）、Y1（复审第 2 轮）：{@code OutboundGate.SEND}（照常发）只许在构造、<b>实例</b>字段初始化里读（当注入前的默认值）；在普通方法里读就是"拿常量问闸门"，
 *       在静态初始化里读（{@code static} 字段 = SEND）就是注入不进来的常量，都等于永远照常发；
 *       自己实现 {@code OutboundGate} 的类只许 OutboundGate 自己（SEND）和 RecordOnlyOutbound；</li>
 *   <li>禁止调用清单 {@link #BANS}（{@link CallSites#banned}，调用对象是子类型也算；Y2/Y3）：绕开 HttpClient 和闸门的发法——{@code URL.openConnection / openStream / getContent}、
 *       {@code RestTemplate}、{@code RestClient}、{@code WebClient}、{@code new Socket}、{@code SocketFactory.createSocket}；绕开 JavaMailSender Bean 的发信——自己 {@code new JavaMailSenderImpl}、
 *       {@code jakarta.mail.Transport.send / sendMessage}（邮件只经 Spring 的 JavaMailSender Bean，演练模式换成只记录的）。</li>
 * </ol>
 * <p>看不到的（靠代码审查）：类里问过闸门、但某个发请求的方法没先问（按类判，不按方法判）；问了闸门却不看结果；字段在别处被换成 SEND；反射；别的 HTTP 库（现在没有）。
 */
class OutboundGateUsedTest {
  static final String GATE = "app.crm.common.outbound.OutboundGate";
  static final Set<String> GATE_IMPLS = Set.of(GATE, "app.crm.common.outbound.RecordOnlyOutbound");

  static final String HTTP = "改用 java.net.http.HttpClient，发之前先问注入的 OutboundGate.recordOnly()";
  static final String MAIL = "注入 JavaMailSender（演练模式换成只记录的）";

  /** 禁止调用清单（复审 Y2/Y3）。WebClient 在 spring-webflux 里，现在不在依赖里，按名字先列上（加依赖那天起生效） */
  static final List<CallSites.Ban> BANS = List.of(
      CallSites.Ban.only("java.net.URL", Set.of("openConnection", "openStream", "getContent"), "URL.openConnection / openStream / getContent", HTTP),
      CallSites.Ban.any("org.springframework.web.client.RestTemplate", "RestTemplate", HTTP),
      CallSites.Ban.any("org.springframework.web.client.RestClient", "RestClient", HTTP),
      CallSites.Ban.any("org.springframework.web.reactive.function.client.WebClient", "WebClient", HTTP),
      CallSites.Ban.only("java.net.Socket", Set.of("<init>"), "new Socket", HTTP),
      CallSites.Ban.prefix("javax.net.SocketFactory", "createSocket", "SocketFactory.createSocket", HTTP),
      CallSites.Ban.only("org.springframework.mail.javamail.JavaMailSenderImpl", Set.of("<init>"), "new JavaMailSenderImpl", MAIL),
      CallSites.Ban.only("jakarta.mail.Transport", Set.of("send", "sendMessage"), "jakarta.mail.Transport.send / sendMessage", MAIL));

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
        if (unit.equals("<clinit>")) out.add(top + "：在静态初始化里读 OutboundGate.SEND（static 字段注入不进来，演练模式也会发出去；只许当实例字段默认值）");
        else if (!unit.equals("<init>")) out.add(top + "：在方法 " + unit + " 里读 OutboundGate.SEND（拿\"照常发\"的常量问闸门，演练模式也会发出去；只许当实例字段默认值）");
      }
      if (!c.getName().startsWith(GATE + "$") && !GATE_IMPLS.contains(c.getName()) && c.getAllRawInterfaces().stream().anyMatch(i -> i.getName().equals(GATE))) {
        out.add(top + "：自己实现了 OutboundGate（" + c.getName() + "）；只许 OutboundGate.SEND 和 RecordOnlyOutbound");
      }
    }
    out.addAll(CallSites.banned(classes, BANS, Set.of()));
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
    // 清单里的类型都认得出（拼错了检查就形同虚设）；WebClient 现在不在依赖里，除外
    for (CallSites.Ban b : BANS) {
      if (b.type().endsWith(".WebClient")) continue;
      assertThat(org.springframework.util.ClassUtils.isPresent(b.type(), getClass().getClassLoader())).as(b.type()).isTrue();
    }
  }

  @Test
  @DisplayName("反例（每个只违反一条）：没问闸门直接发、方法引用 http::send、拿 SEND 常量问、static 字段 = SEND（Y1）、自己实现闸门、URL.openConnection / getContent、new JavaMailSenderImpl、RestTemplate、RestClient（Y2）、new Socket 子类、Transport.send（Y3）都红；先问闸门再发（含 lambda）不报")
  void 反例() {
    var fx = new ClassFileImporter().importPackages("archfixture.outbound");
    List<String> p = problems(fx);
    assertThat(p).hasSize(13)
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadSender：用了 HttpClient.send"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadMethodRef：用了 HttpClient.send"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadSendConstant：在方法 go 里读 OutboundGate.SEND"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadStaticSend：在静态初始化里读 OutboundGate.SEND"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadOwnGate：自己实现了 OutboundGate"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadUrl：调用 URL.openConnection"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadUrlContent：调用 URL.openConnection / openStream / getContent"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadMailImpl：构造 new JavaMailSenderImpl"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadRestTemplate：调用 RestTemplate"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadRestClient：调用 RestClient"))
        .anySatisfy(x -> assertThat(x).startsWith("archfixture.outbound.BadTransport：调用 jakarta.mail.Transport.send"))
        .filteredOn(x -> x.startsWith("archfixture.outbound.BadSocket：构造 new Socket")).hasSize(2);
    assertThat(p)
        .noneSatisfy(x -> assertThat(x).contains("GoodSender"));
  }
}
