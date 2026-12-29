package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 灌演示数据（crm-demo-env#1）的小件：2FA 码按 RFC 6238 的测试向量、证件占位图是合法 PNG、生成的密码够强且每次不同；
 * 开始前的拒绝（没令牌、TopUP 模拟器没起）不起线程、状态不变、没有结果。整条灌数在 CI 的 e2e（装 → crm demo-seed → 门户入金经模拟器到账）里跑。
 */
class DemoSeederTest {
  HttpServer crm;
  final long[] pauses = DemoSeeder.RETRY_PAUSES_MS;

  @AfterEach
  void tearDown() {
    if (crm != null) crm.stop(0);
    DemoSeeder.RETRY_PAUSES_MS = pauses;
  }

  /** 假 crm：按顺序回 replies 里的（状态码、JSON），用完了一直回最后一个；记下每次收到的请求体和 Cookie */
  record Hit(String method, String body, String cookie) {}

  List<Hit> fakeCrm(List<Object[]> replies) throws Exception {
    List<Hit> hits = new CopyOnWriteArrayList<>();
    AtomicInteger n = new AtomicInteger();
    crm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    crm.createContext("/", ex -> {
      hits.add(new Hit(ex.getRequestMethod(), new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), ex.getRequestHeaders().getFirst("Cookie")));
      Object[] r = replies.get(Math.min(n.getAndIncrement(), replies.size() - 1));
      byte[] b = ((String) r[1]).getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.getResponseHeaders().add("Set-Cookie", "crm_portal=s" + n.get() + "; Path=/; HttpOnly");
      ex.sendResponseHeaders((int) r[0], b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    crm.start();
    return hits;
  }

  DemoSeeder seederAt(String url) {
    return new DemoSeeder(null, new TopUpSim(0, "127.0.0.1", "", "", "", 0), null, url, 61_000);
  }

  String url() {
    return "http://127.0.0.1:" + crm.getAddress().getPort();
  }

  static final String LIMITER_DOWN = "{\"code\":\"LIMITER_UNAVAILABLE\",\"message\":\"系统繁忙，请稍后再试\"}";

  @Test
  void crm一时忙_503限流服务不可用_退避重试后成功_请求体和Cookie原样重发() throws Exception {
    DemoSeeder.RETRY_PAUSES_MS = new long[] {1, 1, 1};
    List<Hit> hits = fakeCrm(List.of(new Object[] {503, LIMITER_DOWN}, new Object[] {503, "{\"code\":\"BUSY\"}"}, new Object[] {200, "{\"customerNo\":\"C1\"}"}));
    DemoSeeder s = seederAt(url());
    DemoSeeder.Session session = s.new Session();
    session.cookies.put("crm_portal", "s0");
    var r = session.post("/api/portal/auth/register", Map.of("email", "wei@demo.example.test"));
    assertThat(r.ok("注册").path("customerNo").asString()).isEqualTo("C1");
    assertThat(hits).hasSize(3);
    assertThat(hits).allSatisfy(h -> {
      assertThat(h.method()).isEqualTo("POST");
      assertThat(h.body()).isEqualTo("{\"email\":\"wei@demo.example.test\"}");
      assertThat(h.cookie()).as("每次都带 Cookie，且只有一份").startsWith("crm_portal=s").doesNotContain(";");
    });
    assertThat(hits.get(1).cookie()).as("重试带上一次回应新设的 Cookie").isEqualTo("crm_portal=s1");
    assertThat(s.status().get("steps")).asList().anySatisfy(x -> assertThat(x.toString()).contains("crm 一时忙（LIMITER_UNAVAILABLE）"));
  }

  @Test
  void 一直不可用_重试用完照常报错_共试4次() throws Exception {
    DemoSeeder.RETRY_PAUSES_MS = new long[] {1, 1, 1};
    List<Hit> hits = fakeCrm(List.<Object[]>of(new Object[] {503, LIMITER_DOWN}));
    var r = seederAt(url()).new Session().post("/api/portal/auth/code", Map.of("email", "wei@demo.example.test"));
    assertThat(hits).hasSize(4);
    assertThatThrownBy(() -> r.ok("发邮箱验证码")).hasMessageContaining("发邮箱验证码失败：HTTP 503 LIMITER_UNAVAILABLE");
  }

  @Test
  void 别的错误不重试_503网关不可用_409_500都只发一次() throws Exception {
    DemoSeeder.RETRY_PAUSES_MS = new long[] {1, 1, 1};
    for (Object[] reply : List.of(new Object[] {503, "{\"code\":\"GATEWAY_UNAVAILABLE\"}"}, new Object[] {409, "{\"code\":\"EMAIL_EXISTS\"}"},
        new Object[] {500, "{\"code\":\"LIMITER_UNAVAILABLE\"}"}, new Object[] {503, "not json"})) {
      List<Hit> hits = fakeCrm(List.<Object[]>of(reply));
      var r = seederAt(url()).new Session().post("/api/portal/auth/register", Map.of("email", "a@demo.example.test"));
      assertThat(hits).as(reply[1].toString()).hasSize(1);
      assertThat(r.status()).isEqualTo((int) reply[0]);
      crm.stop(0);
    }
    crm = null;
  }

  @Test
  void 接着灌_失败过的能接着灌_不接着灌的拒绝_正在灌的都拒绝() throws Exception {
    // crm 连不上：灌数线程一开始（演示管理员设密码）就失败 → FAILED
    TopUpSim on = new TopUpSim(-1, "127.0.0.1", "k", "s", "", 0);
    on.start();
    try {
      DemoSeeder s = new DemoSeeder(null, on, null, "http://127.0.0.1:1", 61_000);
      assertThat(s.start("tok", "demo-admin@demo.example.test")).isTrue();
      waitState(s, "FAILED");
      assertThat(s.status().get("error")).isNotNull();
      assertThat(s.start("tok", "demo-admin@demo.example.test")).as("失败过、不说接着灌：拒绝").isFalse();
      assertThat(s.start("tok", "demo-admin@demo.example.test", false)).isFalse();
      assertThat(s.status().get("state")).isEqualTo("FAILED");
      assertThat(s.start("tok", "demo-admin@demo.example.test", true)).as("接着灌：可以重新开始").isTrue();
      // 重新开始时清掉上一次的错误、进度（新的一次再失败也是新的错误）
      waitState(s, "FAILED");
      assertThat(s.takeResult()).isNull();
    } finally {
      on.stop();
    }
  }

  static void waitState(DemoSeeder s, String want) throws InterruptedException {
    for (int i = 0; i < 100 && !want.equals(s.status().get("state")); i++) Thread.sleep(50);
    assertThat(s.status().get("state")).isEqualTo(want);
  }

  @Test
  void 打码邮箱和crm后台客户列表一样() {
    assertThat(DemoSeeder.maskedEmail("wei@demo.example.test")).isEqualTo("we***@demo.example.test");
    assertThat(DemoSeeder.maskedEmail("ib-somchai@demo.example.test")).isEqualTo("ib***@demo.example.test");
    assertThat(DemoSeeder.maskedEmail("ab@demo.example.test")).isEqualTo("a***@demo.example.test");
  }
  @Test
  void 二FA码_按RFC6238的SHA1测试向量() throws Exception {
    // RFC 6238 附录 B：密钥 "12345678901234567890"（Base32 GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ），T = 59 秒 → 94287082，取后 6 位
    assertThat(DemoSeeder.totpAt("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", 59 / 30)).isEqualTo("287082");
    assertThat(DemoSeeder.totpAt("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", 1111111109L / 30)).isEqualTo("081804");
    assertThat(DemoSeeder.totpAt("gezdgnbvgy3tqojqgezdgnbvgy3tqojq", 1234567890L / 30)).as("小写也认").isEqualTo("005924");
    assertThatThrownBy(() -> DemoSeeder.base32("AB1C")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void 证件占位图是能解开的PNG() throws Exception {
    BufferedImage img = ImageIO.read(new ByteArrayInputStream(DemoSeeder.png(400, 250, new int[] {40, 90, 160})));
    assertThat(img).isNotNull();
    assertThat(img.getWidth()).isEqualTo(400);
    assertThat(img.getHeight()).isEqualTo(250);
    assertThat(img.getRGB(10, 10) & 0xffffff).isEqualTo((40 << 16) | (90 << 8) | 160);
  }

  @Test
  void 演示密码_20位_大小写数字符号都有_每次不同() {
    DemoSeeder s = new DemoSeeder(null, new TopUpSim(0, "127.0.0.1", "", "", "", 0), null, "http://crm-app:8080", 61_000);
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < 200; i++) {
      String p = s.password();
      assertThat(p).hasSize(20).containsPattern("[A-Z]").containsPattern("[a-z]").containsPattern("[0-9]").containsPattern("[-_!@#]");
      seen.add(p);
    }
    assertThat(seen).hasSize(200);
  }

  @Test
  void 开始前就拒绝的_不起线程_状态还是IDLE_没有结果() {
    TopUpSim off = new TopUpSim(0, "127.0.0.1", "", "", "", 0);
    DemoSeeder s = new DemoSeeder(null, off, null, "http://crm-app:8080", 61_000);
    assertThatThrownBy(() -> s.start("", "demo-admin@demo.example.test")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> s.start("tok", " ")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> s.start("tok", "demo-admin@demo.example.test")).isInstanceOf(IllegalStateException.class).hasMessageContaining("TopUP 模拟器没启动");
    assertThat(s.status().get("state")).isEqualTo("IDLE");
    assertThat(s.status().get("steps")).asList().isEmpty();
    assertThat(s.takeResult()).isNull();
  }

  @Test
  void 演示客户名单_24个_各种状态都有_邮箱都在演示域名下() {
    assertThat(DemoSeeder.PEOPLE).hasSize(24);
    Set<String> keys = new HashSet<>();
    for (DemoSeeder.Person p : DemoSeeder.PEOPLE) assertThat(keys.add(p.key())).as(p.key()).isTrue();
    for (DemoSeeder.Kind k : DemoSeeder.Kind.values()) assertThat(DemoSeeder.PEOPLE).as(k.name()).anyMatch(p -> p.kind() == k);
    // 挂 IB、出金的都得是正常交易的客户（有钱、有账号）
    for (String k : DemoSeeder.UNDER_TOP) assertThat(kind(k)).isEqualTo(DemoSeeder.Kind.ACTIVE);
    for (String k : DemoSeeder.UNDER_SUB) assertThat(kind(k)).isEqualTo(DemoSeeder.Kind.ACTIVE);
    for (String k : DemoSeeder.WITHDRAW_PAID) assertThat(kind(k)).isEqualTo(DemoSeeder.Kind.ACTIVE);
    for (String k : DemoSeeder.WITHDRAW_PENDING) assertThat(kind(k)).isEqualTo(DemoSeeder.Kind.ACTIVE);
    assertThat(DemoSeeder.DOMAIN).endsWith(".test");
  }

  /** #214 审查 🟡C：灌数报错只带 crm 的错误码，不带回应原文（报错进 mt5-sim 日志和灌数进度） */
  @Test
  void 报错只带错误码() {
    assertThat(DemoSeeder.errorCode("{\"code\":\"CALLBACK_ADDRESS_MISMATCH\",\"message\":\"地址 TXabc 对不上\"}")).isEqualTo("CALLBACK_ADDRESS_MISMATCH");
    assertThat(DemoSeeder.errorCode("{\"code\":\"has space TXabc\"}")).isEqualTo("无错误码");
    assertThat(DemoSeeder.errorCode("not json TXabc")).isEqualTo("无错误码");
    assertThat(DemoSeeder.errorCode(null)).isEqualTo("无错误码");
  }

  static DemoSeeder.Kind kind(String key) {
    return DemoSeeder.PEOPLE.stream().filter(p -> p.key().equals(key)).findFirst().orElseThrow().kind();
  }
}
