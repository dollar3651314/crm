package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.kyc.KycSamples;
import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import app.crm.identity.internal.PortalSessions;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.web.PortalKycController;
import app.crm.notify.mail.MailOutboxSender;
import app.crm.sales.api.SalesRules;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 门户经<b>真的 Tomcat</b> 的用例（MockMvc 不走 Tomcat 的 multipart 解析、上传上限和线程池，测不出下面这几条）：
 * <ul>
 *   <li>第 3 轮 🔴F：大于 1 MB 的证件走临时文件，以前 {@code sniff(f.bytes())} 拿到 null，所有大于 1 MB 的都回 400；
 *       四种大小（小于 1 MB、大于 1 MB、刚好 10 MB、10 MB + 1 字节）各一条，都是真的 multipart；存下来的文件解开和原文一字不差，临时文件删干净。</li>
 *   <li>第 3 轮 🔴F 核对：KYC 并发闸满了立刻 503，不排队占 Tomcat 线程。</li>
 *   <li>PR #29 第 2 轮 🟡2：证件上传没登录不读请求体、立刻 401；同一客户第二个上传立刻 409；传得太慢（过了宽限期平均低于最低速度）、
 *       太久（超过总时长）都被断开（408），线程放出来。这一套把总时长、宽限期调短（6 秒、2 秒），规则本身见 UploadPaceTest。</li>
 *   <li>第 2 轮 🔴D：同一 IP 12 个并发错误登录、16 个并发错误验证码都不出 500，同时另一个正常请求不被拖慢（以前 REQUIRES_NEW 在持有外层连接时再借一个，
 *       Hikari 10 个连接被占满，全部卡 30 秒、3 个 500，别人的请求被拖到 27 秒）。</li>
 * </ul>
 * Tomcat 线程数、连接池大小和 compose 里一样（{@code SERVER_TOMCAT_THREADS_MAX=20}、Hikari 默认 10），排队的情形才和服务器上一样。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // 另一套 Spring 上下文：服务器命令令牌文件单独一个名字（OpsTokenFileIsolationTest）
    properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-portal-http", "server.tomcat.threads.max=20",
        "crm.kyc.upload.max-seconds=6", "crm.kyc.upload.grace-seconds=2"})
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class PortalHttpTest {
  static final String PASSWORD = "Portal-pass-9";
  static final int MB = 1024 * 1024;
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);
  private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @LocalServerPort
  int port;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  StringRedisTemplate redis;
  @Autowired
  MutableClock clock;
  @Autowired
  Customers customers;
  @Autowired
  Wallets wallets;
  @Autowired
  SalesRules sales;
  @Autowired
  PortalSessions sessions;
  @Autowired
  Kyc kyc;
  @Autowired
  PortalKycController kycController;
  @Autowired
  MailOutboxSender sender;
  @Autowired
  app.crm.kyc.web.KycUploadGuard uploadGuard;

  @BeforeEach
  void setUp() {
    // 真服务器上的请求和用例不在一个线程：时钟拨到"现在"附近的固定时刻，会话、验证码按它算
    clock.set(Instant.parse("2026-12-09T08:00:00Z"));
    redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
      c.serverCommands().flushDb();
      return null;
    });
  }

  long customer(String prefix) {
    var encoder = new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(10);
    String email = prefix + SEQ.incrementAndGet() + "@example.test";
    LocalDateTime at = LocalDateTime.parse("2026-01-01T00:00:00");
    long id = customers.create(new Customers.NewCustomer(email, email, encoder.encode(PASSWORD), "TH", null, null, null, "NATURAL", null, "127.0.0.1", at));
    customers.markEmailVerified(id, at);
    wallets.createBoth(id);
    sales.firstSegment(id, null, "TH", java.time.LocalDateTime.of(2026, 12, 1, 3, 0));
    return id;
  }

  String emailOf(long id) {
    return jdbc.queryForObject("SELECT email FROM customer WHERE id = ?", String.class, id);
  }

  long staff() {
    String email = "kyc.http.reviewer@example.test";
    List<Long> has = jdbc.query("SELECT id FROM staff WHERE email_lc = ?", (rs, i) -> rs.getLong(1), email);
    if (!has.isEmpty()) return has.get(0);
    Long role = jdbc.queryForObject("SELECT id FROM role WHERE code = 'cs'", Long.class);
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, created_at) VALUES (?,?,?,?, 'ACTIVE', ?)", email, email, "KYC 审核", role,
        java.sql.Timestamp.valueOf("2026-01-01 00:00:00"));
    return jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email);
  }

  URI uri(String path) {
    return URI.create("http://127.0.0.1:" + port + path);
  }

  /** 一个 JPEG 头 + 随机内容、正好 size 字节的"证件" */
  static byte[] jpeg(int size, long seed) {
    byte[] b = new byte[size];
    new java.util.Random(seed).nextBytes(b);
    b[0] = (byte) 0xFF;
    b[1] = (byte) 0xD8;
    b[2] = (byte) 0xFF;
    b[3] = (byte) 0xE0;
    return b;
  }

  /** 真的 multipart/form-data 请求体（字段 + 文件），和浏览器发的格式一样 */
  static HttpRequest.BodyPublisher multipart(String boundary, Map<String, String> fields, Map<String, byte[]> files) {
    List<byte[]> parts = new ArrayList<>();
    for (var e : fields.entrySet()) {
      parts.add(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + e.getKey() + "\"\r\n\r\n" + e.getValue() + "\r\n")
          .getBytes(StandardCharsets.UTF_8));
    }
    for (var e : files.entrySet()) {
      parts.add(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + e.getKey() + "\"; filename=\"" + e.getKey()
          + ".jpg\"\r\nContent-Type: image/jpeg\r\n\r\n").getBytes(StandardCharsets.UTF_8));
      parts.add(e.getValue());
      parts.add("\r\n".getBytes(StandardCharsets.UTF_8));
    }
    parts.add(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
    return HttpRequest.BodyPublishers.ofByteArrays(parts);
  }

  static final int SELFIE_BYTES = 2000;
  static final int ADDRESS_BYTES = 3000;

  HttpResponse<String> submitKyc(String token, byte[] front, byte[] back) throws Exception {
    Map<String, String> fields = new LinkedHashMap<>();
    fields.put("docType", "ID_CARD");
    fields.put("docNo", "11010119900101" + (1000 + SEQ.incrementAndGet() % 9000));
    fields.put("expiry", "2030-12-31");
    fields.put("birthDate", "1990-01-01");
    fields.put("country", "TH");
    fields.put("nationality", "TH");
    fields.put("fullName", KycSamples.NAME);
    fields.put("address", KycSamples.ADDRESS);
    fields.put("phone", KycSamples.PHONE);
    fields.put("terms", Kyc.AGREEMENTS.get("TERMS"));
    fields.put("risk", Kyc.AGREEMENTS.get("RISK"));
    Map<String, byte[]> files = new LinkedHashMap<>();
    files.put("front", front);
    files.put("back", back);
    // B2 起自拍、地址证明必传：两个小文件（大小固定，四种大小用例按这两个数核对落库大小）
    files.put("selfie", jpeg(SELFIE_BYTES, 31));
    files.put("addressProof", jpeg(ADDRESS_BYTES, 37));
    String boundary = "----crm" + UUID.randomUUID();
    HttpRequest req = HttpRequest.newBuilder(uri("/api/portal/kyc")).timeout(Duration.ofSeconds(60))
        .header("Content-Type", "multipart/form-data; boundary=" + boundary).header("Cookie", PortalSessions.COOKIE + "=" + token)
        .POST(multipart(boundary, fields, files)).build();
    return HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  static long tempUploads() throws Exception {
    try (Stream<Path> s = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
      return s.filter(p -> p.getFileName().toString().startsWith("kyc-upload-")).count();
    }
  }

  /** 存下来的证件文件解开，按种类（ID_FRONT / ID_BACK）给出原文 */
  Map<String, byte[]> stored(long customerId) {
    long app = jdbc.queryForObject("SELECT id FROM kyc_application WHERE customer_id = ? ORDER BY id DESC LIMIT 1", Long.class, customerId);
    Map<String, byte[]> out = new LinkedHashMap<>();
    for (Map<String, Object> d : jdbc.queryForList("SELECT id, kind, bytes FROM kyc_doc WHERE application_id = ? ORDER BY id", app)) {
      out.put((String) d.get("kind"), kyc.openDoc(app, ((Number) d.get("id")).longValue(), staff(), "KYC 审核", "127.0.0.1"));
    }
    return out;
  }

  @Test
  @DisplayName("AC-02-04 第 3 轮 🔴F 真 multipart：小于 1 MB、大于 1 MB、刚好 10 MB 都 200 且解开一字不差；10 MB + 1 字节被拒、不留单；临时文件都删掉")
  void 四种大小() throws Exception {
    long before = tempUploads();
    int[][] ok = {{512 * 1024, 300 * 1024}, {3 * MB, MB + 1}, {10 * MB, 10 * MB}};
    for (int[] sizes : ok) {
      long id = customer("size");
      byte[] front = jpeg(sizes[0], id);
      byte[] back = jpeg(sizes[1], id + 1);
      HttpResponse<String> r = submitKyc(sessions.issue(id, "127.0.0.1"), front, back);
      assertThat(r.statusCode()).as("正面 %d 字节、反面 %d 字节：%s", sizes[0], sizes[1], r.body()).isEqualTo(200);
      assertThat(r.body()).contains("SUBMITTED");
      Map<String, byte[]> got = stored(id);
      assertThat(got.get("ID_FRONT")).as("正面解开和原文一样").isEqualTo(front);
      assertThat(got.get("ID_BACK")).as("反面解开和原文一样").isEqualTo(back);
      assertThat(jdbc.queryForList("SELECT bytes FROM kyc_doc d JOIN kyc_application a ON a.id = d.application_id WHERE a.customer_id = ? ORDER BY d.id",
          Long.class, id)).containsExactly((long) sizes[0], (long) sizes[1], (long) SELFIE_BYTES, (long) ADDRESS_BYTES);
    }
    long id = customer("size");
    HttpResponse<String> r = submitKyc(sessions.issue(id, "127.0.0.1"), jpeg(10 * MB + 1, 1), jpeg(1000, 2));
    assertThat(r.statusCode()).as(r.body()).isEqualTo(413);
    assertThat(r.body()).contains("\"code\":\"DOC_TOO_LARGE\"");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Long.class, id)).as("被拒的不留单").isZero();
    assertThat(tempUploads()).as("控制器建的临时文件提交完都删掉").isEqualTo(before);
  }

  @Test
  @DisplayName("第 3 轮 🔴F 核对：KYC 并发闸满了立刻回 503 BUSY（不排队、不占 Tomcat 线程），闸放开后照常提交")
  void 闸满立刻503() throws Exception {
    var gate = kycController.inFlightForTests();
    int permits = gate.drainPermits();
    try {
      long id = customer("busy");
      long t0 = System.nanoTime();
      HttpResponse<String> r = submitKyc(sessions.issue(id, "127.0.0.1"), jpeg(2 * MB, 3), jpeg(1000, 4));
      long ms = (System.nanoTime() - t0) / 1_000_000;
      assertThat(r.statusCode()).as(r.body()).isEqualTo(503);
      assertThat(r.body()).contains("\"code\":\"BUSY\"");
      assertThat(ms).as("不排队：以前等 30 秒").isLessThan(5_000);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Long.class, id)).isZero();
    } finally {
      gate.release(permits);
    }
    long id = customer("busy");
    assertThat(submitKyc(sessions.issue(id, "127.0.0.1"), jpeg(1000, 5), jpeg(1000, 6)).statusCode()).isEqualTo(200);
  }

  HttpResponse<String> postJson(String path, String json) throws Exception {
    HttpRequest req = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(60)).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(json)).build();
    return HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  /** n 个请求同时放出去（闸门），等全部回来 */
  List<HttpResponse<String>> together(int n, java.util.concurrent.Callable<HttpResponse<String>> call, Runnable whileWaiting) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(n);
    try {
      CountDownLatch go = new CountDownLatch(1);
      List<Future<HttpResponse<String>>> fs = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        fs.add(pool.submit(() -> {
          go.await();
          return call.call();
        }));
      }
      go.countDown();
      whileWaiting.run();
      List<HttpResponse<String>> out = new ArrayList<>();
      for (var f : fs) out.add(f.get(90, java.util.concurrent.TimeUnit.SECONDS));
      return out;
    } finally {
      pool.shutdownNow();
    }
  }

  /** 另一个客户的正常登录要多久（毫秒）；并发错误登录期间测 */
  long normalLoginMillis(String email) {
    try {
      long t0 = System.nanoTime();
      HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri("/api/portal/auth/login")).timeout(Duration.ofSeconds(60))
          .header("Content-Type", "application/json").header("X-Probe", "normal")
          .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}")).build(),
          HttpResponse.BodyHandlers.ofString());
      assertThat(r.statusCode()).as("正常登录：" + r.body()).isEqualTo(200);
      return (System.nanoTime() - t0) / 1_000_000;
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  HttpResponse<String> loginAs(String email, String password, String userAgent) throws Exception {
    HttpRequest req = HttpRequest.newBuilder(uri("/api/portal/auth/login")).timeout(Duration.ofSeconds(60)).header("Content-Type", "application/json")
        .header("User-Agent", userAgent).POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}")).build();
    return HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  /** crm-batch-b#1（遗留客户与门户 3）：门户登录按 User-Agent 记设备（成功、失败都记），只存"浏览器 / 系统"、不存原文。借用上面用例造的客户（本类造的客户不许再多，LeftoverRowsGuard） */
  void 登录记设备(long c) throws Exception {
    String email = emailOf(c);
    String chrome = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    String iphone = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Mobile/15E148 Safari/604.1";
    assertThat(loginAs(email, "wrong-pass-1", iphone).statusCode()).isEqualTo(401);
    assertThat(loginAs(email, PASSWORD, chrome).statusCode()).isEqualTo(200);
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT ok, device FROM customer_login_log WHERE customer_id = ? ORDER BY id DESC LIMIT 2", c);
    assertThat(rows).extracting(r -> r.get("device")).containsExactly("Chrome / Windows", "Safari / iPhone");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_login_log WHERE customer_id = ? AND device LIKE '%Mozilla%'", Long.class, c)).as("不存原文").isZero();

    // #343 审查 crm-review#70 🟢1："邮箱不存在"（NO_ACCOUNT）也记设备；这一行没有客户，按输入的邮箱找，用完删掉（不留残留行）
    String nobody = "no-such-" + System.nanoTime() + "@example.test";
    assertThat(loginAs(nobody, "wrong-pass-1", chrome).statusCode()).isEqualTo(401);
    try {
      assertThat(jdbc.queryForList("SELECT CONCAT(reason, '|', device) FROM customer_login_log WHERE email_lc = ? AND customer_id IS NULL", String.class, nobody))
          .containsExactly("NO_ACCOUNT|Chrome / Windows");
    } finally {
      jdbc.update("DELETE FROM customer_login_log WHERE email_lc = ? AND customer_id IS NULL", nobody);
    }
  }

  /** #343 审查 crm-review#70 🟢1：锁住期间的登录（LOCKED）也记设备 */
  void 锁住也记设备(long locked) throws Exception {
    String iphone = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Mobile/15E148 Safari/604.1";
    assertThat(loginAs(emailOf(locked), PASSWORD, iphone).statusCode()).as("锁住了，密码对也 401").isEqualTo(401);
    assertThat(jdbc.queryForObject("SELECT CONCAT(reason, '|', device) FROM customer_login_log WHERE customer_id = ? ORDER BY id DESC LIMIT 1", String.class, locked))
        .isEqualTo("LOCKED|Safari / iPhone");
  }

  @Test
  @DisplayName("AC-01-60 第 2 轮 🔴D：同一 IP 12 个并发错误登录全部 401、没有 500，失败次数照常累计；同时另一个客户的正常登录不被拖慢（< 3 秒）")
  void 十二个并发错误登录() throws Exception {
    long victim = customer("conc");
    String email = emailOf(victim);
    long other = customer("normal");
    String body = "{\"email\":\"" + email + "\",\"password\":\"wrong-pass-1\"}";
    long[] normal = new long[1];
    List<HttpResponse<String>> rs = together(12, () -> postJson("/api/portal/auth/login", body), () -> normal[0] = normalLoginMillis(emailOf(other)));
    assertThat(rs).extracting(HttpResponse::statusCode).as(rs.stream().map(HttpResponse::body).toList().toString()).containsOnly(401);
    assertThat(normal[0]).as("别人的正常登录不被拖慢（以前 27 秒）").isLessThan(3_000);
    // 12 次失败都落了库：5 次锁一次、计数清零，后面锁住期间的照常记（LOCKED），登录日志 12 行
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_login_log WHERE customer_id = ? AND ok = 0", Long.class, victim)).isEqualTo(12);
    assertThat(jdbc.queryForObject("SELECT locked_until IS NOT NULL FROM customer WHERE id = ?", Boolean.class, victim)).as("错 5 次锁上了").isTrue();
    // crm-batch-b#1：没带浏览器的 UA（Java 客户端）记 "Other / Other"；带了的认出浏览器和系统
    assertThat(jdbc.queryForList("SELECT DISTINCT device FROM customer_login_log WHERE customer_id = ?", String.class, victim)).containsExactly("Other / Other");
    登录记设备(other);
    锁住也记设备(victim);
  }

  @Test
  @DisplayName("PR #23 联合审查 🟡1：12 个人同时用正确的验证码注册，全部 200、没有 500，12 个客户号各不相同；同时另一个客户的正常登录不被拖慢（< 3 秒）")
  void 十二个并发成功注册() throws Exception {
    long other = customer("normal");
    // 12 个邮箱各一条有效的注册验证码（直接写库：同一 IP 每分钟只能发 10 封，发码不是这条用例要测的）
    String code = "246810";
    String hash = app.crm.common.crypto.DocCrypto.sha256(code.getBytes(StandardCharsets.UTF_8));
    List<String> emails = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      String email = "regc" + SEQ.incrementAndGet() + "@example.test";
      emails.add(email);
      jdbc.update("INSERT INTO customer_email_code (email_lc, purpose, code_hash, sent_at, expires_at, ip) VALUES (?, 'REGISTER', ?, ?, ?, '127.0.0.1')", email,
          hash, java.sql.Timestamp.valueOf("2026-12-09 08:00:00"), java.sql.Timestamp.valueOf("2026-12-09 08:05:00"));
    }
    java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
    long[] normal = new long[1];
    long t0 = System.nanoTime();
    List<HttpResponse<String>> rs = together(12, () -> postJson("/api/portal/auth/register", "{\"email\":\"" + emails.get(next.getAndIncrement())
        + "\",\"code\":\"" + code + "\",\"password\":\"" + PASSWORD + "\",\"country\":\"TH\",\"terms\":true,\"risk\":true}"),
        () -> normal[0] = normalLoginMillis(emailOf(other)));
    long ms = (System.nanoTime() - t0) / 1_000_000;
    // 以前（取号 REQUIRES_NEW + BCrypt 都在注册事务里）：一个请求占两个连接，Hikari 10 个连接被占满，等 30 秒后回 500
    assertThat(rs).extracting(HttpResponse::statusCode).as(rs.stream().map(HttpResponse::body).toList().toString()).containsOnly(200);
    assertThat(ms).as("不排队等连接（以前卡 30 秒）").isLessThan(20_000);
    assertThat(normal[0]).as("别人的正常登录不被拖慢").isLessThan(3_000);
    List<String> nos = new ArrayList<>();
    for (String e : emails) nos.add(jdbc.queryForObject("SELECT customer_no FROM customer WHERE email_lc = ?", String.class, e));
    assertThat(nos).as("12 个客户都建好了、客户号不重复").hasSize(12).doesNotHaveDuplicates();
  }

  @Test
  @DisplayName("AC-01-56 第 2 轮 🔴D：16 个并发错误验证码全部 400、没有 500，错误次数停在 5（作废），同时正常请求不被拖慢")
  void 十六个并发错误验证码() throws Exception {
    long other = customer("normal");
    String email = "code" + SEQ.incrementAndGet() + "@example.test";
    assertThat(postJson("/api/portal/auth/code", "{\"email\":\"" + email + "\",\"purpose\":\"register\"}").statusCode()).isEqualTo(200);
    String reg = "{\"email\":\"" + email + "\",\"code\":\"%s\",\"password\":\"" + PASSWORD + "\",\"country\":\"TH\",\"terms\":true,\"risk\":true}";
    String hash = jdbc.queryForObject("SELECT code_hash FROM customer_email_code WHERE email_lc = ? ORDER BY id DESC LIMIT 1", String.class, email);
    String wrong = app.crm.common.crypto.DocCrypto.sha256("000000".getBytes(StandardCharsets.UTF_8)).equals(hash) ? "111111" : "000000";
    long[] normal = new long[1];
    List<HttpResponse<String>> rs = together(16, () -> postJson("/api/portal/auth/register", String.format(reg, wrong)),
        () -> normal[0] = normalLoginMillis(emailOf(other)));
    assertThat(rs).extracting(HttpResponse::statusCode).as(rs.stream().map(HttpResponse::body).toList().toString()).containsOnly(400);
    assertThat(normal[0]).as("别人的正常登录不被拖慢").isLessThan(3_000);
    assertThat(jdbc.queryForObject("SELECT tries FROM customer_email_code WHERE email_lc = ? ORDER BY id DESC LIMIT 1", Integer.class, email)).isEqualTo(5);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Long.class, email)).isZero();
  }


  /** 直接开 TCP 连接发上传：请求头声明 declared 字节，先发 first 字节，之后由调用方慢慢发或者不发 */
  java.net.Socket rawUpload(String token, int declared, int first) throws Exception {
    java.net.Socket so = new java.net.Socket("127.0.0.1", port);
    so.setSoTimeout(15_000);
    String head = "POST /api/portal/kyc HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: multipart/form-data; boundary=----crmslow\r\nContent-Length: " + declared
        + "\r\n" + (token == null ? "" : "Cookie: " + PortalSessions.COOKIE + "=" + token + "\r\n") + "\r\n";
    so.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
    so.getOutputStream().write(("------crmslow\r\nContent-Disposition: form-data; name=\"front\"; filename=\"a.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n")
        .getBytes(StandardCharsets.US_ASCII));
    so.getOutputStream().write(new byte[first]);
    so.getOutputStream().flush();
    return so;
  }

  /** 读回应（读到连接关为止；服务器关连接时请求体没收完会回 RST，算关了）；连接一直不关会在 15 秒后超时、用例失败 */
  static String readAll(java.net.Socket so) throws Exception {
    java.io.ByteArrayOutputStream got = new java.io.ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    try {
      for (int n; (n = so.getInputStream().read(buf)) >= 0;) got.write(buf, 0, n);
    } catch (java.net.SocketTimeoutException e) {
      throw new AssertionError("连接没关：" + got.toString(StandardCharsets.UTF_8), e);
    } catch (java.net.SocketException e) {
      // Connection reset：已经关了
    }
    return got.toString(StandardCharsets.UTF_8);
  }

  @Test
  @DisplayName("PR #29 第 2 轮 🟡2：/api/portal/auth/session 登录了 204、没登录 401、令牌不对 401，都没有响应体（Web 的 Nginx 上传前用它查登录）")
  void 会话查询() throws Exception {
    long id = customer("sess");
    String token = sessions.issue(id, "127.0.0.1");
    HttpResponse<String> in = HTTP.send(HttpRequest.newBuilder(uri("/api/portal/auth/session")).header("Cookie", PortalSessions.COOKIE + "=" + token).GET().build(),
        HttpResponse.BodyHandlers.ofString());
    assertThat(in.statusCode()).isEqualTo(204);
    HttpResponse<String> none = HTTP.send(HttpRequest.newBuilder(uri("/api/portal/auth/session")).GET().build(), HttpResponse.BodyHandlers.ofString());
    assertThat(none.statusCode()).isEqualTo(401);
    assertThat(none.body()).isEmpty();
    HttpResponse<String> bad = HTTP.send(HttpRequest.newBuilder(uri("/api/portal/auth/session")).header("Cookie", PortalSessions.COOKIE + "=nope").GET().build(),
        HttpResponse.BodyHandlers.ofString());
    assertThat(bad.statusCode()).isEqualTo(401);
    // PR #29 第 3 轮：401 的码放在 X-Crm-Code 头，Nginx 照抄进它回的 JSON
    assertThat(none.headers().firstValue("X-Crm-Code")).hasValue("NOT_SIGNED_IN");
    assertThat(bad.headers().firstValue("X-Crm-Code")).hasValue("NOT_SIGNED_IN");
    assertThat(in.headers().firstValue("X-Crm-Code")).isEmpty();
  }

  @Test
  @DisplayName("PR #29 第 2 轮 🟡2：没登录的证件上传不等请求体，立刻 401 并关连接（以前 Tomcat 先把 multipart 读完才轮到登录检查）")
  void 没登录立刻401() throws Exception {
    long t0 = System.nanoTime();
    try (java.net.Socket so = rawUpload(null, 20 * MB, 1024)) {
      String r = readAll(so);
      long ms = (System.nanoTime() - t0) / 1_000_000;
      assertThat(r).startsWith("HTTP/1.1 401").contains("\"code\":\"NOT_SIGNED_IN\"").contains("\"traceId\":\"");
      assertThat(ms).as("没等剩下的 20 MB").isLessThan(3_000);
    }
  }

  @Test
  @DisplayName("PR #29 第 2 轮 🟡2：同一个客户第二个上传立刻 409 UPLOAD_IN_PROGRESS；第一个结束后照常能传")
  void 同一客户只能传一个() throws Exception {
    long id = customer("one");
    String token = sessions.issue(id, "127.0.0.1");
    try (java.net.Socket first = rawUpload(token, 5 * MB, 64 * 1024)) {
      // 等第一个进了关（服务器收到请求头、开始读请求体）
      long deadline = System.nanoTime() + 5_000_000_000L;
      while (!uploadGuard.uploadingForTests(id) && System.nanoTime() < deadline) Thread.onSpinWait();
      assertThat(uploadGuard.uploadingForTests(id)).as("第一个已经在传").isTrue();
      HttpResponse<String> second = submitKyc(token, jpeg(1000, 7), jpeg(1000, 8));
      assertThat(second.statusCode()).as(second.body()).isEqualTo(409);
      assertThat(second.body()).contains("\"code\":\"UPLOAD_IN_PROGRESS\"");
    }
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (uploadGuard.uploadingForTests(id) && System.nanoTime() < deadline) Thread.sleep(50);
    assertThat(submitKyc(token, jpeg(1000, 9), jpeg(1000, 10)).statusCode()).as("第一个断了以后能再传").isEqualTo(200);
  }

  @Test
  @DisplayName("PR #29 第 2 轮 🟡2：过了宽限期平均速度太低（每 0.5 秒 100 字节）被断开，回 408、连接关掉，不再占线程")
  void 太慢被断() throws Exception {
    long id = customer("slow");
    long t0 = System.nanoTime();
    String r;
    try (java.net.Socket so = rawUpload(sessions.issue(id, "127.0.0.1"), 5 * MB, 100)) {
      r = drip(so, 100, 500, 20_000);
    }
    long ms = (System.nanoTime() - t0) / 1_000_000;
    assertThat(r).as(r).startsWith("HTTP/1.1 408");
    assertThat(ms).as("宽限期 2 秒后就断，不等到总时长 6 秒").isBetween(1_900L, 5_000L);
    assertThat(uploadGuard.uploadingForTests(id)).as("同一客户的上传名额放出来了").isFalse();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Long.class, id)).isZero();
  }

  @Test
  @DisplayName("PR #29 第 2 轮 🟡2：速度够（每 0.25 秒 8 KB ≈ 32 KB/s）但超过总时长也被断开，回 408")
  void 太久被断() throws Exception {
    long id = customer("long");
    long t0 = System.nanoTime();
    String r;
    try (java.net.Socket so = rawUpload(sessions.issue(id, "127.0.0.1"), 20 * MB, 8 * 1024)) {
      r = drip(so, 8 * 1024, 250, 30_000);
    }
    long ms = (System.nanoTime() - t0) / 1_000_000;
    assertThat(r).as(r).startsWith("HTTP/1.1 408");
    assertThat(ms).as("总时长 6 秒").isBetween(5_900L, 9_000L);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Long.class, id)).isZero();
  }

  /** 每 everyMs 毫秒发 chunk 字节，直到服务器回应并关连接（返回回应），或者过了 limitMs（返回已读到的） */
  static String drip(java.net.Socket so, int chunk, long everyMs, long limitMs) throws Exception {
    long end = System.nanoTime() + limitMs * 1_000_000L;
    so.setSoTimeout((int) everyMs);
    java.io.ByteArrayOutputStream got = new java.io.ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    while (System.nanoTime() < end) {
      try {
        int n = so.getInputStream().read(buf);
        if (n < 0) break;
        got.write(buf, 0, n);
        continue;
      } catch (java.net.SocketTimeoutException e) {
        // 还没回应：接着发
      }
      try {
        so.getOutputStream().write(new byte[chunk]);
        so.getOutputStream().flush();
      } catch (java.io.IOException e) {
        // 服务器已经关了写的方向：把剩下的回应读完
        so.setSoTimeout(5_000);
        try {
          for (int n; (n = so.getInputStream().read(buf)) >= 0;) got.write(buf, 0, n);
        } catch (java.io.IOException ignored) {
          // 连接被重置：回应可能已经在 got 里
        }
        break;
      }
    }
    return got.toString(StandardCharsets.UTF_8);
  }
}
