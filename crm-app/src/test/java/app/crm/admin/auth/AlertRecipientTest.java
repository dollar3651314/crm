package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.admin.api.AdminContext;
import app.crm.alert.internal.AlertRecipientService;
import app.crm.notify.api.TemplateKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 提醒邮箱（任务书第 1 批 D4-c）：权限、输入上限、删最后一个 409 且无副作用、并发删只剩一个成功、模板只读。
 *
 * <p>断言按任务书"有上限输入要有刚好等于和上限+1两条"、"被拒请求断言无副作用"、"真多线程 ≥5 轮"来写。
 */
class AlertRecipientTest extends ApprovalTestSupport {
  private static final String URL = "/api/admin/alert-recipients";
  private static final int EMAIL_MAX = 254;

  @Autowired
  AlertRecipientService service;

  private int seq;

  String role(String code, String... perms) {
    String real = code + "_" + (++seq) + "_" + (System.nanoTime() % 100000);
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
    return jdbc.queryForObject("SELECT COUNT(*) FROM alert_recipient", Long.class);
  }

  long auditRows() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'alert_recipient'", Long.class);
  }

  static String email(int len) {
    String tail = "@example.test";
    String head = "a".repeat(len - tail.length());
    return head + tail;
  }

  @Test
  @DisplayName("权限：没有 XT-04 一律 403，有 XT-04 能看")
  void needsPerm() throws Exception {
    var plain = role("alert_plain", "KH-01");
    Who blind = who(plain, "看不到提醒邮箱");
    getAs(URL, OFFICE_IP, blind.c()).andExpect(status().isForbidden());

    var allowed = role("alert_ok", "XT-04");
    Who can = who(allowed, "管提醒邮箱");
    getAs(URL, OFFICE_IP, can.c()).andExpect(status().isOk());
  }

  @Test
  @DisplayName("输入上限：254 个字符刚好通过，255 个被拒；列长与上限一致")
  void emailLength() throws Exception {
    var allowed = role("alert_len", "XT-04");
    Who can = who(allowed, "管提醒邮箱长度");
    assertThat(jdbc.queryForObject("SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()"
        + " AND TABLE_NAME = 'alert_recipient' AND COLUMN_NAME = 'email'", Long.class)).isEqualTo(EMAIL_MAX);

    postJson(URL, OFFICE_IP, Map.of("category", "MT5", "email", email(EMAIL_MAX)), can.c()).andExpect(status().isOk());
    long before = rows();
    long audits = auditRows();
    postJson("/api/admin/alert-recipients", OFFICE_IP, Map.of("category", "MT5", "email", email(EMAIL_MAX + 1)), can.c())
        .andExpect(status().isBadRequest());
    assertThat(rows()).as("被拒的请求不能写进表").isEqualTo(before);
    assertThat(auditRows()).as("被拒的请求不能写审计").isEqualTo(audits);
  }

  @Test
  @DisplayName("格式当场提示：没有 @ 的地址 400，且一行都不写")
  void badFormat() throws Exception {
    var allowed = role("alert_fmt", "XT-04");
    Who can = who(allowed, "管提醒邮箱格式");
    long audits = auditRows();
    postJson("/api/admin/alert-recipients", OFFICE_IP, Map.of("category", "MT5", "email", "not-an-email"), can.c())
        .andExpect(status().isBadRequest());
    assertThat(rows()).isZero();
    assertThat(auditRows()).isEqualTo(audits);
  }

  @Test
  @DisplayName("删最后一个：409 AC-08-56，且没有删行、没有审计")
  void lastOne409() throws Exception {
    var allowed = role("alert_last", "XT-04");
    Who can = who(allowed, "管提醒邮箱删除");
    var added = body(postJson(URL, OFFICE_IP, Map.of("category", "RECON", "email", "one@example.test"), can.c()).andExpect(status().isOk()));
    long id = added.get("id").asLong();
    long audits = auditRows();

    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(URL + "/" + id).cookie(can.c())
        .with(r -> {
          r.setRemoteAddr(OFFICE_IP);
          return r;
        })).andExpect(status().isConflict());

    assertThat(rows()).as("409 的被拒请求不能删掉最后一行").isEqualTo(1);
    assertThat(auditRows()).as("被拒请求不能写审计").isEqualTo(audits);
  }

  @Test
  @DisplayName("并发删同一类只剩一个：5 轮每轮只能一个成功")
  void concurrentDeleteLast() throws Exception {
    var allowed = role("alert_cc", "XT-04");
    Who can = who(allowed, "并发的");
    AdminContext ctx = new AdminContext(can.s().id(), can.s().name(), can.s().email(), allowed, Set.of("XT-04"), OFFICE_IP, "h", false);

    for (int round = 0; round < 5; round++) {
      jdbc.update("DELETE FROM alert_recipient");
      long a = body(postJson(URL, OFFICE_IP, Map.of("category", "PAYOUT", "email", "a" + round + "@example.test"), can.c())
          .andExpect(status().isOk())).get("id").asLong();
      long b = body(postJson(URL, OFFICE_IP, Map.of("category", "PAYOUT", "email", "b" + round + "@example.test"), can.c())
          .andExpect(status().isOk())).get("id").asLong();

      ExecutorService pool = Executors.newFixedThreadPool(2);
      List<Callable<String>> jobs = new ArrayList<>();
      for (long id : new long[] {a, b}) {
        jobs.add(() -> {
          try {
            service.delete(id, ctx, OFFICE_IP);
            return "OK";
          } catch (RuntimeException e) {
            return e instanceof app.crm.common.error.BizException be && be.status() == 409 ? "409" : "OTHER:" + e;
          }
        });
      }
      List<Future<String>> out = pool.invokeAll(jobs);
      pool.shutdown();
      List<String> results = new ArrayList<>();
      for (Future<String> f : out) results.add(f.get());
      assertThat(results).as("第 %d 轮", round).containsExactlyInAnyOrder("OK", "409");
      assertThat(rows()).as("最后必须还剩一行").isEqualTo(1);
    }
  }

  @Test
  @DisplayName("模板：两个新键只读、属于安全类")
  void templatesReadOnly() {
    assertThat(TemplateKey.ALERT_TEST.audience).isEqualTo(TemplateKey.Audience.SECURITY);
    assertThat(TemplateKey.ALERT_CHANGED.audience).isEqualTo(TemplateKey.Audience.SECURITY);
    assertThat(TemplateKey.ALERT_TEST.editable()).isFalse();
    assertThat(TemplateKey.ALERT_CHANGED.editable()).isFalse();
  }
}
