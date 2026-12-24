package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.audit.Audit;
import app.crm.common.ratelimit.FixedWindowLimiter;
import app.crm.common.web.TrustedProxies;
import app.crm.notify.api.TemplateMailer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.json.JsonMapper;

/**
 * prod-blockers#1：{@code crm admin-ip} 的 crm-app 一半（{@code /internal/ops/admin-ip}）。
 * 生产的白名单空表一律拒绝后台登录 → 服务器上 add 第一行 → 这个地址能过白名单；删最后一行要显式 allowEmpty；
 * 全放开、写错、太宽都拒，记「拒绝·服务器命令」、表里不多一行。
 */
class IpAllowOpsHttpTest extends ConcurrencySupport {
  static final Map<String, String> IDENTITY = Map.of("path", "ssh-key", "loginUser", "amos", "loginUid", "1000", "sudoUser", "amos", "tty", "pts/0",
      "sshKeyFingerprint", "SHA256:x", "loginuidLocked", "yes");
  static final String ROWS = "SELECT COUNT(*) FROM admin_ip_allow";
  static final String REFUSED = "SELECT COUNT(*) FROM audit_log WHERE action = '拒绝·服务器命令' AND extra_json LIKE '%admin-ip%'";
  static final String ADDED = "SELECT COUNT(*) FROM audit_log WHERE action = '后台 IP 白名单·添加'";
  static final String REMOVED = "SELECT COUNT(*) FROM audit_log WHERE action = '后台 IP 白名单·删除'";

  @Autowired OpsController ops;
  @Autowired StaffAuthRepo repo;
  @Autowired TeamRepo teams;
  @Autowired Audit audit;
  @Autowired TemplateMailer mail;
  @Autowired FixedWindowLimiter limiter;
  @Autowired ActivityStore activity;
  @Autowired TrustedProxies proxies;
  @Autowired org.springframework.transaction.PlatformTransactionManager txm;

  /** 按生产对待的登录服务（没有非生产 profile），只用来问"这个地址过不过白名单" */
  AdminAuthService prod() {
    return new AdminAuthService(repo, audit, mail, limiter, activity, cipher, clock, proxies, new MockEnvironment(), teams, txm);
  }

  ResultActions call(String action, String cidr, String note, Boolean allowEmpty, String operator, boolean token) throws Exception {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("action", action);
    body.put("cidr", cidr);
    body.put("note", note);
    body.put("allowEmpty", allowEmpty);
    body.put("operator", operator);
    body.put("identity", IDENTITY);
    var b = MockMvcRequestBuilders.post("/internal/ops/admin-ip").contentType("application/json").content(JsonMapper.builder().build().writeValueAsString(body));
    if (token) b = b.header("X-Crm-Ops", ops.tokenForTests());
    return mvc.perform(b);
  }

  long count(String sql) {
    return jdbc.queryForObject(sql, Long.class);
  }

  String lastAudit(String action) {
    return jdbc.queryForObject("SELECT CONCAT(actor_type, '|', actor_name, '|', high_risk, '|', CAST(extra_json AS CHAR)) FROM audit_log WHERE action = ? ORDER BY id DESC LIMIT 1",
        String.class, action);
  }

  @Test
  @DisplayName("主流程：生产空表拒登 → crm admin-ip add 203.0.113.7 → 这个地址过白名单、别的地址照旧拒；审计一条「后台 IP 白名单·添加」（高危、服务器命令·Amos）；list 列出来")
  void addThenLogin() throws Exception {
    jdbc.update("DELETE FROM admin_ip_allow");
    assertThat(prod().ipAllowed("203.0.113.7")).as("生产空表拒绝").isFalse();
    long added = count(ADDED);
    call("add", "203.0.113.7", "Amos 办公室", null, "Amos", true).andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].cidr").value("203.0.113.7"))
        .andExpect(jsonPath("$.rows[0].note").value("Amos 办公室"));
    assertThat(prod().ipAllowed("203.0.113.7")).as("加了之后能过").isTrue();
    assertThat(prod().ipAllowed("198.51.100.7")).as("别的地址照旧拒").isFalse();
    assertThat(count(ADDED)).isEqualTo(added + 1);
    assertThat(lastAudit("后台 IP 白名单·添加")).startsWith("SERVER_CMD|服务器命令·Amos|1|").contains("\"cidr\": \"203.0.113.7\"").contains("\"rowsAfter\": 1");
    call("list", null, null, null, null, true).andExpect(status().isOk()).andExpect(jsonPath("$.rows.length()").value(1));
    // 同一写法再加：409，不多一行
    call("add", "203.0.113.7", "", null, "Amos", true).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("EXISTS"));
    assertThat(count(ROWS)).isEqualTo(1);
  }

  @Test
  @DisplayName("删最后一行：没带 allowEmpty → 409 LAST_ROW、表不动、不记删除、记一条「拒绝·服务器命令」；带了才删（审计「后台 IP 白名单·删除」，删后生产拒登）；删不存在的 → 404，同样记拒绝")
  void removeLast() throws Exception {
    jdbc.update("DELETE FROM admin_ip_allow");
    call("add", "203.0.113.0/24", "", null, "Amos", true).andExpect(status().isOk());
    call("add", "2001:db8::/48", "", null, "Amos", true).andExpect(status().isOk());
    long removed = count(REMOVED);
    long refused = count(REFUSED);
    call("remove", "2001:db8::/48", null, null, "Amos", true).andExpect(status().isOk()).andExpect(jsonPath("$.rows.length()").value(1));
    call("remove", "203.0.113.0/24", null, null, "Amos", true).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LAST_ROW"));
    assertThat(count(ROWS)).as("最后一行没删").isEqualTo(1);
    assertThat(count(REMOVED)).isEqualTo(removed + 1);
    assertThat(count(REFUSED)).as("最后一行被拒：记一条拒绝").isEqualTo(refused + 1);
    assertThat(lastAudit("拒绝·服务器命令")).startsWith("SERVER_CMD|服务器命令·Amos|1|").contains("admin-ip remove").contains("最后一行");
    call("remove", "203.0.113.0/24", null, true, "Amos", true).andExpect(status().isOk()).andExpect(jsonPath("$.rows.length()").value(0));
    assertThat(count(REMOVED)).isEqualTo(removed + 2);
    assertThat(prod().ipAllowed("203.0.113.8")).as("删空后生产拒登").isFalse();
    call("remove", "192.0.2.1", null, null, "Amos", true).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
    assertThat(count(REMOVED)).as("删不存在的：不记删除").isEqualTo(removed + 2);
    assertThat(count(REFUSED)).as("删不存在的：记一条拒绝").isEqualTo(refused + 2);
    assertThat(lastAudit("拒绝·服务器命令")).contains("admin-ip remove").contains("白名单里没有");
    assertThat(count(ROWS)).isZero();
  }

  @Test
  @DisplayName("并发（#187 🟡1）：剩两行时两个人同时各删一行（都没带 allowEmpty）→ 一个删成、一个 409 LAST_ROW，表里还剩一行；靠删之前锁住全部行")
  void concurrentRemoves() throws Exception {
    jdbc.update("DELETE FROM admin_ip_allow");
    call("add", "203.0.113.0/24", "", null, "Amos", true).andExpect(status().isOk());
    call("add", "198.51.100.0/24", "", null, "Amos", true).andExpect(status().isOk());
    long removed = count(REMOVED);
    long refused = count(REFUSED);
    List<Res> got = race("SELECT id FROM admin_ip_allow FOR UPDATE", List.of(),
        () -> call("remove", "203.0.113.0/24", null, null, "Amos", true).andReturn(),
        () -> call("remove", "198.51.100.0/24", null, null, "Amos", true).andReturn());
    assertThat(got).as("先排上队的删成，后一个看到只剩一行").containsExactly(new Res(200, "OK"), new Res(409, "LAST_ROW"));
    assertThat(count(ROWS)).as("表没被删空").isEqualTo(1);
    assertThat(count(REMOVED)).isEqualTo(removed + 1);
    assertThat(count(REFUSED)).isEqualTo(refused + 1);
  }

  @Test
  @DisplayName("拒绝：0.0.0.0/0、::/0、太宽（/7、::/15）、写错、一次写两个、经办人没填 → 400，记「拒绝·服务器命令」，表里不多一行、不记添加；没令牌 → 404 什么都不记")
  void refusals() throws Exception {
    jdbc.update("DELETE FROM admin_ip_allow");
    long added = count(ADDED);
    long refused = count(REFUSED);
    List<String[]> cases = List.of(new String[] {"0.0.0.0/0", "TOO_BROAD"}, new String[] {"::/0", "TOO_BROAD"}, new String[] {"10.0.0.0/7", "TOO_BROAD"},
        new String[] {"2001::/15", "TOO_BROAD"}, new String[] {"not-an-ip", "BAD_CIDR"}, new String[] {"203.0.113.300", "BAD_CIDR"},
        new String[] {"203.0.113.7 198.51.100.7", "BAD_CIDR"}, new String[] {"203.0.113.0/33", "BAD_CIDR"}, new String[] {"", "BAD_CIDR"});
    int n = 0;
    for (String[] c : cases) {
      call("add", c[0], "", null, "Amos", true).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(c[1]));
      n++;
      assertThat(count(ROWS)).as(c[0] + "：表里不多一行").isZero();
      assertThat(count(REFUSED)).as(c[0] + "：记一条拒绝").isEqualTo(refused + n);
    }
    call("add", "203.0.113.7", "", null, "", true).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("OPERATOR_REQUIRED"));
    assertThat(count(REFUSED)).isEqualTo(refused + n + 1);
    call("add", "203.0.113.7", "", null, "Amos", false).andExpect(status().isNotFound());
    assertThat(count(REFUSED)).as("没令牌什么都不记").isEqualTo(refused + n + 1);
    assertThat(count(ROWS)).isZero();
    assertThat(count(ADDED)).as("被拒的都没记添加").isEqualTo(added);
    // 对照：/8、/16 是允许的最宽
    call("add", "10.0.0.0/8", "", null, "Amos", true).andExpect(status().isOk());
    call("add", "2001:db8::/16", "", null, "Amos", true).andExpect(status().isOk());
    assertThat(count(ROWS)).isEqualTo(2);
  }
}
