package app.crm.portal;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.notify.fake.FakeSmtp;
import app.crm.sales.api.SalesRules;
import app.crm.notify.mail.MailOutboxSender;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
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
 * 第 2 批（外部门户：注册、登录、KYC）用例的共用件。和 {@code AdminTestSupport} 同一套做法：连真的 MySQL 和 Redis，
 * 时钟可设，邮件发到测试代码里的 SMTP 模拟。
 * <p>放在 {@code app.crm.portal} 而不是各模块下：门户用例跨 identity、customer、kyc 三个模块，只经 HTTP 和库断言。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-portal")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
public abstract class PortalTestSupport {
  static final FakeSmtp SMTP = new FakeSmtp().start();
  static final JsonMapper JSON = JsonMapper.builder().build();
  protected static final String PASSWORD = "Portal-pass-9";
  protected static final String PORTAL_IP = "198.51.100.7";
  static final Instant T0 = Instant.parse("2026-12-09T08:00:00Z");
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);

  @Autowired
  protected Customers customers;
  @Autowired
  protected Wallets wallets;
  @Autowired
  protected SalesRules sales;

  /**
   * 建一个已验证邮箱的客户（不走验证码）。以前挂在生产接口 {@code PortalAuth} 上（PR-③ 返工 🟢），
   * 现在只在测试支撑里：调各模块的 api 建客户，和生产注册走同一套表。
   */
  /** 建一个在职客服，返回 id：KYC 单的 decided_by / 审计的 actor 有外键，得是真员工 */
  protected long staff(String name) {
    String email = name.replace(" ", ".") + "@example.test";
    java.util.List<Long> has = jdbc.query("SELECT id FROM staff WHERE email_lc = ?", (rs, i) -> rs.getLong(1), email);
    if (!has.isEmpty()) return has.get(0);
    Long role = jdbc.queryForObject("SELECT id FROM role WHERE code = 'cs'", Long.class);
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, created_at) VALUES (?,?,?,?, 'ACTIVE', ?)", email, email, name, role,
        java.sql.Timestamp.valueOf("2026-01-01 00:00:00"));
    return jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email);
  }

  protected long seedVerifiedCustomer(String email, String password, String countryCode, java.time.LocalDateTime atUtc) {
    var encoder = new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(10);
    String lc = email.strip().toLowerCase(java.util.Locale.ROOT);
    long id = customers.create(new Customers.NewCustomer(email.strip(), lc, encoder.encode(password), countryCode, null, null, null, "NATURAL", null,
        "127.0.0.1", atUtc));
    customers.markEmailVerified(id, atUtc);
    wallets.createBoth(id);
    sales.firstSegment(id, null, countryCode, java.time.LocalDateTime.of(2026, 12, 1, 3, 0));
    return id;
  }

  @DynamicPropertySource
  static void mail(DynamicPropertyRegistry r) {
    r.add("spring.mail.port", SMTP::port);
  }

  @AfterAll
  static void keepSmtp() {
    // 整个 JVM 共用一个 SMTP 模拟（Spring 上下文缓存会跨类复用），不在这里关
  }

  @Autowired
  protected WebApplicationContext wac;
  @Autowired
  protected JdbcTemplate jdbc;
  @Autowired
  protected StringRedisTemplate redis;
  @Autowired
  protected MutableClock clock;
  @Autowired
  protected MailOutboxSender sender;

  protected MockMvc mvc;

  @BeforeEach
  void portalSetUp() {
    mvc = MockMvcBuilders.webAppContextSetup(wac).build();
    clock.set(T0);
    redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
      c.serverCommands().flushDb();
      return null;
    });
    sender.flush();
    SMTP.reset();
  }

  protected static String uniqueEmail(String prefix) {
    return prefix + SEQ.incrementAndGet() + "@Example.test";
  }

  protected ResultActions postJson(String url, Map<String, ?> body, jakarta.servlet.http.Cookie... cookies) throws Exception {
    var b = post(url).with(r -> {
      r.setRemoteAddr(PORTAL_IP);
      return r;
    }).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body));
    if (cookies.length > 0) b = b.cookie(cookies);
    return mvc.perform(b);
  }

  protected ResultActions getAs(String url, jakarta.servlet.http.Cookie... cookies) throws Exception {
    var b = get(url).with(r -> {
      r.setRemoteAddr(PORTAL_IP);
      return r;
    });
    if (cookies.length > 0) b = b.cookie(cookies);
    return mvc.perform(b);
  }

  protected ResultActions postMultipart(String url, Map<String, String> params, Map<String, MockMultipartFile> files,
      jakarta.servlet.http.Cookie... cookies) throws Exception {
    var b = multipart(url).with(r -> {
      r.setRemoteAddr(PORTAL_IP);
      return r;
    });
    for (var e : params.entrySet()) b = b.param(e.getKey(), e.getValue());
    for (var e : files.entrySet()) b = b.file(e.getValue());
    return mvc.perform(b.cookie(cookies));
  }

  protected static JsonNode body(MvcResult r) throws Exception {
    return JSON.readTree(r.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
  }

  protected static JsonNode body(ResultActions a) throws Exception {
    return body(a.andReturn());
  }

  /** 发出去的邮件（先 flush 发送队列） */
  protected List<FakeSmtp.Message> mailsTo(String addr) {
    sender.flush();
    String lc = addr.toLowerCase();
    return SMTP.messages.stream().filter(m -> m.to().stream().anyMatch(t -> t.toLowerCase().contains(lc))).toList();
  }

  /** 门户验证码邮件（CUST_CODE）正文里的码："{code} 是你的 crm 门户验证码" */
  private static final java.util.regex.Pattern CUST_CODE = java.util.regex.Pattern.compile("(\\d{6}) 是你的 crm 门户验证码");

  /**
   * 最近一封验证码邮件里的 6 位码。按验证码邮件的正文认，不按"最后一封"：发件箱每轮先发验证码（#338，{@code MailOutboxSender.CODE_KINDS}），
   * 同一轮里先排队的别的信（认证结果等）会排在验证码后面发出去，"最后一封"不一定是验证码
   */
  protected String codeSentTo(String email) {
    var mails = mailsTo(email);
    if (mails.isEmpty()) throw new AssertionError("没收到发往 " + email + " 的邮件");
    for (int i = mails.size() - 1; i >= 0; i--) {
      var mt = CUST_CODE.matcher(decoded(mails.get(i)));
      if (mt.find()) return mt.group(1);
    }
    throw new AssertionError("没有验证码邮件，最近一封：" + decoded(mails.getLast()));
  }

  /** 邮件原文解码（JavaMail 对中文正文用 quoted-printable / base64） */
  protected static String decoded(FakeSmtp.Message m) {
    try {
      var msg = new jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(new java.util.Properties()),
          new java.io.ByteArrayInputStream(m.data().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      return msg.getSubject() + "\n" + msg.getContent();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
