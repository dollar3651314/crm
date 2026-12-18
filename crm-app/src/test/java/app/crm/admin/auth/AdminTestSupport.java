package app.crm.admin.auth;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import app.crm.notify.fake.FakeSmtp;
import app.crm.notify.mail.MailOutboxSender;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 后台登录用例的共用件：连真的 MySQL 8.4 和 Redis 7（CI 的 backend job 用服务容器），可设定时钟，邮件发到测试代码里的 SMTP 模拟（{@link FakeSmtp}）。
 * 每个用例建自己的员工（邮箱不重复），用例之间清 Redis、清 IP 白名单。
 */
// 服务器命令令牌文件按 Spring 上下文分开（PR #10 CI 红：RedisDownTest 另起的上下文用同一个默认文件，把这套上下文的令牌覆盖了，
// 之后的 Reset2faTest、StaffPageTest 调 /internal/ops/* 全回 404；本机测试类的执行顺序不同，没暴露）。另起上下文的子类要再换一个文件名
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-admin-support")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
abstract class AdminTestSupport {
  static final FakeSmtp SMTP = new FakeSmtp().start();
  static final String PASSWORD = "Correct-horse-9";
  static final String OFFICE_IP = "203.0.113.8";
  static final Instant T0 = Instant.parse("2026-12-09T08:00:00Z");
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);
  static final JsonMapper JSON = JsonMapper.builder().build();

  @DynamicPropertySource
  static void mail(DynamicPropertyRegistry r) {
    r.add("spring.mail.port", SMTP::port);
  }

  @AfterAll
  static void keepSmtp() {
    // SMTP 模拟整个 JVM 共用一个（上下文缓存会跨类复用），不在这里关
  }

  @Autowired
  WebApplicationContext wac;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  StringRedisTemplate redis;
  @Autowired
  MutableClock clock;
  @Autowired
  TotpCipher cipher;
  @Autowired
  MailOutboxSender sender;

  MockMvc mvc;

  @BeforeEach
  void baseSetUp() {
    mvc = MockMvcBuilders.webAppContextSetup(wac).build();
    clock.set(T0);
    redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
      c.serverCommands().flushDb();
      return null;
    });
    jdbc.update("DELETE FROM admin_ip_allow");
    sender.flush();
    SMTP.reset();
  }

  /**
   * 白名单不留给下一个测试类：TestAdminTest 等不继承这里、不会先清表，前面留下的白名单会让它们的请求 403
   * （PR #29 第 3 轮变异时发现：AdminSessionCheckTest 的"白名单外"排在 TestAdminTest 前面跑就红）。
   */
  @AfterEach
  void clearIpAllow() {
    jdbc.update("DELETE FROM admin_ip_allow");
  }

  /** 一个员工：编号、邮箱、2FA 密钥明文（测试里算动态码用） */
  record Staff(long id, String email, byte[] secret, String name) {}

  long roleId(String code) {
    return jdbc.queryForObject("SELECT id FROM role WHERE code = ?", Long.class, code);
  }

  /** 建一个在职员工（已绑 2FA） */
  Staff staff(String roleCode, String name) {
    return staff(roleCode, name, "ACTIVE");
  }

  Staff staff(String roleCode, String name, String status) {
    String email = name.toLowerCase().replaceAll("[^a-z0-9]", "") + SEQ.incrementAndGet() + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) VALUES (?,?,?,?,?,?, UTC_TIMESTAMP(3))", email,
        email.toLowerCase(), name, roleId(roleCode), status, Passwords.hash(PASSWORD));
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email.toLowerCase());
    byte[] secret = Totp.newSecret();
    if (!"INVITED".equals(status)) jdbc.update("UPDATE staff SET totp_secret_enc = ? WHERE id = ?", cipher.encrypt(id, secret), id);
    return new Staff(id, email, secret, name);
  }

  String code(Staff s) {
    return code(s.secret());
  }

  String code(byte[] secret) {
    return Totp.codeAt(secret, Totp.step(clock.instant()));
  }

  /** 一个"不对"的码：当前前后各一档都对不上 */
  String wrongCode(byte[] secret) {
    long st = Totp.step(clock.instant());
    List<String> real = List.of(Totp.codeAt(secret, st - 1), Totp.codeAt(secret, st), Totp.codeAt(secret, st + 1));
    for (int i = 0; ; i++) {
      String c = String.format("%06d", (123456 + i * 7919) % 1_000_000);
      if (!real.contains(c)) return c;
    }
  }

  void allowIp(String cidr) {
    jdbc.update("INSERT INTO admin_ip_allow (cidr, note, created_by, created_at) VALUES (?, '测试', 0, UTC_TIMESTAMP(3))", cidr);
  }

  ResultActions postJson(String url, String ip, Map<String, ?> body, Cookie... cookies) throws Exception {
    var b = post(url).with(r -> {
      r.setRemoteAddr(ip);
      return r;
    }).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body));
    if (cookies.length > 0) b = b.cookie(cookies);
    return mvc.perform(b);
  }

  ResultActions getAs(String url, String ip, Cookie... cookies) throws Exception {
    var b = get(url).with(r -> {
      r.setRemoteAddr(ip);
      return r;
    });
    if (cookies.length > 0) b = b.cookie(cookies);
    return mvc.perform(b);
  }

  static JsonNode body(MvcResult r) throws Exception {
    return JSON.readTree(r.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
  }

  static JsonNode body(ResultActions a) throws Exception {
    return body(a.andReturn());
  }

  /** 密码一步，返回 {next, ticket} */
  JsonNode passwordStep(Staff s, String ip) throws Exception {
    return body(postJson("/api/admin/auth/login", ip, Map.of("email", s.email(), "password", PASSWORD)));
  }

  /** 完整登录，返回会话 Cookie */
  Cookie login(Staff s, String ip) throws Exception {
    JsonNode st = passwordStep(s, ip);
    if (!"TOTP".equals(st.path("next").asString())) throw new AssertionError("密码这一步没过：" + st);
    MvcResult r = postJson("/api/admin/auth/totp", ip, Map.of("ticket", st.get("ticket").asString(), "code", code(s))).andReturn();
    if (r.getResponse().getStatus() != 200) throw new AssertionError("2FA 这一步没过：" + r.getResponse().getContentAsString());
    Cookie c = r.getResponse().getCookie(AdminInterceptor.COOKIE);
    if (c == null) throw new AssertionError("没有会话 Cookie");
    return new Cookie(c.getName(), c.getValue());
  }

  /** 这个员工没失效的会话数（被拒的请求之后核对"没多出会话、没撤掉会话"） */
  long liveSessions(long staffId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM admin_session WHERE staff_id = ? AND revoked_at IS NULL", Long.class, staffId);
  }

  /** 这个员工的登录日志结果，按时间顺序 */
  List<String> loginResults(Staff s) {
    return jdbc.queryForList("SELECT result FROM login_log WHERE staff_id = ? ORDER BY id", String.class, s.id());
  }

  /** 发出去的邮件（先 flush 发送队列） */
  List<FakeSmtp.Message> mailsTo(String addr) {
    sender.flush();
    return SMTP.messages.stream().filter(m -> m.to().stream().anyMatch(t -> t.contains(addr))).toList();
  }

  /** 邮件正文里的 6 位验证码 */
  static String codeIn(FakeSmtp.Message m) {
    var mt = java.util.regex.Pattern.compile("(\\d{6})").matcher(decoded(m));
    if (!mt.find()) throw new AssertionError("邮件里没有 6 位验证码");
    return mt.group(1);
  }

  /** 邮件原文解码（JavaMail 对中文正文用 quoted-printable / base64） */
  static String decoded(FakeSmtp.Message m) {
    try {
      var msg = new jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(new java.util.Properties()),
          new java.io.ByteArrayInputStream(m.data().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      return msg.getSubject() + "\n" + msg.getContent();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
