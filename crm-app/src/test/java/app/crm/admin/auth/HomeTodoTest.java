package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.time.ServerTime;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 首页待办和看板框架（第 1 批 D4-b）。三个来源各一对"有权限看得到、没权限看不到"；时间、链接、标题精确断言；排序和超时由服务器判。
 * 库里有别的用例留下的员工（已邀请的很多），2FA 来源按本用例建的员工的链接筛出来再断言。
 */
@app.crm.arch.RestoresSharedRows("alert_recipient")
class HomeTodoTest extends ApprovalTestSupport {
  static final DateTimeFormatter WALL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private int seq;

  /** 只带给定权限点的角色，返回角色代码 */
  String role(String code, String... perms) {
    String real = code + "_" + (++seq) + "_" + app.crm.testsupport.TestNames.suffix();
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?,?, 'ALL', 0, 'ACTIVE', UTC_TIMESTAMP(3))", real, real);
    long id = roleId(real);
    for (String p : perms) jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?,?)", id, p);
    return real;
  }

  @BeforeEach
  void clean() {
    jdbc.update("DELETE FROM alert_recipient");
  }

  JsonNode todos(Who w) throws Exception {
    return body(getAs("/api/admin/home/todos", OFFICE_IP, w.c()).andExpect(status().isOk()));
  }

  static List<String> sources(JsonNode body) {
    return body.get("items").valueStream().map(n -> n.get("source").asString()).toList();
  }

  /** 某个来源的全部待办 */
  static List<JsonNode> of(JsonNode body, String source) {
    return body.get("items").valueStream().filter(n -> source.equals(n.get("source").asString())).toList();
  }

  static JsonNode byLink(JsonNode body, String link) {
    List<JsonNode> l = body.get("items").valueStream().filter(n -> link.equals(n.get("link").asString())).toList();
    assertThat(l).as(link).hasSize(1);
    return l.get(0);
  }

  static String wall(LocalDateTime utc) {
    return ServerTime.toWall(utc.toInstant(ZoneOffset.UTC)).format(WALL);
  }

  LocalDateTime earliestPending() {
    return jdbc.queryForObject("SELECT MIN(deadline_at_utc) FROM approval WHERE status = 'PENDING'", LocalDateTime.class);
  }

  @Test
  @DisplayName("来源 1 审批：能审的人看到合成的一条\"待领取审批单 N 张\"，截止 = 最早那张的截止，过了截止 overdue；没有审批权限点、或者单子都是自己发起的，看不到这一条")
  void 审批待办() throws Exception {
    Who sa = who("sa", "首页超管");
    post("/api/admin/approvals/test", sa, Map.of("summary", "首页待办一")).andExpect(status().isOk());
    clock.set(T0.plusSeconds(600));
    sa = relogin(sa);
    post("/api/admin/approvals/test", sa, Map.of("summary", "首页待办二")).andExpect(status().isOk());
    LocalDateTime due = earliestPending();

    Who can = who(role("todo_sp", "SP-01"), "能审的");
    List<JsonNode> l = of(todos(can), "APPROVAL");
    assertThat(l).hasSize(1);
    JsonNode it = l.get(0);
    assertThat(it.get("titleZh").asString()).isEqualTo("待领取审批单 2 张");
    assertThat(it.get("titleEn").asString()).isEqualTo("2 approvals waiting to be claimed");
    assertThat(it.get("dueAt").asString()).as("最早那张的截止（服务器时间）").isEqualTo(wall(due));
    assertThat(it.get("overdue").asBoolean()).isFalse();
    assertThat(it.get("link").asString()).isEqualTo("/approvals");

    Who blind = who(role("todo_nosp", "KH-01", "XT-08"), "没有审批权限");
    assertThat(sources(todos(blind))).doesNotContain("APPROVAL");
    assertThat(sources(todos(sa))).as("两张都是超管自己发起的，自己领不了").doesNotContain("APPROVAL");

    // 过了截止：服务器判超时
    clock.set(due.toInstant(ZoneOffset.UTC).plusSeconds(1));
    can = relogin(can);
    JsonNode late = of(todos(can), "APPROVAL").get(0);
    assertThat(late.get("overdue").asBoolean()).isTrue();
    assertThat(late.get("dueAt").asString()).isEqualTo(wall(due));
  }

  @Test
  @DisplayName("来源 2 没绑 2FA：有 XT-01 的人看到每个没绑的员工一条（已邀请的截止 = 邀请到期、2FA 被重置的截止 = 重置后 24 小时、过了算超时），链接到员工详情；已禁用的不算；没有 XT-01 看不到")
  void 没绑2FA待办() throws Exception {
    Staff invited = staff("cs", "已邀请没绑", "INVITED");
    LocalDateTime inviteExp = LocalDateTime.ofInstant(T0, ZoneOffset.UTC).plusHours(72);
    jdbc.update("INSERT INTO staff_invite (token_hash, staff_id, created_at, expires_at) VALUES (?, ?, ?, ?)", String.format("%064d", invited.id()),
        invited.id(), LocalDateTime.ofInstant(T0, ZoneOffset.UTC), inviteExp);
    Staff reset = staff("cs", "重置了没绑");
    LocalDateTime resetAt = LocalDateTime.ofInstant(T0, ZoneOffset.UTC).minusHours(30);
    jdbc.update("UPDATE staff SET totp_secret_enc = NULL, totp_reset_at = ? WHERE id = ?", resetAt, reset.id());
    Staff disabled = staff("cs", "禁用了没绑", "DISABLED");
    jdbc.update("UPDATE staff SET totp_secret_enc = NULL WHERE id = ?", disabled.id());

    Who can = who(role("todo_staff", "XT-01"), "管员工的");
    JsonNode b = todos(can);
    JsonNode i1 = byLink(b, "/staff/" + invited.id());
    assertThat(i1.get("source").asString()).isEqualTo("STAFF_2FA");
    assertThat(i1.get("titleZh").asString()).isEqualTo("员工\"已邀请没绑\"还没绑 2FA");
    assertThat(i1.get("titleEn").asString()).isEqualTo("Staff \"已邀请没绑\" has not set up 2FA yet");
    assertThat(i1.get("dueAt").asString()).isEqualTo(wall(inviteExp));
    assertThat(i1.get("overdue").asBoolean()).isFalse();
    JsonNode i2 = byLink(b, "/staff/" + reset.id());
    assertThat(i2.get("titleZh").asString()).isEqualTo("员工\"重置了没绑\"还没绑 2FA");
    assertThat(i2.get("dueAt").asString()).isEqualTo(wall(resetAt.plusHours(24)));
    assertThat(i2.get("overdue").asBoolean()).as("重置满 24 小时还没绑").isTrue();
    assertThat(b.get("items").valueStream().filter(n -> n.get("link").asString().equals("/staff/" + disabled.id())).toList()).as("已禁用的不算").isEmpty();
    assertThat(b.get("items").valueStream().filter(n -> n.get("link").asString().equals("/staff/" + can.id())).toList()).as("绑了 2FA 的不算").isEmpty();

    Who blind = who(role("todo_nostaff", "XT-08", "XT-04"), "看审计的");
    assertThat(sources(todos(blind))).doesNotContain("STAFF_2FA");
  }

  @Test
  @DisplayName("来源 2 没绑 2FA（PR #26 联合审查 🟢4）：已邀请但邀请链接全被作废的，标题是\"请重发邀请\"、没有截止；看的人重发不了（对方是超管、自己不是）就不给；真的重发邀请以后回到\"还没绑 2FA\"、截止 = 新链接到期")
  void 邀请链接全作废的待办能处理() throws Exception {
    LocalDateTime t0 = LocalDateTime.ofInstant(T0, ZoneOffset.UTC);
    Staff cs = staff("cs", "链接全作废", "INVITED");
    jdbc.update("INSERT INTO staff_invite (token_hash, staff_id, created_at, expires_at, revoked_at) VALUES (?, ?, ?, ?, ?)", String.format("r%063d", cs.id()),
        cs.id(), t0.minusHours(1), t0.plusHours(71), t0.minusMinutes(30));
    Staff sa = staff("sa", "超管链接全作废", "INVITED");
    jdbc.update("INSERT INTO staff_invite (token_hash, staff_id, created_at, expires_at, revoked_at) VALUES (?, ?, ?, ?, ?)", String.format("r%063d", sa.id()),
        sa.id(), t0.minusHours(1), t0.plusHours(71), t0.minusMinutes(30));

    Who hr = who(role("todo_resend", "XT-01"), "管员工不是超管");
    JsonNode b = todos(hr);
    JsonNode it = byLink(b, "/staff/" + cs.id());
    assertThat(it.get("source").asString()).isEqualTo("STAFF_2FA");
    assertThat(it.get("titleZh").asString()).isEqualTo("员工\"链接全作废\"没有有效的邀请链接，请重发邀请");
    assertThat(it.get("titleEn").asString()).isEqualTo("Staff \"链接全作废\" has no valid invite link; resend the invite");
    assertThat(it.get("dueAt").isNull()).as("没有截止").isTrue();
    assertThat(it.get("overdue").asBoolean()).isFalse();
    assertThat(b.get("items").valueStream().filter(n -> n.get("link").asString().equals("/staff/" + sa.id())).toList())
        .as("对方是超管、看的人不是超管：重发不了，不给这条").isEmpty();

    Who boss = who("sa", "看待办的超管");
    assertThat(byLink(todos(boss), "/staff/" + sa.id()).get("titleZh").asString()).as("超管能重发，给").isEqualTo("员工\"超管链接全作废\"没有有效的邀请链接，请重发邀请");

    // 照着待办去员工页重发邀请：这条变回"还没绑 2FA"，截止 = 新链接到期（72 小时）
    postJson("/api/admin/staff/" + cs.id() + "/resend-invite", OFFICE_IP, Map.of("reason", "链接作废了重发", "confirm", true), hr.c()).andExpect(status().isOk());
    LocalDateTime exp = jdbc.queryForObject("SELECT MAX(expires_at) FROM staff_invite WHERE staff_id = ? AND revoked_at IS NULL AND used_at IS NULL",
        LocalDateTime.class, cs.id());
    JsonNode after = byLink(todos(hr), "/staff/" + cs.id());
    assertThat(after.get("titleZh").asString()).isEqualTo("员工\"链接全作废\"还没绑 2FA");
    assertThat(after.get("dueAt").asString()).isEqualTo(wall(exp));
  }

  @Test
  @DisplayName("来源 3 提醒邮箱（D4-c 接上）：有 XT-04 的人看到\"提醒邮箱有 N 类没填\"，N 随填的类别减少，6 类都填了就没有这一条；没有 XT-04 看不到")
  void 提醒邮箱待办() throws Exception {
    Who can = who(role("todo_alert", "XT-04"), "管提醒邮箱的");
    List<JsonNode> l = of(todos(can), "ALERT_MAIL");
    assertThat(l).hasSize(1);
    assertThat(l.get(0).get("titleZh").asString()).isEqualTo("提醒邮箱有 6 类没填，这类提醒发不出去");
    assertThat(l.get(0).get("titleEn").asString()).isEqualTo("6 alert categories have no recipient; those alerts cannot be sent");
    assertThat(l.get(0).get("dueAt").isNull()).isTrue();
    assertThat(l.get(0).get("overdue").asBoolean()).isFalse();
    assertThat(l.get(0).get("link").asString()).isEqualTo("/settings/alert-recipients");

    List<String> cats = List.of("MT5", "RECON", "UNK", "NORULE", "PAYOUT", "SIG");
    for (int i = 0; i < cats.size(); i++) {
      postJson("/api/admin/alert-recipients", OFFICE_IP, Map.of("category", cats.get(i), "email", "x" + i + "@example.test"), can.c()).andExpect(status().isOk());
      List<JsonNode> now = of(todos(can), "ALERT_MAIL");
      int left = cats.size() - i - 1;
      if (left == 0) assertThat(now).as("6 类都填了").isEmpty();
      else assertThat(now).singleElement().extracting(n -> n.get("titleZh").asString()).isEqualTo("提醒邮箱有 " + left + " 类没填，这类提醒发不出去");
    }
    jdbc.update("DELETE FROM alert_recipient WHERE category = 'SIG'");
    assertThat(of(todos(can), "ALERT_MAIL")).singleElement().extracting(n -> n.get("titleEn").asString())
        .isEqualTo("1 alert category has no recipient; those alerts cannot be sent");

    Who blind = who(role("todo_noalert", "KH-01", "XT-01", "ZJ-02"), "普通客服");
    assertThat(sources(todos(blind))).doesNotContain("ALERT_MAIL");
  }

  @Test
  @DisplayName("排序：按截止升序（已超时的在最前），没有截止的排最后；三个来源都有权限的人（含超管）都看得到三种")
  void 排序和超管() throws Exception {
    Who sa = who("sa", "排序超管");
    post("/api/admin/approvals/test", sa, Map.of("summary", "排序用")).andExpect(status().isOk());
    Staff reset = staff("cs", "排序重置");
    jdbc.update("UPDATE staff SET totp_secret_enc = NULL, totp_reset_at = ? WHERE id = ?", LocalDateTime.ofInstant(T0, ZoneOffset.UTC).minusHours(30), reset.id());
    Who all = who(role("todo_all", "SP-01", "XT-01", "XT-04"), "样样都有");
    JsonNode b = todos(all);
    List<String> mine = new ArrayList<>();
    for (JsonNode n : b.get("items")) {
      String link = n.get("link").asString();
      if (link.equals("/staff/" + reset.id()) || link.equals("/approvals") || link.equals("/settings/alert-recipients")) mine.add(link);
    }
    assertThat(mine).containsExactly("/staff/" + reset.id(), "/approvals", "/settings/alert-recipients");
    // 整个列表：有截止的按截止升序，没有截止的都在后面
    List<String> dues = b.get("items").valueStream().map(n -> n.get("dueAt").isNull() ? null : n.get("dueAt").asString()).toList();
    int firstNull = dues.indexOf(null);
    List<String> withDue = firstNull < 0 ? dues : dues.subList(0, firstNull);
    assertThat(withDue).isSorted();
    if (firstNull >= 0) assertThat(dues.subList(firstNull, dues.size())).containsOnlyNulls();
    assertThat(b.get("now").asString()).isEqualTo(wall(LocalDateTime.ofInstant(T0, ZoneOffset.UTC)));

    Who other = who(role("todo_sp2", "SP-01"), "另一个能审的");
    assertThat(sources(todos(sa))).contains("STAFF_2FA", "ALERT_MAIL").doesNotContain("APPROVAL");
    assertThat(sources(todos(other))).containsExactly("APPROVAL");
  }

  @Test
  @DisplayName("看板：没有 ZJ-02 是 403；有 ZJ-02 拿到 4 张卡（位置固定；crm-proto-gap#1 起接上日报：就绪、数字不是 null、带近 7 天）、近 7 天每天的数，超管也能看")
  void 看板只给ZJ02() throws Exception {
    Who blind = who(role("todo_no_zj", "KH-01", "XT-01", "XT-04", "SP-01"), "没日报权限");
    getAs("/api/admin/home/dashboard", OFFICE_IP, blind.c()).andExpect(status().isForbidden());

    Who can = who(role("todo_zj", "ZJ-02"), "看日报的");
    JsonNode b = body(getAs("/api/admin/home/dashboard", OFFICE_IP, can.c()).andExpect(status().isOk()));
    assertThat(b.get("source").asString()).isEqualTo("DAILY_REPORT");
    assertThat(b.get("ready").asBoolean()).isTrue();
    assertThat(b.get("snapshotAt").isNull()).isFalse();
    assertThat(b.get("days")).hasSize(7);
    assertThat(b.get("cards").valueStream().map(c -> c.get("key").asString()).toList()).containsExactly("deposit", "withdrawal", "netDeposit", "registrations");
    assertThat(b.get("cards").valueStream().map(c -> c.get("titleZh").asString()).toList()).containsExactly("今天入金", "今天出金", "今天净入金", "今天新注册");
    for (JsonNode c : b.get("cards")) {
      assertThat(c.get("value").isNull()).as(c.get("key").asString()).isFalse();
      assertThat(c.get("sum7").isNull()).as(c.get("key").asString()).isFalse();
    }
    assertThat(sources(todos(can))).as("只有 ZJ-02 的人没有待办").isEmpty();

    getAs("/api/admin/home/dashboard", OFFICE_IP, who("sa", "超管看看板").c()).andExpect(status().isOk());
  }

  @Test
  @DisplayName("D4-3 去处理的按钮文字：每个来源给中英两份（审批\"去审批中心领取\"、没绑 2FA\"去员工与角色\"、邀请链接全作废\"去重发邀请\"、提醒邮箱\"去填提醒邮箱\"），前端照抄不拼")
  void 去处理按钮文字() throws Exception {
    Who sa = who("sa", "按钮超管");
    post("/api/admin/approvals/test", sa, Map.of("summary", "按钮用")).andExpect(status().isOk());
    Staff reset = staff("cs", "按钮重置");
    jdbc.update("UPDATE staff SET totp_secret_enc = NULL, totp_reset_at = ? WHERE id = ?", LocalDateTime.ofInstant(T0, ZoneOffset.UTC).minusHours(1), reset.id());
    LocalDateTime t0 = LocalDateTime.ofInstant(T0, ZoneOffset.UTC);
    Staff voided = staff("cs", "按钮作废", "INVITED");
    jdbc.update("INSERT INTO staff_invite (token_hash, staff_id, created_at, expires_at, revoked_at) VALUES (?, ?, ?, ?, ?)", String.format("b%063d", voided.id()),
        voided.id(), t0.minusHours(1), t0.plusHours(71), t0.minusMinutes(30));
    Who all = who(role("todo_btn", "SP-01", "XT-01", "XT-04"), "按钮样样有");
    JsonNode b = todos(all);
    JsonNode ap = byLink(b, "/approvals");
    assertThat(List.of(ap.get("actionZh").asString(), ap.get("actionEn").asString())).containsExactly("去审批中心领取", "Go to approvals");
    JsonNode tf = byLink(b, "/staff/" + reset.id());
    assertThat(List.of(tf.get("actionZh").asString(), tf.get("actionEn").asString())).containsExactly("去员工与角色", "Go to staff");
    JsonNode vo = byLink(b, "/staff/" + voided.id());
    assertThat(List.of(vo.get("actionZh").asString(), vo.get("actionEn").asString())).containsExactly("去重发邀请", "Resend the invite");
    JsonNode al = byLink(b, "/settings/alert-recipients");
    assertThat(List.of(al.get("actionZh").asString(), al.get("actionEn").asString())).containsExactly("去填提醒邮箱", "Add alert recipients");
  }
}
