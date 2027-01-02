package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/** 第 8 批 B8-1：宿主机 crm 命令报来的部署告警（R9，发邮件）和服务器命令审计（operators add-temp / remove-temp、rollback、update --resume） */
class DeployOpsTest extends AdminTestSupport {
  @Autowired OpsController ops;

  private ResultActions post(String path, Object body, String token) throws Exception {
    var b = MockMvcRequestBuilders.post(path).contentType("application/json").content(JSON.writeValueAsString(body));
    if (token != null) b.header("X-Crm-Ops", token);
    return mvc.perform(b);
  }

  private void clean() {
    jdbc.update("DELETE FROM mt_alert WHERE open_key LIKE 'MON:MON_SERVER:%'");
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'MONITOR_ALERT'");
    jdbc.update("DELETE FROM monitor_count WHERE kind LIKE 'MON_SERVER:%'");
    // 邮件名额行带 MonitorCounts.GATE 前缀（GATE:MON_SERVER:…）：不删的话同一 UTC 小时在同一个库里第二次跑，名额挡住了信、0 封（crm-a-batch#3#7 发现，同 #113 StaffPageTest 第 2 次）
    jdbc.update("DELETE FROM monitor_count WHERE kind LIKE 'GATE:MON\\_SERVER:%'");
  }

  private List<String> openKeys() {
    return jdbc.queryForList("SELECT open_key FROM mt_alert WHERE open_key LIKE 'MON:MON_SERVER:%' ORDER BY id", String.class);
  }

  @Test
  @DisplayName("B8-1 R9 /internal/ops/deploy-alerts：生产 crm update 的告警写高级提醒、发 SECURITY_ALERT_EMAILS；同一类同一 UTC 小时只一条；不认识的类别、时刻格式不对 → 400、什么都不写；没令牌 → 404")
  void deployAlerts() throws Exception {
    clean();
    try {
      var a1 = Map.of("kind", "health", "detail", "换镜像后 240 秒内健康检查没通过", "atUtc", "2026-12-23T10:05:00");
      var a2 = Map.of("kind", "health", "detail", "又一次没通过", "atUtc", "2026-12-23T10:06:00");
      var a3 = Map.of("kind", "web", "detail", "web 被 OOM 杀过", "atUtc", "2026-12-23T10:06:00");
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of(a1, a2, a3)), ops.tokenForTests()).andExpect(status().isOk()).andExpect(jsonPath("$.raised").value(2));
      assertThat(openKeys()).containsExactly("MON:MON_SERVER:health@2026-12-23T10", "MON:MON_SERVER:web@2026-12-23T10");
      var title = jdbc.queryForObject("SELECT title_zh FROM mt_alert WHERE open_key = 'MON:MON_SERVER:health@2026-12-23T10'", String.class);
      assertThat(title).isEqualTo("服务器告警（crm update）：换镜像后健康检查没通过");
      assertThat(jdbc.queryForList("SELECT DISTINCT to_addr FROM mail_outbox WHERE kind = 'MONITOR_ALERT' ORDER BY to_addr", String.class))
          .containsExactly("alert1@example.test", "alert2@example.test");
      // 下一个小时同一类再写一条
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of(Map.of("kind", "health", "detail", "x", "atUtc", "2026-12-23T11:00:00"))), ops.tokenForTests())
          .andExpect(jsonPath("$.raised").value(1));
      assertThat(openKeys()).hasSize(3);
      // 第 8 批 B8-2：crm backup 报的（备份没做成 / 没传到异地）同样是高级提醒，标题写明是 crm backup
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of(Map.of("kind", "backup", "detail", "上传异地失败 1 个", "atUtc", "2026-12-23T11:07:00"))), ops.tokenForTests())
          .andExpect(jsonPath("$.raised").value(1));
      assertThat(jdbc.queryForObject("SELECT title_zh FROM mt_alert WHERE open_key = 'MON:MON_SERVER:backup@2026-12-23T11'", String.class))
          .isEqualTo("服务器告警（crm backup）：备份没做成或没传到异地");
      assertThat(openKeys()).hasSize(4);
      // crm-a-batch#1 #288 审查 🟡2：连接上限单独一类 connlimit，和 config 同一小时各写一条（不再抢掉 config 那一条）
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of(Map.of("kind", "connlimit", "detail", "连接上限没装：认不出公网网卡", "atUtc", "2026-12-23T11:01:00"),
          Map.of("kind", "config", "detail", "拒绝：CRM_DOMAIN 不是合法的域名", "atUtc", "2026-12-23T11:01:00"))), ops.tokenForTests()).andExpect(jsonPath("$.raised").value(2));
      assertThat(jdbc.queryForObject("SELECT title_zh FROM mt_alert WHERE open_key = 'MON:MON_SERVER:connlimit@2026-12-23T11'", String.class))
          .isEqualTo("服务器告警（crm update）：80 / 443 连接上限不在或装不上");
      assertThat(openKeys()).contains("MON:MON_SERVER:config@2026-12-23T11").hasSize(6);
      // crm-a-batch#3#7：编排文件和镜像不配套单独一类 compose（不借用 config：同一小时 config 那一条照样各写各的）
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of(Map.of("kind", "compose", "detail", "！！！编排文件旧：/opt/crm/compose.yml 和正在跑的镜像配套的生产编排不一样", "atUtc", "2026-12-23T11:02:00"))),
          ops.tokenForTests()).andExpect(jsonPath("$.raised").value(1));
      assertThat(jdbc.queryForObject("SELECT title_zh FROM mt_alert WHERE open_key = 'MON:MON_SERVER:compose@2026-12-23T11'", String.class))
          .isEqualTo("服务器告警（crm update）：编排文件和正在跑的镜像不配套");
      assertThat(openKeys()).contains("MON:MON_SERVER:config@2026-12-23T11").hasSize(7);
      // 拒绝：什么都不写
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of(Map.of("kind", "rm -rf", "detail", "x", "atUtc", "2026-12-23T12:00:00"))), ops.tokenForTests()).andExpect(status().isBadRequest());
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of(Map.of("kind", "health", "detail", "x", "atUtc", "昨天"))), ops.tokenForTests()).andExpect(status().isBadRequest());
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of()), ops.tokenForTests()).andExpect(status().isBadRequest());
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of(Map.of("kind", "health", "detail", "x", "atUtc", "2026-12-23T13:00:00"))), null).andExpect(status().isNotFound());
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of(Map.of("kind", "health", "detail", "x", "atUtc", "2026-12-23T13:00:00"))), "x" + ops.tokenForTests())
          .andExpect(status().isNotFound());
      assertThat(openKeys()).as("被拒的一条都没写").hasSize(7);
    } finally {
      clean();
    }
  }

  @Test
  @DisplayName("crm-prod-first-start#2（#246 审查 🟡2）：health 类告警按 cause 写标题——卡在数据库 / Redis 和换应用分开写、分开记（同一小时不合并）；没有 cause（旧版工具）、不认识的 cause 照旧标题，不 400")
  void healthTitleByCause() throws Exception {
    clean();
    try {
      String q = "SELECT title_zh FROM mt_alert WHERE open_key = ?";
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of(
          Map.of("kind", "health", "detail", "数据库 / Redis（mysql、redis）的健康检查没通过：等到第 6 秒就失败了", "atUtc", "2026-12-23T10:05:00", "cause", "db-exited"),
          Map.of("kind", "health", "detail", "换镜像后（crm-app）健康检查没通过：等满上限 240 秒", "atUtc", "2026-12-23T10:06:00", "cause", "app-timeout"))), ops.tokenForTests())
          .andExpect(status().isOk()).andExpect(jsonPath("$.raised").value(2));
      assertThat(openKeys()).containsExactly("MON:MON_SERVER:health-db@2026-12-23T10", "MON:MON_SERVER:health@2026-12-23T10");
      assertThat(jdbc.queryForObject(q, String.class, "MON:MON_SERVER:health-db@2026-12-23T10")).isEqualTo("服务器告警（crm update）：数据库 / Redis 中途变 unhealthy 或退出，没有换应用");
      assertThat(jdbc.queryForObject(q, String.class, "MON:MON_SERVER:health@2026-12-23T10")).isEqualTo("服务器告警（crm update）：换镜像后应用容器等满上限仍不健康");
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of(
          Map.of("kind", "health", "detail", "x", "atUtc", "2026-12-23T11:05:00", "cause", "db-timeout"),
          Map.of("kind", "health", "detail", "y", "atUtc", "2026-12-23T12:05:00", "cause", "app-exited"),
          Map.of("kind", "health", "detail", "z", "atUtc", "2026-12-23T13:05:00", "cause", "将来的新原因"))), ops.tokenForTests())
          .andExpect(status().isOk()).andExpect(jsonPath("$.raised").value(3));
      assertThat(jdbc.queryForObject(q, String.class, "MON:MON_SERVER:health-db@2026-12-23T11")).isEqualTo("服务器告警（crm update）：数据库 / Redis 等满上限仍不健康，没有换应用");
      assertThat(jdbc.queryForObject(q, String.class, "MON:MON_SERVER:health@2026-12-23T12")).isEqualTo("服务器告警（crm update）：换镜像后应用容器中途变 unhealthy 或退出");
      assertThat(jdbc.queryForObject(q, String.class, "MON:MON_SERVER:health@2026-12-23T13")).as("不认识的 cause 按旧标题，不 400").isEqualTo("服务器告警（crm update）：换镜像后健康检查没通过");
      // cause 只对 health 类有意义：别的类带了也照旧
      post("/internal/ops/deploy-alerts", Map.of("alerts", List.of(Map.of("kind", "web", "detail", "w", "atUtc", "2026-12-23T14:05:00", "cause", "db-exited"))), ops.tokenForTests())
          .andExpect(status().isOk());
      assertThat(jdbc.queryForObject(q, String.class, "MON:MON_SERVER:web@2026-12-23T14")).isEqualTo("服务器告警（crm update）：web 被 OOM 杀或重启过");
    } finally {
      clean();
    }
  }

  @Test
  @DisplayName("B8-1 /internal/ops/server-audit：临时允许名单加删、回滚、恢复自动更新各记一条高危审计（经办人服务器命令·姓名、带宿主机核对的登录身份和发生时刻）+ 一条高级提醒；不认识的命令 → 400 不记；没令牌 → 404 不记")
  void serverAudit() throws Exception {
    clean();
    String q = "SELECT COUNT(*) FROM audit_log WHERE object_type = 'server'";
    long before = jdbc.queryForObject(q, Long.class);
    try {
      var identity = Map.of("path", "console-root", "loginUser", "root", "tty", "tty1", "evil", "x");
      String[][] cases = new String[][] {{"operators add-temp", "允许名单·临时加入"}, {"operators remove-temp", "允许名单·删除临时"}, {"rollback", "回滚版本"}, {"update --resume", "恢复自动更新"}, {"set-doc-keys", "写入证件密钥"}, {"setup", "填写外部配置"}, {"update-compose", "更新编排文件"}, {"prune-images", "清理旧镜像"}};
      // 用例覆盖审计命令名单里的每一种（名单加了命令，这里不跟着加就红）
      assertThat(java.util.Arrays.stream(cases).map(c -> c[0])).containsExactlyInAnyOrderElementsOf(DeployOpsController.AUDIT_COMMANDS);
      for (String[] c : cases) {
        post("/internal/ops/server-audit", Map.of("command", c[0], "operator", "Amos", "detail", "细节 " + c[0], "atUtc", "2026-12-23T10:0" + c[0].length() % 10 + ":00", "identity", identity),
            ops.tokenForTests()).andExpect(status().isOk());
        var row = jdbc.queryForMap("SELECT actor_type, actor_name, category, action, object_id, high_risk, reason, extra_json FROM audit_log WHERE object_type = 'server' ORDER BY id DESC LIMIT 1");
        assertThat(row.get("actor_type")).isEqualTo("SERVER_CMD");
        assertThat(row.get("actor_name")).isEqualTo("服务器命令·Amos");
        assertThat(row.get("category")).isEqualTo("系统");
        assertThat(row.get("action")).isEqualTo(c[1]);
        assertThat(row.get("object_id")).isEqualTo(c[0]);
        assertThat(row.get("high_risk")).isEqualTo(true);
        assertThat(row.get("reason")).isEqualTo("细节 " + c[0]);
        assertThat(String.valueOf(row.get("extra_json"))).contains("console-root").contains("atUtcOnServer").doesNotContain("evil");
      }
      assertThat(jdbc.queryForObject(q, Long.class)).isEqualTo(before + cases.length); // 每种命令各一条（按名单长度算，不写死个数：crm-ops#1 加 prune-images 时写死的 7 红过）
      assertThat(openKeys()).allMatch(k -> k.startsWith("MON:MON_SERVER:server-cmd@")).isNotEmpty();
      post("/internal/ops/server-audit", Map.of("command", "restore", "operator", "Amos", "detail", "x", "atUtc", "2026-12-23T10:00:00"), ops.tokenForTests()).andExpect(status().isBadRequest());
      post("/internal/ops/server-audit", Map.of("command", "rollback", "operator", "Amos", "detail", "x", "atUtc", "2026-12-23T10:00:00"), null).andExpect(status().isNotFound());
      assertThat(jdbc.queryForObject(q, Long.class)).as("被拒的不记").isEqualTo(before + cases.length);
    } finally {
      clean();
    }
  }
}
