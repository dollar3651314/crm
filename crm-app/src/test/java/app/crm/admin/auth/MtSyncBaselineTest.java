package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.mtsync.api.MtDirectory;
import app.crm.mtsync.api.MtSync;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;

/**
 * crm-sync-baseline#1（#226 审查 🟡1）：MT5 那边真的删了一半以上的账号后，同步一直作废 → "确认账号变少、以本轮为新基线"。
 * 主流程：同步连续作废 → 超管在 MT5 › 同步记录发起（写原因）→ 财务（ZJ-08）在审批中心确认 → 下一轮同步照 MT5 实际数成功、其余账号余额恢复更新，
 * 缺的账号保留"取不到"；每一步高危审计 + 高级安全提醒。项目地图第 92 条：超管可以自己确认（审批中心标"管理员单人完成"、发高级提醒）；
 * 不是超管的不能发起（403 + 越权访问），所以也不会有"非超管确认自己发起的单"。用假 {@link MtDirectory}，真 MySQL。
 * 假目录给的组、产品就是库里现有的（每个用例开始时读出来），同步不改共用表 mt_group / mt_symbol 的内容（只刷新 synced_at，SharedRowsGuard 不比它），
 * 所以不用 {@code @RestoresSharedRows}。
 */
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class MtSyncBaselineTest extends ApprovalTestSupport {
  static final String BASE = "/api/admin/mt/sync-baseline";

  static final class Dir implements MtDirectory {
    final List<Account> accounts = new ArrayList<>();
    final List<Group> groups = new ArrayList<>();
    final List<Symbol> symbols = new ArrayList<>();

    @Override
    public List<Group> groups() {
      return List.copyOf(groups);
    }

    @Override
    public List<Symbol> symbols() {
      return List.copyOf(symbols);
    }

    @Override
    public List<Account> accounts() {
      return List.copyOf(accounts);
    }
  }

  @TestConfiguration
  static class Cfg {
    @Bean
    @Primary
    Dir baselineDir() {
      return new Dir();
    }
  }

  @Autowired
  Dir dir;
  @Autowired
  MtSync sync;

  @BeforeEach
  @AfterEach
  void cleanMt() {
    jdbc.update("DELETE FROM mt_change");
    jdbc.update("DELETE FROM mt_alert");
    jdbc.update("DELETE FROM mt_account");
    jdbc.update("DELETE FROM mt_sync_run");
    jdbc.update("DELETE FROM mt_sync_baseline");
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'MONITOR_ALERT'");
    dir.accounts.clear();
    // 组、产品照库里现有的给（同步写回同样的值，不动共用表）
    dir.groups.clear();
    dir.groups.addAll(jdbc.query("SELECT name, currency FROM mt_group", (rs, i) -> new MtDirectory.Group(rs.getString(1), rs.getString(2))));
    dir.symbols.clear();
    dir.symbols.addAll(jdbc.query("SELECT symbol, description, path, digits FROM mt_symbol WHERE deleted_at IS NULL",
        (rs, i) -> new MtDirectory.Symbol(rs.getString(1), rs.getString(2), rs.getString(3), rs.getObject(4, Integer.class))));
  }

  private static MtDirectory.Account acc(long login, String bal) {
    return new MtDirectory.Account(login, "real\\standard", 100, new BigDecimal(bal), BigDecimal.ZERO, LocalDateTime.of(2026, 12, 1, 0, 0));
  }

  /** 先成功同步 8 个账号，再让 MT5 只剩前 3 个（第 1 个余额变成 999），同步两轮都"少了一半"作废 */
  private List<Long> eightThenThree() {
    List<Long> logins = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      long l = 8_300_000L + i;
      dir.accounts.add(acc(l, (100 + i) + ".00"));
      logins.add(l);
    }
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    dir.accounts.clear();
    dir.accounts.add(acc(logins.get(0), "999.00"));
    dir.accounts.add(acc(logins.get(1), "101.00"));
    dir.accounts.add(acc(logins.get(2), "102.00"));
    for (int i = 0; i < 2; i++) {
      MtSync.Run r = sync.sync("SCHEDULE");
      assertThat(r.result()).isEqualTo("FAILED");
      assertThat(r.error()).contains("少了一半以上");
    }
    return logins;
  }

  private String baselineStatus() {
    return jdbc.queryForObject("SELECT status FROM mt_sync_baseline ORDER BY id DESC LIMIT 1", String.class);
  }

  private long approvalOf(String no) {
    return jdbc.queryForObject("SELECT id FROM approval WHERE approval_no = ?", Long.class, no);
  }

  private long highAudits(String action) {
    // 只数这个用例的基线（审计只增，别的用例留下的不算）
    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'mt_sync_baseline' AND action = ? AND high_risk = 1"
        + " AND object_id IN (SELECT CAST(id AS CHAR) FROM mt_sync_baseline)", action);
  }

  private long guardMails(String like) {
    return count("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND to_addr = 'alert1@example.test' AND subject LIKE ?", "%" + like + "%");
  }

  @Test
  @DisplayName("主流程：同步连续作废 → 超管发起（写原因）→ 财务在审批中心确认 → 下一轮同步照 MT5 实际 3 个成功、给了的余额更新、缺的 5 个保留取不到 → 再下一轮按 3 个照常成功；"
      + "发起 / 确认 / 用掉各一条高危审计和一封安全提醒；没确认前同步照旧作废；已有没结束的再发起 409")
  void 主流程() throws Exception {
    List<Long> logins = eightThenThree();
    Who sa = who("sa", "基线超管");
    Who fn = who("fn", "基线财务");
    JsonNode v = getOk(BASE, sa);
    assertThat(v.get("canInitiate").asBoolean()).isTrue();

    long au = count("SELECT COUNT(*) FROM audit_log");
    post(BASE, sa, Map.of("reason", " ")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("REASON_REQUIRED"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("被拒不记审计").isEqualTo(au);
    assertThat(count("SELECT COUNT(*) FROM mt_sync_baseline")).isZero();
    JsonNode r = body(post(BASE, sa, Map.of("reason", "MT5 运维确认清理了 5 个测试账号")).andExpect(status().isOk()));
    assertThat(r.get("status").asString()).isEqualTo("PENDING");
    String no = r.get("approvalNo").asString();
    // crm-a-batch#3 遗留 ⑤：新基线 3 个（少于 4 个）——审批中心详情的摘要写明"以后再少一半也不报"，同步记录页有 lowBase
    assertThat(jdbc.queryForObject("SELECT summary FROM approval WHERE approval_no = ?", String.class, no))
        .startsWith("以同步 #").contains("（3 个账号，少于 4 个：确认后以后再少一半也不报）").endsWith("MT5 运维确认清理了 5 个测试账号");
    assertThat(getOk(BASE, sa).get("latest").get("lowBase").asBoolean()).isTrue();
    assertThat(highAudits("发起以本轮为新基线")).isEqualTo(1);
    assertThat(guardMails("有人发起 MT5 同步以本轮为新基线")).isEqualTo(1);
    long au1 = count("SELECT COUNT(*) FROM audit_log");
    post(BASE, sa, Map.of("reason", "再来一条")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BASELINE_OPEN"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("被拒不记审计").isEqualTo(au1);
    assertThat(count("SELECT COUNT(*) FROM mt_sync_baseline")).as("被拒不建第二条").isEqualTo(1);
    assertThat(getOk(BASE, sa).get("canInitiate").asBoolean()).isFalse();

    // 没确认前：同步照旧作废
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("FAILED");
    assertThat(baselineStatus()).isEqualTo("PENDING");

    long aid = approvalOf(no);
    post("/api/admin/approvals/" + aid + "/claim", fn).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", fn).andExpect(status().isOk());
    assertThat(baselineStatus()).isEqualTo("CONFIRMED");
    assertThat(highAudits("确认以本轮为新基线")).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT CAST(after_json AS CHAR) FROM audit_log WHERE object_type = 'mt_sync_baseline' AND action = '确认以本轮为新基线'"
        + " AND object_id IN (SELECT CAST(id AS CHAR) FROM mt_sync_baseline)", String.class))
        .as("财务确认的不是管理员单人完成").doesNotContain("adminAlone");
    assertThat(guardMails("MT5 同步新基线已确认")).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM mt_alert WHERE category = 'ADMIN_ALONE'")).isZero();

    MtSync.Run ok = sync.sync("SCHEDULE");
    assertThat(ok.result()).isEqualTo("OK");
    assertThat(ok.accounts()).isEqualTo(3);
    assertThat(jdbc.queryForObject("SELECT balance FROM mt_account WHERE login = ?", BigDecimal.class, logins.get(0))).as("其余账号余额恢复更新").isEqualByComparingTo("999.00");
    assertThat(jdbc.queryForList("SELECT login FROM mt_account WHERE missing_since IS NOT NULL ORDER BY login", Long.class)).as("缺的保留取不到")
        .isEqualTo(logins.subList(3, 8));
    assertThat(baselineStatus()).isEqualTo("USED");
    assertThat(count("SELECT used_run_id FROM mt_sync_baseline")).isEqualTo(ok.id());
    assertThat(highAudits("按新基线通过同步")).isEqualTo(1);
    assertThat(guardMails("MT5 同步已按新基线通过")).isEqualTo(1);

    // 以后按 3 个判断：照常成功；基线只用一次
    dir.accounts.set(1, acc(logins.get(1), "201.00"));
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    assertThat(jdbc.queryForObject("SELECT balance FROM mt_account WHERE login = ?", BigDecimal.class, logins.get(1))).isEqualByComparingTo("201.00");
    assertThat(highAudits("按新基线通过同步")).isEqualTo(1);
    JsonNode after = getOk(BASE, sa);
    assertThat(after.get("canInitiate").asBoolean()).isFalse();
    assertThat(after.get("latest").get("status").asString()).isEqualTo("USED");
    assertThat(after.get("latest").get("confirmer").asString()).isEqualTo(fn.s().name());
  }

  @Test
  @DisplayName("LB-11（crm-scope-fix#3，#283 审查 🟡2）：基线页最近一条的发起原因里的钱包地址只留前 6 后 4（库里原文不动）")
  void 原因打码() throws Exception {
    eightThenThree();
    Who sa = who("sa", "基线超管打码");
    String raw = "客户 0X52908400098527886E0F7030069857D2E4169EE7 的账号已在 MT5 删除";
    post(BASE, sa, Map.of("reason", raw)).andExpect(status().isOk());
    long id = jdbc.queryForObject("SELECT id FROM mt_sync_baseline ORDER BY id DESC LIMIT 1", Long.class);
    assertThat(getOk(BASE, sa).get("latest").get("reason").asString()).isEqualTo("客户 0X5290…9EE7 的账号已在 MT5 删除");
    assertThat(jdbc.queryForObject("SELECT reason FROM mt_sync_baseline WHERE id = ?", String.class, id)).isEqualTo(raw);
    // 收尾：取消（审批单跟着撤回，不留在审的单）
    post(BASE + "/" + id + "/cancel", sa, Map.of("reason", "用例收尾")).andExpect(status().isOk());
  }

  @Test
  @DisplayName("项目地图第 92 条：超管自己发起、自己在审批中心确认 → 放行；基线审计标\"管理员单人完成\"、审批中心发 ADMIN_ALONE 高级提醒；下一轮同步照实际数通过")
  void 超管单人完成() throws Exception {
    eightThenThree();
    Who sa = who("sa", "基线超管单人");
    String no = body(post(BASE, sa, Map.of("reason", "MT5 迁移后只保留 3 个账号")).andExpect(status().isOk())).get("approvalNo").asString();
    long aid = approvalOf(no);
    post("/api/admin/approvals/" + aid + "/claim", sa).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", sa).andExpect(status().isOk());
    assertThat(baselineStatus()).isEqualTo("CONFIRMED");
    assertThat(jdbc.queryForObject("SELECT CAST(after_json AS CHAR) FROM audit_log WHERE object_type = 'mt_sync_baseline' AND action = '确认以本轮为新基线'"
        + " AND object_id IN (SELECT CAST(id AS CHAR) FROM mt_sync_baseline)", String.class))
        .contains("adminAlone").contains("管理员单人完成");
    assertThat(count("SELECT COUNT(*) FROM mt_alert WHERE category = 'ADMIN_ALONE' AND level = 'HIGH'")).isEqualTo(1);
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    assertThat(baselineStatus()).isEqualTo("USED");
  }

  @Test
  @DisplayName("不是超管不能发起（财务有 ZJ-08 也不行）：403 FORBIDDEN、记一条越权访问、不建基线也不建审批单；所以不会有非超管确认自己发起的单")
  void 非超管不能发起() throws Exception {
    eightThenThree();
    Who fn = who("fn", "基线财务发起");
    long denied0 = count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", fn.id());
    post(BASE, fn, Map.of("reason", "想自己发起")).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", fn.id())).isEqualTo(denied0 + 1);
    // crm-a-batch#3：带非法参数（原因空、超长）也先拒权限——不让没权限的人用 400 / 403 的区别试出接口在校验什么
    post(BASE, fn, Map.of("reason", " ")).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    post(BASE, fn, Map.of("reason", "长".repeat(app.crm.mtsync.internal.MtBaselineService.REASON_MAX + 1))).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", fn.id())).isEqualTo(denied0 + 3);
    // 有 MT-01、不是超管的运维：过了权限点那层，走到服务里的超管判断——原因空、超长也是 403，不是 400
    Who op = who("op", "基线运维发起");
    long opDenied0 = count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", op.id());
    post(BASE, op, Map.of("reason", " ")).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    post(BASE, op, Map.of("reason", "长".repeat(app.crm.mtsync.internal.MtBaselineService.REASON_MAX + 1))).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    post(BASE, op, Map.of()).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", op.id())).isEqualTo(opDenied0 + 3);
    assertThat(count("SELECT COUNT(*) FROM mt_sync_baseline")).isZero();
    assertThat(count("SELECT COUNT(*) FROM approval WHERE type = 'MT_BASELINE' AND status <> 'WITHDRAWN'")).isZero();
  }

  @Test
  @DisplayName("用不上的不放：最近一轮成功 → 409 BASELINE_NOT_NEEDED；已确认后 MT5 一个账号都不给 → 照旧作废、基线还是已确认；MT5 恢复全部 8 个 → 成功、基线作废（不留到以后）；"
      + "驳回后可以再发起")
  void 边界() throws Exception {
    Who sa = who("sa", "基线超管边界");
    Who fn = who("fn", "基线财务边界");
    for (int i = 0; i < 8; i++) dir.accounts.add(acc(8_300_100L + i, "100.00"));
    List<MtDirectory.Account> all = List.copyOf(dir.accounts);
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    long au0 = count("SELECT COUNT(*) FROM audit_log");
    post(BASE, sa, Map.of("reason", "没作废也发起")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BASELINE_NOT_NEEDED"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("被拒不记审计").isEqualTo(au0);
    assertThat(count("SELECT COUNT(*) FROM mt_sync_baseline")).as("被拒不建基线").isZero();

    dir.accounts.subList(3, 8).clear();
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("FAILED");
    String no = body(post(BASE, sa, Map.of("reason", "第一次")).andExpect(status().isOk())).get("approvalNo").asString();
    long aid = approvalOf(no);
    post("/api/admin/approvals/" + aid + "/claim", fn).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/reject", fn, Map.of("reason", "MT5 那边没删，查网关")).andExpect(status().isOk());
    assertThat(baselineStatus()).isEqualTo("REJECTED");
    assertThat(highAudits("驳回以本轮为新基线")).isEqualTo(1);
    // crm-a-batch#3（#234 审查 🟡4 / 遗留 ⑥）：驳回、撤回也发高级提醒
    assertThat(guardMails("MT5 同步新基线被驳回")).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM mt_alert WHERE category = 'SYNC_BASELINE' AND level = 'HIGH' AND title_zh = 'MT5 同步新基线被驳回'")).isEqualTo(1);
    no = body(post(BASE, sa, Map.of("reason", "发起后自己撤回")).andExpect(status().isOk())).get("approvalNo").asString();
    post("/api/admin/approvals/" + approvalOf(no) + "/withdraw", sa).andExpect(status().isOk());
    assertThat(baselineStatus()).isEqualTo("WITHDRAWN");
    assertThat(highAudits("撤回以本轮为新基线")).isEqualTo(1);
    assertThat(guardMails("MT5 同步新基线被撤回")).isEqualTo(1);

    no = body(post(BASE, sa, Map.of("reason", "第二次")).andExpect(status().isOk())).get("approvalNo").asString();
    aid = approvalOf(no);
    post("/api/admin/approvals/" + aid + "/claim", fn).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", fn).andExpect(status().isOk());
    dir.accounts.clear();
    MtSync.Run zero = sync.sync("SCHEDULE");
    assertThat(zero.result()).as("一个账号都没给不放过").isEqualTo("FAILED");
    assertThat(zero.error()).contains("拉到 0 个账号");
    assertThat(baselineStatus()).isEqualTo("CONFIRMED");

    dir.accounts.addAll(all);
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    assertThat(baselineStatus()).as("没少一半，用不上，作废").isEqualTo("EXPIRED");
    assertThat(highAudits("新基线作废")).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM mt_account WHERE missing_since IS NOT NULL")).isZero();

    // 遗留 ⑤ 反例：8 → 4 以外（10 → 4）新基线 4 个，不到门槛以下，摘要不带提示、lowBase 为 false
    dir.accounts.add(acc(8_300_108L, "100.00"));
    dir.accounts.add(acc(8_300_109L, "100.00"));
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
    dir.accounts.subList(4, 10).clear();
    assertThat(sync.sync("SCHEDULE").result()).isEqualTo("FAILED");
    no = body(post(BASE, sa, Map.of("reason", "第四次")).andExpect(status().isOk())).get("approvalNo").asString();
    assertThat(jdbc.queryForObject("SELECT summary FROM approval WHERE approval_no = ?", String.class, no)).contains("（4 个账号）为新基线").doesNotContain("少于");
    assertThat(getOk(BASE, sa).get("latest").get("lowBase").asBoolean()).isFalse();
    long id4 = jdbc.queryForObject("SELECT id FROM mt_sync_baseline ORDER BY id DESC LIMIT 1", Long.class);
    post(BASE + "/" + id4 + "/cancel", sa, Map.of("reason", "用完收掉")).andExpect(status().isOk());
  }

  /** MT5 只剩前 n 个（余额照旧），同步一轮，回结果 */
  private MtSync.Run onlyFirst(List<Long> logins, int n) {
    dir.accounts.clear();
    for (int i = 0; i < n; i++) dir.accounts.add(acc(logins.get(i), (100 + i) + ".00"));
    return sync.sync("SCHEDULE");
  }

  private List<Long> eightOk() {
    List<Long> logins = new ArrayList<>();
    for (int i = 0; i < 8; i++) logins.add(8_300_200L + i);
    onlyFirst(logins, 8);
    return logins;
  }

  private String approvalStatus(String no) {
    return jdbc.queryForObject("SELECT status FROM approval WHERE approval_no = ?", String.class, no);
  }

  /** 审批中心对这张单记的"系统撤回"审计条数（#234 复审 🟡1） */
  private long systemWithdrawn(String no) {
    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND action = '撤回' AND actor_type = 'SYSTEM' AND object_id = ?",
        String.valueOf(approvalOf(no)));
  }

  @Test
  @DisplayName("#234 审查 🔴2 P1（b）+ 复审 🟡1：8 → 3 作废、超管发起 → MT5 恢复 8 个同步成功 → 等确认的基线作废、唯一键腾出、审批中心那张单由系统撤回（不留待办，记系统撤回审计）"
      + " → 后来只剩 2 个作废、没人审过的这一次照旧作废 → 超管可以就这一次重新发起")
  void 恢复后旧单作废() throws Exception {
    List<Long> logins = eightOk();
    Who sa = who("sa", "基线超管P1");
    Who fn = who("fn", "基线财务P1");
    assertThat(onlyFirst(logins, 3).result()).isEqualTo("FAILED");
    String no = body(post(BASE, sa, Map.of("reason", "MT5 删了 5 个")).andExpect(status().isOk())).get("approvalNo").asString();
    assertThat(onlyFirst(logins, 8).result()).isEqualTo("OK");
    assertThat(baselineStatus()).as("发起后同步成功过：等确认的也作废").isEqualTo("EXPIRED");
    assertThat(count("SELECT COUNT(*) FROM mt_sync_baseline WHERE open_flag IS NOT NULL")).as("唯一键腾出").isZero();
    assertThat(highAudits("新基线作废")).isEqualTo(1);
    assertThat(approvalStatus(no)).as("审批单由系统撤回，不留成待办").isEqualTo("WITHDRAWN");
    assertThat(systemWithdrawn(no)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM mt_sync_baseline WHERE approval_closed_at IS NULL")).isZero();
    assertThat(highAudits("撤回以本轮为新基线")).as("系统撤回不经处理器、不再改基线").isZero();

    long aid = approvalOf(no);
    long auClaim = count("SELECT COUNT(*) FROM audit_log");
    post("/api/admin/approvals/" + aid + "/claim", fn).andExpect(status().isConflict());
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("已撤回的单领不了、不记审计").isEqualTo(auClaim);
    assertThat(approvalStatus(no)).isEqualTo("WITHDRAWN");
    assertThat(onlyFirst(logins, 2).result()).as("没人审过的这一次照旧作废").isEqualTo("FAILED");
    assertThat(count("SELECT COUNT(*) FROM mt_account WHERE login = ? AND missing_since IS NULL", logins.get(0))).isEqualTo(1);
    assertThat(systemWithdrawn(no)).as("下一轮不再撤同一张").isEqualTo(1);
    post(BASE, sa, Map.of("reason", "这次只剩 2 个，重新发起")).andExpect(status().isOk());
    assertThat(count("SELECT pulled FROM mt_sync_baseline WHERE status = 'PENDING'")).isEqualTo(2);
  }

  @Test
  @DisplayName("#234 审查 🔴2 P2 + 复审 🔴1 a：8 → 3 作废、超管发起（3 个）→ 没恢复、又只剩 2 个作废 → 这条基线（3 个）管不了这一次：作废、高危审计 + 高级提醒、审批单系统撤回"
      + " → 超管可以按 2 个重新发起")
  void 发起后又变了作废() throws Exception {
    List<Long> logins = eightOk();
    Who sa = who("sa", "基线超管P2");
    assertThat(onlyFirst(logins, 3).result()).isEqualTo("FAILED");
    String no = body(post(BASE, sa, Map.of("reason", "MT5 删了 5 个")).andExpect(status().isOk())).get("approvalNo").asString();
    long mails = guardMails("MT5 同步新基线已作废");
    assertThat(onlyFirst(logins, 2).result()).isEqualTo("FAILED");
    assertThat(baselineStatus()).isEqualTo("EXPIRED");
    assertThat(highAudits("新基线作废")).isEqualTo(1);
    assertThat(guardMails("MT5 同步新基线已作废")).isEqualTo(mails + 1);
    assertThat(approvalStatus(no)).isEqualTo("WITHDRAWN");
    assertThat(systemWithdrawn(no)).isEqualTo(1);
    assertThat(getOk(BASE, sa).get("canInitiate").asBoolean()).isTrue();
    post(BASE, sa, Map.of("reason", "这次只剩 2 个")).andExpect(status().isOk());
    assertThat(count("SELECT pulled FROM mt_sync_baseline WHERE status = 'PENDING'")).isEqualTo(2);
  }

  @Test
  @DisplayName("#234 审查 🔴2 a：确认前核对——8 → 3 发起后 MT5 一个账号都没给（作废，但不是\"少了一半\"，基线不动）→ 财务确认 409 HANDLER_REJECTED（why BASELINE_STALE）、"
      + "基线还是等确认、不记审计")
  void 发起后情况变了不能确认() throws Exception {
    List<Long> logins = eightOk();
    Who sa = who("sa", "基线超管A");
    Who fn = who("fn", "基线财务A");
    assertThat(onlyFirst(logins, 3).result()).isEqualTo("FAILED");
    String no = body(post(BASE, sa, Map.of("reason", "MT5 删了 5 个")).andExpect(status().isOk())).get("approvalNo").asString();
    assertThat(onlyFirst(logins, 0).result()).isEqualTo("FAILED");
    assertThat(baselineStatus()).isEqualTo("PENDING");
    long aid = approvalOf(no);
    post("/api/admin/approvals/" + aid + "/claim", fn).andExpect(status().isOk());
    long au = count("SELECT COUNT(*) FROM audit_log");
    post("/api/admin/approvals/" + aid + "/approve", fn).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("HANDLER_REJECTED"))
        .andExpect(jsonPath("$.why").value("BASELINE_STALE"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("被拒不记审计").isEqualTo(au);
    assertThat(baselineStatus()).isEqualTo("PENDING");
  }

  @Test
  @DisplayName("#234 审查 🔴2 c + 复审 🔴1 P4：8 → 3 发起、确认 → MT5 变成 2 个 → 不放行、作废（以前一直是已确认、不能再发起、单子撤不了，没有出口）"
      + " → 回到 3 个也不再放行（基线已作废）→ 超管能重新发起")
  void 确认后账号数又变了() throws Exception {
    List<Long> logins = eightOk();
    Who sa = who("sa", "基线超管C");
    Who fn = who("fn", "基线财务C");
    assertThat(onlyFirst(logins, 3).result()).isEqualTo("FAILED");
    String no = body(post(BASE, sa, Map.of("reason", "MT5 删了 5 个")).andExpect(status().isOk())).get("approvalNo").asString();
    long aid = approvalOf(no);
    post("/api/admin/approvals/" + aid + "/claim", fn).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", fn).andExpect(status().isOk());
    assertThat(baselineStatus()).isEqualTo("CONFIRMED");
    MtSync.Run two = onlyFirst(logins, 2);
    assertThat(two.result()).as("账号数和发起时不一样：不放行").isEqualTo("FAILED");
    assertThat(baselineStatus()).as("P4：作废，留出口").isEqualTo("EXPIRED");
    assertThat(count("SELECT COUNT(*) FROM mt_sync_baseline WHERE open_flag IS NOT NULL")).isZero();
    assertThat(approvalStatus(no)).as("审批单本来就通过了，不动").isEqualTo("APPROVED");
    assertThat(onlyFirst(logins, 3).result()).as("已作废，回到 3 个也不放行").isEqualTo("FAILED");
    assertThat(getOk(BASE, sa).get("canInitiate").asBoolean()).isTrue();
    post(BASE, sa, Map.of("reason", "MT5 现在 3 个，重新发起")).andExpect(status().isOk());
  }

  @Test
  @DisplayName("#234 复审 🔴1 b：超管取消没结束的基线——已确认的：不是超管 403 + 越权访问、原因必填，超管取消 → CANCELLED、高危审计 + 高级提醒、之后同样账号数也不放行、再取消 409；"
      + "等确认的：取消后审批单由系统撤回")
  void 超管取消() throws Exception {
    List<Long> logins = eightOk();
    Who sa = who("sa", "基线超管取消");
    Who fn = who("fn", "基线财务取消");
    assertThat(onlyFirst(logins, 3).result()).isEqualTo("FAILED");
    String no = body(post(BASE, sa, Map.of("reason", "MT5 删了 5 个")).andExpect(status().isOk())).get("approvalNo").asString();
    long aid = approvalOf(no);
    post("/api/admin/approvals/" + aid + "/claim", fn).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", fn).andExpect(status().isOk());
    long id = jdbc.queryForObject("SELECT id FROM mt_sync_baseline ORDER BY id DESC LIMIT 1", Long.class);
    String cancel = BASE + "/" + id + "/cancel";

    long au = count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权访问'");
    long denied = count("SELECT COUNT(*) FROM audit_log WHERE action = '越权访问' AND object_type = 'mt_sync_baseline' AND object_id = ?", String.valueOf(id));
    Who op = who("op", "基线运维取消"); // 有 MT-01、不是超管：走到服务里的超管判断（财务没有 MT-01，在权限点那层就 403 了）
    post(cancel, op, Map.of("reason", "运维想取消")).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    // crm-a-batch#3：非法参数（原因空）也是先拒权限
    post(cancel, op, Map.of("reason", " ")).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '越权访问' AND object_type = 'mt_sync_baseline' AND object_id = ?", String.valueOf(id)))
        .isEqualTo(denied + 2);
    post(cancel, sa, Map.of("reason", " ")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("REASON_REQUIRED"));
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权访问'")).as("被拒不记审计").isEqualTo(au);
    assertThat(baselineStatus()).isEqualTo("CONFIRMED");

    long mails = guardMails("MT5 同步新基线被取消");
    post(cancel, sa, Map.of("reason", "MT5 那边又要调整，先取消")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
    assertThat(baselineStatus()).isEqualTo("CANCELLED");
    assertThat(highAudits("取消新基线")).isEqualTo(1);
    assertThat(guardMails("MT5 同步新基线被取消")).isEqualTo(mails + 1);
    assertThat(onlyFirst(logins, 3).result()).as("取消后同样 3 个也不放行").isEqualTo("FAILED");
    long au2 = count("SELECT COUNT(*) FROM audit_log");
    post(cancel, sa, Map.of("reason", "再取消一次")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BASELINE_NOT_OPEN"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("被拒不记审计").isEqualTo(au2);

    String no2 = body(post(BASE, sa, Map.of("reason", "重新发起")).andExpect(status().isOk())).get("approvalNo").asString();
    long id2 = jdbc.queryForObject("SELECT id FROM mt_sync_baseline ORDER BY id DESC LIMIT 1", Long.class);
    post(BASE + "/" + id2 + "/cancel", sa, Map.of("reason", "发错了")).andExpect(status().isOk());
    assertThat(approvalStatus(no2)).as("等确认的取消后审批单由系统撤回").isEqualTo("WITHDRAWN");
    assertThat(systemWithdrawn(no2)).isEqualTo(1);
  }

  static final String GATE_BASELINE = "SELECT id FROM mt_sync_baseline WHERE id = ? FOR UPDATE";

  @Test
  @DisplayName("crm-a-batch#3（#234 复审 🟡2 / 遗留 ⑩）：作废和确认同时进行（真并发，闸门锁住基线行）——确认在前：确认成功、同步成功后照样作废（status IN 不漏已确认的）；"
      + "同步在前：作废、确认 409 改不到（单子还开着，随后由系统撤回）")
  void 作废和确认同时() throws Exception {
    List<Long> logins = eightOk();
    Who sa = who("sa", "基线超管并发");
    Who fn = who("fn", "基线财务并发");
    for (boolean confirmFirst : new boolean[] {true, false}) {
      assertThat(onlyFirst(logins, 3).result()).isEqualTo("FAILED");
      String no = body(post(BASE, sa, Map.of("reason", "并发 " + confirmFirst)).andExpect(status().isOk())).get("approvalNo").asString();
      long aid = approvalOf(no);
      long id = jdbc.queryForObject("SELECT id FROM mt_sync_baseline ORDER BY id DESC LIMIT 1", Long.class);
      post("/api/admin/approvals/" + aid + "/claim", fn).andExpect(status().isOk());
      // MT5 恢复 8 个：这一轮同步成功，要把没结束的基线（等确认、已确认）都作废
      dir.accounts.clear();
      for (int i = 0; i < 8; i++) dir.accounts.add(acc(logins.get(i), (100 + i) + ".00"));
      java.util.concurrent.Callable<Object> approve = () -> post("/api/admin/approvals/" + aid + "/approve", fn).andReturn();
      java.util.concurrent.Callable<Object> syncOk = () -> {
        assertThat(sync.sync("SCHEDULE").result()).isEqualTo("OK");
        return null;
      };
      List<Res> r = confirmFirst ? race(GATE_BASELINE, id, approve, syncOk) : race(GATE_BASELINE, id, syncOk, approve);
      Res ap = confirmFirst ? r.get(0) : r.get(1);
      Res sy = confirmFirst ? r.get(1) : r.get(0);
      assertThat(sy).as("同步成功").isEqualTo(new Res(200, "OK"));
      assertThat(baselineStatus()).as("不管谁先，最后都是作废（同步成功过，基线用不上）").isEqualTo("EXPIRED");
      assertThat(highAudits("新基线作废")).as("作废审计一条").isEqualTo(confirmFirst ? 1 : 2);
      if (confirmFirst) {
        assertThat(ap).isEqualTo(new Res(200, "OK"));
        assertThat(approvalStatus(no)).isEqualTo("APPROVED");
      } else {
        assertThat(ap.status()).as("基线已作废，确认改不到").isEqualTo(409);
        assertThat(highAudits("确认以本轮为新基线")).as("没确认上").isEqualTo(1);
        assertThat(approvalStatus(no)).as("单子由系统撤回，不留待办").isEqualTo("WITHDRAWN");
      }
    }
  }
}
