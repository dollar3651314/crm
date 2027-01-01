package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import app.crm.approval.api.ApprovalCenter;
import app.crm.common.guard.ExcludedCountries;
import app.crm.common.param.SystemParams;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * crm-proto-gap#1 第 4 项 设置 › 系统参数（真 MySQL + Redis）。主流程：超管打开系统参数 → 看到 5 项现在的值和来源（.env / 默认）→ 改一项、写原因 →
 * 立即生效（注册 / KYC 用的不接受国家、开户上限、审批领取分钟数、安全提醒门槛都按后台的值）、来源变"后台"、记一条高危审计（改前改后）。
 * 意外：范围校验（账号 1～20、金额大于 0、每档整数、国家 ISO 两位认不出拒绝、空清单拒绝）、没原因、没这个参数、没 XT-03；被手工 SQL 写坏的值退回 .env；
 * 第一次迁移从 .env 导入一次（记审计、来源），再导不重复，后台已有的值不被 .env 盖掉。
 * 测试配置关了启动时导入（{@code crm.params.import-env=false}），这里直接调；动过的 sys_param 行用例前后存好、还原。
 */
class SystemParamsTest extends AdminTestSupport {
  private static final String IP = "203.0.113.21";
  private static final String BASE = "/api/admin/settings/params";
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  @Autowired SystemParams params;
  @Autowired ExcludedCountries excluded;
  @Autowired ApprovalCenter approvals;

  final Map<String, Map<String, Object>> saved = new LinkedHashMap<>();
  long auditFrom;

  @BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  @BeforeEach
  void saveRows() {
    for (String k : SystemParams.KEYS) {
      List<Map<String, Object>> r = jdbc.queryForList("SELECT * FROM sys_param WHERE param_key = ?", k);
      if (!r.isEmpty()) saved.put(k, r.get(0));
      jdbc.update("DELETE FROM sys_param WHERE param_key = ?", k);
    }
    auditFrom = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM audit_log", Long.class);
  }

  @AfterEach
  void restoreRows() {
    for (String k : SystemParams.KEYS) jdbc.update("DELETE FROM sys_param WHERE param_key = ?", k);
    for (Map<String, Object> r : saved.values()) {
      jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?,?,?,?)", r.get("param_key"), r.get("param_value"), r.get("updated_at"),
          r.get("updated_by"));
    }
    params.refresh();
  }

  /** 照页面的做法保存：带上这个参数现在的版本号（0 = 还没有这一行） */
  ResultActions save(String key, Object value, String reason, Cookie c) throws Exception {
    return save(key, value, reason, version(key), null, c);
  }

  /** version 为 null 时不带版本号；confirmEmpty 为 null 时不带 */
  ResultActions save(String key, Object value, String reason, Long version, Boolean confirmEmpty, Cookie c) throws Exception {
    Map<String, Object> b = new LinkedHashMap<>();
    if (value != null) b.put("value", value);
    if (reason != null) b.put("reason", reason);
    if (version != null) b.put("version", version);
    if (confirmEmpty != null) b.put("confirmEmpty", confirmEmpty);
    return mvc.perform(put(BASE + "/" + key).with(r -> {
      r.setRemoteAddr(IP);
      return r;
    }).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(b)).cookie(c));
  }

  /** 这个参数现在的版本号（没有行为 0） */
  long version(String key) {
    List<Long> v = jdbc.queryForList("SELECT version FROM sys_param WHERE param_key = ?", Long.class, key);
    return v.isEmpty() ? 0 : v.get(0);
  }

  static JsonNode item(JsonNode list, String key) {
    for (JsonNode i : list.get("items")) if (key.equals(i.get("key").asString())) return i;
    throw new AssertionError("没有 " + key);
  }

  /** 本用例开始后"改系统参数"审计的条数（被拒前后用同一个方法读，核对没多记） */
  long auditCount() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE id > ? AND action = '改系统参数'", Long.class, auditFrom);
  }

  /** 这个参数在 sys_param 里的值（没有行为 "-"） */
  String row(String key) {
    List<String> v = jdbc.queryForList("SELECT param_value FROM sys_param WHERE param_key = ?", String.class, key);
    return v.isEmpty() ? "-" : v.get(0);
  }

  List<Map<String, Object>> audits(String action) {
    return jdbc.queryForList("SELECT * FROM audit_log WHERE id > ? AND action = ? ORDER BY id", auditFrom, action);
  }

  @Test
  @DisplayName("主流程：5 项现在的值和来源（.env / 默认）→ 改账号上限、国家清单、领取分钟数、大额门槛、每档 → 立即生效、来源变后台、各一条高危审计（改前改后、原因）")
  void 主流程() throws Exception {
    Staff sa = staff("sa", "参数超管");
    Cookie c = login(sa, IP);
    JsonNode l = body(getAs(BASE, IP, c).andExpect(status().isOk()));
    assertThat(l.get("items").valueStream().map(i -> i.get("key").asString()).toList()).containsExactlyElementsOf(SystemParams.KEYS);
    assertThat(item(l, SystemParams.ACCOUNT_LIMIT).get("value").asString()).isEqualTo("5");
    assertThat(item(l, SystemParams.ACCOUNT_LIMIT).get("source").asString()).isEqualTo("DEFAULT");
    assertThat(item(l, SystemParams.EXCLUDED_COUNTRIES).get("source").asString()).isEqualTo("ENV");
    assertThat(item(l, SystemParams.EXCLUDED_COUNTRIES).get("codes").valueStream().map(JsonNode::asString).toList()).contains("US", "KP", "FR").isSorted();
    assertThat(item(l, SystemParams.CLAIM_MINUTES).get("value").asString()).isEqualTo("30");
    assertThat(item(l, SystemParams.LARGE_AMOUNT).get("value").asString()).isEqualTo("5000.00");
    assertThat(item(l, SystemParams.LARGE_TIER).get("value").asString()).isEqualTo("20000");
    assertThat(item(l, SystemParams.ACCOUNT_LIMIT).get("updatedAt").isNull()).isTrue();

    JsonNode a = body(save(SystemParams.ACCOUNT_LIMIT, "3", "  客户反馈账号太多  ", c).andExpect(status().isOk()));
    assertThat(a.get("value").asString()).isEqualTo("3");
    assertThat(a.get("source").asString()).isEqualTo("ADMIN");
    assertThat(a.get("updatedAt").isNull()).isFalse();
    assertThat(params.accountLimit()).isEqualTo(3);

    body(save(SystemParams.EXCLUDED_COUNTRIES, "us; kp ,ir  US", "只留美国和两个 FATF", c).andExpect(status().isOk()));
    assertThat(excluded.codes()).containsExactlyInAnyOrder("US", "KP", "IR");
    assertThat(excluded.contains("FR")).as("原来 .env 里的 FR 不在后台清单里了：后台为准").isFalse();
    assertThat(excluded.contains("kp")).isTrue();
    JsonNode cfg = body(getAs("/api/portal/auth/config", IP).andExpect(status().isOk()));
    assertThat(cfg.get("excludedCountries").valueStream().map(JsonNode::asString).toList()).containsExactly("IR", "KP", "US");

    body(save(SystemParams.CLAIM_MINUTES, "45", "夜班审批慢", c).andExpect(status().isOk()));
    assertThat(approvals.claimMinutes()).isEqualTo(45);
    body(save(SystemParams.LARGE_AMOUNT, "8000.5", "门槛调高", c).andExpect(status().isOk()));
    assertThat(params.largeAmount()).isEqualByComparingTo("8000.50");
    body(save(SystemParams.LARGE_TIER, "30000.00", "每档调高", c).andExpect(status().isOk()));
    assertThat(params.largeTier()).isEqualByComparingTo("30000");
    // crm-a-batch#1#9（#304 审查 🟡1）：注册按地址的两个上限，测试配置 .env 是 1000 / 1000；先调小每小时的、再调小每天的（每小时不能大于每天），读的地方马上是新值
    assertThat(item(l, SystemParams.REGISTER_IP_PER_HOUR).get("source").asString()).isEqualTo("ENV");
    assertThat(item(l, SystemParams.REGISTER_IP_PER_HOUR).get("value").asString()).isEqualTo("1000");
    body(save(SystemParams.REGISTER_IP_PER_HOUR, "25", "推介会现场共用一个出口", c).andExpect(status().isOk()));
    assertThat(params.registerIpPerHour()).isEqualTo(25);
    body(save(SystemParams.REGISTER_IP_PER_DAY, "80", "推介会当天", c).andExpect(status().isOk()));
    assertThat(params.registerIpPerDay()).isEqualTo(80);

    JsonNode after = body(getAs(BASE, IP, c).andExpect(status().isOk()));
    assertThat(item(after, SystemParams.LARGE_AMOUNT).get("value").asString()).isEqualTo("8000.50");
    assertThat(item(after, SystemParams.LARGE_TIER).get("value").asString()).isEqualTo("30000");
    for (JsonNode i : after.get("items")) assertThat(i.get("source").asString()).as(i.get("key").asString()).isEqualTo("ADMIN");

    List<Map<String, Object>> rows = audits("改系统参数");
    assertThat(rows).hasSize(7);
    Map<String, Object> first = rows.get(0);
    assertThat(first.get("object_type")).isEqualTo("sys_param");
    assertThat(first.get("object_id")).isEqualTo(SystemParams.ACCOUNT_LIMIT);
    assertThat(first.get("high_risk")).isEqualTo(true);
    assertThat(first.get("category")).isEqualTo("系统");
    assertThat(first.get("reason")).isEqualTo("客户反馈账号太多");
    assertThat(((Number) first.get("actor_id")).longValue()).isEqualTo(sa.id());
    assertThat(String.valueOf(first.get("before_json"))).contains("\"5\"").contains("DEFAULT");
    assertThat(String.valueOf(first.get("after_json"))).contains("\"3\"");
    assertThat(String.valueOf(rows.get(1).get("after_json"))).contains("IR,KP,US");
  }

  @Test
  @DisplayName("范围校验：账号 0 / 21 / 小数 / 字母、金额 0 / 负数 / 三位小数、每档带角分、领取 0 / 1441、国家认不出（带 unknown）/ 空清单都 400 PARAM_INVALID；"
      + "没原因 400、没这个参数 404、没 XT-03 403；拒绝的一次都不改值、不记审计；"
      + "crm-accept-fix#1：全角 / 科学计数 / 正号的参数值也拒，出金设置三个金额写法不对 400 AMOUNT_INVALID reason=FORMAT")
  void 意外() throws Exception {
    Staff sa = staff("sa", "参数超管乙");
    Cookie c = login(sa, IP);
    // crm-accept-fix#1：出金设置（PUT /api/admin/settings/withdraw）的单笔下限 / 单笔上限 / 每日上限写法不对——JSON 数字 1e1、字符串 "1e1"、全角——
    // 400 AMOUNT_INVALID reason=FORMAT，出金设置一行不改、不记审计（用本用例的超管，不多建在职超管：改参数的安全提醒按在职超管人数发信）
    List<Map<String, Object>> wBefore = jdbc.queryForList("SELECT * FROM sys_param WHERE param_key LIKE 'withdraw.%' ORDER BY param_key");
    long wAudits = auditCount();
    for (String f : List.of("min", "maxPerTx", "maxPerDay")) {
      for (String v : List.of("1e1", "1E1", "\"1e1\"", "\"\uFF11\"", "\"+1\"")) {
        var wr = mvc.perform(put("/api/admin/settings/withdraw").with(x -> {
          x.setRemoteAddr(IP);
          return x;
        }).contentType(MediaType.APPLICATION_JSON).content("{\"" + f + "\":" + v + ",\"reason\":\"试试\"}").cookie(c)).andExpect(status().isBadRequest())
            .andReturn();
        JsonNode wb = body(wr);
        assertThat(wb.get("code").asString()).as(f + "=" + v).isEqualTo("AMOUNT_INVALID");
        assertThat(wb.get("reason").asString()).as(f + "=" + v).isEqualTo("FORMAT");
      }
    }
    assertThat(jdbc.queryForList("SELECT * FROM sys_param WHERE param_key LIKE 'withdraw.%' ORDER BY param_key")).as("出金设置没改").isEqualTo(wBefore);
    assertThat(auditCount()).as("出金设置被拒不记审计").isEqualTo(wAudits);
    Map<String, List<String>> bad = Map.of(
        // crm-accept-fix#1：全角数字（Integer.parseInt、new BigDecimal 都认）、科学计数、正号也拒
        SystemParams.ACCOUNT_LIMIT, List.of("0", "21", "2.5", "abc", "-1", "", "\uFF13", "+3"),
        SystemParams.LARGE_AMOUNT, List.of("0", "-5", "1.001", "x", "99999999999", "1e3", "\uFF15\uFF10\uFF10\uFF10", "+5000", "5,000", ".5"),
        SystemParams.LARGE_TIER, List.of("100.50", "0", "-1", "1e3", "\uFF11\uFF10\uFF10"),
        SystemParams.CLAIM_MINUTES, List.of("0", "1441", "\uFF16\uFF10"),
        SystemParams.EXCLUDED_COUNTRIES, List.of("", " , ; "));
    for (var e : bad.entrySet()) {
      for (String v : e.getValue()) {
        long n0 = auditCount();
        String r0 = row(e.getKey());
        JsonNode b = body(save(e.getKey(), v, "试试", c).andExpect(status().isBadRequest()));
        assertThat(auditCount()).as("被拒不记审计").isEqualTo(n0);
        assertThat(row(e.getKey())).as("被拒不改值").isEqualTo(r0);
        assertThat(b.get("code").asString()).as(e.getKey() + "=" + v).isEqualTo("PARAM_INVALID");
        assertThat(b.get("key").asString()).isEqualTo(e.getKey());
      }
    }
    long n1 = auditCount();
    String r1 = row(SystemParams.EXCLUDED_COUNTRIES);
    JsonNode u = body(save(SystemParams.EXCLUDED_COUNTRIES, "US,XX,ZZ,kp", "试试", c).andExpect(status().isBadRequest()));
    assertThat(auditCount()).isEqualTo(n1);
    assertThat(row(SystemParams.EXCLUDED_COUNTRIES)).isEqualTo(r1);
    assertThat(u.get("unknown").valueStream().map(JsonNode::asString).toList()).containsExactly("XX", "ZZ");
    assertThat(u.get("message").asString()).contains("XX").contains("ZZ");
    for (String why : new String[] {null, "   "}) {
      long n2 = auditCount();
      String r2 = row(SystemParams.ACCOUNT_LIMIT);
      JsonNode nr = body(save(SystemParams.ACCOUNT_LIMIT, "3", why, c).andExpect(status().isBadRequest()));
      assertThat(auditCount()).isEqualTo(n2);
      assertThat(row(SystemParams.ACCOUNT_LIMIT)).isEqualTo(r2);
      assertThat(nr.get("code").asString()).isEqualTo("REASON_REQUIRED");
    }
    long n3 = auditCount();
    save("withdraw.min", "3", "试试", c).andExpect(status().isNotFound());
    assertThat(auditCount()).isEqualTo(n3);
    assertThat(row("withdraw.min")).as("出金的参数不能从这里改").isNotEqualTo("3");
    // 边界值能存
    body(save(SystemParams.ACCOUNT_LIMIT, "20", "上限边界", c).andExpect(status().isOk()));
    body(save(SystemParams.ACCOUNT_LIMIT, "1", "下限边界", c).andExpect(status().isOk()));
    body(save(SystemParams.CLAIM_MINUTES, "1440", "上限边界", c).andExpect(status().isOk()));
    assertThat(audits("改系统参数")).hasSize(3);
    assertThat(params.accountLimit()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_param WHERE param_key IN (?, ?, ?)", Integer.class,
        SystemParams.LARGE_AMOUNT, SystemParams.LARGE_TIER, SystemParams.EXCLUDED_COUNTRIES)).as("拒绝的都没写").isZero();

    Staff op = staff("op", "参数运营");
    Cookie oc = login(op, IP);
    getAs(BASE, IP, oc).andExpect(status().isForbidden());
    long n4 = auditCount();
    String r4 = row(SystemParams.ACCOUNT_LIMIT);
    save(SystemParams.ACCOUNT_LIMIT, "4", "越权", oc).andExpect(status().isForbidden());
    assertThat(auditCount()).isEqualTo(n4);
    assertThat(row(SystemParams.ACCOUNT_LIMIT)).isEqualTo(r4);
    assertThat(params.accountLimit()).isEqualTo(1);
  }

  @Test
  @DisplayName("#225 审查 🔴1：有 XT-03 的非超管（自定义角色）读和改都 403、值不变、不记\"改系统参数\"，各记一条\"越权访问\"（接口、要超管）")
  void 非超管有XT03() throws Exception {
    String code = "param_xt03_" + (System.nanoTime() % 1000000);
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?,?, 'ALL', 0, 'ACTIVE', UTC_TIMESTAMP(3))", code, code);
    for (String p : List.of("XT-03", "XT-05")) jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?,?)", roleId(code), p);
    Staff x = staff(code, "参数自定义");
    Cookie xc = login(x, IP);
    long d0 = denied(x.id());
    getAs(BASE, IP, xc).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    assertThat(denied(x.id())).as("读被拒记一条越权访问").isEqualTo(d0 + 1);
    long n = auditCount();
    String before = row(SystemParams.LARGE_AMOUNT);
    long mails = paramMails();
    save(SystemParams.LARGE_AMOUNT, "9999999999.99", "把提醒调失效", xc).andExpect(status().isForbidden());
    assertThat(denied(x.id())).as("改被拒再记一条越权访问").isEqualTo(d0 + 2);
    assertThat(auditCount()).isEqualTo(n);
    assertThat(row(SystemParams.LARGE_AMOUNT)).isEqualTo(before);
    assertThat(paramMails()).as("被拒不发安全提醒").isEqualTo(mails);
    assertThat(params.largeAmount()).isEqualByComparingTo("5000.00");
    String ex = jdbc.queryForObject("SELECT CAST(extra_json AS CHAR) FROM audit_log WHERE action = '越权访问' AND actor_type = 'STAFF' AND actor_id = ? ORDER BY id DESC LIMIT 1", String.class, x.id());
    assertThat(ex).contains("PUT /api/admin/settings/params/{key}").contains("超管");
  }

  @Test
  @DisplayName("#225 审查 🟡1：N13 单笔门槛、当天每档、不接受国家改了 → 安全提醒\"系统参数被改\"发给 SECURITY_ALERT_EMAILS + 全部在职超管（改前改后、原因）；账号上限、领取分钟、值没变的不发")
  void 改了发安全提醒() throws Exception {
    Staff sa = staff("sa", "参数提醒超管");
    Cookie c = login(sa, IP);
    long from = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM mail_outbox", Long.class);
    body(save(SystemParams.LARGE_AMOUNT, "8000", "门槛调高", c).andExpect(status().isOk()));
    List<String> to = jdbc.queryForList("SELECT to_addr FROM mail_outbox WHERE kind = 'PARAM_CHANGED' AND id > ? ORDER BY id", String.class, from);
    List<String> sas = jdbc.queryForList("SELECT s.email FROM staff s JOIN role r ON r.id = s.role_id WHERE r.code = 'sa' AND s.status = 'ACTIVE'", String.class);
    assertThat(to).contains("alert1@example.test", "alert2@example.test", sa.email()).containsAll(sas).doesNotHaveDuplicates();
    Map<String, Object> m = jdbc.queryForMap("SELECT subject, body FROM mail_outbox WHERE kind = 'PARAM_CHANGED' AND id > ? ORDER BY id LIMIT 1", from);
    assertThat(String.valueOf(m.get("subject"))).contains("单笔大额门槛").doesNotContain("N13"); // 界面和信里不露内部编号（crm-regression-fix-b 🟡15）
    assertThat(String.valueOf(m.get("body"))).contains("参数提醒超管").contains("5000.00").contains("8000.00").contains("门槛调高");
    int per = to.size();
    body(save(SystemParams.LARGE_TIER, "30000", "每档调高", c).andExpect(status().isOk()));
    body(save(SystemParams.EXCLUDED_COUNTRIES, "KP,IR", "缩清单", c).andExpect(status().isOk()));
    body(save(SystemParams.ACCOUNT_LIMIT, "3", "不发", c).andExpect(status().isOk()));
    body(save(SystemParams.CLAIM_MINUTES, "40", "不发", c).andExpect(status().isOk()));
    body(save(SystemParams.LARGE_AMOUNT, "8000.00", "值没变不发", c).andExpect(status().isOk()));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'PARAM_CHANGED' AND id > ?", Long.class, from)).isEqualTo(3L * per);
  }

  long denied(long staffId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '越权访问' AND actor_type = 'STAFF' AND actor_id = ?", Long.class, staffId);
  }

  long paramMails() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'PARAM_CHANGED'", Long.class);
  }

  @Test
  @DisplayName("被手工 SQL 写坏的值不用、退回 .env / 默认（来源照写 .env / 默认，不让一行坏数据把开户、审批打挂）")
  void 坏值退回() throws Exception {
    jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?, 'abc', UTC_TIMESTAMP(3), NULL), (?, '0', UTC_TIMESTAMP(3), NULL),"
        + " (?, 'XX', UTC_TIMESTAMP(3), NULL)", SystemParams.ACCOUNT_LIMIT, SystemParams.CLAIM_MINUTES, SystemParams.EXCLUDED_COUNTRIES);
    params.refresh();
    assertThat(params.accountLimit()).isEqualTo(5);
    assertThat(params.claimMinutes()).isEqualTo(30);
    assertThat(excluded.contains("FR")).isTrue();
    List<SystemParams.Item> l = params.list();
    assertThat(l.stream().filter(i -> i.key().equals(SystemParams.ACCOUNT_LIMIT)).findFirst().orElseThrow().source()).isEqualTo(SystemParams.Source.DEFAULT);
    assertThat(l.stream().filter(i -> i.key().equals(SystemParams.CLAIM_MINUTES)).findFirst().orElseThrow().source()).isEqualTo(SystemParams.Source.ENV);
  }

  @Test
  @DisplayName("第一次迁移：没有行的参数从 .env / 默认导入一次，各记一条高危审计（经办人系统、附来源）；再导一次什么都不做；后台已经改过的不被 .env 盖掉")
  void 导入() throws Exception {
    Staff sa = staff("sa", "参数超管丙");
    Cookie c = login(sa, IP);
    body(save(SystemParams.ACCOUNT_LIMIT, "7", "导入前先改", c).andExpect(status().isOk()));
    List<String> done = params.importFromEnv();
    assertThat(done).containsExactly(SystemParams.EXCLUDED_COUNTRIES, SystemParams.LARGE_AMOUNT, SystemParams.LARGE_TIER, SystemParams.CLAIM_MINUTES,
        SystemParams.REGISTER_IP_PER_HOUR, SystemParams.REGISTER_IP_PER_DAY);
    assertThat(row(SystemParams.REGISTER_IP_PER_HOUR)).as("注册上限从 .env 导入").isEqualTo("1000");
    assertThat(params.accountLimit()).as("后台改过的不被盖掉").isEqualTo(7);
    assertThat(jdbc.queryForObject("SELECT param_value FROM sys_param WHERE param_key = ?", String.class, SystemParams.CLAIM_MINUTES)).isEqualTo("30");
    assertThat(jdbc.queryForObject("SELECT param_value FROM sys_param WHERE param_key = ?", String.class, SystemParams.EXCLUDED_COUNTRIES)).contains("FR").startsWith("AT,");
    List<Map<String, Object>> rows = audits("导入系统参数");
    assertThat(rows).hasSize(6);
    List<String> sources = new ArrayList<>();
    for (Map<String, Object> r : rows) {
      assertThat(r.get("actor_type")).isEqualTo("SYSTEM");
      assertThat(r.get("high_risk")).isEqualTo(true);
      assertThat(String.valueOf(r.get("reason"))).startsWith("第一次迁移");
      sources.add(String.valueOf(r.get("extra_json")));
    }
    assertThat(sources.get(0)).contains("ENV");
    assertThat(sources.get(1)).contains("DEFAULT");
    for (SystemParams.Item i : params.list()) assertThat(i.source()).as(i.key()).isEqualTo(SystemParams.Source.ADMIN);
    assertThat(params.importFromEnv()).isEmpty();
    assertThat(audits("导入系统参数")).hasSize(6);
  }

  @Test
  @DisplayName("crm-sysparam-fix#1 并发覆盖（回归 R4）：两个窗口读到同一版本 → 甲把开户上限 5 改成 3 成功；乙拿旧版本改 4 回 409 PARAM_STALE，值还是 3、只多一条审计（改前 5）；乙刷新后再改 4，审计改前是 3")
  void 两个窗口同时改() throws Exception {
    Staff sa = staff("sa", "参数超管甲");
    Cookie c = login(sa, IP);
    JsonNode l = body(getAs(BASE, IP, c).andExpect(status().isOk()));
    long v = item(l, SystemParams.ACCOUNT_LIMIT).get("version").asLong();
    assertThat(v).as("还没有这一行，版本号 0").isZero();
    body(save(SystemParams.ACCOUNT_LIMIT, "3", "窗口一", v, null, c).andExpect(status().isOk()));
    long n = auditCount();
    JsonNode st = body(save(SystemParams.ACCOUNT_LIMIT, "4", "窗口二", v, null, c).andExpect(status().isConflict()));
    assertThat(st.get("code").asString()).isEqualTo("PARAM_STALE");
    assertThat(st.get("message").asString()).contains("已被别人改过").contains("刷新");
    assertThat(row(SystemParams.ACCOUNT_LIMIT)).as("后保存的没有悄悄盖掉").isEqualTo("3");
    assertThat(auditCount()).as("被拒不记审计").isEqualTo(n);
    assertThat(params.accountLimit()).isEqualTo(3);
    JsonNode l2 = body(getAs(BASE, IP, c).andExpect(status().isOk()));
    long v2 = item(l2, SystemParams.ACCOUNT_LIMIT).get("version").asLong();
    assertThat(v2).isEqualTo(1);
    JsonNode ok = body(save(SystemParams.ACCOUNT_LIMIT, "4", "窗口二刷新后", v2, null, c).andExpect(status().isOk()));
    assertThat(ok.get("version").asLong()).isEqualTo(2);
    assertThat(params.accountLimit()).isEqualTo(4);
    List<Map<String, Object>> rows = audits("改系统参数");
    assertThat(rows).hasSize(2);
    assertThat(String.valueOf(rows.get(0).get("before_json"))).contains("\"5\"");
    assertThat(String.valueOf(rows.get(0).get("after_json"))).contains("\"3\"");
    assertThat(String.valueOf(rows.get(1).get("before_json"))).as("改前是保存那一刻的真实值").contains("\"3\"").doesNotContain("\"5\"");
    assertThat(String.valueOf(rows.get(1).get("after_json"))).contains("\"4\"");
    // 拿着更旧的版本号也不行；不带版本号 400；被拒都不改值、不记审计
    long n2 = auditCount();
    String r2 = row(SystemParams.ACCOUNT_LIMIT);
    save(SystemParams.ACCOUNT_LIMIT, "6", "旧版本", v2, null, c).andExpect(status().isConflict());
    assertThat(auditCount()).isEqualTo(n2);
    assertThat(row(SystemParams.ACCOUNT_LIMIT)).isEqualTo(r2);
    JsonNode nv = body(save(SystemParams.ACCOUNT_LIMIT, "6", "不带版本号", null, null, c).andExpect(status().isBadRequest()));
    assertThat(auditCount()).isEqualTo(n2);
    assertThat(row(SystemParams.ACCOUNT_LIMIT)).isEqualTo(r2);
    assertThat(nv.get("code").asString()).isEqualTo("VERSION_REQUIRED");
    assertThat(params.accountLimit()).isEqualTo(4);
  }

  @Test
  @DisplayName("crm-sysparam-fix#1 真并发：两个人拿同一个版本号同时保存（还没有行时走插入、已有行时走带条件的更新），每轮正好一个成功、一个 409，审计只有一条、改前是保存那一刻的值")
  void 真并发() throws Exception {
    Staff sa = staff("sa", "参数超管乙并发");
    for (long base : new long[] {0, 1}) {
      if (base == 1) assertThat(version(SystemParams.ACCOUNT_LIMIT)).isEqualTo(1);
      String before = String.valueOf(params.accountLimit());
      long n = auditCount();
      java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
      java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
      List<java.util.concurrent.Future<String>> fs = new ArrayList<>();
      for (String val : new String[] {"3", "4"}) {
        fs.add(pool.submit(() -> {
          go.await();
          try {
            params.update(SystemParams.ACCOUNT_LIMIT, val, "并发 " + val, base, false, sa.id(), sa.name(), IP, null);
            return "OK " + val;
          } catch (app.crm.common.error.BizException e) {
            return e.code();
          }
        }));
      }
      go.countDown();
      List<String> got = new ArrayList<>();
      for (var f : fs) got.add(f.get(30, java.util.concurrent.TimeUnit.SECONDS));
      pool.shutdown();
      assertThat(got).as("版本 " + base + "：" + got).filteredOn(x -> x.startsWith("OK ")).hasSize(1);
      assertThat(got).filteredOn("PARAM_STALE"::equals).hasSize(1);
      String winner = got.stream().filter(x -> x.startsWith("OK ")).findFirst().orElseThrow().substring(3);
      assertThat(row(SystemParams.ACCOUNT_LIMIT)).isEqualTo(winner);
      assertThat(version(SystemParams.ACCOUNT_LIMIT)).isEqualTo(base + 1);
      assertThat(auditCount()).isEqualTo(n + 1);
      List<Map<String, Object>> rows = audits("改系统参数");
      assertThat(String.valueOf(rows.get(rows.size() - 1).get("before_json"))).contains("\"" + before + "\"");
    }
  }

  @Test
  @DisplayName("crm-sysparam-fix#1 不接受的国家回到空（回归 R4）：没带二次确认 400（EMPTY_NEEDS_CONFIRM）、不改不记；确认后存成空 = 不排除任何国家，注册 / 门户 /config 立即不拦，记高危审计、发安全提醒；之后还能再填回去")
  void 国家清单设成空() throws Exception {
    Staff sa = staff("sa", "参数超管清空");
    Cookie c = login(sa, IP);
    JsonNode l = body(getAs(BASE, IP, c).andExpect(status().isOk()));
    assertThat(l.get("limits").get("allowEmptyCountries").asBoolean()).as("测试环境（非生产）允许设成空").isTrue();
    body(save(SystemParams.EXCLUDED_COUNTRIES, "us, fj", "先在后台写过值", c).andExpect(status().isOk()));
    assertThat(excluded.codes()).containsExactlyInAnyOrder("US", "FJ");
    long n = auditCount();
    for (Boolean confirm : new Boolean[] {null, false}) {
      JsonNode b = body(save(SystemParams.EXCLUDED_COUNTRIES, " ", "清空", version(SystemParams.EXCLUDED_COUNTRIES), confirm, c).andExpect(status().isBadRequest()));
      assertThat(b.get("code").asString()).isEqualTo("PARAM_INVALID");
      assertThat(b.get("reason").asString()).isEqualTo(SystemParams.EMPTY_NEEDS_CONFIRM);
      assertThat(row(SystemParams.EXCLUDED_COUNTRIES)).isEqualTo("FJ,US");
      assertThat(auditCount()).isEqualTo(n);
    }
    long from = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM mail_outbox", Long.class);
    JsonNode e = body(save(SystemParams.EXCLUDED_COUNTRIES, "", "不排除任何国家", version(SystemParams.EXCLUDED_COUNTRIES), true, c).andExpect(status().isOk()));
    assertThat(e.get("value").asString()).isEmpty();
    assertThat(e.get("codes").size()).isZero();
    assertThat(e.get("source").asString()).as("后台明确设成空，不退回 .env").isEqualTo("ADMIN");
    assertThat(row(SystemParams.EXCLUDED_COUNTRIES)).isEmpty();
    assertThat(excluded.codes()).isEmpty();
    assertThat(excluded.contains("US")).isFalse();
    JsonNode cfg = body(getAs("/api/portal/auth/config", IP).andExpect(status().isOk()));
    assertThat(cfg.get("excludedCountries").size()).isZero();
    List<Map<String, Object>> rows = audits("改系统参数");
    Map<String, Object> last = rows.get(rows.size() - 1);
    assertThat(last.get("high_risk")).isEqualTo(true);
    assertThat(String.valueOf(last.get("before_json"))).contains("FJ,US");
    assertThat(String.valueOf(last.get("after_json"))).contains("不排除任何国家");
    String body = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'PARAM_CHANGED' AND id > ? ORDER BY id LIMIT 1", String.class, from);
    assertThat(body).contains("FJ,US").contains("不排除任何国家");
    body(save(SystemParams.EXCLUDED_COUNTRIES, "KP", "再填回去", c).andExpect(status().isOk()));
    assertThat(excluded.codes()).containsExactly("KP");
  }

  @Test
  @DisplayName("crm-a-batch#1#9（#304 审查 🟡1）注册按地址上限：每小时的不能大于每天的（改哪一个都按另一个现在的值核）、范围 1～10000 / 1～100000，被拒 400、值不变、不记审计；只有超管能改")
  void 注册上限() throws Exception {
    Staff sa = staff("sa", "参数超管戊");
    Cookie c = login(sa, IP);
    // .env 是 1000 / 1000：先把每天调成 30 不行（每小时 1000 比它大），要先调每小时
    long n0 = auditCount();
    JsonNode first = body(save(SystemParams.REGISTER_IP_PER_DAY, "30", "每天 30", c).andExpect(status().isBadRequest()));
    assertThat(first.get("reason").asString()).isEqualTo(SystemParams.HOUR_OVER_DAY);
    assertThat(row(SystemParams.REGISTER_IP_PER_DAY)).isEqualTo("-");
    assertThat(auditCount()).as("被拒不记审计").isEqualTo(n0);
    body(save(SystemParams.REGISTER_IP_PER_HOUR, "10", "每小时 10", c).andExpect(status().isOk()));
    body(save(SystemParams.REGISTER_IP_PER_DAY, "30", "每天 30", c).andExpect(status().isOk()));
    long n = auditCount();
    JsonNode over = body(save(SystemParams.REGISTER_IP_PER_HOUR, "31", "每小时比每天还多", c).andExpect(status().isBadRequest()));
    assertThat(over.get("code").asString()).isEqualTo("PARAM_INVALID");
    assertThat(over.get("reason").asString()).isEqualTo(SystemParams.HOUR_OVER_DAY);
    assertThat(over.get("hour").asInt()).isEqualTo(31);
    assertThat(over.get("day").asInt()).isEqualTo(30);
    assertThat(row(SystemParams.REGISTER_IP_PER_HOUR)).isEqualTo("10");
    assertThat(auditCount()).as("被拒不记审计").isEqualTo(n);
    body(save(SystemParams.REGISTER_IP_PER_HOUR, "30", "等于每天的可以", c).andExpect(status().isOk()));
    JsonNode under = body(save(SystemParams.REGISTER_IP_PER_DAY, "29", "每天比每小时还少", c).andExpect(status().isBadRequest()));
    assertThat(under.get("reason").asString()).isEqualTo(SystemParams.HOUR_OVER_DAY);
    assertThat(row(SystemParams.REGISTER_IP_PER_DAY)).isEqualTo("30");
    for (String[] bad : new String[][] {{SystemParams.REGISTER_IP_PER_HOUR, "0"}, {SystemParams.REGISTER_IP_PER_HOUR, "10001"}, {SystemParams.REGISTER_IP_PER_HOUR, "-1"},
        {SystemParams.REGISTER_IP_PER_HOUR, "2.5"}, {SystemParams.REGISTER_IP_PER_DAY, "0"}, {SystemParams.REGISTER_IP_PER_DAY, "100001"}, {SystemParams.REGISTER_IP_PER_DAY, "abc"}}) {
      JsonNode b = body(save(bad[0], bad[1], "越界", c).andExpect(status().isBadRequest()));
      assertThat(b.get("code").asString()).as(bad[0] + "=" + bad[1]).isEqualTo("PARAM_INVALID");
    }
    assertThat(row(SystemParams.REGISTER_IP_PER_HOUR)).isEqualTo("30");
    assertThat(row(SystemParams.REGISTER_IP_PER_DAY)).isEqualTo("30");
    assertThat(auditCount()).as("越界都不记审计").isEqualTo(n + 1);
    // 手工 SQL 把每天写得比每小时小：读的时候每天按每小时的算（不会出现"每天的上限比每小时还紧"）
    jdbc.update("UPDATE sys_param SET param_value = '5' WHERE param_key = ?", SystemParams.REGISTER_IP_PER_DAY);
    params.refresh();
    assertThat(params.registerIpPerHour()).isEqualTo(30);
    assertThat(params.registerIpPerDay()).isEqualTo(30);
    // 非超管：403（权限和别的系统参数一样）
    Staff ops = staff("op", "参数运营己");
    Cookie oc = login(ops, IP);
    long n5 = auditCount();
    save(SystemParams.REGISTER_IP_PER_HOUR, "5", "运营想改", oc).andExpect(status().isForbidden());
    assertThat(auditCount()).isEqualTo(n5);
    assertThat(row(SystemParams.REGISTER_IP_PER_HOUR)).isEqualTo("30");
  }
}
