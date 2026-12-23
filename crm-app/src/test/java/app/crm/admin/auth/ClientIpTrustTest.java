package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.common.web.TrustedProxies;
import app.crm.notify.api.TemplateMailer;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;

/**
 * 客户端 IP 的来源（PR #8 运维安全 🔴1），走真的 Tomcat（MockMvc 不经过 Tomcat 的 RemoteIpValve，测不出来）。
 * 这里把"可信代理"设成 127.0.0.2（扮演 web 容器），测试从 127.0.0.1 发请求扮演 crm-net 里别的容器 / 客户端直连。
 * 另外：真实 IP 丢了（网桥网关地址，这里用 198.51.100.99 扮演）、白名单为空、白名单有坏行时怎么处理。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // 单独的服务器命令令牌文件：这是另一套 Spring 上下文，用同一个文件会把别的测试类（Reset2faTest）的令牌覆盖掉
    properties = {"crm.net.trusted-proxies=127.0.0.2", "crm.net.unreliable-client-ips=198.51.100.99", "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-client-ip-test"})
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class ClientIpTrustTest {
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);

  @LocalServerPort
  int port;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  StringRedisTemplate redis;
  @Autowired
  MutableClock clock;
  @Autowired
  StaffAuthRepo repo;
  @Autowired
  TeamRepo teams;
  @Autowired
  Audit audit;
  @Autowired
  TemplateMailer mail;
  @Autowired
  FixedWindowLimiter limiter;
  @Autowired
  ActivityStore activity;
  @Autowired
  TotpCipher cipher;
  @Autowired
  TrustedProxies proxies;

  @BeforeEach
  void setUp() {
    clock.set(Instant.parse("2026-12-09T08:00:00Z"));
    redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
      c.serverCommands().flushDb();
      return null;
    });
    jdbc.update("DELETE FROM admin_ip_allow");
  }

  /** 白名单行是本用例插的（note='测试'），跑完删掉：否则后面的用例在"白名单非空"的状态下跑，登录/后台请求全被 IP 拒（PR-③ 返工发现） */
  @AfterEach
  void cleanWhitelist() {
    jdbc.update("DELETE FROM admin_ip_allow WHERE note = '测试'");
  }

  /** 从指定的本机地址（127.0.0.1 / 127.0.0.2）发一个登录请求，带上 X-Forwarded-For；返回 HTTP 状态码 */
  int login(String from, String xff, String email) throws Exception {
    String body = "{\"email\":\"" + email + "\",\"password\":\"x\"}";
    byte[] b = body.getBytes(StandardCharsets.UTF_8);
    try (Socket s = new Socket(InetAddress.getByName("127.0.0.1"), port, InetAddress.getByName(from), 0)) {
      OutputStream out = s.getOutputStream();
      out.write(("POST /api/admin/auth/login HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nConnection: close\r\n"
          + (xff == null ? "" : "X-Forwarded-For: " + xff + "\r\n") + "Content-Length: " + b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
      out.write(b);
      out.flush();
      InputStream in = s.getInputStream();
      ByteArrayOutputStream all = new ByteArrayOutputStream();
      in.transferTo(all);
      String head = all.toString(StandardCharsets.UTF_8);
      return Integer.parseInt(head.substring(9, 12));
    }
  }

  String ipLogged(String email) {
    return jdbc.queryForObject("SELECT ip FROM login_log WHERE email_lc = ? ORDER BY id DESC LIMIT 1", String.class, email);
  }

  static String email() {
    return "nobody" + SEQ.incrementAndGet() + "@example.test";
  }

  @Test
  @DisplayName("AC-14-03 不是可信代理发来的 X-Forwarded-For 一律不认（冒充白名单地址、冒充 127.0.0.1 都没用）；可信代理（web 容器）传来的才认")
  void 只认可信代理的XFF() throws Exception {
    String e1 = email();
    assertThat(login("127.0.0.1", "203.0.113.8", e1)).isEqualTo(401);
    assertThat(ipLogged(e1)).isEqualTo("127.0.0.1");
    String e2 = email();
    assertThat(login("127.0.0.1", "127.0.0.9", e2)).isEqualTo(401);
    assertThat(ipLogged(e2)).isEqualTo("127.0.0.1");
    String e3 = email();
    assertThat(login("127.0.0.2", "203.0.113.8", e3)).isEqualTo(401);
    assertThat(ipLogged(e3)).isEqualTo("203.0.113.8");
    String e4 = email();
    assertThat(login("127.0.0.2", null, e4)).isEqualTo(401);
    assertThat(ipLogged(e4)).isEqualTo("127.0.0.2");
  }

  @Test
  @DisplayName("AC-14-67 两个不同的真实 IP 经可信代理进来，按 IP 限次分开算：一个用满 20 次被拦，另一个照常；不可信来源带不同的 X-Forwarded-For 绕不开自己的计数")
  void 不同真实IP分开计数() throws Exception {
    for (int i = 0; i < 20; i++) assertThat(login("127.0.0.2", "198.51.100.1", email())).isEqualTo(401);
    assertThat(login("127.0.0.2", "198.51.100.1", email())).isEqualTo(429);
    assertThat(login("127.0.0.2", "198.51.100.2", email())).isEqualTo(401);
    for (int i = 0; i < 20; i++) assertThat(login("127.0.0.1", "192.0.2." + i, email())).isEqualTo(401);
    assertThat(login("127.0.0.1", "192.0.2.200", email())).isEqualTo(429);
  }

  @Test
  @DisplayName("取不到真实客户端 IP（看到的是网桥网关地址）：测试环境放行并告警，记下的就是这个地址")
  void 真实IP丢了_测试环境放行() throws Exception {
    String e = email();
    assertThat(login("127.0.0.2", "198.51.100.99", e)).isEqualTo(401);
    assertThat(ipLogged(e)).isEqualTo("198.51.100.99");
  }

  @Autowired
  org.springframework.transaction.PlatformTransactionManager txm;

  AdminAuthService service(boolean production) {
    MockEnvironment env = new MockEnvironment();
    if (!production) env.setActiveProfiles("test");
    return new AdminAuthService(repo, audit, mail, limiter, activity, cipher, clock, proxies, env, teams, txm);
  }

  void allowIp(String cidr) {
    jdbc.update("INSERT INTO admin_ip_allow (cidr, note, created_by, created_at) VALUES (?, '测试', 0, UTC_TIMESTAMP(3))", cidr);
  }

  @Test
  @DisplayName("生产：取不到真实客户端 IP 拒绝（503）、白名单为空拒绝；测试环境：白名单为空不限制（PR #8 运维安全 🔴1、🟡5）")
  void 生产的白名单边界() {
    AdminAuthService prod = service(true);
    AdminAuthService test = service(false);
    assertThatThrownBy(() -> prod.ipAllowed("198.51.100.99")).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("CLIENT_IP_UNKNOWN"));
    assertThat(prod.ipAllowed("203.0.113.8")).isFalse();
    assertThat(test.ipAllowed("203.0.113.8")).isTrue();
    allowIp("203.0.113.0/24");
    assertThat(prod.ipAllowed("203.0.113.8")).isTrue();
    assertThat(prod.ipAllowed("198.51.100.7")).isFalse();
  }

  @Test
  @DisplayName("白名单有一行写坏了：登录时只跳过那一行（别的行照常，超管不会被关在外面）；启动校验写明第几行、id、写的是什么")
  void 白名单坏行() {
    allowIp("203.0.113.0/24");
    allowIp("not-an-ip");
    allowIp("2001:db8::/129");
    allowIp("198.51.100.7 192.0.2.1");
    AdminAuthService test = service(false);
    assertThat(test.ipAllowed("203.0.113.8")).isTrue();
    assertThat(test.ipAllowed("192.0.2.1")).isFalse();
    List<String> p = IpAllowCheck.problems(repo.ipAllow());
    assertThat(p).hasSize(3);
    assertThat(p.get(0)).startsWith("第 2 行（id=").contains("\"not-an-ip\"");
    assertThat(p.get(1)).startsWith("第 3 行").contains("2001:db8::/129");
    assertThat(p.get(2)).startsWith("第 4 行");
    assertThatThrownBy(() -> new IpAllowCheck(repo).run(null)).hasMessageContaining("拒绝启动").hasMessageContaining("not-an-ip");
    jdbc.update("DELETE FROM admin_ip_allow");
  }
}
