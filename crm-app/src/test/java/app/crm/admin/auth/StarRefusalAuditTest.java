package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 绕过页面的 ★ 请求被拒 → "越权·★"审计（Amos 2026-12-11，{@link StarRefusalAudit}）：记谁、哪个接口、哪些 ★ 权限点、结果；不发信；
 * 每位员工一分钟最多一条（多出来的计数写进下一条）；被拒这条路上别的都不变（响应、业务数据、会话、发信、别的审计）。
 * 另有机器检查：生产代码里每个 403 错误码都要归类（算 ★ / 不算 ★），新加的不归类就红。
 */
class StarRefusalAuditTest extends AdminTestSupport {
  static final String STAR_ROWS = "SELECT COUNT(*) FROM audit_log WHERE action = '" + StarRefusalAudit.ACTION + "' AND actor_id = ?";

  long count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Long.class, args);
  }

  String uniq(String p) {
    return p + (System.nanoTime() % 1_000_000);
  }

  Map<String, Object> req(Object... kv) {
    Map<String, Object> m = new java.util.LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    m.putIfAbsent("reason", "按需调整");
    m.putIfAbsent("confirm", true);
    return m;
  }

  long createRole(Cookie by, String name, String scope, String... perms) throws Exception {
    return body(postJson("/api/admin/roles", OFFICE_IP, req("name", name, "dataScope", scope, "perms", List.of(perms)), by).andExpect(status().isOk()))
        .get("id").asLong();
  }

  /** 有 XT-01、不是超管的"人事" */
  Staff hr(Cookie saC, String name) throws Exception {
    long hr = createRole(saC, uniq("人事"), "ALL", "XT-01");
    Staff h = staff("op", name);
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", hr, h.id());
    return h;
  }

  List<Map<String, Object>> starRows(long staffId) {
    return jdbc.queryForList("SELECT actor_type, actor_name, category, object_type, object_id, ip, reason, high_risk, CAST(extra_json AS CHAR) AS extra"
        + " FROM audit_log WHERE action = ? AND actor_id = ? ORDER BY id", StarRefusalAudit.ACTION, staffId);
  }

  static JsonNode json(Object s) {
    return JSON.readTree(String.valueOf(s));
  }

  @Test
  @DisplayName("人事 H1 绕过页面新建员工到 ★ 角色、把人改成 ★ 角色、恢复到 ★ 角色：响应照旧 403 HIGH_RISK_ROLE；只记一条\"越权·★\"（谁、哪个接口、哪些 ★ 权限点、结果，高危），"
      + "一分钟内后两次只计数；员工、角色、会话、发信、别的审计都没变；过了一分钟再被拒记第二条，写明之前有 2 次没单独记")
  void 带星角色被拒记一条() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Cookie saC = login(sa1, OFFICE_IP);
    long star = createRole(saC, uniq("带星"), "ALL", "KH-01", "ZJ-04");
    long plain = createRole(saC, uniq("不带星"), "ALL", "KH-01");
    Staff h1 = hr(saC, "H1");
    Cookie hC = login(h1, OFFICE_IP);
    Staff t = staff("op", "T");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", plain, t.id());
    long staffN = count("SELECT COUNT(*) FROM staff");
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    long others = count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION);
    long pv = count("SELECT perm_version FROM staff WHERE id = ?", t.id());

    JsonNode r1 = body(postJson("/api/admin/staff", OFFICE_IP, req("email", "star" + System.nanoTime() + "@example.test", "name", "S", "roleId", star), hC)
        .andExpect(status().isForbidden()));
    assertThat(r1.get("code").asString()).isEqualTo("HIGH_RISK_ROLE");
    assertThat(r1.get("message").asString()).contains("只有超管能分给员工");
    assertThat(r1.get("perms").get(0).asString()).isEqualTo("ZJ-04");
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", star), hC).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("HIGH_RISK_ROLE"));
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", star), hC).andExpect(status().isForbidden());

    List<Map<String, Object>> rows = starRows(h1.id());
    assertThat(rows).hasSize(1);
    Map<String, Object> row = rows.get(0);
    assertThat(row).containsEntry("actor_type", "STAFF").containsEntry("actor_name", "H1").containsEntry("category", AdminAuthService.CATEGORY)
        .containsEntry("ip", OFFICE_IP).containsEntry("reason", null).containsEntry("high_risk", true).containsEntry("object_id", null);
    JsonNode x = json(row.get("extra"));
    assertThat(x.get("api").asString()).isEqualTo("POST /api/admin/staff");
    assertThat(x.get("perms").get(0).asString()).isEqualTo("ZJ-04");
    assertThat(x.get("result").asString()).isEqualTo("HIGH_RISK_ROLE");
    assertThat(x.has("notRecordedBefore")).isFalse();
    // 被拒这条路上别的都没变
    assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
    assertThat(count("SELECT role_id FROM staff WHERE id = ?", t.id())).isEqualTo(plain);
    assertThat(count("SELECT perm_version FROM staff WHERE id = ?", t.id())).isEqualTo(pv);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION)).isEqualTo(others);

    // 59 秒：还在一分钟里，不记
    clock.advance(Duration.ofSeconds(59));
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", star), hC).andExpect(status().isForbidden());
    assertThat(count(STAR_ROWS, h1.id())).isEqualTo(1);
    // 再过 2 秒（离第一条 61 秒）：记第二条，之前有 3 次没单独记；对象是员工 T
    clock.advance(Duration.ofSeconds(2));
    postJson("/api/admin/staff/" + t.id() + "/role", OFFICE_IP, req("roleId", star), hC).andExpect(status().isForbidden());
    rows = starRows(h1.id());
    assertThat(rows).hasSize(2);
    assertThat(rows.get(1)).containsEntry("object_type", "staff").containsEntry("object_id", String.valueOf(t.id()));
    JsonNode x2 = json(rows.get(1).get("extra"));
    assertThat(x2.get("api").asString()).isEqualTo("POST /api/admin/staff/{id}/role");
    assertThat(x2.get("notRecordedBefore").asLong()).isEqualTo(3);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION)).isEqualTo(others);
    assertThat(count("SELECT role_id FROM staff WHERE id = ?", t.id())).isEqualTo(plain);
  }

  @Test
  @DisplayName("别的 ★ 被拒也记：★ 权限点加进角色（HIGH_RISK_PERM）、改 ★ 角色的数据范围（HIGH_RISK_SCOPE）、禁用超管（SUPER_ADMIN_ONLY）各一条，对象是那个角色 / 员工；"
      + "一分钟限额按人算（两个人同一分钟各记各的）；不算 ★ 的 403（改自己的角色）不记；角色、范围、超管状态都没变，不发信")
  void 别的星被拒也记() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff sa2 = staff("sa", "SA2");
    Cookie saC = login(sa1, OFFICE_IP);
    long star = createRole(saC, uniq("带星"), "ALL", "KH-01", "ZJ-04");
    Staff h1 = hr(saC, "H1");
    Staff h2 = hr(saC, "H2");
    Staff h3 = hr(saC, "H3");
    Cookie c1 = login(h1, OFFICE_IP);
    Cookie c2 = login(h2, OFFICE_IP);
    Cookie c3 = login(h3, OFFICE_IP);
    long mails = count("SELECT COUNT(*) FROM mail_outbox");
    long others = count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION);
    long roles = count("SELECT COUNT(*) FROM role");
    String name = jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, star);
    postJson("/api/admin/roles", OFFICE_IP, req("name", uniq("偷加"), "dataScope", "ALL", "perms", List.of("ZJ-04")), c1).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("HIGH_RISK_PERM"));
    postJson("/api/admin/roles/" + star, OFFICE_IP, req("name", name, "dataScope", "OWN", "perms", List.of("KH-01", "ZJ-04"), "version",
        jdbc.queryForObject("SELECT version FROM role WHERE id = ?", Integer.class, star)), c2)
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HIGH_RISK_SCOPE"));
    postJson("/api/admin/staff/" + sa2.id() + "/disable", OFFICE_IP, req(), c3).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SUPER_ADMIN_ONLY"));
    JsonNode p = json(starRows(h1.id()).get(0).get("extra"));
    assertThat(p.get("result").asString()).isEqualTo("HIGH_RISK_PERM");
    assertThat(p.get("perms").get(0).asString()).isEqualTo("ZJ-04");
    assertThat(p.get("api").asString()).isEqualTo("POST /api/admin/roles");
    Map<String, Object> s = starRows(h2.id()).get(0);
    assertThat(s).containsEntry("object_type", "role").containsEntry("object_id", String.valueOf(star));
    assertThat(json(s.get("extra")).get("result").asString()).isEqualTo("HIGH_RISK_SCOPE");
    Map<String, Object> d = starRows(h3.id()).get(0);
    assertThat(d).containsEntry("object_type", "staff").containsEntry("object_id", String.valueOf(sa2.id()));
    assertThat(json(d.get("extra")).get("result").asString()).isEqualTo("SUPER_ADMIN_ONLY");
    assertThat(json(d.get("extra")).has("perms")).isFalse();
    assertThat(jdbc.queryForObject("SELECT data_scope FROM role WHERE id = ?", String.class, star)).isEqualTo("ALL");
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, sa2.id())).isEqualTo("ACTIVE");
    assertThat(count("SELECT COUNT(*) FROM role")).isEqualTo(roles);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION)).isEqualTo(others);
    // 不算 ★ 的 403：改自己的角色
    long plain = createRole(saC, uniq("不带星"), "ALL", "KH-01");
    clock.advance(Duration.ofMinutes(2));
    long others2 = count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION);
    long mine = count("SELECT role_id FROM staff WHERE id = ?", h1.id());
    postJson("/api/admin/staff/" + h1.id() + "/role", OFFICE_IP, req("roleId", plain), c1).andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("CANNOT_CHANGE_OWN_ROLE"));
    assertThat(count(STAR_ROWS, h1.id())).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> ?", StarRefusalAudit.ACTION)).isEqualTo(others2);
    assertThat(count("SELECT role_id FROM staff WHERE id = ?", h1.id())).isEqualTo(mine);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox")).isEqualTo(mails);
  }

  // ---------------------------------------------------------------- 机器检查：403 错误码都要归类

  /** 不算 ★ 的 403（不记"越权·★"）：没权限点的"越权访问"由 AdminInterceptor 另记；别的是登录、本人、审批、测试接口这类规则 */
  static final Set<String> NOT_STAR = Set.of("FORBIDDEN", "PERM_CHANGED", "IP_DENIED", "NOT_ACTIVE", "RESET_EXPIRED", "TEST_ADMIN_FORBIDDEN", "CANNOT_RESET_SELF",
      "CANNOT_CHANGE_OWN_ROLE", StaffService.CANNOT_DISABLE_SELF, "NO_PERMISSION", "SELF_INITIATED", "SELF_CUSTOMER", "NOT_INITIATOR", "TEST_ONLY",
      "TEST_TYPE_IN_PRODUCTION", "TEMPLATE_LOCKED");

  static final Pattern NEW_BIZ = Pattern.compile("new\\s+BizException\\(\\s*([^,)]*)");
  static final Pattern CODE_403 = Pattern.compile("new\\s+BizException\\(\\s*403\\s*,\\s*([^,)]*)");

  /** 一个源文件里的问题：状态码不是数字字面量、403 的错误码不是字面量也找不到常量、错误码没归类 */
  static List<String> problems(String file, String src) {
    List<String> out = new ArrayList<>();
    Matcher n = NEW_BIZ.matcher(src);
    while (n.find()) {
      if (!n.group(1).strip().matches("\\d{3}")) out.add(file + "：BizException 的状态码要写数字（" + n.group(1).strip() + "），不然查不出哪些是 403");
    }
    Matcher m = CODE_403.matcher(src);
    while (m.find()) {
      String e = m.group(1).strip();
      String code = null;
      if (e.matches("\"[A-Z0-9_]+\"")) code = e.substring(1, e.length() - 1);
      else if (e.matches("[A-Z][A-Z0-9_]*")) {
        Matcher c = Pattern.compile("static final String " + e + "\\s*=\\s*\"([A-Z0-9_]+)\"").matcher(src);
        if (c.find()) code = c.group(1);
      }
      if (code == null) out.add(file + "：403 的错误码要写字面量或本文件的常量（" + e + "）");
      else if (!StarRefusalAudit.STAR_CODES.contains(code) && !NOT_STAR.contains(code)) out.add(file + "：403 " + code + " 没归类：算 ★ 放进 StarRefusalAudit.STAR_CODES，不算放进 NOT_STAR");
    }
    return out;
  }

  @Test
  @DisplayName("机器检查（整个生产代码 + 名单）：每个 403 错误码要么算 ★（StarRefusalAudit.STAR_CODES，被拒记\"越权·★\"），要么在\"不算 ★\"名单里；两个名单不重叠、名单里没有用不到的码")
  void 每个403都归类() throws IOException {
    List<String> out = new ArrayList<>();
    Set<String> seen = new TreeSet<>();
    try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
      for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) {
        String src = Files.readString(f);
        out.addAll(problems(f.toString(), src));
        Matcher m = CODE_403.matcher(src);
        while (m.find()) {
          String e = m.group(1).strip();
          if (e.startsWith("\"")) seen.add(e.replace("\"", ""));
          else {
            Matcher c = Pattern.compile("static final String " + e + "\\s*=\\s*\"([A-Z0-9_]+)\"").matcher(src);
            if (c.find()) seen.add(c.group(1));
          }
        }
      }
    }
    assertThat(out).isEmpty();
    assertThat(seen).contains("HIGH_RISK_ROLE", "SUPER_ADMIN_ONLY", "CANNOT_DISABLE_SELF");
    assertThat(StarRefusalAudit.STAR_CODES).doesNotContainAnyElementsOf(NOT_STAR);
    Set<String> listed = new TreeSet<>(StarRefusalAudit.STAR_CODES);
    listed.addAll(NOT_STAR);
    assertThat(seen).containsAll(listed);
  }

  @Test
  @DisplayName("机器检查的反例（每条只违反一条规则）：没归类的 403 码红；常量找得到值就照值归类；错误码是表达式红；状态码不是数字红；归过类的字面量、不是 403 的不报")
  void 机器检查反例() {
    assertThat(problems("A", "throw new BizException(403, \"BRAND_NEW\", \"x\");")).singleElement().asString().contains("没归类");
    assertThat(problems("B", "static final String X = \"HIGH_RISK_ROLE\"; throw new BizException(403, X, \"x\");")).isEmpty();
    assertThat(problems("C", "static final String X = \"BRAND_NEW\"; throw new BizException(403, X, \"x\");")).singleElement().asString().contains("没归类");
    assertThat(problems("D", "throw new BizException(403, code(), \"x\");")).singleElement().asString().contains("字面量或本文件的常量");
    assertThat(problems("E", "throw new BizException(status, \"BRAND_NEW\", \"x\");")).singleElement().asString().contains("状态码要写数字");
    assertThat(problems("F", "throw new BizException(403, \"FORBIDDEN\", \"x\"); throw new BizException(409, \"BRAND_NEW\", \"x\");")).isEmpty();
  }
}
