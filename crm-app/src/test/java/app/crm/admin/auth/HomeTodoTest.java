package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 首页待办与看板（任务书第 1 批 D4-b）。
 *
 * <p>要求"每个来源至少一对用例：有权限能看到 / 没权限看不到"，三个来源各三条，另外加排序与看板权限两条。
 * 断言都用 {@code singleElement()}/{@code noneMatch}，不写"至少一条"这种松断言——列错人时也要红。
 */
class HomeTodoTest extends ApprovalTestSupport {

  /** 造一个只带给定权限点的角色（内置角色的权限表会变，用例不能靠它） */
  private int seq;

  /** 造一个只带给定权限点的角色，返回真正落库的角色代码（带随机后缀，同一个类跑几遍都不撞唯一键） */
  String role(String code, String... perms) {
    String real = code + "_" + (++seq) + "_" + (System.nanoTime() % 100000);
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?,?, 'ALL', 0, 'ACTIVE', UTC_TIMESTAMP(3))", real, real);
    long id = roleId(real);
    for (String p : perms) jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?,?)", id, p);
    return real;
  }

  JsonNode todos(Who w) throws Exception {
    return body(getAs("/api/admin/home/todos", OFFICE_IP, w.c()).andExpect(status().isOk()));
  }

  static List<String> sources(JsonNode body) {
    return body.get("items").valueStream().map(n -> n.get("source").asString()).toList();
  }

  static JsonNode item(JsonNode body, String source) {
    Iterator<JsonNode> it = body.get("items").values().iterator();
    JsonNode found = null;
    while (it.hasNext()) {
      JsonNode n = it.next();
      if (source.equals(n.get("source").asString())) {
        assertThat(found).as("来源 %s 只应出现一条", source).isNull();
        found = n;
      }
    }
    assertThat(found).as("没有 %s 这条待办", source).isNotNull();
    return found;
  }

  @Test
  @DisplayName("审批待办：能领的人看得到合成一条，看不到别人单子的人一条都没有")
  void approvalTodoNeedsClaimable() throws Exception {
    Who sa = who("sa", "首页超管");
    // 一张给 op 领的测试单（发起人是超管，所以 op 能领、超管自己领不了）
    post("/api/admin/approvals/test", sa, Map.of("summary", "首页待办用")).andExpect(status().isOk());
    Who can = who("op", "审批运营");
    JsonNode b = todos(can);
    JsonNode it = item(b, "APPROVAL");
    assertThat(it.get("titleZh").asString()).contains("待领取审批 1 张");
    assertThat(it.get("dueAt").isNull()).isFalse();
    assertThat(it.get("level").asString()).isEqualTo("WARN");

    // 只有 KH-01 的人没有任何审批权限点：看不到这条（连"0 张"都不出现）
    var kh = role("todo_kh", "KH-01");
    Who blind = who(kh, "只看客户");
    assertThat(sources(todos(blind))).doesNotContain("APPROVAL");
  }

  @Test
  @DisplayName("2FA 待办：有 XT-01 才看得到，且名字来自真员工表")
  void twoFactorTodoNeedsStaffPerm() throws Exception {
    String nomfa = "nomfa" + System.nanoTime() + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) VALUES (?,?,?,?, 'ACTIVE', ?, UTC_TIMESTAMP(3))",
        nomfa, nomfa, "没绑二步", roleId("sl"), Passwords.hash(PASSWORD));
    var staffRole = role("todo_staff", "XT-01");
    Who can = who(staffRole, "管员工的");
    JsonNode it = item(todos(can), "STAFF_2FA");
    assertThat(it.get("titleZh").asString()).contains("没绑 2FA");

    var auditRole = role("todo_audit", "XT-08");
    Who blind = who(auditRole, "看审计的");
    assertThat(sources(todos(blind))).doesNotContain("STAFF_2FA");
  }

  @Test
  @DisplayName("提醒邮箱待办：有 XT-04 才看得到，6 类全空时写明几类")
  void alertMailTodoNeedsAlertPerm() throws Exception {
    var alertRole = role("todo_alert", "XT-04");
    Who can = who(alertRole, "管提醒邮箱的");
    JsonNode it = item(todos(can), "ALERT_MAIL");
    assertThat(it.get("titleZh").asString()).contains("6 类没填").contains("发不出去");

    var plainRole = role("todo_plain", "KH-01");
    Who blind = who(plainRole, "普通客服");
    assertThat(sources(todos(blind))).doesNotContain("ALERT_MAIL");
  }

  @Test
  @DisplayName("排序：有截止的那条排在没截止的前面")
  void sortedByDue() throws Exception {
    Who sa = who("sa", "排序超管");
    var allRole = role("todo_all", "SP-01", "XT-01", "XT-04", "ZJ-02");
    Who all = who(allRole, "样样都有");
    post("/api/admin/approvals/test", sa, Map.of("summary", "排序用")).andExpect(status().isOk());
    JsonNode b = todos(all);
    List<String> src = sources(b);
    assertThat(src).first().isEqualTo("APPROVAL");
    assertThat(src).contains("STAFF_2FA", "ALERT_MAIL");
  }

  @Test
  @DisplayName("看板：没有 ZJ-02 是 403，有 ZJ-02 拿到框架（数字全 null）")
  void dashboardNeedsDailyReportPerm() throws Exception {
    var noZj = role("todo_no_zj", "KH-01");
    Who blind = who(noZj, "没日报权限");
    getAs("/api/admin/home/dashboard", OFFICE_IP, blind.c()).andExpect(status().isForbidden());

    var zjRole = role("todo_zj", "ZJ-02");
    Who can = who(zjRole, "看日报的");
    JsonNode b = body(getAs("/api/admin/home/dashboard", OFFICE_IP, can.c()).andExpect(status().isOk()));
    assertThat(b.get("implemented").asBoolean()).isFalse();
    assertThat(b.get("cards").size()).isEqualTo(4);
    for (JsonNode c : b.get("cards")) {
      assertThat(c.get("value").isNull()).isTrue();
      assertThat(c.get("state").asString()).isEqualTo("NOT_CONNECTED");
    }
  }
}
