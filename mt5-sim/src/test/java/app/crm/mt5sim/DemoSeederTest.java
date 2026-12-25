package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.awt.image.BufferedImage;
import java.util.HashSet;
import java.util.Set;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

/**
 * 灌演示数据（crm-demo-env#1）的小件：2FA 码按 RFC 6238 的测试向量、证件占位图是合法 PNG、生成的密码够强且每次不同；
 * 开始前的拒绝（没令牌、TopUP 模拟器没起）不起线程、状态不变、没有结果。整条灌数在 CI 的 e2e（装 → crm demo-seed → 门户入金经模拟器到账）里跑。
 */
class DemoSeederTest {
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
