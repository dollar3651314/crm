package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * 设置 › 通知模板（第 1 批 D3b；说明书 32 的 TZ-3、TZ-4，技术方案 9.2，AC-32-05；D3 方案的坏值表、K1、K2）。真 MySQL + Redis。
 * 每个用例结束把改过的模板改回种子的文字（插一个新版本：表只增，不能删），别的测试类数邮件正文时不受影响。
 */
class TemplateAdminTest extends ConcurrencySupport {
  static final String URL = "/api/admin/mail-templates/";

  @Autowired
  TemplateMailer mailer;
  @Autowired
  app.crm.notify.api.Templates templates;

  Cookie sa;
  /** STAFF_CODE 种子的中英主题正文 */
  Map<String, String> seed;

  @BeforeEach
  void setUpTemplates() throws Exception {
    sa = login(staff("sa", "模板超管"), OFFICE_IP);
    seed = text("STAFF_CODE", 1);
  }

  @AfterEach
  void restoreTemplates() {
    pool.shutdownNow();
    for (TemplateKey k : TemplateKey.values()) {
      int max = version(k.name());
      if (max == 1 || text(k.name(), max).equals(text(k.name(), 1))) continue;
      for (String lang : List.of("zh", "en")) {
        jdbc.update("INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at)"
            + " SELECT template_key, lang, ?, subject, body, 'SYSTEM', NULL, UTC_TIMESTAMP(3) FROM notify_template WHERE template_key = ? AND lang = ? AND version = 1",
            max + 1, k.name(), lang);
      }
    }
  }

  int version(String key) {
    return jdbc.queryForObject("SELECT MAX(version) FROM notify_template WHERE template_key = ?", Integer.class, key);
  }

  /** 某一版的中英主题正文（zhSubject、zhBody、enSubject、enBody） */
  Map<String, String> text(String key, int v) {
    Map<String, String> m = new LinkedHashMap<>();
    jdbc.query("SELECT lang, subject, body FROM notify_template WHERE template_key = ? AND version = ?", rs -> {
      m.put(rs.getString(1) + "Subject", rs.getString(2));
      m.put(rs.getString(1) + "Body", rs.getString(3));
    }, key, v);
    return m;
  }

  long versions() {
    return count("SELECT COUNT(*) FROM notify_template");
  }

  long tplAudits() {
    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'template'");
  }

  long outbox() {
    return count("SELECT COUNT(*) FROM mail_outbox");
  }

  /** 保存请求体：草稿取 STAFF_CODE 种子，overrides 按 zhSubject / zhBody / enSubject / enBody 换掉 */
  Map<String, Object> draft(Map<String, String> base, Map<String, String> overrides, Integer baseVersion) {
    Map<String, String> t = new LinkedHashMap<>(base);
    t.putAll(overrides);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("zh", Map.of("subject", t.get("zhSubject"), "body", t.get("zhBody")));
    m.put("en", Map.of("subject", t.get("enSubject"), "body", t.get("enBody")));
    if (baseVersion != null) m.put("baseVersion", baseVersion);
    m.put("reason", "改文案");
    m.put("confirm", true);
    return m;
  }

  ResultActions save(String key, Map<String, Object> body) throws Exception {
    return postJson(URL + key, OFFICE_IP, body, sa);
  }

  ResultActions preview(String key, Map<String, Object> body) throws Exception {
    return postJson(URL + key + "/preview", OFFICE_IP, body, sa);
  }

  JsonNode get(String path, Cookie c) throws Exception {
    return body(getAs(path, OFFICE_IP, c).andExpect(status().isOk()));
  }

  @Test
  @DisplayName("列表、详情：全部模板键（STAFF_NEW 拆成两个），按目录顺序；详情带中英主题正文、版本、必须 / 可选变量、样例值")
  void 列表和详情() throws Exception {
    JsonNode list = get("/api/admin/mail-templates", sa).get("items");
    List<String> keys = new ArrayList<>();
    for (JsonNode r : list) keys.add(r.get("key").asString());
    assertThat(keys).containsExactly("STAFF_INVITE", "STAFF_CODE", "E49_REBOUND", "E49_RESET", "E49_ALERT", "STAFF_NEW", "STAFF_NEW_INIT", "STAFF_ROLE",
        "ROLE_PERMS", "CERT_EXPIRY", "CUST_CODE", "CUST_REGISTERED", "CUST_IB_NEW_CUSTOMER", "CUST_IB_NEW_REFERRAL", "CUST_KYC_APPROVED", "CUST_KYC_REJECTED", "CUST_MT_OPENED", "CUST_WITHDRAW_SUBMITTED", "CUST_WITHDRAW_REJECTED",
        "CUST_WITHDRAW_COMPLETED", "CUST_COMMISSION_SETTLED", "CUST_CWD_REJECTED", "CUST_IB_APPROVED", "CUST_TRANSFER_RETURNED", "CUST_WITHDRAW_ADDRESS_DISABLED", "CUST_DEPOSIT_RECEIVED", "CUST_PASSWORD_CHANGED", "CUST_WITHDRAW_REFUNDED", "LIMITER_DOWN", "CODE_LIMITER_DOWN", "ALERT_TEST", "ALERT_CHANGED", "PARAM_CHANGED", "CLOCK_ALERT",
        "REBATE_ALERT", "NIGHTLY_ALERT", "RECON_DIFF", "MONITOR_ALERT", "FUND_ALERT", "N13_ALERT", "RESTORE_PENDING");
    assertThat(list.get(0).get("zhSubject").asString()).isEqualTo("邀请你加入 crm 内部后台");
    assertThat(list.get(0).get("audience").asString()).isEqualTo("STAFF");
    assertThat(list.get(4).get("audience").asString()).isEqualTo("SECURITY");
    JsonNode d = get(URL + "STAFF_INVITE", sa);
    assertThat(d.get("version").asInt()).isEqualTo(version("STAFF_INVITE"));
    assertThat(d.get("required").toString()).isEqualTo("[\"deadline\",\"link\"]");
    assertThat(d.get("optional").toString()).isEqualTo("[\"name\",\"role\"]");
    assertThat(d.get("zh").get("body").asString()).contains("{link}").contains("{deadline}");
    assertThat(d.get("samples").get("link").get(1).asString()).startsWith("https://");
    // 审计页把"中文名 / English name"按 " / " 拆成两半：模板名里不能有这串字
    for (TemplateKey k : TemplateKey.values()) assertThat(k.nameZh + k.nameEn).as(k.name()).doesNotContain(" / ");
  }

  @Test
  @DisplayName("D4-3 收件对象：页面\"发给谁\"按 recipients 写——提醒邮箱的测试邮件发给刚加的地址（ALERT_NEW），\"提醒收件人被改\"发给安全提醒邮箱 + 这一类改之前的收件人（SECURITY_AND_ALERT），别的就是 audience；列表、详情一致")
  void 收件对象() throws Exception {
    JsonNode list = get("/api/admin/mail-templates", sa).get("items");
    Map<String, String> want = new java.util.LinkedHashMap<>();
    for (TemplateKey k : TemplateKey.values()) want.put(k.name(), k.audience.name());
    want.put("ALERT_TEST", "ALERT_NEW");
    want.put("ALERT_CHANGED", "SECURITY_AND_ALERT");
    want.put("PARAM_CHANGED", "SECURITY_AND_SA"); // #225 审查 🟡1 系统参数被改：安全提醒邮箱 + 全部在职超管
    want.put("CLOCK_ALERT", "ALERT_LIST"); // B147 时钟告警：提醒邮箱"MT5 异常"那一类
    want.put("REBATE_ALERT", "ALERT_LIST"); // B5-5 返佣提醒：提醒邮箱"未配返佣的成交"那一类
    want.put("RECON_DIFF", "ALERT_LIST"); // B6-2 对账差异：提醒邮箱"对账差异"那一类
    want.put("CUST_TRANSFER_RETURNED", "CUSTOMER_NOTICE"); // B6-6 E-44：只发客户站内信、不发邮件
    want.put("NIGHTLY_ALERT", "ALERT_LIST"); // B6-1 夜间任务链失败 / 01:00 没做完：提醒邮箱"MT5 异常"那一类（另加安全类收件人，页面文案见 PR 待统一修复）
    want.put("FUND_ALERT", "ALERT_LIST"); // B6-10 E-43 划转金额不一致：提醒邮箱"资金单状态不明"那一类
    want.put("MONITOR_ALERT", "MONITOR_ROUTE"); // crm-batch-b#1（遗留 通知 B2）：按提醒项发提醒邮箱对应那一类，部分再加安全提醒邮箱
    Map<String, String> got = new java.util.LinkedHashMap<>();
    for (JsonNode r : list) got.put(r.get("key").asString(), r.get("recipients").asString());
    assertThat(got).containsExactlyEntriesOf(want);
    // audience 不变（还是 SECURITY：管只读、管走哪个发信入口）
    for (JsonNode r : list) if (r.get("key").asString().startsWith("ALERT_")) assertThat(r.get("audience").asString()).isEqualTo("SECURITY");
    assertThat(get(URL + "ALERT_TEST", sa).get("recipients").asString()).isEqualTo("ALERT_NEW");
    assertThat(get(URL + "ALERT_CHANGED", sa).get("recipients").asString()).isEqualTo("SECURITY_AND_ALERT");
    assertThat(get(URL + "CLOCK_ALERT", sa).get("recipients").asString()).isEqualTo("ALERT_LIST");
    assertThat(get(URL + "E49_ALERT", sa).get("recipients").asString()).isEqualTo("SECURITY");
  }

  @Test
  @DisplayName("没有 XT-06：列表、详情、预览、保存都 403，模板版本、模板审计、发件箱都没变")
  void 没有权限() throws Exception {
    Cookie fn = login(staff("fn", "财务无模板权限"), OFFICE_IP);
    long v0 = versions();
    long a0 = tplAudits();
    long o0 = outbox();
    getAs("/api/admin/mail-templates", OFFICE_IP, fn).andExpect(status().isForbidden());
    getAs(URL + "STAFF_CODE", OFFICE_IP, fn).andExpect(status().isForbidden());
    postJson(URL + "STAFF_CODE/preview", OFFICE_IP, draft(seed, Map.of(), null), fn).andExpect(status().isForbidden());
    assertThat(versions()).isEqualTo(v0);
    postJson(URL + "STAFF_CODE", OFFICE_IP, draft(seed, Map.of("zhBody", seed.get("zhBody") + "！"), version("STAFF_CODE")), fn).andExpect(status().isForbidden());
    assertThat(versions()).isEqualTo(v0);
    assertThat(tplAudits()).isEqualTo(a0);
    assertThat(outbox()).isEqualTo(o0);
  }

  @Test
  @DisplayName("AC-32-05 只改文字能存：新版本（中英同一个版本号）、高危审计带改前改后、固定正文的安全提醒发给每个提醒邮箱；之后发信用的是新版本")
  void 保存() throws Exception {
    int v = version("STAFF_CODE");
    String newZh = "验证码：{code}\n5 分钟内有效。";
    long o0 = outbox();
    JsonNode r = body(save("STAFF_CODE", draft(seed, Map.of("zhBody", newZh), v)).andExpect(status().isOk()));
    assertThat(r.get("version").asInt()).isEqualTo(v + 1);
    assertThat(text("STAFF_CODE", v + 1)).containsEntry("zhBody", newZh).containsEntry("enBody", seed.get("enBody")).containsEntry("zhSubject", seed.get("zhSubject"));
    Map<String, Object> a = jdbc.queryForMap("SELECT category, action, object_id, high_risk, reason, actor_name, JSON_UNQUOTE(JSON_EXTRACT(before_json, '$.zhBody')) b,"
        + " JSON_UNQUOTE(JSON_EXTRACT(after_json, '$.zhBody')) a, JSON_EXTRACT(after_json, '$.version') av, JSON_EXTRACT(after_json, '$.enBody') en"
        + " FROM audit_log WHERE object_type = 'template' ORDER BY id DESC LIMIT 1");
    assertThat(a).containsEntry("category", "系统").containsEntry("action", "改通知模板").containsEntry("object_id", "STAFF_CODE").containsEntry("reason", "改文案")
        .containsEntry("actor_name", "模板超管").containsEntry("b", seed.get("zhBody")).containsEntry("a", newZh);
    assertThat(a.get("high_risk")).isIn(true, 1, 1L);
    assertThat(String.valueOf(a.get("av"))).isEqualTo(String.valueOf(v + 1));
    assertThat(a.get("en")).as("英文没改，审计里不放").isNull();
    assertThat(jdbc.queryForList("SELECT lang FROM notify_template WHERE template_key = 'STAFF_CODE' AND version = ? ORDER BY id", String.class, v + 1))
        .as("锁顺序：先插中文行、后插英文行").containsExactly("zh", "en");
    // 固定正文的安全提醒：两个提醒邮箱各一封；改后的文字里的换行转义了
    List<Map<String, Object>> alerts = jdbc.queryForList("SELECT to_addr, subject, body FROM mail_outbox WHERE kind = 'TEMPLATE_CHANGED' ORDER BY id DESC LIMIT 2");
    assertThat(alerts).extracting(m -> m.get("to_addr")).containsExactlyInAnyOrder("alert1@example.test", "alert2@example.test");
    String alert = (String) alerts.get(0).get("body");
    assertThat(alerts.get(0).get("subject")).isEqualTo("【安全提醒】通知模板被改 / Notification template changed");
    assertThat(alert).contains("模板超管 改了通知模板「重新绑定 2FA 的邮箱验证码」（STAFF_CODE，第 " + (v + 1) + " 版），原因：改文案")
        .contains("验证码：{code}\\u000A5 分钟内有效。").contains("version " + (v + 1));
    // 改了的字段写成人话，不写 zh.body 这种代号（PR #19 产品审查 🟡5）
    assertThat(alert).contains("· 中文正文 改前：").contains("· Chinese body before: ").doesNotContain("zh.body").doesNotContain("中文主题");
    assertThat(outbox()).isEqualTo(o0 + 2);
    // 审计日志页：按"通知模板 + 模板键"筛得到这一条，对象显示模板的中英文名（PR #19 产品审查 🟡3）；"最后修改"是服务器时间（🟡6）
    JsonNode au = get("/api/admin/audit?objectType=template&objectId=STAFF_CODE", sa).get("items");
    assertThat(au.get(0).get("action").asString()).isEqualTo("改通知模板");
    assertThat(au.get(0).get("objectName").asString()).isEqualTo("重新绑定 2FA 的邮箱验证码 / 2FA re-bind verification code");
    String at = jdbc.queryForObject("SELECT DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') FROM notify_template WHERE template_key = 'STAFF_CODE' AND version = ? AND lang = 'zh'", String.class, v + 1);
    assertThat(get(URL + "STAFF_CODE", sa).get("updatedAt").asString()).as("服务器时间（GMT+2 / +3），不是库里的 UTC")
        .isEqualTo(app.crm.notify.api.Notices.wall(java.time.LocalDateTime.parse(at.replace(' ', 'T')))).isNotEqualTo(at);
    // 发信用新版本：变量换成值，中文在前、英文在后
    mailer.send(TemplateKey.STAFF_CODE, "code-to@example.test", MailVars.of().put("code", "654321"));
    String mail = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE to_addr = 'code-to@example.test' ORDER BY id DESC LIMIT 1", String.class);
    // 正文后面各加固定的一句（运维安全审查 🟡2，后台改不掉）
    assertThat(mail).isEqualTo("验证码：654321\n5 分钟内有效。\n\n不是你本人操作请马上联系超管。" + "\n\n" + seed.get("enBody").replace("{code}", "654321")
        + "\n\nIf this was not you, contact a super admin immediately.");
  }

  @Test
  @DisplayName("AC-32-05 删掉必须的变量不让存：400 TEMPLATE_INVALID，字段 zh.body 缺 code；模板版本、审计、发件箱都没变")
  void 删变量() throws Exception {
    long v0 = versions();
    long a0 = tplAudits();
    long o0 = outbox();
    JsonNode b = body(save("STAFF_CODE", draft(seed, Map.of("zhBody", seed.get("zhBody").replace("{code}", "")), version("STAFF_CODE"))).andExpect(status().isBadRequest()));
    assertThat(b.get("code").asString()).isEqualTo("TEMPLATE_INVALID");
    assertThat(b.get("fields").get("zh.body").toString()).isEqualTo("{\"code\":\"MISSING_VAR\",\"detail\":\"code\"}");
    assertThat(versions()).isEqualTo(v0);
    assertThat(tplAudits()).isEqualTo(a0);
    assertThat(outbox()).isEqualTo(o0);
    b = body(save("STAFF_CODE", draft(seed, Map.of("enBody", seed.get("enBody").replace("{code}", "")), version("STAFF_CODE"))).andExpect(status().isBadRequest()));
    assertThat(b.get("fields").get("en.body").get("code").asString()).isEqualTo("MISSING_VAR");
    assertThat(versions()).isEqualTo(v0);
    assertThat(tplAudits()).isEqualTo(a0);
  }

  /** 坏值表的一行：往字段里加的值（prepend 为真时加在前面）、期望的问题码、只对哪些字段（空 = 四个都试） */
  record Bad(String value, String code, boolean prepend, List<String> only) {
    Bad(String value, String code) {
      this(value, code, false, List.of());
    }
  }

  static final List<String> FIELDS = List.of("zhSubject", "zhBody", "enSubject", "enBody");

  static List<Bad> bads() {
    List<Bad> l = new ArrayList<>();
    for (String c : List.of("\u0000", "\u0007", "\u001B", "\u007F", "\u0085", "\r")) l.add(new Bad(c, "BAD_CHAR"));
    l.add(new Bad("\n", "BAD_CHAR", false, List.of("zhSubject", "enSubject")));
    for (String c : List.of("\u202E", "\u2066", "\u2067", "\u2068", "\u2069", "\u200F", "\u061C")) l.add(new Bad(c, "BAD_CHAR"));
    for (String c : List.of("\u200B", "\u200C", "\u200D", "\u2060", "\uFEFF")) l.add(new Bad(c, "BAD_CHAR"));
    l.add(new Bad("a\u0301\u0302\u0303\u0304", "BAD_CHAR"));
    l.add(new Bad("\u0301", "BAD_CHAR", true, List.of()));
    for (String v : List.of("{{code}}", "{ code }", "{Code}", "\uFF5Bcode\uFF5D", "{code", "code}", "${code}")) l.add(new Bad(v, "VAR_SYNTAX"));
    l.add(new Bad("{unknown}", "UNKNOWN_VAR"));
    // 网址：全小写的域名不论顶级域名、常见顶级域名不论大小写、全角点也算（PR #19 产品审查 🟡2 改规则后保留的反例）
    for (String v : List.of(" http://x", " HTTPS://X", " www.x.com", " WWW.X", " x.com", " evil.zone", " X.COM", " Evil.Top", " x．com", " x｡cn", " x.com/a"))
      l.add(new Bad(v, "LINK"));
    // PR #19 测试审查 🟡4 的漏网（全部名单在 TemplateTextTest）：IP、首字母大写的冷门顶级域名、非英文域名、全角字母、变量挖掉后连起来的
    for (String v : List.of(" 1.2.3.4", " 192.168.1.10/login", " Evil.Zone", " EVIL.GOV", " 例子.com", " пример.рф", " ｅｖｉｌ．ｃｏｍ", " evil{code}.com"))
      l.add(new Bad(v, "LINK"));
    // PR #19 第 3 轮复审 🟡1：第 2 轮审定的"点 + 小写字母一律算"恢复后照拦（全部名单在 TemplateTextTest）
    for (String v : List.of(" evil.me", " verify.to", " paypaz-support.help", " crm-admin.sh", " reset.md", " EVIL.HELP"))
      l.add(new Bad(v, "LINK"));
    // 渲染上限（🔴1）：{code} 渲染后最多 201 个字，主题写 5 次超 1000、正文写 100 次超 20000
    l.add(new Bad("{code}".repeat(5), "TOO_LONG_RENDERED", false, List.of("zhSubject", "enSubject")));
    l.add(new Bad("{code}".repeat(100), "TOO_LONG_RENDERED", false, List.of("zhBody", "enBody")));
    l.add(new Bad("字".repeat(201), "TOO_LONG", false, List.of("zhSubject", "enSubject")));
    l.add(new Bad("字".repeat(4001), "TOO_LONG", false, List.of("zhBody", "enBody")));
    return l;
  }

  static String field(String f) {
    return f.substring(0, 2) + "." + f.substring(2).toLowerCase();
  }

  @Test
  @DisplayName("坏值表（D3 方案）：控制、双向、零宽、组合叠字、行首附加符、变量注入、网址、超长，四个字段逐个试；预览和保存都 400 指到字段，保存被拒什么都不写")
  void 坏值() throws Exception {
    int v = version("STAFF_CODE");
    long v0 = versions();
    long a0 = tplAudits();
    long o0 = outbox();
    int n = 0;
    for (Bad bad : bads()) {
      for (String f : FIELDS) {
        if (!bad.only().isEmpty() && !bad.only().contains(f)) continue;
        String val = bad.prepend() ? bad.value() + seed.get(f) : seed.get(f) + bad.value();
        if (bad.code().equals("TOO_LONG")) val = bad.value();
        if (bad.code().equals("TOO_LONG") && f.endsWith("Body")) val = bad.value().substring(10) + "{code}" + "字".repeat(4);
        Map<String, Object> body = draft(seed, Map.of(f, val), v);
        String what = f + " ← " + bad.code() + " " + bad.value().codePoints().limit(6).mapToObj(c -> String.format("U+%04X", c)).toList();
        JsonNode p = body(preview("STAFF_CODE", body).andExpect(status().isBadRequest()));
        assertThat(p.get("fields").get(field(f)).get("code").asString()).as("预览 " + what).isEqualTo(bad.code());
        JsonNode s = body(save("STAFF_CODE", body).andExpect(status().isBadRequest()));
        assertThat(s.get("fields").get(field(f)).get("code").asString()).as("保存 " + what).isEqualTo(bad.code());
        assertThat(versions()).as(what).isEqualTo(v0);
        assertThat(tplAudits()).as(what).isEqualTo(a0);
        n++;
      }
    }
    assertThat(n).isGreaterThan(100);
    assertThat(outbox()).isEqualTo(o0);
    // 空的、只有空格的（原型："英文为空：预览报错、不能保存"）
    for (String f : FIELDS) {
      for (String empty : List.of("", "   ")) {
        JsonNode s = body(save("STAFF_CODE", draft(seed, Map.of(f, empty), v)).andExpect(status().isBadRequest()));
        assertThat(s.get("fields").get(field(f)).get("code").asString()).as(f).isEqualTo("EMPTY");
        assertThat(versions()).isEqualTo(v0);
        assertThat(tplAudits()).isEqualTo(a0);
      }
    }
  }

  @Test
  @DisplayName("PR #23 联合审查 🟢 验证码类的信（STAFF_CODE、CUST_CODE）主题里放 {code}：中英文各试，保存、预览都 400 CODE_IN_SUBJECT 指到主题，什么都不写；正文里放照常能存")
  void 验证码不许放主题() throws Exception {
    long v0 = versions();
    long a0 = tplAudits();
    for (String key : List.of("STAFF_CODE", "CUST_CODE")) {
      Map<String, String> base = text(key, version(key));
      for (String f : List.of("zhSubject", "enSubject")) {
        for (String subject : List.of("{code}", "验证码 {code}", "Your code: {code}")) {
          Map<String, Object> body = draft(base, Map.of(f, subject), version(key));
          JsonNode p = body(preview(key, body).andExpect(status().isBadRequest()));
          assertThat(p.get("fields").get(field(f)).get("code").asString()).as("预览 %s %s %s", key, f, subject).isEqualTo("CODE_IN_SUBJECT");
          JsonNode r = body(save(key, body).andExpect(status().isBadRequest()));
          assertThat(r.get("fields").get(field(f)).get("code").asString()).as("保存 %s %s %s", key, f, subject).isEqualTo("CODE_IN_SUBJECT");
          assertThat(r.get("fields").get(field(f)).get("detail").asString()).isEqualTo("code");
          assertThat(versions()).isEqualTo(v0);
          assertThat(tplAudits()).isEqualTo(a0);
        }
      }
    }
    // 对照：同样的改法放在正文里照常能存（规则只管主题）
    Map<String, String> base = text("CUST_CODE", version("CUST_CODE"));
    save("CUST_CODE", draft(base, Map.of("zhBody", "验证码 {code}，{minutes} 分钟内有效。"), version("CUST_CODE"))).andExpect(status().isOk());
    assertThat(versions()).isEqualTo(v0 + 2);
  }

  @Test
  @DisplayName("正例：é（一个组合附加符）、越南文两个附加符、200 个表情的主题（按字算，不按 UTF-16）、正文 4000 个字、换行，预览都能过")
  void 正例() throws Exception {
    for (Map<String, String> ok : List.of(Map.of("zhBody", "Café {code}"), Map.of("enBody", "Vie\u0323\u0302t {code}"), Map.of("zhSubject", "😀".repeat(200)),
        Map.of("zhBody", "{code}" + "字".repeat(3994)), Map.of("enBody", "line1\nline2 {code}"),
        // 不是网址（PR #19 产品审查 🟡2）：中文句号后面跟英文词、句点后面大写开头的词、和英文常用词同形的国家域名大写写
        Map.of("zhBody", "请绑定 2FA。Google 验证器 {code}"), Map.of("enBody", "Contact support.If not you {code}"),
        Map.of("enBody", "Ask support.In the meantime {code}"), Map.of("zhBody", "官网 x。com {code}"), Map.of("enBody", "Version 1.20 {code}"),
        // 大写开头的常见顶级域名只在整个词时算（"Coming" 不是 .co）
        Map.of("enBody", "Thanks.Coming soon {code}"),
        // PR #19 测试审查 🟡4 的误报：紧挨在文件名后面的扩展名、两个大写开头的词（全部名单在 TemplateTextTest；漏了空格的小写英文按第 2 轮审定的规则照拦）
        Map.of("enBody", "See Node.js, README.md, renewal.log, certbot.timer, Go.Live {code}"), Map.of("zhBody", "负责区域：1.中国 2.香港 {code}"))) {
      preview("STAFF_CODE", draft(seed, ok, null)).andExpect(status().isOk());
    }
    JsonNode p = body(preview("STAFF_INVITE", draft(text("STAFF_INVITE", 1), Map.of(), null)).andExpect(status().isOk()));
    assertThat(p.get("subject").asString()).isEqualTo("邀请你加入 crm 内部后台 / Invitation to the crm admin console");
    assertThat(p.get("body").asString()).startsWith("张三，你好：").contains("https://crm.example.test/invite#示例").contains("https://crm.example.test/invite#sample");
    assertThat(p.get("en").get("body").asString()).startsWith("Hello Zhang San,").contains("as Support.").doesNotContain("{link}");
  }

  @Test
  @DisplayName("原因、二次确认：没填 400 REASON_REQUIRED、超过 500 字 400 REASON_TOO_LONG、有单独的 \\r 或 U+202E 400 REASON_INVALID、没勾确认 400 CONFIRM_REQUIRED；都什么都不写（换行可以，见下一条）")
  void 原因和确认() throws Exception {
    int v = version("STAFF_CODE");
    long v0 = versions();
    long a0 = tplAudits();
    long o0 = outbox();
    Map<String, String> changed = Map.of("zhBody", seed.get("zhBody") + "！");
    for (Map.Entry<String, String> e : Map.of("", "REASON_REQUIRED", "长".repeat(501), "REASON_TOO_LONG", "改\r【安全提醒】", "REASON_INVALID", "改\u202E文案", "REASON_INVALID")
        .entrySet()) {
      Map<String, Object> b = draft(seed, changed, v);
      b.put("reason", e.getKey());
      assertThat(body(save("STAFF_CODE", b).andExpect(status().isBadRequest())).get("code").asString()).isEqualTo(e.getValue());
      assertThat(versions()).isEqualTo(v0);
      assertThat(tplAudits()).isEqualTo(a0);
    }
    Map<String, Object> b = draft(seed, changed, v);
    b.put("confirm", false);
    assertThat(body(save("STAFF_CODE", b).andExpect(status().isBadRequest())).get("code").asString()).isEqualTo("CONFIRM_REQUIRED");
    assertThat(versions()).isEqualTo(v0);
    assertThat(tplAudits()).isEqualTo(a0);
    assertThat(outbox()).isEqualTo(o0);
  }

  @Test
  @DisplayName("原因可以换行（Amos 2026-12-11）：\\r\\n 换成 \\n 存进审计；安全提醒邮件里换行转成看得见的 \\u000A，伪造不出单独一行\"【安全提醒】\"；按字数算：499 个字 + 1 个换行 = 500 可以")
  void 原因可以换行() throws Exception {
    int v = version("STAFF_CODE");
    Map<String, Object> b = draft(seed, Map.of("zhBody", seed.get("zhBody") + "。"), v);
    b.put("reason", "  统一说法\r\n【安全提醒】伪造的一行  ");
    save("STAFF_CODE", b).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT reason FROM audit_log WHERE object_type = 'template' ORDER BY id DESC LIMIT 1", String.class))
        .isEqualTo("统一说法\n【安全提醒】伪造的一行");
    String alert = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'TEMPLATE_CHANGED' ORDER BY id DESC LIMIT 1", String.class);
    assertThat(alert).contains("统一说法\\u000A【安全提醒】伪造的一行");
    assertThat(alert.lines()).noneMatch(l -> l.startsWith("【安全提醒】伪造"));
    Map<String, Object> b2 = draft(seed, Map.of("zhBody", seed.get("zhBody") + "。。"), v + 1);
    b2.put("reason", "长".repeat(250) + "\r\n" + "长".repeat(249));
    save("STAFF_CODE", b2).andExpect(status().isOk());
  }

  @Test
  @DisplayName("409 / 400 / 404：基于旧版本 409 TEMPLATE_CHANGED（带当前版本）、没改动 400 NO_CHANGE、缺 baseVersion 400、缺中文 400 EMPTY、坏 JSON 400、没有这个模板 404；都什么都不写")
  void 拒绝() throws Exception {
    int v = version("STAFF_CODE");
    long v0 = versions();
    long a0 = tplAudits();
    long o0 = outbox();
    Map<String, String> changed = Map.of("zhBody", seed.get("zhBody") + "！");
    JsonNode b = body(save("STAFF_CODE", draft(seed, changed, v - 1)).andExpect(status().isConflict()));
    assertThat(b.get("code").asString()).isEqualTo("TEMPLATE_CHANGED");
    assertThat(b.get("version").asInt()).isEqualTo(v);
    assertThat(tplAudits()).isEqualTo(a0);
    assertThat(versions()).isEqualTo(v0);
    assertThat(body(save("STAFF_CODE", draft(seed, Map.of(), v)).andExpect(status().isBadRequest())).get("code").asString()).isEqualTo("NO_CHANGE");
    assertThat(tplAudits()).isEqualTo(a0);
    assertThat(body(save("STAFF_CODE", draft(seed, changed, null)).andExpect(status().isBadRequest())).get("code").asString()).isEqualTo("BAD_REQUEST");
    assertThat(tplAudits()).isEqualTo(a0);
    Map<String, Object> noZh = draft(seed, changed, v);
    noZh.remove("zh");
    JsonNode z = body(save("STAFF_CODE", noZh).andExpect(status().isBadRequest()));
    assertThat(z.get("fields").get("zh.subject").get("code").asString()).isEqualTo("EMPTY");
    assertThat(tplAudits()).isEqualTo(a0);
    mvc.perform(post(URL + "STAFF_CODE").with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(sa).contentType(MediaType.APPLICATION_JSON).content("{\"zh\":")).andExpect(status().isBadRequest());
    assertThat(tplAudits()).isEqualTo(a0);
    assertThat(body(save("NO_SUCH", draft(seed, changed, v)).andExpect(status().isNotFound())).get("code").asString()).isEqualTo("NOT_FOUND");
    assertThat(tplAudits()).isEqualTo(a0);
    assertThat(body(preview("NO_SUCH", draft(seed, changed, v)).andExpect(status().isNotFound())).get("code").asString()).isEqualTo("NOT_FOUND");
    getAs(URL + "NO_SUCH", OFFICE_IP, sa).andExpect(status().isNotFound());
    getAs(URL + "staff_code", OFFICE_IP, sa).andExpect(status().isNotFound());
    assertThat(versions()).isEqualTo(v0);
    assertThat(tplAudits()).isEqualTo(a0);
    assertThat(outbox()).isEqualTo(o0);
  }

  @Test
  @DisplayName("渲染只扫一遍、值一律转义：名字里写 {link} 原样输出不会换成链接；换行、U+202E、反斜杠转成看得见的；值超长按字截短")
  void 渲染() {
    mailer.send(TemplateKey.STAFF_INVITE, "render@example.test",
        MailVars.of().put("name", "{link}\u202E\n\\").put("role", "r".repeat(300)).put("deadline", "D").put("link", "https://x.test/invite#t"));
    String mail = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE to_addr = 'render@example.test' ORDER BY id DESC LIMIT 1", String.class);
    assertThat(mail).startsWith("{link}\\u202E\\u000A\\\\，你好：").doesNotContain("\u202E");
    assertThat(mail.split("https://x.test/invite#t", -1)).as("链接只出现在 {link} 的两处（中、英）").hasSize(3);
    assertThat(mail).contains("（角色：" + "r".repeat(200) + "…）");
    // 调用方少给一个变量是代码写错了：抛出来，不发半封信
    assertThatThrownBy(() -> mailer.send(TemplateKey.STAFF_INVITE, "render@example.test", MailVars.of().put("name", "N").put("role", "R").put("deadline", "D")))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("link");
  }

  @Test
  @DisplayName("库里的模板写法坏了（只可能绕过接口直接改库）：照样发出、整段原样输出并转义，不展开变量、不发空信")
  void 坏模板() {
    int v = version("E49_RESET") + 1;
    for (String lang : List.of("zh", "en")) {
      jdbc.update("INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at)"
          + " VALUES ('E49_RESET', ?, ?, ?, ?, 'SYSTEM', NULL, UTC_TIMESTAMP(3))", lang, v, "S " + lang, "{{x}} \u202E " + lang);
    }
    mailer.send(TemplateKey.E49_RESET, "broken@example.test", MailVars.of());
    String mail = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE to_addr = 'broken@example.test' ORDER BY id DESC LIMIT 1", String.class);
    // 固定结尾照样加在后面（运维安全审查 🟡2）
    assertThat(mail).isEqualTo("{{x}} \\u202E zh\n\n不是你申请的重置请马上联系超管。\n\n{{x}} \\u202E en\n\nIf you did not request this reset, contact a super admin immediately.");
  }

  @Test
  @DisplayName("K1 真并发（闸门 + data_lock_waits）：两位超管同时基于同一版保存，一个 200、一个 409；只多一版（中英两行）、一条审计、一组提醒")
  void 同时保存() throws Exception {
    Cookie sa2 = login(staff("sa", "模板超管二"), OFFICE_IP);
    int v = version("STAFF_CODE");
    long v0 = versions();
    long a0 = tplAudits();
    long alerts = count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'TEMPLATE_CHANGED'");
    Map<String, Object> b1 = draft(seed, Map.of("zhBody", seed.get("zhBody") + "一"), v);
    Map<String, Object> b2 = draft(seed, Map.of("zhBody", seed.get("zhBody") + "二"), v);
    List<Res> r = race(c -> {
      try (var ps = c.prepareStatement("INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at)"
          + " VALUES ('STAFF_CODE', 'zh', ?, '闸门', '闸门', 'SYSTEM', NULL, UTC_TIMESTAMP(3))")) {
        ps.setInt(1, v + 1);
        ps.execute();
      }
    }, () -> postJson(URL + "STAFF_CODE", OFFICE_IP, b1, sa).andReturn(), () -> postJson(URL + "STAFF_CODE", OFFICE_IP, b2, sa2).andReturn());
    assertThat(r.stream().map(Res::toString).sorted().toList()).containsExactly("200 OK", "409 TEMPLATE_CHANGED");
    assertThat(versions()).isEqualTo(v0 + 2);
    assertThat(version("STAFF_CODE")).isEqualTo(v + 1);
    assertThat(tplAudits()).isEqualTo(a0 + 1);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'TEMPLATE_CHANGED'")).isEqualTo(alerts + 2);
    assertThat(text("STAFF_CODE", v + 1).get("zhBody")).as("赢的那个的文字").isEqualTo(seed.get("zhBody") + (r.get(0).status() == 200 ? "一" : "二"));
  }

  @Test
  @DisplayName("K2 真并发：闸门占住英文那一行，两个保存都按中文→英文的固定顺序插入，没有死锁（不出 500），一个 200、一个 409")
  void 同时保存英文行() throws Exception {
    Cookie sa2 = login(staff("sa", "模板超管三"), OFFICE_IP);
    int v = version("STAFF_CODE");
    long a0 = tplAudits();
    Map<String, Object> b1 = draft(seed, Map.of("enBody", seed.get("enBody") + " 1"), v);
    Map<String, Object> b2 = draft(seed, Map.of("enBody", seed.get("enBody") + " 2"), v);
    List<Res> r = race(c -> {
      try (var ps = c.prepareStatement("INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at)"
          + " VALUES ('STAFF_CODE', 'en', ?, '闸门', '闸门', 'SYSTEM', NULL, UTC_TIMESTAMP(3))")) {
        ps.setInt(1, v + 1);
        ps.execute();
      }
    }, () -> postJson(URL + "STAFF_CODE", OFFICE_IP, b1, sa).andReturn(), () -> postJson(URL + "STAFF_CODE", OFFICE_IP, b2, sa2).andReturn());
    assertThat(r.stream().map(Res::toString).sorted().toList()).containsExactly("200 OK", "409 TEMPLATE_CHANGED");
    assertThat(version("STAFF_CODE")).isEqualTo(v + 1);
    assertThat(tplAudits()).isEqualTo(a0 + 1);
  }

  @Test
  @DisplayName("运维安全审查 🟡2（Amos 12-11 定）：发给安全提醒邮箱的 6 个模板只读——列表、详情标 editable=false，详情、预览照常；保存 403 TEMPLATE_LOCKED（先于原因、确认检查），什么都不写")
  void 安全提醒模板不能改() throws Exception {
    JsonNode items = get("/api/admin/mail-templates", sa).get("items");
    List<String> locked = new ArrayList<>();
    for (JsonNode i : items) if (!i.get("editable").asBoolean()) locked.add(i.get("key").asString());
    // 第 1 批 D4-c 加了两个只读模板（提醒邮箱的测试邮件、"提醒收件人被改"安全提醒），排在最后
    // B147 加了时钟告警（CLOCK_ALERT，发提醒邮箱"MT5 异常"那一类，只读）；B5-5 加了返佣提醒（REBATE_ALERT，"未配返佣的成交"那一类，只读）；B6-1 加了夜间任务链提醒（NIGHTLY_ALERT，"MT5 异常"那一类，只读）；B6-2 加了对账差异（RECON_DIFF，"对账差异"那一类，只读）；B6-7 加了运行监控提醒（MONITOR_ALERT，只读）；B6-10 加了资金单待人工（FUND_ALERT）、N13 安全提醒（N13_ALERT）；#225 加了系统参数被改（PARAM_CHANGED）；crm-batch-b#1 加了验证码限流告警（CODE_LIMITER_DOWN，紧跟 LIMITER_DOWN）、恢复数据待确认（RESTORE_PENDING），都只读
    assertThat(locked).containsExactly("E49_ALERT", "STAFF_NEW", "STAFF_NEW_INIT", "STAFF_ROLE", "ROLE_PERMS", "CERT_EXPIRY", "LIMITER_DOWN", "CODE_LIMITER_DOWN", "ALERT_TEST", "ALERT_CHANGED", "PARAM_CHANGED",
        "CLOCK_ALERT", "REBATE_ALERT", "NIGHTLY_ALERT", "RECON_DIFF", "MONITOR_ALERT", "FUND_ALERT", "N13_ALERT", "RESTORE_PENDING");
    long v0 = versions();
    long a0 = tplAudits();
    long o0 = outbox();
    for (String k : locked) {
      JsonNode d = get(URL + k, sa);
      assertThat(d.get("editable").asBoolean()).as(k).isFalse();
      assertThat(d.get("fixedTail").get("zh").isNull()).as(k + " 不加固定结尾").isTrue();
      Map<String, String> t = text(k, version(k));
      preview(k, draft(t, Map.of(), null)).andExpect(status().isOk());
      Map<String, Object> b = draft(t, Map.of("zhBody", t.get("zhBody") + "！"), version(k));
      assertThat(body(save(k, b).andExpect(status().isForbidden())).get("code").asString()).as(k).isEqualTo("TEMPLATE_LOCKED");
      // 原因没填、没勾确认也是 403 TEMPLATE_LOCKED（先说清不能改，不让人填半天）
      b.put("reason", "");
      b.put("confirm", false);
      assertThat(body(save(k, b).andExpect(status().isForbidden())).get("code").asString()).isEqualTo("TEMPLATE_LOCKED");
      // 第二道（PR #19 第 3 轮复审 🟢1）：绕过接口层直接调 Templates.save 也拦（以后别的入口调 save 时不靠接口层）
      assertThatThrownBy(() -> templates.save(new app.crm.notify.api.Templates.Editor(1, "超管", "127.0.0.1"), k,
          new app.crm.notify.api.TemplateText.Draft(t.get("zhSubject"), t.get("zhBody") + "！"), new app.crm.notify.api.TemplateText.Draft(t.get("enSubject"), t.get("enBody")),
          version(k), "直接调")).as(k).isInstanceOfSatisfying(app.crm.common.error.BizException.class, e -> {
            assertThat(e.status()).isEqualTo(403);
            assertThat(e.code()).isEqualTo("TEMPLATE_LOCKED");
          });
    }
    assertThat(versions()).isEqualTo(v0);
    assertThat(tplAudits()).isEqualTo(a0);
    assertThat(outbox()).isEqualTo(o0);
    // 发给员工本人的 4 个和发给客户的 5 个照样能改（安全提醒仍然只读）
    for (JsonNode i : items) if (i.get("editable").asBoolean()) assertThat(i.get("audience").asString()).isIn("STAFF", "CUSTOMER");
  }

  @Test
  @DisplayName("运维安全审查 🟡2：发给员工本人的模板正文后面固定加一句（改不掉）；预览单独给 tail、整封信里中英各一次；详情给 fixedTail；发出去的信和预览同一段代码")
  void 固定结尾() throws Exception {
    JsonNode d = get(URL + "E49_REBOUND", sa);
    assertThat(d.get("editable").asBoolean()).isTrue();
    assertThat(d.get("fixedTail").get("zh").asString()).isEqualTo("不是你本人操作请马上联系超管。");
    assertThat(d.get("fixedTail").get("en").asString()).isEqualTo("If this was not you, contact a super admin immediately.");
    assertThat(d.get("zh").get("body").asString()).as("种子里不再写这一句（不重复）").doesNotContain("联系超管");
    // 每个模板一句（复审 🟡4）：重置、邀请各自的文字；邀请信种子里原来的"不是你申请的请忽略这封邮件。"删了
    JsonNode r = get(URL + "E49_RESET", sa);
    assertThat(r.get("fixedTail").get("zh").asString()).isEqualTo("不是你申请的重置请马上联系超管。");
    assertThat(r.get("fixedTail").get("en").asString()).isEqualTo("If you did not request this reset, contact a super admin immediately.");
    JsonNode inv = get(URL + "STAFF_INVITE", sa);
    assertThat(inv.get("fixedTail").get("zh").asString()).isEqualTo("没想加入或不认识邀请你的人，不要打开链接，删掉这封信即可。");
    assertThat(inv.get("fixedTail").get("en").asString()).isEqualTo("Not expecting this invitation? Do not open the link; just delete this email.");
    assertThat(jdbc.queryForObject("SELECT body FROM notify_template WHERE template_key = 'STAFF_INVITE' AND lang = 'zh' AND version = 1", String.class))
        .doesNotContain("不是你申请的请忽略").endsWith("不要转发给别人。");
    mailer.send(TemplateKey.E49_RESET, "tail-reset@example.test", MailVars.of());
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE to_addr = 'tail-reset@example.test' ORDER BY id DESC LIMIT 1", String.class))
        .contains("\n\n不是你申请的重置请马上联系超管。\n\n").endsWith("\n\nIf you did not request this reset, contact a super admin immediately.")
        .doesNotContain("不是你本人操作");
    JsonNode p = body(preview("E49_REBOUND", draft(text("E49_REBOUND", version("E49_REBOUND")), Map.of(), null)).andExpect(status().isOk()));
    assertThat(p.get("zh").get("tail").asString()).isEqualTo("不是你本人操作请马上联系超管。");
    assertThat(p.get("zh").get("body").asString()).doesNotContain("联系超管");
    String all = p.get("body").asString();
    assertThat(all.split("不是你本人操作请马上联系超管。", -1)).hasSize(2);
    assertThat(all.split("If this was not you, contact a super admin immediately.", -1)).hasSize(2);
    mailer.send(TemplateKey.E49_REBOUND, "tail@example.test", MailVars.of());
    String mail = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE to_addr = 'tail@example.test' ORDER BY id DESC LIMIT 1", String.class);
    assertThat(mail).isEqualTo(all).endsWith("\n\nIf this was not you, contact a super admin immediately.");
    // 固定结尾的位置（PR #19 第 3 轮复审 🟢7）：管理员自己在中英正文里也写了这一句，tailAt 只指中文那段末尾和整封信末尾
    Map<String, String> t = text("E49_REBOUND", version("E49_REBOUND"));
    JsonNode q = body(preview("E49_REBOUND", draft(t, Map.of("zhBody", "不是你本人操作请马上联系超管。" + t.get("zhBody"),
        "enBody", t.get("enBody") + "\n\nIf this was not you, contact a super admin immediately."), null)).andExpect(status().isOk()));
    String qb = q.get("body").asString();
    JsonNode at = q.get("tailAt");
    assertThat(at).hasSize(2);
    assertThat(qb.substring(at.get(0).get(0).asInt(), at.get(0).get(1).asInt())).isEqualTo("不是你本人操作请马上联系超管。");
    assertThat(qb.substring(at.get(1).get(0).asInt(), at.get(1).get(1).asInt())).isEqualTo("If this was not you, contact a super admin immediately.");
    assertThat(at.get(1).get(1).asInt()).isEqualTo(qb.length());
    assertThat(qb.indexOf("不是你本人操作请马上联系超管。")).as("自己写的那句在前面，不是 tailAt 指的").isLessThan(at.get(0).get(0).asInt());
    assertThat(qb.substring(at.get(0).get(1).asInt())).startsWith("\n\n").contains("If this was not you");
    // 安全提醒模板没有固定结尾，tailAt 为空
    assertThat(body(preview("E49_ALERT", draft(text("E49_ALERT", version("E49_ALERT")), Map.of(), null)).andExpect(status().isOk())).get("tailAt")).isEmpty();
    // 渲染上限算上固定结尾：正文 {code} 写 99 次（99 × 201 = 19899）+ 85 个字 = 19984，加上空一行和 15 个字的结尾 = 20001 超了；84 个字正好 20000
    long v0 = versions();
    long a0 = tplAudits();
    long o0 = outbox();
    Map<String, Object> b = draft(seed, Map.of("zhBody", "{code}".repeat(99) + "字".repeat(85)), null);
    assertThat(body(preview("STAFF_CODE", b).andExpect(status().isBadRequest())).get("fields").get("zh.body").get("code").asString()).isEqualTo("TOO_LONG_RENDERED");
    assertThat(versions()).isEqualTo(v0);
    assertThat(tplAudits()).isEqualTo(a0);
    assertThat(outbox()).isEqualTo(o0);
    b = draft(seed, Map.of("zhBody", "{code}".repeat(99) + "字".repeat(84)), null);
    preview("STAFF_CODE", b).andExpect(status().isOk());
  }

  @Test
  @DisplayName("测试审查 🟡1：四段都写到上限再保存，200；提醒信里每项改前改后超过 500 字截短并写\"全文见审计日志\"，审计里是全文")
  void 改到上限的提醒截短() throws Exception {
    int v = version("STAFF_CODE");
    Map<String, String> big = Map.of("zhSubject", "主".repeat(200), "enSubject", "S".repeat(200), "zhBody", "{code}" + "正".repeat(3994),
        "enBody", "{code}" + "B".repeat(3994));
    long o0 = outbox();
    body(save("STAFF_CODE", draft(seed, big, v)).andExpect(status().isOk()));
    List<String> alerts = jdbc.queryForList("SELECT body FROM mail_outbox WHERE kind = 'TEMPLATE_CHANGED' ORDER BY id DESC LIMIT 2", String.class);
    assertThat(outbox()).isEqualTo(o0 + 2);
    for (String a : alerts) {
      // 每项截到 500 个字（{code} 占 6 个）+ "…" + 说明；中文段写中文说明，英文段写英文说明
      assertThat(a).contains("{code}" + "正".repeat(494) + "…（太长，后面省略，全文见审计日志）").doesNotContain("正".repeat(495))
          .contains("{code}" + "B".repeat(494) + "… (truncated; see the audit log for the full text)").doesNotContain("B".repeat(495))
          .contains("主".repeat(200)).contains("S".repeat(200));
    }
    Map<String, Object> au = jdbc.queryForMap("SELECT after_json FROM audit_log WHERE object_type = 'template' AND object_id = 'STAFF_CODE' ORDER BY id DESC LIMIT 1");
    assertThat(au.get("after_json").toString()).contains("正".repeat(3994));
  }
}
