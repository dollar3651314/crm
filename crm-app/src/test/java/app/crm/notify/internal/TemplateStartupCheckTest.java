package app.crm.notify.internal;

import app.crm.notify.api.TemplateKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import app.crm.notify.api.TemplateMailer;
import org.springframework.test.context.ActiveProfiles;

/**
 * 启动检查 TemplateStartupCheck（PR #19 运维安全审查 🟢2、测试审查 🟡3 的库里检查；复审 🟡3 按默认分两种）：Flyway 跑完的库过得了；
 * 缺行、变量错（会让发信失败）拒绝启动；网址、太长、看不见的字只告警、发一封固定正文的安全提醒、照常启动。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-template-startup")
@ActiveProfiles("test")
class TemplateStartupCheckTest {
  @Autowired
  TemplateRepo repo;
  @Autowired
  TemplateMailer mailer;
  @Autowired
  JdbcTemplate jdbc;

  TemplateRepo fake(List<TemplateRepo.Row> rows) {
    return new TemplateRepo(null) {
      @Override
      public List<Row> allCurrent() {
        return rows;
      }
    };
  }

  @Autowired
  java.time.Clock clock;

  TemplateStartupCheck check(TemplateRepo r) {
    return new TemplateStartupCheck(r, mailer, jdbc, clock);
  }

  /** 把以前发过的"模板有问题"提醒都挪到两天前，免得 24 小时一次的限制影响这次用例 */
  void ageAlerts() {
    jdbc.update("UPDATE mail_outbox SET created_at = ? WHERE kind = 'TEMPLATE_CHECK'", app.crm.common.time.ClockConfig.utc(clock).minusDays(2));
  }

  long checkMails() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'TEMPLATE_CHECK'", Long.class);
  }

  @Test
  @DisplayName("Flyway 跑完的库：目录里每个键（按 TemplateKey 数算，不写死 20 行）× 中英的当前版本都在，都过 TemplateText.check")
  void 库里的模板都过检查() {
    List<TemplateRepo.Row> cur = repo.allCurrent();
    assertThat(cur).hasSize(TemplateKey.values().length * 2);
    assertThat(TemplateStartupCheck.problems(cur)).isEmpty();
  }

  static List<TemplateRepo.Row> replace(List<TemplateRepo.Row> rows, String key, String lang, String subject, String body) {
    List<TemplateRepo.Row> out = new ArrayList<>();
    for (TemplateRepo.Row r : rows) {
      if (r.key().equals(key) && r.lang().equals(lang)) {
        if (subject != null) out.add(new TemplateRepo.Row(r.key(), r.lang(), r.version(), subject, body, r.byType(), r.byId(), r.byName(), r.at()));
      } else out.add(r);
    }
    return out;
  }

  @Test
  @DisplayName("反例：缺英文行、正文带网址、少必须的变量都报；有问题时启动直接失败，信息里有键和字段")
  void 反例() {
    List<TemplateRepo.Row> cur = repo.allCurrent();
    assertThat(TemplateStartupCheck.problems(replace(cur, "STAFF_CODE", "en", null, null))).containsExactly("STAFF_CODE 当前版本缺英文");
    assertThat(TemplateStartupCheck.problems(replace(cur, "STAFF_INVITE", "zh", "邀请", "访问 evil.com 登录 {link} {role} {deadline}")))
        .containsExactly("STAFF_INVITE/zh.body：LINK evil.com");
    assertThat(TemplateStartupCheck.problems(replace(cur, "E49_ALERT", "zh", "提醒", "{operator} {staffId}"))).containsExactly("E49_ALERT/zh.body：MISSING_VAR reason");
    long m0 = checkMails();
    assertThatThrownBy(() -> check(fake(replace(cur, "STAFF_CODE", "en", null, null))).afterSingletonsInstantiated())
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("拒绝启动").hasMessageContaining("STAFF_CODE 当前版本缺英文");
    check(repo).afterSingletonsInstantiated();
    assertThat(checkMails()).as("库里没问题：不发提醒").isEqualTo(m0);
  }

  @Test
  @DisplayName("复审 🟡3：会让发信失败的（缺行、变量写法不对、不认识的变量、少必须的变量）拒绝启动，不发提醒；同一字段里排在前面的\"只告警\"问题盖不住变量错误")
  void 会让发信失败的拒绝启动() {
    List<TemplateRepo.Row> cur = repo.allCurrent();
    long m0 = checkMails();
    List<List<TemplateRepo.Row>> bad = List.of(
        replace(cur, "STAFF_CODE", "zh", null, null),
        replace(cur, "STAFF_CODE", "zh", "验证码", "验证码 {code"),
        replace(cur, "STAFF_CODE", "en", "Code {nope}", "Code {code}"),
        replace(cur, "STAFF_CODE", "zh", "验证码", "没有变量"),
        // 看不见的字（BAD_CHAR，排在变量检查前面）+ 不认识的变量：仍然拒绝启动
        replace(cur, "STAFF_CODE", "zh", "验证码", "\u202E {code} {nope}"),
        // 太长（TOO_LONG）+ 少必须的变量
        replace(cur, "STAFF_CODE", "zh", "验证码", "字".repeat(4001)),
        // 网址 + 变量写法不对
        replace(cur, "STAFF_INVITE", "en", "Invite", "evil.com {link} {deadline"));
    List<String> want = List.of("STAFF_CODE 当前版本缺中文", "STAFF_CODE/zh.body：VAR_SYNTAX", "STAFF_CODE/en.subject：UNKNOWN_VAR nope",
        "STAFF_CODE/zh.body：MISSING_VAR code", "STAFF_CODE/zh.body：UNKNOWN_VAR nope", "STAFF_CODE/zh.body：MISSING_VAR code", "STAFF_INVITE/en.body：VAR_SYNTAX");
    for (int i = 0; i < bad.size(); i++) {
      var rows = bad.get(i);
      assertThatThrownBy(() -> check(fake(rows)).afterSingletonsInstantiated()).as(want.get(i))
          .isInstanceOf(IllegalStateException.class).hasMessageContaining("拒绝启动").hasMessageContaining(want.get(i));
    }
    assertThat(checkMails()).isEqualTo(m0);
  }

  @Test
  @DisplayName("复审 🟡3：不影响发信的（网址、展开后太长、看不见的字）只告警：照常启动，给每个安全提醒邮箱发一封固定正文的提醒，只写键、字段、代码，不写网址原文")
  void 不影响发信的只告警() {
    List<TemplateRepo.Row> cur = repo.allCurrent();
    List<TemplateRepo.Row> rows = replace(cur, "STAFF_INVITE", "zh", "邀请", "访问 evil.com 登录 {link} {role} {deadline}");
    rows = replace(rows, "STAFF_CODE", "zh", "验证码 {code}", "{code}".repeat(99) + "字".repeat(100));
    rows = replace(rows, "E49_RESET", "en", "Reset\u202E", "Your 2FA was reset.");
    // 主题里的 {code}（PR #23 联合审查 🟢 新加的 CODE_IN_SUBJECT）也只告警、照常启动：库里已有的旧模板不会因为这条新规则起不来
    assertThat(TemplateStartupCheck.problems(rows)).containsExactlyInAnyOrder("STAFF_INVITE/zh.body：LINK evil.com", "STAFF_CODE/zh.body：TOO_LONG_RENDERED 20000",
        "STAFF_CODE/zh.subject：CODE_IN_SUBJECT code", "E49_RESET/en.subject：BAD_CHAR U+202E");
    ageAlerts();
    long m0 = checkMails();
    check(fake(rows)).afterSingletonsInstantiated();
    List<java.util.Map<String, Object>> mails = jdbc.queryForList("SELECT to_addr, subject, body FROM mail_outbox WHERE kind = 'TEMPLATE_CHECK' ORDER BY id DESC LIMIT 2");
    assertThat(checkMails()).isEqualTo(m0 + 2);
    assertThat(mails).extracting(m -> m.get("to_addr")).containsExactlyInAnyOrder("alert1@example.test", "alert2@example.test");
    for (var m : mails) {
      assertThat((String) m.get("subject")).isEqualTo("【安全提醒】通知模板有问题 / Notification templates need attention");
      assertThat((String) m.get("body")).contains("STAFF_INVITE / zh.body：LINK", "STAFF_CODE / zh.body：TOO_LONG_RENDERED", "STAFF_CODE / zh.subject：CODE_IN_SUBJECT", "E49_RESET / en.subject：BAD_CHAR")
          .doesNotContain("evil.com").doesNotContain("\u202E").contains("不影响发信").contains("mail still goes out");
    }
    // 24 小时内再启动：不再发（复审 🟢4）；过了 24 小时再发
    check(fake(rows)).afterSingletonsInstantiated();
    assertThat(checkMails()).isEqualTo(m0 + 2);
    ageAlerts();
    check(fake(rows)).afterSingletonsInstantiated();
    assertThat(checkMails()).isEqualTo(m0 + 4);
    // 只有告警的也不会被当成拒绝启动
    assertThat(TemplateStartupCheck.findings(rows)).noneMatch(TemplateStartupCheck.Finding::fatal);
    // 别让别的测试的发送任务把这两封捡去发
    jdbc.update("UPDATE mail_outbox SET status = 'FAILED' WHERE kind = 'TEMPLATE_CHECK' AND status = 'PENDING'");
  }
}
