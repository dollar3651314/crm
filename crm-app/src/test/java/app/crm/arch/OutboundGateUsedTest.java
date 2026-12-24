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
 *   <li>对外 I/O 按<b>允许清单</b>（{@link #IO}，{@link CallSites#outside}；#160 复审 N1～N4 后从禁止清单改来）：{@link #IO_PREFIXES} 圈住的类型（整个 {@code java.net.}、
 *       {@code java.nio.channels.}、外部进程、各家 HTTP 客户端和 {@code RestOperations} 接口、邮件包……）里，只许 {@link #IO_ALLOWED} 上的成员——真正连出去的只有
 *       {@code HttpClient.send / sendAsync} 和 {@code JavaMailSender.send}；生产类也不许继承 / 实现范围内的类型（JavaMailSender 除外）。逐个放行的调用点登记在 {@link #IO_SITES}（精确签名，每个正好一处）。</li>
 * </ol>
 * <p>看不到的（靠代码审查）：类里问过闸门、但某个发请求的方法没先问（按类判，不按方法判）；问了闸门却不看结果；字段在别处被换成 SEND；反射；JNI；不在 {@link #IO_PREFIXES} 里的库（加依赖时把它的包补进来；
 * crm-arch-hardening#3 补了 ImageIO、XML、SAX、DriverManager、MethodHandles.Lookup，URI 去掉 toURL）。
 */
class OutboundGateUsedTest {
  static final String GATE = "app.crm.common.outbound.OutboundGate";
  static final Set<String> GATE_IMPLS = Set.of(GATE, "app.crm.common.outbound.RecordOnlyOutbound");

  static final String WHY = "对外 I/O 只许经两个入口：java.net.http.HttpClient.send / sendAsync（发之前先问注入的 OutboundGate.recordOnly()）和注入的 JavaMailSender（演练模式换成只记录的）";

  /** 归"对外 I/O"管的类型：网络、套接字通道、外部进程、远程调用 / 目录服务、各家 HTTP 客户端（含接口 RestOperations），包按前缀圈 */
  static final List<String> IO_PREFIXES = List.of(
      "java.net.", "java.nio.channels.", "javax.net.", "jdk.net.", "sun.net.", "com.sun.net.", "java.rmi.", "javax.naming.", "javax.management.remote.",
      "jakarta.mail.", "org.springframework.mail.", "org.springframework.web.client.", "org.springframework.web.reactive.", "org.springframework.web.socket.",
      "org.springframework.http.client.", "org.apache.hc.", "org.apache.http.", "okhttp3.", "io.netty.", "reactor.netty.",
      "java.lang.ProcessBuilder", "java.lang.Process", "java.lang.ProcessHandle", "java.lang.Runtime",
      // crm-arch-hardening#3（#162 复审 🟡A）：按网址取内容的库——ImageIO.read(URL)（P1）、XML 解析 / 转换按系统标识符（网址）取文档（P2，
      // DocumentBuilder.parse("http://…")、Transformer、SAX XMLReader.parse(String)）、DriverManager.getConnection 连任意 JDBC 地址（P3）；
      // MethodHandles.Lookup.find* 按名字找方法再调，和反射一样看不到调的是谁（P6），整类禁（生产代码现在都没用到，所以范围里不放行任何成员）
      "javax.imageio.", "javax.xml.", "org.xml.sax.", "java.sql.DriverManager", "java.lang.invoke.MethodHandles", "java.lang.invoke.MethodHandles$Lookup");

  /** java.net.URI 允许的成员：全部公开成员去掉 toURL（用例里拿反射核对，JDK 加了新方法会报出来再判） */
  static final Set<String> URI_MEMBERS = Set.of("<init>", "create", "resolve", "relativize", "normalize", "parseServerAuthority", "getScheme", "isAbsolute", "isOpaque",
      "getRawSchemeSpecificPart", "getSchemeSpecificPart", "getRawAuthority", "getAuthority", "getRawUserInfo", "getUserInfo", "getHost", "getPort", "getRawPath",
      "getPath", "getRawQuery", "getQuery", "getRawFragment", "getFragment", "equals", "hashCode", "compareTo", "toString", "toASCIIString");

  /** 范围里允许的成员（数据类、构造请求、读响应、地址字面量；真正连出去的只有 HttpClient.send / sendAsync 和 JavaMailSender.send） */
  static final java.util.Map<String, Set<String>> IO_ALLOWED = java.util.Map.ofEntries(
      java.util.Map.entry("java.net.http.HttpClient", Set.of("newBuilder", "newHttpClient", "send", "sendAsync")),
      java.util.Map.entry("java.net.http.HttpClient$Builder", Set.of("*")),
      java.util.Map.entry("java.net.http.HttpRequest", Set.of("*")),
      java.util.Map.entry("java.net.http.HttpRequest$Builder", Set.of("*")),
      java.util.Map.entry("java.net.http.HttpRequest$BodyPublishers", Set.of("*")),
      java.util.Map.entry("java.net.http.HttpResponse", Set.of("*")),
      java.util.Map.entry("java.net.http.HttpResponse$BodyHandlers", Set.of("*")),
      java.util.Map.entry("java.net.http.HttpHeaders", Set.of("*")),
      // URI：除 toURL 以外都行（#162 复审 🟡A P1：URI.toURL() 拿到 URL 就能交给 ImageIO.read / URL.openStream 之类连出去）；URI_MEMBERS 用例核对清单齐全
      java.util.Map.entry("java.net.URI", URI_MEMBERS),
      java.util.Map.entry("java.net.URLEncoder", Set.of("*")),
      java.util.Map.entry("java.net.URLDecoder", Set.of("*")),
      // 地址：只许读字面量和判断类别（ofLiteral 不查 DNS）
      java.util.Map.entry("java.net.InetAddress", Set.of("ofLiteral", "getAddress", "getHostAddress", "isLoopbackAddress", "isAnyLocalAddress", "isLinkLocalAddress", "isSiteLocalAddress")),
      java.util.Map.entry("java.lang.Runtime", Set.of("getRuntime", "availableProcessors", "totalMemory", "freeMemory", "maxMemory")),
      java.util.Map.entry("org.springframework.mail.javamail.JavaMailSender", Set.of("send", "createMimeMessage")),
      java.util.Map.entry("org.springframework.mail.MailSender", Set.of("send")),
      java.util.Map.entry("org.springframework.mail.javamail.MimeMessageHelper", Set.of("*")),
      java.util.Map.entry("org.springframework.mail.SimpleMailMessage", Set.of("*")));

  /**
   * 对外 I/O 范围里逐个放行的调用点（{@link CallSites.Access#site()}：调用方完整签名 → 目标完整签名，每个必须正好匹配一处；crm-arch-hardening#2 定）：
   * 只记录的发信实现（演练模式）造空信件——{@code Session.getInstance(new Properties())} 只是空配置，{@code new MimeMessage(session)} 只在内存里建信，都不连邮件服务器。
   */
  static final Set<String> IO_SITES = Set.of(
      "app.crm.common.outbound.RecordOnlyMailSender.createMimeMessage() -> jakarta.mail.Session.getInstance(java.util.Properties)",
      "app.crm.common.outbound.RecordOnlyMailSender.createMimeMessage() -> jakarta.mail.internet.MimeMessage.<init>(jakarta.mail.Session)",
      "app.crm.common.outbound.RecordOnlyMailSender.createMimeMessage(java.io.InputStream) -> jakarta.mail.Session.getInstance(java.util.Properties)",
      "app.crm.common.outbound.RecordOnlyMailSender.createMimeMessage(java.io.InputStream) -> jakarta.mail.internet.MimeMessage.<init>(jakarta.mail.Session, java.io.InputStream)");

  static boolean ioScope(String type, String member) {
    for (String p : IO_PREFIXES) if (type.equals(p) || (p.endsWith(".") && type.startsWith(p))) return true;
    return false;
  }

  static final CallSites.Allowlist IO = new CallSites.Allowlist("对外 I/O", OutboundGateUsedTest::ioScope, IO_ALLOWED,
      Set.of("org.springframework.mail.javamail.JavaMailSender", "org.springframework.mail.MailSender"), WHY);

  static List<String> problems(Iterable<JavaClass> classes) {
    return problems(classes, IO_SITES);
  }

  static List<String> problems(Iterable<JavaClass> classes, Set<String> sites) {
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
    out.addAll(CallSites.outside(classes, IO, sites));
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
    // 允许清单里的类型都认得出（拼错了 = 允许的东西被当成没允许，或反过来）
    for (String t : IO_ALLOWED.keySet()) {
      assertThat(org.springframework.util.ClassUtils.isPresent(t, getClass().getClassLoader())).as(t).isTrue();
    }
  }

  @Test
  @DisplayName("URI 允许清单 = URI 的全部公开成员去掉 toURL（#162 复审 🟡A P1；JDK 加了新成员这里会红，判过再补）")
  void URI除toURL都行() {
    Set<String> all = new TreeSet<>();
    for (var m : java.net.URI.class.getMethods()) if (m.getDeclaringClass() == java.net.URI.class) all.add(m.getName());
    all.add("<init>");
    all.remove("toURL");
    assertThat(new TreeSet<>(URI_MEMBERS)).isEqualTo(all);
  }

  /** 每个反例类（外层类）→ 它那几行问题 */
  static java.util.Map<String, List<String>> byClass(List<String> problems) {
    java.util.Map<String, List<String>> out = new java.util.TreeMap<>();
    for (String p : problems) out.computeIfAbsent(p.substring(0, p.indexOf('：')).replaceAll("\\$.*", ""), k -> new ArrayList<>()).add(p);
    return out;
  }

  @Test
  @DisplayName("反例（含 #162 复审 🟡A：URI.toURL + ImageIO.read、DocumentBuilder.parse / Transformer / XMLReader 按网址取、DriverManager.getConnection、MethodHandles.Lookup.find*）：没问闸门直接发、方法引用 http::send、拿 SEND 常量问、static 字段 = SEND、自己实现闸门；I/O 允许清单外的 URL.openConnection / getContent、new JavaMailSenderImpl、RestTemplate、RestClient、Socket 子类、Transport.send，以及 #160 复审 N1 WebSocket builder、N2 SocketChannel / AsynchronousSocketChannel.open、N3 ProcessBuilder / Runtime.exec、N4 经 RestOperations 接口调，都红；先问闸门再发（含 lambda）不报")
  void 反例() {
    var fx = new ClassFileImporter().importPackages("archfixture.outbound");
    var p = byClass(problems(fx, Set.of()));
    String f = "archfixture.outbound.";
    assertThat(p.keySet()).containsExactlyInAnyOrder(f + "BadSender", f + "BadMethodRef", f + "BadSendConstant", f + "BadStaticSend", f + "BadOwnGate", f + "BadUrl",
        f + "BadUrlContent", f + "BadMailImpl", f + "BadRestTemplate", f + "BadRestClient", f + "BadSocket", f + "BadTransport",
        f + "BadWebSocket", f + "BadChannel", f + "BadProcess", f + "BadRestOperations", f + "BadImageIo", f + "BadXml", f + "BadDriverManager", f + "BadLookup");
    assertThat(p.get(f + "BadSender")).singleElement().asString().contains("用了 HttpClient.send");
    assertThat(p.get(f + "BadMethodRef")).singleElement().asString().contains("用了 HttpClient.send");
    assertThat(p.get(f + "BadSendConstant")).singleElement().asString().contains("在方法 go 里读 OutboundGate.SEND");
    assertThat(p.get(f + "BadStaticSend")).singleElement().asString().contains("在静态初始化里读 OutboundGate.SEND");
    assertThat(p.get(f + "BadOwnGate")).singleElement().asString().contains("自己实现了 OutboundGate");
    assertThat(p.get(f + "BadUrl")).anySatisfy(x -> assertThat(x).contains("java.net.URL.openConnection"));
    assertThat(p.get(f + "BadUrlContent")).anySatisfy(x -> assertThat(x).contains("java.net.URL.getContent"));
    assertThat(p.get(f + "BadMailImpl")).anySatisfy(x -> assertThat(x).contains("构造 org.springframework.mail.javamail.JavaMailSenderImpl.<init>"));
    assertThat(p.get(f + "BadRestTemplate")).anySatisfy(x -> assertThat(x).contains("org.springframework.web.client.RestTemplate.getForObject"));
    assertThat(p.get(f + "BadRestClient")).anySatisfy(x -> assertThat(x).contains("org.springframework.web.client.RestClient.create"));
    assertThat(p.get(f + "BadSocket")).anySatisfy(x -> assertThat(x).contains("继承 / 实现了 java.net.Socket"))
        .anySatisfy(x -> assertThat(x).contains("构造 java.net.Socket.<init>"));
    assertThat(p.get(f + "BadTransport")).anySatisfy(x -> assertThat(x).contains("jakarta.mail.Transport.send"));
    assertThat(p.get(f + "BadWebSocket")).anySatisfy(x -> assertThat(x).contains("java.net.http.HttpClient.newWebSocketBuilder"));
    assertThat(p.get(f + "BadChannel")).anySatisfy(x -> assertThat(x).contains("java.nio.channels.SocketChannel.open"))
        .anySatisfy(x -> assertThat(x).contains("java.nio.channels.AsynchronousSocketChannel.open"));
    assertThat(p.get(f + "BadProcess")).anySatisfy(x -> assertThat(x).contains("java.lang.ProcessBuilder.start"))
        .anySatisfy(x -> assertThat(x).contains("java.lang.Runtime.exec"))
        .noneSatisfy(x -> assertThat(x).contains("Runtime.getRuntime"));
    assertThat(p.get(f + "BadRestOperations")).anySatisfy(x -> assertThat(x).contains("org.springframework.web.client.RestOperations.getForObject"));
    // crm-arch-hardening#3（#162 复审 🟡A P1/P2/P3/P6）
    assertThat(p.get(f + "BadImageIo")).anySatisfy(x -> assertThat(x).contains("java.net.URI.toURL"))
        .anySatisfy(x -> assertThat(x).contains("javax.imageio.ImageIO.read"))
        .noneSatisfy(x -> assertThat(x).contains("java.net.URI.create"));
    assertThat(p.get(f + "BadXml")).anySatisfy(x -> assertThat(x).contains("javax.xml.parsers.DocumentBuilder.parse"))
        .anySatisfy(x -> assertThat(x).contains("javax.xml.transform.Transformer.transform"))
        .anySatisfy(x -> assertThat(x).contains("org.xml.sax.XMLReader.parse"));
    assertThat(p.get(f + "BadDriverManager")).anySatisfy(x -> assertThat(x).contains("java.sql.DriverManager.getConnection"));
    assertThat(p.get(f + "BadLookup")).anySatisfy(x -> assertThat(x).contains("java.lang.invoke.MethodHandles$Lookup.findVirtual"))
        .anySatisfy(x -> assertThat(x).contains("java.lang.invoke.MethodHandles$Lookup.findStatic"))
        .anySatisfy(x -> assertThat(x).contains("java.lang.invoke.MethodHandles.lookup"));
  }
}
