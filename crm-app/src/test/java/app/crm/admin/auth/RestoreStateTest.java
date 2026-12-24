package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.funds.withdraw.WithdrawSettings;
import app.crm.identity.internal.PortalAuthService;
import app.crm.payment.deposit.DepositAddressService;
import app.crm.restore.api.RestoreGate;
import app.crm.tradeacct.internal.MtOpenService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import tools.jackson.databind.JsonNode;

/**
 * 第 7 批 B7-1：{@code crm restore} 导入备份后、启动应用前写的 SQL（技术方案 8.7 续第 1、2 条）。
 * SQL 从 {@code deploy/crm} 的 {@code restore_sql} 原样取出（"-- restore.sql 开始 / 结束"之间），参数用同一个脚本的 {@code restore_vars} 生成（真的跑 bash + python3），
 * 在测试库上执行后核对：5 个业务开关全关（用各模块真的读法读）、{@code restore.pending} 为真、红条接口、{@code /actuator/health} 的 restore 组件、{@code /api/ping} 仍 200、审计两条。
 * 改动的共用表 sys_param 每个用例后按原值还原（SharedRowsGuard 核对），restore_state 删掉。
 */
class RestoreStateTest extends ApprovalTestSupport {
  static final Path CRM = Path.of("../deploy/crm");
  static final List<String> KEYS = List.of(WithdrawSettings.ENABLED, DepositAddressService.KEY_ENABLED, DepositAddressService.KEY_REASON, MtOpenService.PAUSE_KEY,
      app.crm.common.param.SysParams.REGISTER_PAUSED, "TRANSFER_ENABLED");

  @Autowired RestoreGate gate;
  @Autowired WithdrawSettings withdraw;
  @Autowired DepositAddressService deposit;
  @Autowired MtOpenService mtOpen;
  @Autowired PortalAuthService portal;

  private final Map<String, String> saved = new LinkedHashMap<>();

  @BeforeEach
  void save() {
    saved.clear();
    for (String k : KEYS) jdbc.queryForList("SELECT param_value FROM sys_param WHERE param_key = ?", String.class, k).stream().findFirst().ifPresent(v -> saved.put(k, v));
    jdbc.update("DELETE FROM restore_state");
    // 开关先全开（恢复前的样子），才看得出是 SQL 关的
    jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at) VALUES ('withdraw.enabled', '1', UTC_TIMESTAMP(3)), ('DEPOSIT_ENABLED', '1', UTC_TIMESTAMP(3)),"
        + " ('MT_OPEN_PAUSED', '0', UTC_TIMESTAMP(3)) AS v ON DUPLICATE KEY UPDATE param_value = v.param_value");
    jdbc.update("DELETE FROM sys_param WHERE param_key IN ('REGISTER_PAUSED', 'TRANSFER_ENABLED')");
  }

  @AfterEach
  void restoreParams() {
    jdbc.update("DELETE FROM restore_state");
    for (String k : KEYS) {
      // B7-2 起 TRANSFER_ENABLED 由迁移种子带着，开头被删过：按原值插回（不只 UPDATE）
      if (saved.containsKey(k)) jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at) VALUES (?, ?, UTC_TIMESTAMP(3)) AS v"
          + " ON DUPLICATE KEY UPDATE param_value = v.param_value", k, saved.get(k));
      else jdbc.update("DELETE FROM sys_param WHERE param_key = ?", k);
    }
  }

  /** deploy/crm 里 restore_sql 那一段（一行一句） */
  static List<String> restoreSql() throws IOException {
    return section("restore.sql");
  }

  /** deploy/crm 里"-- 名字 开始 / 结束"之间的 SQL（一行一句） */
  static List<String> section(String name) throws IOException {
    List<String> lines = Files.readAllLines(CRM, StandardCharsets.UTF_8);
    int from = lines.indexOf("-- " + name + " 开始");
    int to = lines.indexOf("-- " + name + " 结束");
    assertThat(from).as("deploy/crm 里找到 " + name + " 开始").isNotNegative();
    assertThat(to).as("deploy/crm 里找到 " + name + " 结束").isGreaterThan(from);
    List<String> out = new ArrayList<>();
    for (String l : lines.subList(from + 1, to)) {
      if (l.isBlank() || l.startsWith("--")) continue;
      assertThat(l).as("一行一句").endsWith(";");
      out.add(l.substring(0, l.length() - 1));
    }
    return out;
  }

  /** 用 deploy/crm 的 restore_vars 生成 SET 语句（真的跑脚本） */
  static String vars(String op, String actor, String ack, String identity, String point, String backup) throws Exception {
    return vars(op, actor, ack, identity, point, backup, "3");
  }

  static String vars(String op, String actor, String ack, String identity, String point, String backup, String refused) throws Exception {
    // 参数经 UTF-8 文件传（命令行参数的编码跟着 JVM 的区域设置走，没设 LANG 时中文会变成 ?）
    Path args = Files.createTempFile("restore-vars-", ".txt");
    Files.writeString(args, String.join("\n", op, actor, ack, identity, point, backup, refused) + "\n", StandardCharsets.UTF_8);
    Process p = new ProcessBuilder("bash", "-c", "source \"$1\"; mapfile -t a < \"$2\"; restore_vars \"${a[@]}\"", "_", CRM.toString(), args.toString())
        .redirectErrorStream(true).start();
    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
    assertThat(p.waitFor()).as(out).isZero();
    Files.delete(args);
    assertThat(out).startsWith("SET @operator = ");
    return out.substring(0, out.length() - 1);
  }

  void runRestoreSql(String setVars) throws Exception {
    List<String> sql = new ArrayList<>();
    sql.add(setVars);
    sql.addAll(restoreSql());
    jdbc.execute((ConnectionCallback<Void>) con -> {
      try (Statement st = con.createStatement()) {
        for (String s : sql) st.execute(s);
      }
      return null;
    });
  }

  long restoreAudits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action IN ('恢复数据', '恢复后关闭业务开关')", Long.class);
  }

  @Test
  @DisplayName("AC-43-14 恢复后写库：5 个开关全关、restore.pending 为真、红条、health 的 restore 组件待确认、/api/ping 仍 200、审计含输入内容和服务器命令·Amos")
  void restoreWritesPausedState() throws Exception {
    Who cs = who("cs", "Restore Cs");
    // 恢复前：不暂停、开关开着
    assertThat(gate.pending()).isFalse();
    assertThat(getOk("/api/admin/restore/status", cs).get("pending").asBoolean()).isFalse();
    assertThat(withdraw.snapshot().enabled()).isTrue();
    assertThat(deposit.enabled()).isTrue();
    long audits0 = restoreAudits();

    String identity = "{\"path\": \"ssh-key\", \"loginUser\": \"amos\", \"sshKeyFingerprint\": \"SHA256:" + "a".repeat(43) + "\"}";
    runRestoreSql(vars("Amos", "服务器命令·Amos", "旧实例已停止", identity, "2026-12-22 03:00:00", "crm-test-20261222T030000Z.sql.gz"));

    // 开关：用各模块自己的读法
    assertThat(withdraw.snapshot().enabled()).as("出金").isFalse();
    assertThat(deposit.enabled()).as("入金").isFalse();
    assertThat(mtOpen.manualPaused()).as("开户").isTrue();
    assertThat(portal.registerPausedReason()).as("注册").isPresent();
    assertThat(jdbc.queryForObject("SELECT param_value FROM sys_param WHERE param_key = 'TRANSFER_ENABLED'", String.class)).as("划转（B7-2 起读）").isEqualTo("0");
    // pending、状态行
    assertThat(gate.pending()).isTrue();
    RestoreGate.State s = gate.state().orElseThrow();
    assertThat(s.restorePointUtc()).hasToString("2026-12-22T03:00");
    assertThat(s.restoredAtUtc()).isNotNull();
    assertThat(s.convertedAtUtc()).isNull();
    assertThat(s.operator()).isEqualTo("Amos");
    assertThat(s.ackText()).isEqualTo("旧实例已停止");
    assertThat(s.backupFile()).isEqualTo("crm-test-20261222T030000Z.sql.gz");
    // 红条接口：登录的员工都看得到（cs 没有资金权限）
    JsonNode st = getOk("/api/admin/restore/status", cs);
    assertThat(st.get("pending").asBoolean()).isTrue();
    assertThat(st.get("restorePoint").asString()).as("服务器时间（冬令时 GMT+2）").startsWith("2026-12-22T05:00");
    assertThat(st.has("operator")).as("不回执行人").isFalse();
    // 健康检查：/actuator/health 的 restore 组件待确认、HTTP 200；容器健康检查用的 /api/ping 仍 200
    var h = mvc.perform(get("/actuator/health")).andExpect(status().isOk()).andReturn();
    JsonNode health = body(h);
    assertThat(health.get("components").get("restore").get("status").asString()).isEqualTo("RESTORE_PENDING");
    assertThat(health.get("status").asString()).as("整体也显示待确认，crm update、监控读它").isEqualTo("RESTORE_PENDING");
    mvc.perform(get("/api/ping")).andExpect(status().isOk());
    // 审计两条：服务器命令·Amos（输入内容、登录身份）+ 系统·恢复数据（关开关）
    assertThat(restoreAudits()).isEqualTo(audits0 + 2);
    Map<String, Object> a = jdbc.queryForMap("SELECT actor_type, actor_name, category, reason, high_risk, JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.ackText')) ack,"
        + " JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.loginUser')) login, JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.command')) cmd,"
        + " JSON_EXTRACT(extra_json, '$.refusedBefore24h') refused FROM audit_log WHERE action = '恢复数据' ORDER BY id DESC LIMIT 1");
    assertThat(a).containsEntry("actor_type", "SERVER_CMD").containsEntry("actor_name", "服务器命令·Amos").containsEntry("category", "系统").containsEntry("reason", "旧实例已停止")
        .containsEntry("ack", "旧实例已停止").containsEntry("login", "amos").containsEntry("cmd", "restore");
    assertThat(String.valueOf(a.get("refused"))).as("#143 🟡4：导入前数的被拒次数").isEqualTo("3");
    assertThat(a.get("high_risk")).isIn(true, 1, 1L);
    Map<String, Object> b = jdbc.queryForMap("SELECT actor_type, actor_name, category FROM audit_log WHERE action = '恢复后关闭业务开关' ORDER BY id DESC LIMIT 1");
    assertThat(b).containsEntry("actor_type", "SYSTEM").containsEntry("actor_name", "系统·恢复数据").containsEntry("category", "系统");
  }

  @Test
  @DisplayName("AC-43-14 b 再恢复一次（已轮换密钥）：覆盖上一次的状态行、转换时刻清空；输入里带引号、反斜杠原样存（restore_vars 转义）")
  void restoreAgainOverwrites() throws Exception {
    runRestoreSql(vars("Amos", "服务器命令·Amos", "旧实例已停止", "{}", "2026-12-22 03:00:00", "a.sql.gz"));
    jdbc.update("UPDATE restore_state SET converted_at_utc = UTC_TIMESTAMP(3), confirmed_at_utc = UTC_TIMESTAMP(3), pending = 0");
    String odd = "O'Brien \\ \"x\"";
    runRestoreSql(vars(odd, "服务器命令·" + odd, "已轮换密钥", "{\"loginUser\": \"o'b\"}", "2026-12-23 04:05:06", "b.sql.gz"));
    RestoreGate.State s = gate.state().orElseThrow();
    assertThat(s.pending()).isTrue();
    assertThat(s.convertedAtUtc()).isNull();
    assertThat(s.confirmedAtUtc()).isNull();
    assertThat(s.operator()).isEqualTo(odd);
    assertThat(s.ackText()).isEqualTo("已轮换密钥");
    assertThat(s.restorePointUtc()).hasToString("2026-12-23T04:05:06");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM restore_state", Long.class)).isEqualTo(1L);
    assertThat(jdbc.queryForObject("SELECT actor_name FROM audit_log WHERE action = '恢复数据' ORDER BY id DESC LIMIT 1", String.class)).isEqualTo("服务器命令·" + odd);
  }

  @Test
  @DisplayName("没恢复过（没有这一行）/ 已确认（pending = 0）：不暂停，红条不显示，health 的 restore 组件 UP")
  void notPending() throws Exception {
    Who cs = who("cs", "Restore Cs2");
    assertThat(gate.state()).isEmpty();
    assertThat(body(mvc.perform(get("/actuator/health")).andExpect(status().isOk()).andReturn()).get("components").get("restore").get("status").asString()).isEqualTo("UP");
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 0, UTC_TIMESTAMP(3))");
    assertThat(gate.pending()).isFalse();
    assertThat(getOk("/api/admin/restore/status", cs).get("pending").asBoolean()).isFalse();
    assertThat(getOk("/api/admin/restore/status", cs).get("restoredAt").isNull()).isTrue();
  }

  @Test
  @DisplayName("红条接口要登录：没登录 401，不回状态")
  void statusNeedsLogin() throws Exception {
    long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class);
    mvc.perform(get("/api/admin/restore/status").with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    })).andExpect(status().isUnauthorized());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class)).isEqualTo(audits);
  }

  @Test
  @DisplayName("#143 🟡4 导入前数近 24 小时 crm restore 被拒几次（deploy/crm 的 refused.sql 原样执行）：只算 command = restore、24 小时内的；数不了记 NULL")
  void refusedCount() throws Exception {
    List<String> q = section("refused.sql");
    assertThat(q).hasSize(1);
    long before = jdbc.queryForObject(q.get(0), Long.class);
    String ins = "INSERT INTO audit_log (actor_type, actor_id, actor_name, at_utc, category, object_type, object_id, action, extra_json, high_risk)"
        + " VALUES ('SERVER_CMD', NULL, '服务器命令·Amos', ?, '系统', NULL, NULL, '拒绝·服务器命令', ?, 1)";
    java.time.LocalDateTime now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
    jdbc.update(ins, now.minusMinutes(5), "{\"command\": \"restore\", \"why\": \"x\"}");
    jdbc.update(ins, now.minusHours(23), "{\"command\": \"restore\", \"why\": \"x\"}");
    jdbc.update(ins, now.minusHours(25), "{\"command\": \"restore\", \"why\": \"太早\"}");
    jdbc.update(ins, now.minusMinutes(5), "{\"command\": \"reset-2fa\", \"why\": \"别的命令\"}");
    assertThat(jdbc.queryForObject(q.get(0), Long.class)).isEqualTo(before + 2);
    // 数不了（脚本传空）→ NULL，不是 0
    assertThat(vars("Amos", "服务器命令·Amos", "旧实例已停止", "{}", "2026-12-22 03:00:00", "a.sql.gz", "")).endsWith("@refused = NULL");
    assertThat(vars("Amos", "服务器命令·Amos", "旧实例已停止", "{}", "2026-12-22 03:00:00", "a.sql.gz", "1; DROP TABLE x")).endsWith("@refused = NULL");
  }
}
