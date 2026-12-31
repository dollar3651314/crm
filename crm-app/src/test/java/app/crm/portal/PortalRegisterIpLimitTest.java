package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/**
 * crm-a-batch#1#6（遗留 crm-a-batch-1 第 5 条）：注册按来源地址限数。只经 HTTP、Redis 计数和库断言。
 * <p>测试配置的上限是 1000（接口用例都从同一个地址注册），这里往 Redis 里把"这一小时 / 这一天已经注册成功几个"预置到上限，再看下一个被拒；
 * 键的写法（{@code vc:reg-ok:h:<地址>:<窗口序号>}）和 FixedWindowLimiter 一样，窗口序号按 crm 时钟算。
 */
class PortalRegisterIpLimitTest extends PortalTestSupport {
  static final long LIMIT = 1000;
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  @BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  /** 类结束按 TestRows 删掉本类注册的客户（arch/LeftoverRowsGuard） */
  @AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  ResultActions postFrom(String url, String ip, Map<String, ?> body) throws Exception {
    return mvc.perform(post(url).with(r -> {
      r.setRemoteAddr(ip);
      return r;
    }).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body)));
  }

  Map<String, Object> reg(String email, String code) {
    Map<String, Object> m = new HashMap<>();
    m.put("email", email);
    m.put("code", code);
    m.put("password", PASSWORD);
    m.put("country", "TH");
    m.put("name", "张三");
    return m;
  }

  String sendCodeFrom(String ip, String email) throws Exception {
    postFrom("/api/portal/auth/code", ip, Map.of("email", email, "purpose", "register")).andExpect(status().isOk());
    return codeSentTo(email);
  }

  String key(String window, String rateKey) {
    long idx = clock.millis() / (window.equals("h") ? Duration.ofHours(1) : Duration.ofDays(1)).toMillis();
    return "vc:reg-ok:" + window + ":" + rateKey + ":" + idx;
  }

  long count(String window, String rateKey) {
    String v = redis.opsForValue().get(key(window, rateKey));
    return v == null ? 0 : Long.parseLong(v);
  }

  int customers(String email) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, email.toLowerCase());
  }

  @Test
  @DisplayName("主流程：正常注册不受影响、成功一个记一个（小时、天各一份）；验证码错的不算")
  void 成功才记() throws Exception {
    String ip = "203.0.113.20";
    String email = uniqueEmail("IpOk");
    String code = sendCodeFrom(ip, email);
    postFrom("/api/portal/auth/register", ip, reg(email, code.equals("000000") ? "111111" : "000000")).andExpect(status().is4xxClientError());
    assertThat(count("h", ip)).as("验证码错：不算").isZero();
    postFrom("/api/portal/auth/register", ip, reg(email, code)).andExpect(status().isOk());
    assertThat(count("h", ip)).isEqualTo(1);
    assertThat(count("d", ip)).isEqualTo(1);
  }

  @Test
  @DisplayName("同一地址这一小时到了上限：发码、注册都 429 REGISTER_IP_LIMITED（带上限、窗口、多久后再试），不发信、不建客户、验证码不被用掉；别的地址照常")
  void 小时上限() throws Exception {
    String ip = "203.0.113.21";
    String email = uniqueEmail("IpLimit");
    String code = sendCodeFrom(ip, email);
    redis.opsForValue().set(key("h", ip), String.valueOf(LIMIT), Duration.ofHours(2));

    int mails = mailsTo(email).size();
    postFrom("/api/portal/auth/code", ip, Map.of("email", uniqueEmail("IpLimit2"), "purpose", "register")).andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.code").value("REGISTER_IP_LIMITED"));
    postFrom("/api/portal/auth/register", ip, reg(email, code)).andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.code").value("REGISTER_IP_LIMITED")).andExpect(jsonPath("$.limit").value((int) LIMIT))
        .andExpect(jsonPath("$.window").value("hour")).andExpect(jsonPath("$.retryAfter").value(3600));
    assertThat(mailsTo(email)).as("被拒不发信").hasSize(mails);
    assertThat(customers(email)).isZero();

    // 别的地址不受影响
    String other = uniqueEmail("IpOther");
    postFrom("/api/portal/auth/register", "203.0.113.22", reg(other, sendCodeFrom("203.0.113.22", other))).andExpect(status().isOk());

    // 下一个整点换窗口：同一个验证码还能用（被拒时没用掉；验证码 5 分钟有效，这里只拨到窗口边上）
    clock.set(T0.plus(Duration.ofMinutes(59)).plusSeconds(59));
    postFrom("/api/portal/auth/register", ip, reg(email, code)).andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.retryAfter").value(1));
    assertThat(customers(email)).as("还是没建").isZero();
  }

  @Test
  @DisplayName("被拒时验证码没被用掉：计数清掉后同一个验证码照样注册成功")
  void 验证码不被用掉() throws Exception {
    String ip = "203.0.113.23";
    String email = uniqueEmail("IpKeep");
    String code = sendCodeFrom(ip, email);
    redis.opsForValue().set(key("h", ip), String.valueOf(LIMIT), Duration.ofHours(2));
    postFrom("/api/portal/auth/register", ip, reg(email, code)).andExpect(status().isTooManyRequests());
    assertThat(customers(email)).as("被拒不建客户").isZero();
    redis.delete(key("h", ip));
    postFrom("/api/portal/auth/register", ip, reg(email, code)).andExpect(status().isOk());
  }

  @Test
  @DisplayName("一天的上限单独算：小时没到、天到了也拒（window=day）")
  void 天上限() throws Exception {
    String ip = "203.0.113.24";
    String email = uniqueEmail("IpDay");
    String code = sendCodeFrom(ip, email);
    redis.opsForValue().set(key("d", ip), String.valueOf(LIMIT), Duration.ofDays(2));
    postFrom("/api/portal/auth/register", ip, reg(email, code)).andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.code").value("REGISTER_IP_LIMITED")).andExpect(jsonPath("$.window").value("day"));
    assertThat(customers(email)).as("被拒不建客户").isZero();
  }

  @Test
  @DisplayName("IPv6 按 /64 算：同一个 /64 里换地址绕不开")
  void ipv6按64() throws Exception {
    redis.opsForValue().set(key("h", "2001:db8:1:2::/64"), String.valueOf(LIMIT), Duration.ofHours(2));
    String email = uniqueEmail("Ip6");
    postFrom("/api/portal/auth/code", "2001:db8:1:2::99", Map.of("email", email, "purpose", "register")).andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.code").value("REGISTER_IP_LIMITED"));
    assertThat(mailsTo(email)).as("被拒不发信").isEmpty();
    postFrom("/api/portal/auth/code", "2001:db8:1:3::99", Map.of("email", email, "purpose", "register")).andExpect(status().isOk());
  }
}
