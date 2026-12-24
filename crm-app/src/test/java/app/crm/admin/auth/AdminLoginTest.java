package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** 后台登录（说明书 R-14-07；技术方案 8.1、11.7）：IP 白名单 → 密码 → 2FA、锁定、按 IP 限次、12 小时、空闲 30 分钟。 */
class AdminLoginTest extends AdminTestSupport {

  @Test
  @DisplayName("主路径：白名单内、密码对、2FA 对 → 登录成功，会话 Cookie HttpOnly、SameSite=Lax、不回给页面；我是谁；退出后会话失效")
  void 登录主路径() throws Exception {
    allowIp("203.0.113.0/24");
    Staff f9 = staff("fn", "F9");
    JsonNode st = passwordStep(f9, OFFICE_IP);
    assertThat(st.get("next").asString()).isEqualTo("TOTP");
    var r = postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", st.get("ticket").asString(), "code", code(f9)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("F9")).andReturn();
    String setCookie = r.getResponse().getHeader("Set-Cookie");
    assertThat(setCookie).contains("crm_admin=").contains("HttpOnly").contains("SameSite=Lax").contains("Path=/api/");
    assertThat(r.getResponse().getContentAsString()).doesNotContain(r.getResponse().getCookie("crm_admin").getValue());
    Cookie c = new Cookie("crm_admin", r.getResponse().getCookie("crm_admin").getValue());
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isOk()).andExpect(jsonPath("$.staffId").value(f9.id())).andExpect(jsonPath("$.superAdmin").value(false));
    assertThat(loginResults(f9)).containsExactly("SUCCESS");
    // 库里只有令牌的 SHA-256
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM admin_session WHERE token_hash = ?", Integer.class, Tokens.sha256(c.getValue()))).isEqualTo(1);
    postJson("/api/admin/auth/logout", OFFICE_IP, Map.of(), c).andExpect(status().isOk());
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SESSION_REVOKED"));
  }

  @Test
  @DisplayName("B8-5（07 页第 4 节第 3 条）2FA 绕不过去：只过密码这一步不发会话 Cookie；把登录凭据当会话 Cookie 用 401；2FA 码错不发 Cookie、不多出会话；凭据换不了别人的会话")
  void 绕过2FA() throws Exception {
    // #145 残留行检查：本用例（B8-5 新加）造的客户、员工、资金单用例结束删掉，不进存量名单
    app.crm.arch.LeftoverRowsGuard.Marks rowMarks = app.crm.arch.TestRows.mark();
    try {
      allowIp("203.0.113.0/24");
      Staff f9 = staff("fn", "F9");
      Staff other = staff("fn", "F8");
      var pw = postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", f9.email(), "password", PASSWORD)).andExpect(status().isOk()).andReturn();
      assertThat(pw.getResponse().getCookie(AdminInterceptor.COOKIE)).as("密码这一步不发会话").isNull();
      String ticket = body(pw).get("ticket").asString();
      getAs("/api/admin/me", OFFICE_IP, new Cookie(AdminInterceptor.COOKIE, ticket)).andExpect(status().isUnauthorized());
      var bad = postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", ticket, "code", wrongCode(f9.secret()))).andReturn();
      assertThat(bad.getResponse().getStatus()).as("2FA 码错").isNotEqualTo(200);
      assertThat(bad.getResponse().getCookie(AdminInterceptor.COOKIE)).isNull();
      // 拿 F9 的凭据配 F8 的 2FA 码：凭据是谁的就只认谁的码
      var cross = postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", ticket, "code", code(other))).andReturn();
      assertThat(cross.getResponse().getCookie(AdminInterceptor.COOKIE)).isNull();
      assertThat(liveSessions(f9.id()) + liveSessions(other.id())).as("没多出会话").isZero();
  
    } finally {
      app.crm.arch.TestRows.deleteSince(rowMarks);
    }
  }

  @Test
  @DisplayName("没登录、乱填 Cookie 调后台接口 → 401 请重新登录")
  void 没登录() throws Exception {
    getAs("/api/admin/me", OFFICE_IP).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.message").value("请重新登录"));
    getAs("/api/admin/me", OFFICE_IP, new Cookie("crm_admin", "abc")).andExpect(status().isUnauthorized());
  }

  @Test
  @DisplayName("AC-14-03 白名单外的 IP 登录（密码、2FA 都对）→ 拒绝，login_log 记白名单外和 IP；伪造 X-Forwarded-For 不起作用；已登录的会话换到白名单外也用不了")
  void AC_14_03_白名单外() throws Exception {
    allowIp("203.0.113.0/24");
    Staff f9 = staff("fn", "F9");
    var out = "198.51.100.7";
    var a = postJson("/api/admin/auth/login", out, Map.of("email", f9.email(), "password", PASSWORD)).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("IP_DENIED")).andExpect(jsonPath("$.ip").value(out));
    assertThat(body(a).get("message").asString()).contains("198.51.100.7").contains("不在白名单");
    assertThat(jdbc.queryForList("SELECT CONCAT(result, ' ', ip) FROM login_log WHERE staff_id = ?", String.class, f9.id()))
        .containsExactly("IP_DENIED 198.51.100.7");
    // 伪造 XFF：业务代码只认 remoteAddr（Nginx 覆盖写入，Tomcat 只采信内网代理）
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/admin/auth/login").with(rq -> {
      rq.setRemoteAddr(out);
      return rq;
    }).header("X-Forwarded-For", OFFICE_IP).contentType("application/json")
        .content(JSON.writeValueAsString(Map.of("email", f9.email(), "password", PASSWORD)))).andExpect(status().isForbidden());
    // 审计另记一条登录失败（SJ-5）
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_id = ? AND action = '登录失败'", Integer.class, String.valueOf(f9.id())))
        .isEqualTo(2);
    Cookie c = login(f9, OFFICE_IP);
    // 后台任意页面的门禁（/api/admin/me）同样带 ip，前端照"IP 被拒"显示（PR #8 产品 🔴1）
    getAs("/api/admin/me", out, c).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("IP_DENIED")).andExpect(jsonPath("$.ip").value(out));
    // 白名单为空：测试环境放行（记警告）；生产拒绝（ClientIpTrustTest）
    jdbc.update("DELETE FROM admin_ip_allow");
    getAs("/api/admin/me", out, c).andExpect(status().isOk());
  }

  @Test
  @DisplayName("AC-14-59 连续输错密码 5 次锁 15 分钟：锁定期间输对也进不去、提示剩余时间；15 分钟后能进；login_log 5 次密码错、1 次已锁定")
  void AC_14_59_密码错5次锁定() throws Exception {
    Staff f9 = staff("fn", "F9");
    for (int i = 1; i <= 5; i++) {
      var a = postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", f9.email(), "password", "wrong-" + i));
      if (i < 5) a.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("BAD_CREDENTIALS"));
      else a.andExpect(status().isLocked()).andExpect(jsonPath("$.minutes").value(15));
    }
    clock.advance(Duration.ofMinutes(5));
    postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", f9.email(), "password", PASSWORD)).andExpect(status().isLocked())
        .andExpect(jsonPath("$.code").value("LOCKED")).andExpect(jsonPath("$.minutes").value(10))
        .andExpect(jsonPath("$.message").value("失败次数过多，账号已锁定，请 10 分钟后再试"));
    clock.advance(Duration.ofMinutes(10));
    login(f9, OFFICE_IP);
    assertThat(loginResults(f9)).containsExactly("BAD_PASSWORD", "BAD_PASSWORD", "BAD_PASSWORD", "BAD_PASSWORD", "BAD_PASSWORD", "LOCKED", "SUCCESS");
  }

  @Test
  @DisplayName("AC-14-61 2FA 错和密码错计入同一个计数、换 IP 接着算：2FA 错 3 次 + 换白名单内另一个 IP 密码错 2 次 → 锁定，对的也进不去")
  void AC_14_61_2FA错也计入() throws Exception {
    allowIp("203.0.113.0/24");
    Staff f9 = staff("fn", "F9");
    for (int i = 0; i < 3; i++) {
      JsonNode st = passwordStep(f9, OFFICE_IP);
      postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", st.get("ticket").asString(), "code", wrongCode(f9.secret())))
          .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("BAD_TOTP"));
    }
    String ip2 = "203.0.113.99";
    postJson("/api/admin/auth/login", ip2, Map.of("email", f9.email(), "password", "nope")).andExpect(status().isUnauthorized());
    postJson("/api/admin/auth/login", ip2, Map.of("email", f9.email(), "password", "nope")).andExpect(status().isLocked());
    postJson("/api/admin/auth/login", ip2, Map.of("email", f9.email(), "password", PASSWORD)).andExpect(status().isLocked())
        .andExpect(jsonPath("$.message").value("失败次数过多，账号已锁定，请 15 分钟后再试"));
    assertThat(loginResults(f9)).containsExactly("BAD_TOTP", "BAD_TOTP", "BAD_TOTP", "BAD_PASSWORD", "BAD_PASSWORD", "LOCKED");
  }

  @Test
  @DisplayName("2FA 同一个时间步的码只能用一次（防重放）；前后各 1 档能用；凭据用过一次就作废")
  void 动态码只能用一次() throws Exception {
    Staff f9 = staff("fn", "F9");
    String c1 = code(f9);
    JsonNode st = passwordStep(f9, OFFICE_IP);
    postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", st.get("ticket").asString(), "code", c1)).andExpect(status().isOk());
    postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", st.get("ticket").asString(), "code", c1)).andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("TICKET_INVALID"));
    assertThat(liveSessions(f9.id())).as("被拒不多出会话").isEqualTo(1);
    JsonNode st2 = passwordStep(f9, OFFICE_IP);
    postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", st2.get("ticket").asString(), "code", c1)).andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("BAD_TOTP"));
    assertThat(liveSessions(f9.id())).as("被拒不多出会话").isEqualTo(1);
    // 下一档的码（时钟慢了 30 秒的情况）能用
    JsonNode st3 = passwordStep(f9, OFFICE_IP);
    String next = Totp.codeAt(f9.secret(), Totp.step(clock.instant()) + 1);
    postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", st3.get("ticket").asString(), "code", next)).andExpect(status().isOk());
  }

  @Test
  @DisplayName("登录凭据 10 分钟过期：过期后输 2FA → 请重新输入密码")
  void 凭据过期() throws Exception {
    Staff f9 = staff("fn", "F9");
    JsonNode st = passwordStep(f9, OFFICE_IP);
    clock.advance(Duration.ofMinutes(10));
    postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", st.get("ticket").asString(), "code", code(f9))).andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("TICKET_INVALID"));
    assertThat(liveSessions(f9.id())).as("过期凭据不建会话").isZero();
    assertThat(jdbc.queryForObject("SELECT last_login_at IS NULL FROM staff WHERE id = ?", Boolean.class, f9.id())).isTrue();
  }

  @Test
  @DisplayName("没激活（已邀请）、已禁用的员工：密码对也不让登录；邮箱不存在和密码错提示一样")
  void 未激活和禁用() throws Exception {
    Staff inv = staff("fn", "Inv", "INVITED");
    Staff dis = staff("fn", "Dis", "DISABLED");
    postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", inv.email(), "password", PASSWORD)).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.message").value("还没激活：请先打开邀请邮件设置密码并绑 2FA"));
    postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", dis.email(), "password", PASSWORD)).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.message").value("这个账号已被禁用，不能登录"));
    var a = body(postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", "nobody@example.test", "password", PASSWORD)).andExpect(status().isUnauthorized()));
    var b = body(postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", inv.email(), "password", "bad")).andExpect(status().isUnauthorized()));
    assertThat(a.get("message")).isEqualTo(b.get("message"));
  }

  @Test
  @DisplayName("AC-14-62 登录满 12 小时：一直在用（每 5 分钟点一次）19:59 照常，20:00:01 要重新登录（空闲没到 30 分钟也要）")
  void AC_14_62_满12小时() throws Exception {
    Staff f9 = staff("fn", "F9");
    Cookie c = login(f9, OFFICE_IP); // 08:00
    while (clock.instant().isBefore(T0.plus(Duration.ofHours(11)).plus(Duration.ofMinutes(55)))) {
      clock.advance(Duration.ofMinutes(5));
      getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isOk());
    }
    clock.set(T0.plus(Duration.ofHours(11)).plus(Duration.ofMinutes(59)));
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isOk());
    clock.set(T0.plus(Duration.ofHours(12)).plusSeconds(1));
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SESSION_EXPIRED"));
  }

  @Test
  @DisplayName("AC-14-56 空闲：最后一次请求后 29 分 59 秒照常，满 30 分钟要重新登录（按 Redis 里的最后活动时刻，不按库里的过期时间）")
  void AC_14_56_空闲30分钟() throws Exception {
    Staff f9 = staff("fn", "F9");
    Cookie c = login(f9, OFFICE_IP);
    clock.advance(Duration.ofMinutes(29).plusSeconds(59));
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isOk());
    clock.advance(Duration.ofMinutes(29).plusSeconds(59));
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isOk());
    clock.advance(Duration.ofMinutes(30));
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SESSION_IDLE"));
    // 空闲作废后不能"复活"
    clock.advance(Duration.ofSeconds(1));
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isUnauthorized());
  }

  @Test
  @DisplayName("空闲兜底：Redis 里的最后活动时刻丢了，按库里的 last_active_at 判（最多提前 59 秒）")
  void 空闲兜底() throws Exception {
    Staff f9 = staff("fn", "F9");
    Cookie c = login(f9, OFFICE_IP);
    clock.advance(Duration.ofMinutes(20));
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isOk()); // 库里落到 08:20
    redis.delete("adm:act:" + Tokens.sha256(c.getValue()));
    clock.advance(Duration.ofMinutes(29));
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isOk());
    redis.delete("adm:act:" + Tokens.sha256(c.getValue()));
    clock.advance(Duration.ofMinutes(30));
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isUnauthorized());
  }

  @Test
  @DisplayName("AC-14-67 同一 IP 每整分钟最多试 20 次：10:00:00～10:00:40 别的账号错 20 次，10:00:45 F9 对的也被拦（1 分钟后再试、带 Retry-After），F9 的错误次数不加；10:01:00 能登录")
  void AC_14_67_按IP限次() throws Exception {
    clock.set(java.time.Instant.parse("2026-12-09T08:00:00Z"));
    Staff f9 = staff("fn", "F9");
    Staff other = staff("cs", "K1");
    for (int i = 0; i < 20; i++) {
      clock.set(java.time.Instant.parse("2026-12-09T08:00:00Z").plusSeconds(i * 2));
      // 别的账号：K1 错 4 次（不到锁定），其余是不存在的邮箱
      postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", i < 4 ? other.email() : "x" + i + "@example.test", "password", "bad"))
          .andExpect(status().isUnauthorized());
    }
    clock.set(java.time.Instant.parse("2026-12-09T08:00:45Z"));
    postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", f9.email(), "password", PASSWORD)).andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.message").value("操作太频繁，请 1 分钟后再试")).andExpect(header().string("Retry-After", "15"));
    assertThat(jdbc.queryForObject("SELECT failed_count FROM staff WHERE id = ?", Integer.class, f9.id())).isZero();
    assertThat(loginResults(f9)).isEmpty();
    // 别的 IP 不受影响
    postJson("/api/admin/auth/login", "203.0.113.9", Map.of("email", f9.email(), "password", PASSWORD)).andExpect(status().isOk());
    clock.set(java.time.Instant.parse("2026-12-09T08:01:00Z"));
    login(f9, OFFICE_IP);
  }

  @Test
  @DisplayName("按 IP 限次时 IPv6 按 /64 计：同一个 /64 里换地址合计算，另一个 /64 不受影响")
  void IPv6按64计() throws Exception {
    Staff f9 = staff("fn", "F9");
    for (int i = 0; i < 20; i++) {
      postJson("/api/admin/auth/login", "2001:db8:1:2::" + Integer.toHexString(i + 1), Map.of("email", "nobody@example.test", "password", "bad"))
          .andExpect(status().isUnauthorized());
    }
    postJson("/api/admin/auth/login", "2001:db8:1:2:ffff::1", Map.of("email", f9.email(), "password", PASSWORD)).andExpect(status().isTooManyRequests());
    // 被限次：密码对也没往下走（没发登录凭据、没建会话、没记 F9 的登录日志）
    assertThat(liveSessions(f9.id())).isZero();
    assertThat(loginResults(f9)).isEmpty();
    postJson("/api/admin/auth/login", "2001:db8:1:3::1", Map.of("email", f9.email(), "password", PASSWORD)).andExpect(status().isOk());
  }

  @Test
  @DisplayName("错误回包不回显输入（11.9）：密码、邮箱都不出现在回包里")
  void 不回显() throws Exception {
    var r = postJson("/api/admin/auth/login", OFFICE_IP, Map.of("email", "secret-mail@example.test", "password", "Sup3r-Secret-Pw")).andReturn();
    assertThat(r.getResponse().getContentAsString()).doesNotContain("Sup3r-Secret-Pw").doesNotContain("secret-mail");
    assertThat(Collections.list(r.getRequest().getHeaderNames())).isNotNull();
  }

  @Test
  @DisplayName("同一张登录凭据只能换一个会话：两个请求同时到、分别带当前档和下一档的 2FA 码（都先读到凭据没用过，再排队等员工行锁），只有一个成功（PR #8 测试审查 🟡1；连做 6 轮）")
  void 登录凭据并发只用一次() throws Exception {
    // 行锁放开后谁先拿到不确定：带当前档的先拿到时，后一个的下一档码本身还是对的，只能靠"凭据只用得掉一次"拦住（不加这道检查时会开出两个会话）；
    // 带下一档的先拿到时，后一个的码比"最后用过的档"小，本来就不对。连做几轮，两种先后都覆盖到
    for (int round = 0; round < 6; round++) {
      clock.set(T0.plus(Duration.ofMinutes(round)));
      Staff f9 = staff("fn", "F9");
      String ticket = passwordStep(f9, OFFICE_IP).get("ticket").asString();
      long st = Totp.step(clock.instant());
      String now = Totp.codeAt(f9.secret(), st);
      String next = Totp.codeAt(f9.secret(), st + 1);
      java.util.List<Integer> statuses = new java.util.ArrayList<>();
      var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
      try (java.sql.Connection lock = jdbc.getDataSource().getConnection()) {
        lock.setAutoCommit(false);
        try (var stt = lock.createStatement()) {
          stt.executeQuery("SELECT id FROM staff WHERE id = " + f9.id() + " FOR UPDATE").close();
        }
        var a = pool.submit(() -> postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", ticket, "code", now)).andReturn().getResponse().getStatus());
        waitLockWaiters(1);
        var b = pool.submit(() -> postJson("/api/admin/auth/totp", OFFICE_IP, Map.of("ticket", ticket, "code", next)).andReturn().getResponse().getStatus());
        waitLockWaiters(2);
        lock.commit();
        statuses.add(a.get());
        statuses.add(b.get());
      } finally {
        pool.shutdownNow();
      }
      assertThat(statuses).as("第 %d 轮", round).containsExactlyInAnyOrder(200, 401);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM admin_session WHERE staff_id = ?", Integer.class, f9.id())).as("第 %d 轮", round).isEqualTo(1);
    }
  }

  /**
   * 等到有 n 个请求卡在员工行锁上（同一个数据库账号的连接，不要 PROCESS 权限也看得到）。认的是 {@code StaffAuthRepo.byIdForUpdate} 第一句
   * （B5-6 起先单表按主键锁员工行、再 JOIN 角色取整行，LockOrder 规则 13）
   */
  void waitLockWaiters(int n) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 20_000;
    while (jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE COMMAND = 'Query' AND INFO LIKE '%SELECT s.id FROM staff s WHERE s.id = %FOR UPDATE OF s%'",
        Integer.class) < n) {
      if (System.currentTimeMillis() > deadline) throw new AssertionError("没有 " + n + " 个请求等在行锁上");
      Thread.sleep(50);
    }
  }
}
