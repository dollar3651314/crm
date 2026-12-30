package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.arch.TestRows;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;

/**
 * 后台"模拟邮箱（仅测试环境）"页（crm-sim-mailbox#1）：只给超管看、每次查看记审计、只读、mt5-sim 不在时不报 500、日志里没有正文 / 验证码 / 链接。
 * 假 mt5-sim 用本机起的 HttpServer（只回 GET /sim/mails，记下收到的每个请求）。生产不注册见 ProductionGuardTest、SimMailboxProdTest。
 */
@ExtendWith({TestRows.CleanupAfterClass.class, OutputCaptureExtension.class})
class SimMailboxTest extends ApprovalTestSupport {
  static final String URL = "/api/admin/sim-mailbox";
  static final String CODE = "482913";
  static final String INVITE = "http://127.0.0.1:8081/admin/invite#t=AbC-123_xyz";

  @Autowired
  SimMailboxClient client;

  HttpServer server;
  final List<String> requests = new CopyOnWriteArrayList<>();
  private int seq;

  /** 假 mt5-sim：3 封信（旧的在前，和真 mt5-sim 一样），to 参数原样记下 */
  @BeforeEach
  void fakeSim() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/sim/mails", ex -> {
      requests.add(ex.getRequestMethod() + " " + ex.getRequestURI());
      String body = """
          {"retcode":"0 Done","answer":{"port":2525,"mails":[
            {"id":1,"from":"noreply@crm.example.test","to":["old@example.test"],"subject":"旧信","text":"没有码","receivedAt":"2026-12-09T07:50:00Z"},
            {"id":2,"from":"noreply@crm.example.test","to":["a@example.test"],"subject":"出金审批单 APR-261229","text":"单号 APR-261229 已提交；验证码%s，5 分钟内有效。","receivedAt":"2026-12-09T07:58:00Z"},
            {"id":3,"from":"noreply@crm.example.test","to":["staff@example.test"],"subject":"邀请你加入 crm 后台","text":"点链接设置密码：%s 。72 小时内有效。","receivedAt":"2026-12-09T07:59:30Z"}
          ]}}""".formatted(CODE, INVITE);
      byte[] b = body.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    server.start();
    client.urlForTests("http://127.0.0.1:" + server.getAddress().getPort());
  }

  @AfterEach
  void stopSim() {
    server.stop(0);
    client.urlForTests("http://127.0.0.1:1");
  }

  /** 非超管、但有全部权限点的角色 */
  String allPermsRole() {
    String code = "simmail_all_" + (++seq) + "_" + app.crm.testsupport.TestNames.suffix();
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?,?, 'ALL', 0, 'ACTIVE', UTC_TIMESTAMP(3))", code, code);
    jdbc.update("INSERT INTO role_permission (role_id, perm_code) SELECT ?, code FROM permission", roleId(code));
    return code;
  }

  long audits(String action, long staffId) {
    return count("SELECT COUNT(*) FROM audit_log WHERE action = ? AND actor_type = 'STAFF' AND actor_id = ?", action, staffId);
  }

  @Test
  @DisplayName("超管：菜单可见（me.simMailbox）→ 不填邮箱看全部最近的信（新的在前），验证码、链接（含邀请链接）单独列出，单号 APR-261229 里的 6 位不算验证码；记审计（谁、查的哪个邮箱），审计里没有正文和验证码；日志里也没有")
  void 超管看信(CapturedOutput out) throws Exception {
    Who sa = who("sa", "模拟邮箱超管");
    JsonNode me = getOk("/api/admin/me", sa);
    assertThat(me.path("simMailbox").asBoolean()).isTrue();
    // 当前版本只给超管（crm-regression-fix-b）：测试里没有 CRM_REVISION，是 null
    assertThat(me.has("version")).isTrue();
    assertThat(me.path("version").isNull()).isTrue();

    JsonNode all = getOk(URL, sa);
    assertThat(all.path("available").asBoolean()).isTrue();
    assertThat(all.path("mails").valueStream().map(m -> m.path("id").asLong()).toList()).containsExactly(3L, 2L, 1L);
    JsonNode invite = all.path("mails").get(0);
    assertThat(invite.path("links").valueStream().map(JsonNode::asString).toList()).containsExactly(INVITE);
    assertThat(invite.path("codes")).isEmpty();
    assertThat(invite.path("receivedAt").asString()).isEqualTo("2026-12-09T07:59:30Z");
    JsonNode code = all.path("mails").get(1);
    assertThat(code.path("codes").valueStream().map(JsonNode::asString).toList()).as("APR-261229 不是验证码").containsExactly(CODE);
    assertThat(code.path("text").asString()).contains(CODE);
    assertThat(code.path("to").get(0).asString()).isEqualTo("a@example.test");
    assertThat(requests).containsExactly("GET /sim/mails");

    // 按邮箱查：to 原样传给 mt5-sim
    getOk(URL + "?to=a@example.test", sa);
    assertThat(requests).last().isEqualTo("GET /sim/mails?to=a%40example.test");

    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT category, object_type, extra_json AS extra, ip, actor_name FROM audit_log WHERE action = '查看模拟邮箱' AND actor_type = 'STAFF' AND actor_id = ? ORDER BY id", sa.id());
    assertThat(rows).hasSize(2);
    assertThat(rows.get(0).get("category")).isEqualTo("系统");
    assertThat(rows.get(0).get("object_type")).isEqualTo("sim_mailbox");
    assertThat(rows.get(0).get("actor_name")).isEqualTo("模拟邮箱超管");
    assertThat(rows.get(0).get("ip")).isEqualTo(OFFICE_IP);
    assertThat(String.valueOf(rows.get(0).get("extra"))).contains("全部收件人").contains("\"simMails\"").doesNotContain(CODE);
    assertThat(String.valueOf(rows.get(1).get("extra"))).contains("a@example.test").doesNotContain(CODE).doesNotContain("invite");
    assertThat(out.getAll()).doesNotContain(CODE).doesNotContain("admin/invite#").doesNotContain("72 小时内有效");
  }

  @Test
  @DisplayName("非超管哪怕有全部权限点也 403（记一条越权访问），me.simMailbox 为假；没有权限点的普通员工也 403；都没去读 mt5-sim、没记查看审计")
  void 非超管403() throws Exception {
    Who all = who(allPermsRole(), "全部权限点的非超管");
    Who cs = who("cs", "客服看模拟邮箱");
    for (Who w : List.of(all, cs)) {
      JsonNode me = getOk("/api/admin/me", w);
      assertThat(me.path("simMailbox").asBoolean()).isFalse();
      assertThat(me.has("version")).as("非超管不给版本号").isFalse();
      getAs(URL, OFFICE_IP, w.c()).andExpect(status().isForbidden());
      getAs(URL + "?to=a@example.test", OFFICE_IP, w.c()).andExpect(status().isForbidden());
      assertThat(audits("查看模拟邮箱", w.id())).isZero();
      assertThat(audits("越权访问", w.id())).isEqualTo(2);
    }
    assertThat(requests).isEmpty();
    // 没登录 401
    getAs(URL, OFFICE_IP).andExpect(status().isUnauthorized());
    assertThat(requests).isEmpty();
  }

  @Test
  @DisplayName("mt5-sim 不在（连不上）：200 available=false，不报 500；照样记一条查看审计（可用 = false）")
  void mt5sim不在() throws Exception {
    Who sa = who("sa", "模拟邮箱超管不可用");
    client.urlForTests("http://127.0.0.1:1");
    JsonNode b = getOk(URL, sa);
    assertThat(b.path("available").asBoolean()).isFalse();
    assertThat(b.path("mails")).isEmpty();
    assertThat(audits("查看模拟邮箱", sa.id())).isEqualTo(1);
    JsonNode extra = JSON.readTree(jdbc.queryForObject("SELECT extra_json FROM audit_log WHERE action = '查看模拟邮箱' AND actor_type = 'STAFF' AND actor_id = ?", String.class, sa.id()));
    assertThat(extra.has("simAvailable")).isTrue();
    assertThat(extra.path("simAvailable").asBoolean()).isFalse();
  }

  @Test
  @DisplayName("mt5-sim 回的不是 200 / 格式不对：也是 available=false，不报 500")
  void mt5sim回错() throws Exception {
    Who sa = who("sa", "模拟邮箱超管回错");
    server.removeContext("/sim/mails");
    server.createContext("/sim/mails", ex -> {
      requests.add(ex.getRequestMethod() + " " + ex.getRequestURI());
      ex.sendResponseHeaders(404, -1);
      ex.close();
    });
    assertThat(getOk(URL, sa).path("available").asBoolean()).isFalse();
    server.removeContext("/sim/mails");
    server.createContext("/sim/mails", ex -> {
      byte[] b = "<html>oops</html>".getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    assertThat(getOk(URL, sa).path("available").asBoolean()).isFalse();
  }

  @Test
  @DisplayName("邮箱格式不对、超长：400 BAD_EMAIL，不读 mt5-sim、不记查看审计；只读：POST / DELETE 不支持，假邮箱没收到删信请求")
  void 输入和只读() throws Exception {
    Who sa = who("sa", "模拟邮箱超管输入");
    getAs(URL + "?to=not-an-email", OFFICE_IP, sa.c()).andExpect(status().isBadRequest());
    getAs(URL + "?to=" + "a".repeat(250) + "@b.test", OFFICE_IP, sa.c()).andExpect(status().isBadRequest());
    getAs(URL + "?to=a@b.test%26x=1", OFFICE_IP, sa.c()).andExpect(status().isBadRequest());
    assertThat(requests).isEmpty();
    assertThat(audits("查看模拟邮箱", sa.id())).isZero();
    int post = postJson(URL, OFFICE_IP, Map.of(), sa.c()).andReturn().getResponse().getStatus();
    int del = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(URL).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(sa.c())).andReturn().getResponse().getStatus();
    assertThat(post).isNotEqualTo(200);
    assertThat(del).isNotEqualTo(200);
    assertThat(requests).isEmpty();
  }

  @Test
  @DisplayName("取验证码、链接的规则：单号里的 6 位、链接里的数字、7 位数不算；中文紧挨着的算；链接末尾的英文标点去掉")
  void 提取规则() {
    assertThat(SimMailboxController.codes("单号 APR-261229，验证码123456。")).containsExactly("123456");
    assertThat(SimMailboxController.codes("1234567 和 ID_654321 和 654321x 都不是")).isEmpty();
    assertThat(SimMailboxController.codes("打开 http://h/x?c=999999 输入 111111")).containsExactly("111111");
    assertThat(SimMailboxController.codes("111111 再发一次 111111，另一个 222222.")).containsExactly("111111", "222222");
    assertThat(SimMailboxController.links("看 https://a.test/p?q=1. 或（http://b.test/x#y）")).containsExactly("https://a.test/p?q=1", "http://b.test/x#y");
    assertThat(SimMailboxController.links(null)).isEmpty();
    assertThat(SimMailboxController.codes(null)).isEmpty();
  }
}
