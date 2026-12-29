package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.notify.api.TemplateKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * 设置 › 提醒邮箱（第 1 批 D4-c；需求 08 的 R-08-12、AC-08-56，32 的 E-32；技术方案 09 的 9.3、04 的 4.9）。
 *
 * <p>被拒的请求一律核"没有副作用"：表的行数、这类对象的审计条数、发件箱条数都和被拒之前一样（项目地图第 22 条做法、check-rejection-side-effects）。
 * 审计按 object_type + object_id 查（问题索引"按 object_id 查审计撞号"）。
 */
class AlertRecipientTest extends ApprovalTestSupport {
  static final String URL = "/api/admin/alert-recipients";
  static final int EMAIL_MAX = 254;
  /** application-test.yml 里的 SECURITY_ALERT_EMAILS */
  static final List<String> SECURITY = List.of("alert1@example.test", "alert2@example.test");
  static final List<String> CATEGORIES = List.of("MT5", "RECON", "UNK", "NORULE", "PAYOUT", "SIG");

  private int seq;

  /** 只带给定权限点的角色（内置角色的权限表会变，用例不靠它），返回角色代码 */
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

  long rows() {
    return count("SELECT COUNT(*) FROM alert_recipient");
  }

  long auditRows() {
    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'alert_recipient'");
  }

  long outbox() {
    return count("SELECT COUNT(*) FROM mail_outbox");
  }

  long mailId() {
    return count("SELECT COALESCE(MAX(id), 0) FROM mail_outbox");
  }

  /** 某个 id 之后发件箱里这一种信的收件人（按 id 排） */
  List<String> recipients(String kind, long afterId) {
    return jdbc.queryForList("SELECT to_addr FROM mail_outbox WHERE kind = ? AND id > ? ORDER BY id", String.class, kind, afterId);
  }

  ResultActions addMail(Who w, String category, String email) throws Exception {
    return postJson(URL, OFFICE_IP, Map.of("category", category, "email", email), w.c());
  }

  long addMailOk(Who w, String category, String email) throws Exception {
    return body(addMail(w, category, email).andExpect(status().isOk())).get("id").asLong();
  }

  ResultActions delMail(Who w, long id) throws Exception {
    return mvc.perform(delete(URL + "/" + id).cookie(w.c()).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }));
  }

  ResultActions retryMail(Who w, long id) throws Exception {
    return postJson(URL + "/" + id + "/retry", OFFICE_IP, Map.of(), w.c());
  }

  JsonNode listMails(Who w) throws Exception {
    return body(getAs(URL, OFFICE_IP, w.c()).andExpect(status().isOk()));
  }

  /** 列表里某一行的测试邮件状态 */
  String testStatus(Who w, long id) throws Exception {
    for (JsonNode c : listMails(w).get("categories")) for (JsonNode e : c.get("emails")) if (e.get("id").asLong() == id) return e.get("testStatus").asString();
    throw new AssertionError("列表里没有 " + id);
  }

  /** 一条审计（按对象类型 + 对象号 + 动作），列名 → 值 */
  Map<String, Object> auditOf(long id, String action) {
    List<Map<String, Object>> l = jdbc.queryForList("SELECT actor_type, actor_id, category, action, before_json, after_json, extra_json, ip, high_risk"
        + " FROM audit_log WHERE object_type = 'alert_recipient' AND object_id = ? AND action = ?", String.valueOf(id), action);
    assertThat(l).as("审计 %s %s", id, action).hasSize(1);
    return l.get(0);
  }

  static Map<String, Object> json(Object v) throws Exception {
    if (v == null) return null;
    Map<String, Object> m = new HashMap<>();
    JSON.readTree(v.toString()).properties().forEach(e -> m.put(e.getKey(), e.getValue().isNumber() ? (Object) e.getValue().asLong() : e.getValue().asString()));
    return m;
  }

  Who keeper(String name) throws Exception {
    return who(role("alert_keeper", "XT-04"), name);
  }

  @Test
  @DisplayName("权限：没有 XT-04 看、加、删、重发一律 403，什么都不写；有 XT-04 看到 6 类（固定顺序、一开始都空）、安全类收件人（只读，来自环境变量）、邮箱上限")
  void 权限和页面结构() throws Exception {
    Who can = keeper("管提醒邮箱");
    long id = addMailOk(can, "MT5", "keep@example.test");
    jdbc.update("UPDATE mail_outbox SET status = 'FAILED' WHERE id = (SELECT test_mail_id FROM alert_recipient WHERE id = ?)", id);
    Who blind = who(role("alert_plain", "KH-01", "XT-01", "XT-08"), "看不到提醒邮箱");
    long rows = rows();
    long audits = auditRows();
    long mails = outbox();
    getAs(URL, OFFICE_IP, blind.c()).andExpect(status().isForbidden());
    addMail(blind, "MT5", "x@example.test").andExpect(status().isForbidden());
    assertThat(rows()).isEqualTo(rows);
    assertThat(auditRows()).isEqualTo(audits);
    assertThat(outbox()).isEqualTo(mails);
    delMail(blind, id).andExpect(status().isForbidden());
    assertThat(rows()).isEqualTo(rows);
    assertThat(auditRows()).isEqualTo(audits);
    assertThat(outbox()).isEqualTo(mails);
    retryMail(blind, id).andExpect(status().isForbidden());
    assertThat(rows()).isEqualTo(rows);
    assertThat(auditRows()).isEqualTo(audits);
    assertThat(outbox()).isEqualTo(mails);

    jdbc.update("DELETE FROM alert_recipient");
    JsonNode b = listMails(can);
    List<String> keys = new ArrayList<>();
    for (JsonNode c : b.get("categories")) {
      keys.add(c.get("key").asString());
      assertThat(c.get("emails").size()).as(c.get("key").asString()).isZero();
    }
    assertThat(keys).containsExactlyElementsOf(CATEGORIES);
    assertThat(b.get("categories").get(0).get("nameZh").asString()).isEqualTo("MT5 异常");
    assertThat(b.get("categories").get(5).get("nameEn").asString()).isEqualTo("TopUP callback signature failures");
    assertThat(b.get("securityEmails").valueStream().map(JsonNode::asString).toList()).containsExactlyElementsOf(SECURITY);
    assertThat(b.get("emailMax").asInt()).isEqualTo(EMAIL_MAX);
    // 超管有全部权限点，也能看
    getAs(URL, OFFICE_IP, who("sa", "超管看提醒邮箱").c()).andExpect(status().isOk());
  }

  @Test
  @DisplayName("R-08-12 输入上限：邮箱刚好 254 个字能存（列长也是 254），255 个字 400，被拒的什么都不写")
  void R_08_12_邮箱长度上限() throws Exception {
    Who can = keeper("管提醒邮箱长度");
    assertThat(count("SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()"
        + " AND TABLE_NAME = 'alert_recipient' AND COLUMN_NAME = 'email'")).isEqualTo(EMAIL_MAX);
    String at254 = "a".repeat(60) + "@" + "b".repeat(EMAIL_MAX - 60 - 1 - 5) + ".test";
    assertThat(at254).hasSize(EMAIL_MAX);
    long id = addMailOk(can, "MT5", at254);
    assertThat(jdbc.queryForObject("SELECT email FROM alert_recipient WHERE id = ?", String.class, id)).isEqualTo(at254);

    String at255 = "a".repeat(60) + "@" + "b".repeat(EMAIL_MAX - 60 - 5) + ".test";
    assertThat(at255).hasSize(EMAIL_MAX + 1);
    long rows = rows();
    long audits = auditRows();
    long mails = outbox();
    addMail(can, "MT5", at255).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EMAIL_INVALID"));
    assertThat(rows()).as("被拒的请求不写表").isEqualTo(rows);
    assertThat(auditRows()).as("被拒的请求不写审计").isEqualTo(audits);
    assertThat(outbox()).as("被拒的请求不发信").isEqualTo(mails);
  }

  @Test
  @DisplayName("R-08-12 格式不对当场 400 EMAIL_INVALID（没有 @、没有点、中间有空格、全角字、本地部分超过 64、空的）；类别不对 400 CATEGORY_INVALID；都不写任何东西")
  void R_08_12_格式和类别() throws Exception {
    Who can = keeper("管提醒邮箱格式");
    long rows = rows();
    long audits = auditRows();
    long mails = outbox();
    for (String bad : List.of("not-an-email", "a@b", "a b@example.test", "运维@例子.中国", "a".repeat(65) + "@example.test", "   ", "a@@example.test")) {
      addMail(can, "MT5", bad).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EMAIL_INVALID"));
      assertThat(rows()).as(bad).isEqualTo(rows);
      assertThat(auditRows()).as(bad).isEqualTo(audits);
      assertThat(outbox()).as(bad).isEqualTo(mails);
    }
    for (String bad : List.of("SECURITY", "", "mt6")) {
      addMail(can, bad, "ok@example.test").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CATEGORY_INVALID"));
      assertThat(rows()).as(bad).isEqualTo(rows);
      assertThat(auditRows()).as(bad).isEqualTo(audits);
      assertThat(outbox()).as(bad).isEqualTo(mails);
    }
  }

  @Test
  @DisplayName("🟡1 大小写：存小写；大小写不同、前后带空格的同一个地址在同一类里算重复 409 DUPLICATE，什么都不写；别的类可以再加")
  void 邮箱大小写算同一个() throws Exception {
    Who can = keeper("管提醒邮箱大小写");
    long before = mailId();
    long id = addMailOk(can, "MT5", "Ops.Team@Example.TEST");
    assertThat(jdbc.queryForObject("SELECT email FROM alert_recipient WHERE id = ?", String.class, id)).isEqualTo("ops.team@example.test");
    assertThat(recipients("ALERT_TEST", before)).containsExactly("ops.team@example.test");
    long rows = rows();
    long audits = auditRows();
    long mails = outbox();
    for (String same : List.of("ops.team@example.test", "OPS.TEAM@EXAMPLE.TEST", "  Ops.Team@example.test ")) {
      addMail(can, "MT5", same).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DUPLICATE"));
      assertThat(rows()).as(same).isEqualTo(rows);
      assertThat(auditRows()).as(same).isEqualTo(audits);
      assertThat(outbox()).as(same).isEqualTo(mails);
    }
    addMailOk(can, "RECON", "OPS.TEAM@example.test");
    assertThat(jdbc.queryForList("SELECT email FROM alert_recipient ORDER BY id", String.class)).containsExactly("ops.team@example.test", "ops.team@example.test");
  }

  @Test
  @DisplayName("AC-08-03 AC-08-08 E-32、R-08-12：新加的发一封测试邮件\"已加入 crm 提醒\"；状态取发件箱那封信——发送中 / 已发 / 发送失败；发送失败邮箱照样保存，能重发，重发后回到发送中")
  void E_32_测试邮件三种状态和重发() throws Exception {
    Who can = keeper("管提醒邮箱测试信");
    long before = mailId();
    JsonNode added = body(addMail(can, "UNK", "first@example.test").andExpect(status().isOk()));
    long id = added.get("id").asLong();
    assertThat(added.get("testStatus").asString()).as("刚排进发件箱").isEqualTo("PENDING");
    assertThat(recipients("ALERT_TEST", before)).containsExactly("first@example.test");
    long mail1 = count("SELECT test_mail_id FROM alert_recipient WHERE id = ?", id);
    assertThat(jdbc.queryForObject("SELECT subject FROM mail_outbox WHERE id = ?", String.class, mail1)).isEqualTo("已加入 crm 提醒 / Added to crm alerts");
    assertThat(testStatus(can, id)).isEqualTo("PENDING");
    jdbc.update("UPDATE mail_outbox SET status = 'SENDING' WHERE id = ?", mail1);
    assertThat(testStatus(can, id)).as("发送中（SENDING）也算发送中").isEqualTo("PENDING");
    jdbc.update("UPDATE mail_outbox SET status = 'PENDING' WHERE id = ?", mail1);

    // 已发：真的经发件箱发出去（测试 SMTP 收到）
    sender.flush();
    assertThat(testStatus(can, id)).isEqualTo("SENT");
    assertThat(mailsTo("first@example.test")).hasSize(1);
    long rows = rows();
    long audits = auditRows();
    long mails = outbox();
    retryMail(can, id).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NOT_FAILED"));
    assertThat(rows()).isEqualTo(rows);
    assertThat(auditRows()).as("已发的不能重发，不记审计").isEqualTo(audits);
    assertThat(outbox()).as("已发的不能重发，不再排信").isEqualTo(mails);

    // 发送失败：邮箱照样在，状态是发送失败
    long id2 = addMailOk(can, "UNK", "second@example.test");
    long mail2 = count("SELECT test_mail_id FROM alert_recipient WHERE id = ?", id2);
    long audits1 = auditRows();
    long mails1 = outbox();
    retryMail(can, id2).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NOT_FAILED"));
    assertThat(auditRows()).as("发送中的不能重发（会重复）").isEqualTo(audits1);
    assertThat(outbox()).isEqualTo(mails1);
    jdbc.update("UPDATE mail_outbox SET status = 'FAILED' WHERE id = ?", mail2);
    assertThat(testStatus(can, id2)).isEqualTo("FAILED");
    assertThat(count("SELECT COUNT(*) FROM alert_recipient WHERE id = ?", id2)).as("发不出去邮箱照样保存").isOne();

    // 重发：排一封新的测试邮件，状态回到发送中，记一条重发审计（不是高危）
    long beforeRetry = mailId();
    JsonNode r = body(retryMail(can, id2).andExpect(status().isOk()));
    assertThat(r.get("testStatus").asString()).isEqualTo("PENDING");
    assertThat(recipients("ALERT_TEST", beforeRetry)).containsExactly("second@example.test");
    assertThat(recipients("ALERT_CHANGED", beforeRetry)).as("重发不是改收件人，不发安全提醒").isEmpty();
    long mail3 = count("SELECT test_mail_id FROM alert_recipient WHERE id = ?", id2);
    assertThat(mail3).isGreaterThan(mail2);
    assertThat(testStatus(can, id2)).isEqualTo("PENDING");
    Map<String, Object> a = auditOf(id2, "重发测试邮件");
    assertThat(a.get("high_risk")).isEqualTo(false);
    assertThat(json(a.get("extra_json"))).isEqualTo(Map.of("category", "UNK", "email", "second@example.test"));
    sender.flush();
    assertThat(testStatus(can, id2)).isEqualTo("SENT");
    assertThat(mailsTo("second@example.test")).hasSize(1);

    // 删掉了的重发 404，什么都不写
    long gone = id2 + 1_000_000;
    long rows2 = rows();
    long audits2 = auditRows();
    long mails2 = outbox();
    retryMail(can, gone).andExpect(status().isNotFound());
    assertThat(rows()).isEqualTo(rows2);
    assertThat(auditRows()).isEqualTo(audits2);
    assertThat(outbox()).isEqualTo(mails2);
  }

  @Test
  @DisplayName("AC-08-03 添加：高危审计（改后 = 类别 + 邮箱，这一类现在几个）；安全提醒\"提醒收件人被改\"发给 SECURITY_ALERT_EMAILS 和这一类改之前的收件人（不含别的类、不含新加的）")
  void 添加的审计和安全提醒收件人() throws Exception {
    Who can = keeper("管提醒邮箱添加");
    addMailOk(can, "MT5", "a@example.test");
    addMailOk(can, "MT5", "b@example.test");
    addMailOk(can, "RECON", "other@example.test");
    long before = mailId();
    long id = addMailOk(can, "MT5", "C@example.test");

    Map<String, Object> a = auditOf(id, "添加提醒邮箱");
    assertThat(a.get("actor_type")).isEqualTo("STAFF");
    assertThat(((Number) a.get("actor_id")).longValue()).isEqualTo(can.id());
    assertThat(a.get("category")).isEqualTo("系统");
    assertThat(a.get("high_risk")).isEqualTo(true);
    assertThat(a.get("ip")).isEqualTo(OFFICE_IP);
    assertThat(a.get("before_json")).isNull();
    assertThat(json(a.get("after_json"))).isEqualTo(Map.of("category", "MT5", "email", "c@example.test"));
    assertThat(json(a.get("extra_json"))).isEqualTo(Map.of("total", 3L));

    assertThat(recipients("ALERT_CHANGED", before)).containsExactly("alert1@example.test", "alert2@example.test", "a@example.test", "b@example.test");
    assertThat(recipients("ALERT_TEST", before)).containsExactly("c@example.test");
    String body = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'ALERT_CHANGED' AND id > ? ORDER BY id LIMIT 1", String.class, before);
    assertThat(body).contains("在「MT5 异常」添加了提醒收件人 c@example.test").contains("added the alert recipient c@example.test for MT5 alerts");

    // 第一类第一个：改之前没有收件人，只发给安全提醒收件人
    long before2 = mailId();
    addMailOk(can, "SIG", "first@example.test");
    assertThat(recipients("ALERT_CHANGED", before2)).containsExactlyElementsOf(SECURITY);
  }

  @Test
  @DisplayName("删除：高危审计（改前 = 类别 + 邮箱，这一类还剩几个）；安全提醒发给 SECURITY_ALERT_EMAILS 和改之前的收件人（含被删的那个），不发测试邮件")
  void 删除的审计和安全提醒收件人() throws Exception {
    Who can = keeper("管提醒邮箱删除");
    addMailOk(can, "PAYOUT", "a@example.test");
    long b = addMailOk(can, "PAYOUT", "b@example.test");
    addMailOk(can, "PAYOUT", "c@example.test");
    addMailOk(can, "NORULE", "other@example.test");
    long before = mailId();
    delMail(can, b).andExpect(status().isOk());
    assertThat(jdbc.queryForList("SELECT email FROM alert_recipient WHERE category = 'PAYOUT' ORDER BY id", String.class))
        .containsExactly("a@example.test", "c@example.test");

    Map<String, Object> a = auditOf(b, "删除提醒邮箱");
    assertThat(((Number) a.get("actor_id")).longValue()).isEqualTo(can.id());
    assertThat(a.get("high_risk")).isEqualTo(true);
    assertThat(a.get("ip")).isEqualTo(OFFICE_IP);
    assertThat(json(a.get("before_json"))).isEqualTo(Map.of("category", "PAYOUT", "email", "b@example.test"));
    assertThat(a.get("after_json")).isNull();
    assertThat(json(a.get("extra_json"))).isEqualTo(Map.of("total", 2L));

    assertThat(recipients("ALERT_CHANGED", before)).containsExactly("alert1@example.test", "alert2@example.test", "a@example.test", "b@example.test",
        "c@example.test");
    assertThat(recipients("ALERT_TEST", before)).isEmpty();
    String body = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'ALERT_CHANGED' AND id > ? ORDER BY id LIMIT 1", String.class, before);
    assertThat(body).contains("在「出金付款异常」删除了提醒收件人 b@example.test").contains("removed the alert recipient b@example.test for Payout failures");

    // 删不存在的：404，什么都不写
    long rows = rows();
    long audits = auditRows();
    long mails = outbox();
    delMail(can, b).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
    assertThat(rows()).isEqualTo(rows);
    assertThat(auditRows()).isEqualTo(audits);
    assertThat(outbox()).isEqualTo(mails);
  }

  @Test
  @DisplayName("AC-08-56：6 类每一类只剩 1 个时删它，409 LAST_ONE\"每类至少留 1 个邮箱\"；那一行还在、不记审计、不发信")
  void AC_08_56_每类删最后一个409() throws Exception {
    Who can = keeper("管提醒邮箱最后一个");
    for (String c : CATEGORIES) {
      long id = addMailOk(can, c, "only-" + c.toLowerCase() + "@example.test");
      long rows = rows();
      long audits = auditRows();
      long mails = outbox();
      delMail(can, id).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LAST_ONE"))
          .andExpect(jsonPath("$.message").value("每类至少留 1 个邮箱"));
      assertThat(rows()).as(c + "：409 不能删掉最后一行").isEqualTo(rows);
      assertThat(count("SELECT COUNT(*) FROM alert_recipient WHERE id = ?", id)).as(c).isOne();
      assertThat(auditRows()).as(c + "：被拒不写审计").isEqualTo(audits);
      assertThat(outbox()).as(c + "：被拒不发信").isEqualTo(mails);
    }
  }

  @Test
  @DisplayName("AC-08-56 并发：同一类只剩 2 个，两个人同时各删一个（闸门先锁住这一类、两个请求都排上队再放），5 轮每轮只有一个成功、另一个 409 LAST_ONE，最后剩 1 个")
  void AC_08_56_并发删到最后一个只成功一个() throws Exception {
    Who can = keeper("并发删一");
    Who can2 = keeper("并发删二");
    for (int round = 0; round < 5; round++) {
      jdbc.update("DELETE FROM alert_recipient");
      long a = addMailOk(can, "PAYOUT", "a" + round + "@example.test");
      long b = addMailOk(can, "PAYOUT", "b" + round + "@example.test");
      long audits = auditRows();
      long alerts = count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'ALERT_CHANGED'");
      List<Res> r = race("SELECT id FROM alert_recipient WHERE category = ? FOR UPDATE", "PAYOUT", () -> delMail(can, a).andReturn(),
          () -> delMail(can2, b).andReturn());
      assertThat(r.stream().map(Res::toString).sorted().toList()).as("第 %d 轮", round).containsExactly("200 OK", "409 LAST_ONE");
      assertThat(rows()).as("第 %d 轮：最后必须还剩一行", round).isOne();
      assertThat(auditRows()).as("第 %d 轮：只有成功的那次记审计", round).isEqualTo(audits + 1);
      assertThat(count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'ALERT_CHANGED'")).as("第 %d 轮：只有成功的那次发安全提醒", round)
          .isEqualTo(alerts + SECURITY.size() + 2);
    }
  }

  @Test
  @DisplayName("并发加同一个邮箱：闸门先占住这个唯一键、两个请求都排上队再放，5 轮每轮只有一个成功、另一个 409 DUPLICATE，表里只有一行、只记一条审计")
  void 并发加同一个邮箱只成功一个() throws Exception {
    Who can = keeper("并发加一");
    Who can2 = keeper("并发加二");
    for (int round = 0; round < 5; round++) {
      jdbc.update("DELETE FROM alert_recipient");
      String email = "same" + round + "@example.test";
      long audits = auditRows();
      List<Res> r = race(c -> {
        try (var ps = c.prepareStatement("INSERT INTO alert_recipient (category, email, created_at) VALUES ('SIG', ?, UTC_TIMESTAMP(3))")) {
          ps.setString(1, email);
          ps.execute();
        }
      }, () -> addMail(can, "SIG", email).andReturn(), () -> addMail(can2, "SIG", email.toUpperCase()).andReturn());
      assertThat(r.stream().map(Res::toString).sorted().toList()).as("第 %d 轮", round).containsExactly("200 OK", "409 DUPLICATE");
      assertThat(jdbc.queryForList("SELECT email FROM alert_recipient", String.class)).as("第 %d 轮", round).containsExactly(email);
      assertThat(auditRows()).as("第 %d 轮", round).isEqualTo(audits + 1);
    }
  }

  /** 某个 id 之后的 ALERT_CHANGED：被加的那个邮箱 → 这封安全提醒的收件人（按 id 排） */
  Map<String, List<String>> changedByEmail(long afterId, String... added) {
    Map<String, List<String>> out = new HashMap<>();
    for (Map<String, Object> m : jdbc.queryForList("SELECT to_addr, body FROM mail_outbox WHERE kind = 'ALERT_CHANGED' AND id > ? ORDER BY id", afterId)) {
      String body = (String) m.get("body");
      List<String> hit = java.util.Arrays.stream(added).filter(e -> body.contains("添加了提醒收件人 " + e)).toList();
      assertThat(hit).as("每封安全提醒只说一个被加的邮箱：" + body).hasSize(1);
      out.computeIfAbsent(hit.get(0), k -> new ArrayList<>()).add((String) m.get("to_addr"));
    }
    return out;
  }

  @Test
  @DisplayName("并发往同一类加两个不同的邮箱（PR #26 联合审查 🟡4）：添加先锁住这一类，后到的排在先到的后面，\"改之前的收件人\"含先到的那个；这一类已有邮箱、还是空的两种各 5 轮，两个都成功，两封安全提醒的收件人精确")
  void 并发加两个不同邮箱改之前的收件人精确() throws Exception {
    Who can = keeper("并发加不同一");
    Who can2 = keeper("并发加不同二");
    for (int round = 0; round < 5; round++) {
      // 这一类已有 1 个：闸门锁住它，两个添加都排在闸门后面；放开后先排上的先做完，后一个看到 seed + x
      jdbc.update("DELETE FROM alert_recipient");
      String seed = "seed" + round + "@example.test";
      String x = "x" + round + "@example.test";
      String y = "y" + round + "@example.test";
      addMailOk(can, "SIG", seed);
      long before = mailId();
      List<Res> r = race("SELECT id FROM alert_recipient WHERE category = ? FOR UPDATE", "SIG", () -> addMail(can, "SIG", x).andReturn(),
          () -> addMail(can2, "SIG", y).andReturn());
      assertThat(r.stream().map(Res::toString).toList()).as("第 %d 轮（已有邮箱）", round).containsExactly("200 OK", "200 OK");
      Map<String, List<String>> got = changedByEmail(before, x, y);
      List<String> first = new ArrayList<>(SECURITY);
      first.add(seed);
      List<String> second = new ArrayList<>(first);
      second.add(x);
      assertThat(got).as("第 %d 轮（已有邮箱）：先排上的 x 改之前只有 seed，后到的 y 改之前是 seed + x", round).isEqualTo(Map.of(x, first, y, second));
      assertThat(jdbc.queryForList("SELECT email FROM alert_recipient WHERE category = 'SIG' ORDER BY id", String.class)).containsExactly(seed, x, y);

      // 这一类还是空的：闸门先插一行再回滚，两个添加都等它；放开后两边只锁得到"空位"，插入时 MySQL 判一方死锁，那一方整个重来、看到先提交的那个
      jdbc.update("DELETE FROM alert_recipient");
      String p = "p" + round + "@example.test";
      String q = "q" + round + "@example.test";
      long before2 = mailId();
      List<Res> r2 = race(c -> {
        try (var ps = c.prepareStatement("INSERT INTO alert_recipient (category, email, created_at) VALUES ('RECON', 'gate@example.test', UTC_TIMESTAMP(3))")) {
          ps.execute();
        }
      }, () -> addMail(can, "RECON", p).andReturn(), () -> addMail(can2, "RECON", q).andReturn());
      assertThat(r2.stream().map(Res::toString).toList()).as("第 %d 轮（空的一类）：两个都成功，不会被当成重复", round).containsExactly("200 OK", "200 OK");
      Map<String, List<String>> got2 = changedByEmail(before2, p, q);
      List<String> withP = new ArrayList<>(SECURITY);
      withP.add(p);
      List<String> withQ = new ArrayList<>(SECURITY);
      withQ.add(q);
      assertThat(got2).as("第 %d 轮（空的一类）：先提交的那个改之前没有人，后提交的改之前是先提交的那个", round)
          .isIn(Map.of(p, SECURITY, q, withP), Map.of(q, SECURITY, p, withQ));
      assertThat(jdbc.queryForList("SELECT email FROM alert_recipient WHERE category = 'RECON' ORDER BY email", String.class)).containsExactly(p, q);
    }
  }

  @Test
  @DisplayName("两个模板只读：属于安全类（editable = false），模板表里中英各一行第 1 版")
  void 模板只读() {
    assertThat(TemplateKey.ALERT_TEST.editable()).isFalse();
    assertThat(TemplateKey.ALERT_CHANGED.editable()).isFalse();
    assertThat(jdbc.queryForList("SELECT CONCAT(template_key, ':', lang, ':', version) FROM notify_template WHERE template_key IN ('ALERT_TEST', 'ALERT_CHANGED')"
        + " ORDER BY template_key, lang", String.class)).containsExactly("ALERT_CHANGED:en:1", "ALERT_CHANGED:zh:1", "ALERT_TEST:en:1", "ALERT_TEST:zh:1");
  }
}
