package app.crm.notify.mail;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import app.crm.notify.api.TemplateText;
import app.crm.notify.internal.MailOutbox;
import app.crm.notify.fake.FakeSmtp;
import app.crm.testsupport.MutableClock;
import app.crm.testsupport.TestClockConfig;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 邮件发送队列（技术方案 9.1、9.5）：发出后清空正文；SMTP 临时失败 → 1、5 分钟后各重试一次，三次都失败 → 失败。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-mail-outbox")
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class MailOutboxSenderTest {
  static final FakeSmtp SMTP = new FakeSmtp().start();

  @DynamicPropertySource
  static void mail(DynamicPropertyRegistry r) {
    r.add("spring.mail.port", SMTP::port);
  }

  @Autowired
  MailOutbox mail;
  @Autowired
  MailOutboxSender sender;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  MutableClock clock;
  @Autowired
  TemplateMailer mailer;

  @Test
  @DisplayName("发成功：状态已发、正文清空；前两次失败第三次成功；三次都失败标失败")
  void 发送和重试() {
    clock.set(Instant.parse("2026-12-09T08:00:00Z"));
    // 别的用例类留下的待发邮件（发往别的 SMTP 模拟端口）先清走，只数这个用例自己的
    jdbc.update("UPDATE mail_outbox SET status = 'FAILED' WHERE status IN ('PENDING', 'SENDING')");
    SMTP.reset();
    String n = String.valueOf(System.nanoTime());
    mail.enqueueRaw("TEST", "a" + n + "@example.test", "主题", "正文 123456");
    assertThat(sender.flush()).isEqualTo(1);
    assertThat(SMTP.messages).hasSize(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND status = 'SENT' AND body IS NULL", Integer.class, "a" + n + "@example.test"))
        .isEqualTo(1);

    SMTP.reset();
    SMTP.failFirst.set(2);
    mail.enqueueRaw("TEST", "b" + n + "@example.test", "主题", "正文");
    assertThat(sender.flush()).isZero();
    clock.advance(Duration.ofSeconds(59));
    assertThat(sender.flush()).isZero(); // 1 分钟没到不重试
    clock.advance(Duration.ofSeconds(1));
    assertThat(sender.flush()).isZero();
    clock.advance(Duration.ofMinutes(5));
    assertThat(sender.flush()).isEqualTo(1);

    SMTP.reset();
    SMTP.failFirst.set(3);
    mail.enqueueRaw("TEST", "c" + n + "@example.test", "主题", "正文");
    sender.flush();
    clock.advance(Duration.ofMinutes(1));
    sender.flush();
    clock.advance(Duration.ofMinutes(5));
    sender.flush();
    assertThat(jdbc.queryForObject("SELECT status FROM mail_outbox WHERE to_addr = ?", String.class, "c" + n + "@example.test")).isEqualTo("FAILED");
    // 放弃了也清空正文，长邮件的 body_long 也清（PR #19 第 3 轮复审 🟢5）
    SMTP.reset();
    SMTP.failFirst.set(3);
    mail.enqueueRaw("TEST", "d" + n + "@example.test", "主题", "😀".repeat(16384));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND body_long IS NOT NULL", Integer.class, "d" + n + "@example.test")).isEqualTo(1);
    sender.flush();
    clock.advance(Duration.ofMinutes(1));
    sender.flush();
    clock.advance(Duration.ofMinutes(5));
    sender.flush();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr IN (?, ?) AND status = 'FAILED' AND body IS NULL AND body_long IS NULL", Integer.class,
        "c" + n + "@example.test", "d" + n + "@example.test")).isEqualTo(2);
  }

  /** 解码后的主题、正文（JavaMail 对中文用 base64 / quoted-printable，长主题会折行） */
  static String[] decode(FakeSmtp.Message m) throws Exception {
    var msg = new jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(new java.util.Properties()),
        new java.io.ByteArrayInputStream(m.data().getBytes(StandardCharsets.UTF_8)));
    return new String[] {msg.getSubject(), String.valueOf(msg.getContent()).replace("\r\n", "\n")};
  }

  @Test
  @DisplayName("PR #19 测试审查 🔴1：四段都写到上限、每个变量都是最长的值，真发出去——主题、正文一字不少（长的走 V7 的 subject_long、body_long），发完正文清空")
  void 模板和变量都到上限也发得出去() throws Exception {
    clock.set(Instant.parse("2026-12-09T08:00:00Z"));
    jdbc.update("UPDATE mail_outbox SET status = 'FAILED' WHERE status IN ('PENDING', 'SENDING')");
    SMTP.reset();
    TemplateKey k = TemplateKey.E49_ALERT;
    // 渲染后最坏长度正好等于上限：reason 501、operator 129、staffId 201（截短后各多一个"…"）
    String zhS = "{reason}{operator}{staffId}" + "😀".repeat(TemplateText.RENDERED_SUBJECT_MAX - 501 - 129 - 201);
    String zhB = "{reason}".repeat(39) + "{operator}{staffId}" + "😀".repeat(TemplateText.RENDERED_BODY_MAX - 39 * 501 - 129 - 201);
    String enS = "{reason}{operator}{staffId}" + "x".repeat(TemplateText.RENDERED_SUBJECT_MAX - 501 - 129 - 201);
    String enB = "{reason}".repeat(39) + "{operator}{staffId}" + "y".repeat(TemplateText.RENDERED_BODY_MAX - 39 * 501 - 129 - 201);
    assertThat(TemplateText.check(k, new TemplateText.Draft(zhS, zhB), new TemplateText.Draft(enS, enB))).as("这份模板能保存").isEmpty();
    // 多一个字就不能保存
    assertThat(TemplateText.check(k, new TemplateText.Draft(zhS + "a", zhB), new TemplateText.Draft(enS, enB + "b")))
        .containsOnlyKeys("zh.subject", "en.body").allSatisfy((f, p) -> assertThat(p.code()).isEqualTo("TOO_LONG_RENDERED"));
    int v0 = jdbc.queryForObject("SELECT MAX(version) FROM notify_template WHERE template_key = ?", Integer.class, k.name());
    long id0 = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM mail_outbox", Long.class);
    String ins = "INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_at) VALUES (?, ?, ?, ?, ?, 'SYSTEM', UTC_TIMESTAMP(3))";
    jdbc.update(ins, k.name(), "zh", v0 + 1, zhS, zhB);
    jdbc.update(ins, k.name(), "en", v0 + 1, enS, enB);
    try {
      MailVars vars = MailVars.of().put("reason", "😀".repeat(600)).put("operator", "😀".repeat(300)).put("staffId", "😀".repeat(300))
          .put("email", "😀".repeat(300));
      assertThat(mailer.alert(k, vars)).isEqualTo(2);
      Map<String, String> one = Map.of("reason", "😀".repeat(500) + "…", "operator", "😀".repeat(128) + "…", "staffId", "😀".repeat(200) + "…");
      String subject = TemplateText.render(zhS, one::get) + " / " + TemplateText.render(enS, one::get);
      String body = TemplateText.render(zhB, one::get) + "\n\n" + TemplateText.render(enB, one::get);
      assertThat(subject.codePointCount(0, subject.length())).isEqualTo(2 * TemplateText.RENDERED_SUBJECT_MAX + 3);
      assertThat(body.codePointCount(0, body.length())).isEqualTo(2 * TemplateText.RENDERED_BODY_MAX + 2);
      assertThat(body.getBytes(StandardCharsets.UTF_8).length).as("比 TEXT 列（65535 字节）长").isGreaterThan(65_535);
      // 长的写进 subject_long、body_long；subject 留前 200 个字给列表看，body 空着
      assertThat(jdbc.queryForList("SELECT subject, body, subject_long, body_long FROM mail_outbox WHERE id > ?", id0)).hasSize(2).allSatisfy(r -> {
        assertThat(r.get("subject_long")).isEqualTo(subject);
        assertThat(r.get("body_long")).isEqualTo(body);
        assertThat(r.get("body")).isNull();
        assertThat((String) r.get("subject")).isEqualTo(subject.substring(0, subject.offsetByCodePoints(0, 200)));
      });
      assertThat(sender.flush()).isEqualTo(2);
      assertThat(SMTP.messages).hasSize(2);
      for (FakeSmtp.Message m : SMTP.messages) {
        String[] d = decode(m);
        assertThat(d[0]).isEqualTo(subject);
        assertThat(d[1].strip()).isEqualTo(body);
      }
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE id > ? AND status = 'SENT' AND body IS NULL AND body_long IS NULL", Integer.class, id0))
          .isEqualTo(2);
    } finally {
      // 恢复成种子文字（只增表，插一个新版本）
      for (String lang : java.util.List.of("zh", "en")) {
        Map<String, Object> r = jdbc.queryForMap("SELECT subject, body FROM notify_template WHERE template_key = ? AND lang = ? AND version = 1", k.name(), lang);
        jdbc.update(ins, k.name(), lang, v0 + 2, r.get("subject"), r.get("body"));
      }
    }
  }

  @Test
  @DisplayName("短的照旧写 subject、body（长列空着）；正文按字节算：TEXT 装得下的不进 body_long")
  void 短信照旧写原来的列() {
    long id0 = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM mail_outbox", Long.class);
    String n = String.valueOf(System.nanoTime());
    mail.enqueueRaw("TEST", "s" + n + "@example.test", "主".repeat(200), "😀".repeat(16_383));
    mail.enqueueRaw("TEST", "t" + n + "@example.test", "主".repeat(201), "😀".repeat(16_384));
    var rows = jdbc.queryForList("SELECT to_addr, subject, body, subject_long, body_long FROM mail_outbox WHERE id > ? ORDER BY id", id0);
    assertThat(rows).hasSize(2);
    assertThat(rows.get(0).get("subject_long")).isNull();
    assertThat(rows.get(0).get("body_long")).isNull();
    assertThat(rows.get(0).get("body")).isEqualTo("😀".repeat(16_383));
    assertThat(rows.get(1).get("subject_long")).isEqualTo("主".repeat(201));
    assertThat(rows.get(1).get("subject")).isEqualTo("主".repeat(200));
    assertThat(rows.get(1).get("body_long")).isEqualTo("😀".repeat(16_384));
    assertThat(rows.get(1).get("body")).isNull();
    jdbc.update("UPDATE mail_outbox SET status = 'FAILED' WHERE id > ?", id0);
  }
}
