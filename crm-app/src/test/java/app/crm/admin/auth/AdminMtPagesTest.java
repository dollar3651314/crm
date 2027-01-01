package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 后台 MT5 页面第 2 批用到的后端小补（走真接口：登录、2FA、权限拦截器都在）：
 * <ul>
 *   <li>列表翻页：变更记录、提醒、同步记录、开户单、改杠杆单原来回的 next 只是 id，带回 after 第 2 页 400；组、品种、账号类型原来不翻页（size 不管用）。
 *       现在第 2 页接得上、不重复，total 是筛选后的全部条数。</li>
 *   <li>概览是一个对象（不再套成一页）。</li>
 *   <li>立即同步：变更记录里记一条"手动同步"（谁、何时、结果，AC-08-02）。</li>
 *   <li>首页待办：待人工核对的开户单 / 改杠杆单（AC-03-01"客服待办 +1"）、待处理的 MT5 提醒。</li>
 *   <li>账号类型改动原因必填（★，和页面同一条规则）。</li>
 * </ul>
 * 造的数据时间都在 2099 年（排在各列表最前面），用完删掉；只数本用例自己造的行。
 */
class AdminMtPagesTest extends AdminTestSupport {
  static final String TAG = "mtpg" + System.nanoTime() % 100000;
  final List<Long> alerts = new ArrayList<>();
  final List<Long> changes = new ArrayList<>();
  final List<Long> runs = new ArrayList<>();
  final List<Long> opens = new ArrayList<>();
  final List<Long> levs = new ArrayList<>();

  @AfterEach
  void clean() {
    alerts.forEach(id -> jdbc.update("DELETE FROM mt_alert WHERE id = ?", id));
    changes.forEach(id -> jdbc.update("DELETE FROM mt_change WHERE id = ?", id));
    runs.forEach(id -> jdbc.update("DELETE FROM mt_sync_run WHERE id = ?", id));
    opens.forEach(id -> jdbc.update("DELETE FROM mt_open_order WHERE id = ?", id));
    levs.forEach(id -> jdbc.update("DELETE FROM mt_leverage_order WHERE id = ?", id));
    jdbc.update("DELETE FROM mt_group WHERE name LIKE ?", "!" + TAG + "%");
    jdbc.update("DELETE FROM mt_symbol WHERE symbol LIKE ?", "!" + TAG + "%");
    jdbc.update("DELETE FROM mt_account_type WHERE code LIKE ?", "ZZ" + TAG.toUpperCase() + "%");
  }

  long lastId() {
    return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
  }

  /** 时间都落在 2099-01-01 起每条差 1 秒；i 越大越新 */
  static String at(int i) {
    return String.format("2099-01-01 00:%02d:%02d.000", i / 60, i % 60);
  }

  /** 一个列表翻两页（每页 10 条）：拿到的 id（或 key）依次放进 out，回第 1 页的 total */
  long twoPages(String url, Cookie c, String key, List<String> out) throws Exception {
    JsonNode p1 = body(getAs(url + (url.contains("?") ? "&" : "?") + "size=10", OFFICE_IP, c).andExpect(status().isOk()));
    p1.get("items").forEach(n -> out.add(n.get(key).asString()));
    String next = p1.get("next").asString();
    assertThat(next).as(url + " 第 1 页有下一页").isNotBlank();
    JsonNode p2 = body(getAs(url + (url.contains("?") ? "&" : "?") + "size=10&after=" + next, // MockMvc 按 URI 模板自己编码，这里再编码会变成 %2521
        OFFICE_IP, c).andExpect(status().isOk()));
    p2.get("items").forEach(n -> out.add(n.get(key).asString()));
    return p1.get("total").asLong();
  }

  @Test
  @DisplayName("后台 MT5 列表翻页：提醒、变更记录的第 2 页接得上、不重复（以前回的游标第 2 页 400），total 是全部条数；提醒状态不认识 400")
  void mtListsPage() throws Exception {
    Staff op = staff("op", "MT5页面运营");
    Cookie c = login(op, OFFICE_IP);
    for (int i = 0; i < 12; i++) {
      jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at) VALUES ('MEDIUM','GROUP',?,?,'','','OPEN',?)",
          TAG + "提醒" + i, TAG + " alert " + i, at(i));
      alerts.add(lastId());
      jdbc.update("INSERT INTO mt_change (kind, login, field, before_value, after_value, source, severity, status, detected_at) VALUES ('LEVERAGE',?, 'leverage','100','200','MT5','MEDIUM','NEW',?)",
          990000 + i, at(i));
      changes.add(lastId());
      jdbc.update("INSERT INTO mt_sync_run (trigger_kind, started_at, finished_at, result) VALUES ('SCHEDULE',?,?,'OK')", at(i), at(i));
      runs.add(lastId());
    }
    // 提醒：按发现时间倒序，前 12 条正好是我造的 11..0
    List<String> got = new ArrayList<>();
    long total = twoPages("/api/admin/mt/alerts?status=OPEN", c, "id", got);
    List<String> want = new ArrayList<>();
    for (int i = 11; i >= 0; i--) want.add(String.valueOf(alerts.get(i)));
    assertThat(got.subList(0, 12)).as("提醒两页接得上").isEqualTo(want);
    assertThat(new HashSet<>(got)).as("不重复").hasSize(got.size());
    assertThat(total).isEqualTo(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE status = 'OPEN'", Long.class));
    // 已处理筛选不认识的状态 400
    getAs("/api/admin/mt/alerts?status=WHATEVER", OFFICE_IP, c).andExpect(status().isBadRequest());

    got.clear();
    total = twoPages("/api/admin/mt/changes?source=MT5", c, "id", got);
    want.clear();
    for (int i = 11; i >= 0; i--) want.add(String.valueOf(changes.get(i)));
    assertThat(got.subList(0, 12)).as("变更记录两页接得上").isEqualTo(want);
    assertThat(total).isEqualTo(jdbc.queryForObject("SELECT COUNT(*) FROM mt_change WHERE source = 'MT5'", Long.class));
  }

  @Test
  @DisplayName("AC-08-55 #46 偏离第 6 条：提醒按级别筛、按内容搜（% 按字面）；超 24 小时没处理的 overdue = true（标红）；\"确认无需处理\"不写原因 400 REASON_REQUIRED、状态不动不记审计，写了原因 → IGNORED、出现在已处理里、审计带原因；没有 MT-03 的 403")
  void alertFilterAndIgnore() throws Exception {
    Staff op = staff("op", "MT5提醒运营");
    Staff cs = staff("cs", "MT5提醒客服");
    Cookie c = login(op, OFFICE_IP);
    java.time.LocalDateTime now25 = app.crm.common.time.ClockConfig.utc(clock).minusHours(25);
    jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at) VALUES ('HIGH','BALANCE',?,?,'','','OPEN',?)",
        TAG + "高级 100%", TAG + " high", at(1));
    long high = lastId();
    alerts.add(high);
    jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at) VALUES ('MEDIUM','GROUP',?,?,'','','OPEN',?)",
        TAG + "中级", TAG + " medium", now25);
    long medium = lastId();
    alerts.add(medium);
    JsonNode hi = body(getAs("/api/admin/mt/alerts?status=OPEN&level=HIGH&q=" + TAG, OFFICE_IP, c).andExpect(status().isOk()));
    assertThat(hi.get("total").asLong()).isEqualTo(1);
    assertThat(hi.get("items").get(0).get("id").asLong()).isEqualTo(high);
    assertThat(body(getAs("/api/admin/mt/alerts?status=OPEN&q=" + TAG + "高级 100%", OFFICE_IP, c)).get("total").asLong()).isEqualTo(1);
    assertThat(body(getAs("/api/admin/mt/alerts?status=OPEN&q=" + TAG + "高级 1%", OFFICE_IP, c)).get("total").asLong()).as("% 按字面找").isZero();
    getAs("/api/admin/mt/alerts?level=LOW", OFFICE_IP, c).andExpect(status().isBadRequest());
    JsonNode med = body(getAs("/api/admin/mt/alerts?status=OPEN&level=MEDIUM&q=" + TAG, OFFICE_IP, c));
    assertThat(med.get("items").get(0).get("overdue").asBoolean()).as("25 小时没处理标红").isTrue();

    long before = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'mt_alert' AND object_id = ?", Long.class, String.valueOf(medium));
    postJson("/api/admin/mt/alerts/" + medium + "/ignore", OFFICE_IP, Map.of("reason", "x"), login(cs, OFFICE_IP)).andExpect(status().isForbidden());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'mt_alert' AND object_id = ?", Long.class, String.valueOf(medium))).isEqualTo(before);
    var noWhy = body(postJson("/api/admin/mt/alerts/" + medium + "/ignore", OFFICE_IP, Map.of("reason", "  "), c).andExpect(status().isBadRequest()));
    assertThat(noWhy.get("code").asString()).isEqualTo("REASON_REQUIRED");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_alert WHERE id = ?", String.class, medium)).isEqualTo("OPEN");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'mt_alert' AND object_id = ?", Long.class, String.valueOf(medium))).isEqualTo(before);
    postJson("/api/admin/mt/alerts/" + medium + "/ignore", OFFICE_IP, Map.of("reason", "测试组，不用管"), c).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT status FROM mt_alert WHERE id = ?", String.class, medium)).isEqualTo("IGNORED");
    assertThat(jdbc.queryForObject("SELECT reason FROM audit_log WHERE object_type = 'mt_alert' AND object_id = ? AND action = '确认 MT5 提醒无需处理'", String.class,
        String.valueOf(medium))).isEqualTo("测试组，不用管");
    JsonNode done = body(getAs("/api/admin/mt/alerts?status=ACK&q=" + TAG, OFFICE_IP, c));
    assertThat(done.get("items").get(0).get("status").asString()).isEqualTo("IGNORED");
  }

  @Test
  @DisplayName("#46 偏离第 4、5 条：用户组带账号数和返佣（返佣方案第 5 批才有，一律 NONE = 未配）；产品组 = 品种路径的最末一级，带产品数和产品代码，按组名翻页")
  void groupsAndSymbolGroups() throws Exception {
    Staff op = staff("op", "MT5产品组运营");
    Cookie c = login(op, OFFICE_IP);
    jdbc.update("INSERT INTO mt_group (name, currency, synced_at) VALUES (?, 'USD', NOW(3))", "!" + TAG + "g");
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?,0,?,100,0,0,'ACTIVE',NOW(3))",
        8_390_001L, "!" + TAG + "g");
    try {
      JsonNode g = body(getAs("/api/admin/mt/groups?size=50", OFFICE_IP, c).andExpect(status().isOk()));
      JsonNode mine = null;
      for (JsonNode n : g.get("items")) if (("!" + TAG + "g").equals(n.get("name").asString())) mine = n;
      assertThat(mine).isNotNull();
      assertThat(mine.get("accounts").asLong()).isEqualTo(1);
      assertThat(mine.get("rebate").asString()).isEqualTo("NONE");
    } finally {
      jdbc.update("DELETE FROM mt_account WHERE login = 8390001");
    }
    jdbc.update("INSERT INTO mt_symbol (symbol, description, path, digits, synced_at) VALUES (?, '', ?, 5, NOW(3))", "!" + TAG + "A", "Forex\\!" + TAG + "pg");
    jdbc.update("INSERT INTO mt_symbol (symbol, description, path, digits, synced_at) VALUES (?, '', ?, 5, NOW(3))", "!" + TAG + "B", "Forex\\!" + TAG + "pg");
    JsonNode pg = body(getAs("/api/admin/mt/symbol-groups?size=10", OFFICE_IP, c).andExpect(status().isOk()));
    JsonNode found = null;
    for (JsonNode n : pg.get("items")) if (("!" + TAG + "pg").equals(n.get("name").asString())) found = n;
    assertThat(found).as("! 开头的组排最前").isNotNull();
    assertThat(found.get("symbols").asLong()).isEqualTo(2);
    assertThat(found.get("list").toString()).contains("!" + TAG + "A", "!" + TAG + "B");
  }

  /** crm-mt5-sync-guard#1 后台 MT5 账号列表：同步时 MT5 里找不到的账号余额、信用回 null、unsynced=true、带 missingSince（不把旧快照当真）；正常账号照常回余额、unsynced=false */
  private void accountsUnsynced(Cookie c) throws Exception {
    long gone = 979_000_001L;
    long ok = 979_000_002L;
    try {
      jdbc.update("INSERT INTO mt_account (login, group_name, leverage, balance, credit, status, synced_at, missing_since) VALUES (?, 'real\\standard', 100, 321.00, 5.00, 'ACTIVE', ?, ?)",
          gone, at(1), at(2));
      jdbc.update("INSERT INTO mt_account (login, group_name, leverage, balance, credit, status, synced_at) VALUES (?, 'real\\standard', 100, 654.00, 0.00, 'ACTIVE', ?)", ok, at(1));
      JsonNode g = body(getAs("/api/admin/mt/accounts?login=" + gone, OFFICE_IP, c).andExpect(status().isOk())).get("items").get(0);
      assertThat(g.get("login").asLong()).isEqualTo(gone);
      assertThat(g.get("balance").isNull()).as("不回旧余额").isTrue();
      assertThat(g.get("credit").isNull()).isTrue();
      assertThat(g.get("unsynced").asBoolean()).isTrue();
      assertThat(g.get("missingSince").asString()).startsWith("2099-01-01T00:00:02");
      JsonNode o = body(getAs("/api/admin/mt/accounts?login=" + ok, OFFICE_IP, c).andExpect(status().isOk())).get("items").get(0);
      assertThat(o.get("balance").decimalValue()).isEqualByComparingTo("654.00");
      assertThat(o.get("unsynced").asBoolean()).isFalse();
      assertThat(o.get("missingSince").isNull()).isTrue();
      // crm-accept-fix#1 🟢1：关键字（客户号 / 姓名 / 登录号模糊）里的 _ % 按字面找：97900000_ 以前两个号都匹配上，现在一个也没有；整号照旧搜得到
      assertThat(body(getAs("/api/admin/mt/accounts?keyword=97900000_", OFFICE_IP, c).andExpect(status().isOk())).get("items").size()).as("_ 不当通配").isZero();
      assertThat(body(getAs("/api/admin/mt/accounts?keyword=9790000%2", OFFICE_IP, c).andExpect(status().isOk())).get("items").size()).as("% 不当通配").isZero();
      assertThat(body(getAs("/api/admin/mt/accounts?keyword=" + ok, OFFICE_IP, c).andExpect(status().isOk())).get("items").size()).isOne();
    } finally {
      jdbc.update("DELETE FROM mt_account WHERE login IN (?, ?)", gone, ok);
    }
  }

  @Test
  @DisplayName("后台 MT5 按登录号筛变更记录只回这个号的；同步记录、组、品种两页接得上；概览回一个对象（几项计数和最近一次同步）；"
      + "（crm-mt5-sync-guard#1）账号列表里 MT5 找不到的账号余额回 null、unsynced=true")
  void mtListsPage2() throws Exception {
    Staff op = staff("op", "MT5页面运营二");
    Cookie c = login(op, OFFICE_IP);
    for (int i = 0; i < 12; i++) {
      jdbc.update("INSERT INTO mt_change (kind, login, field, before_value, after_value, source, severity, status, detected_at) VALUES ('LEVERAGE',?, 'leverage','100','200','MT5','MEDIUM','NEW',?)",
          980000 + i, at(i));
      changes.add(lastId());
      jdbc.update("INSERT INTO mt_sync_run (trigger_kind, started_at, finished_at, result) VALUES ('SCHEDULE',?,?,'OK')", at(i), at(i));
      runs.add(lastId());
      jdbc.update("INSERT INTO mt_group (name, currency, synced_at) VALUES (?, 'USD', UTC_TIMESTAMP(3))", String.format("!%s-%02d", TAG, i));
      jdbc.update("INSERT INTO mt_symbol (symbol, description, path, digits, synced_at) VALUES (?, 'x', 'Forex\\\\Major', 5, UTC_TIMESTAMP(3))", String.format("!%s-%02d", TAG, i));
    }
    JsonNode one = body(getAs("/api/admin/mt/changes?login=980003&size=10", OFFICE_IP, c).andExpect(status().isOk()));
    assertThat(one.get("total").asLong()).isEqualTo(1);
    assertThat(one.get("items").get(0).get("id").asLong()).isEqualTo(changes.get(3));
    assertThat(one.get("next").isNull()).isTrue();

    List<String> got = new ArrayList<>();
    twoPages("/api/admin/mt/sync-runs", c, "id", got);
    List<String> want = new ArrayList<>();
    for (int i = 11; i >= 0; i--) want.add(String.valueOf(runs.get(i)));
    assertThat(got.subList(0, 12)).as("同步记录两页接得上").isEqualTo(want);

    for (String what : List.of("groups:name", "symbols:symbol")) {
      String[] k = what.split(":");
      got.clear();
      long total = twoPages("/api/admin/mt/" + k[0], c, k[1], got);
      List<String> names = new ArrayList<>();
      for (int i = 0; i < 12; i++) names.add(String.format("!%s-%02d", TAG, i));
      assertThat(got).as(k[0] + " 按名字两页接得上").startsWith(names.toArray(String[]::new));
      assertThat(total).isEqualTo(jdbc.queryForObject("SELECT COUNT(*) FROM mt_" + (k[0].equals("groups") ? "group" : "symbol"), Long.class));
    }
    getAs("/api/admin/mt/groups?size=7", OFFICE_IP, c).andExpect(status().isBadRequest());

    JsonNode ov = body(getAs("/api/admin/mt/overview", OFFICE_IP, c).andExpect(status().isOk()));
    assertThat(ov.has("items")).as("概览不是一页").isFalse();
    assertThat(ov.get("groups").asLong()).isEqualTo(jdbc.queryForObject("SELECT COUNT(*) FROM mt_group", Long.class));
    assertThat(ov.get("lastSync").get("id").asLong()).isEqualTo(jdbc.queryForObject("SELECT MAX(id) FROM mt_sync_run", Long.class));

    accountsUnsynced(c);
  }

  @Test
  @DisplayName("AC-03-01 开户单、改杠杆单列表第 2 页接得上，带待人工条数；客服首页待办有\"开户单 N 张待人工核对\"\"改杠杆单 N 张待人工核对\"（都带 ?status=MANUAL），运营没有；按状态筛开户单、改杠杆单")
  void ordersAndTodos() throws Exception {
    Staff cs = staff("cs", "MT5页面客服");
    Staff op = staff("op", "MT5页面运营三");
    Cookie c = login(cs, OFFICE_IP);
    for (int i = 0; i < 12; i++) {
      jdbc.update("INSERT INTO mt_open_order (order_no, customer_id, group_name, account_type_code, leverage, status, login, created_at) VALUES (?,0,'real\\\\standard','STANDARD',100,?,?,?)",
          TAG + "O" + i, i < 2 ? "MANUAL" : "DONE", 970000 + i, at(i));
      opens.add(lastId());
      jdbc.update("INSERT INTO mt_leverage_order (order_no, customer_id, login, from_leverage, to_leverage, status, created_at) VALUES (?,0,?,100,200,?,?)",
          TAG + "L" + i, 960000 + i, i < 3 ? "MANUAL" : "DONE", at(i));
      levs.add(lastId());
    }
    List<String> got = new ArrayList<>();
    long total = twoPages("/api/admin/mt/open/orders", c, "id", got);
    List<String> want = new ArrayList<>();
    for (int i = 11; i >= 0; i--) want.add(String.valueOf(opens.get(i)));
    assertThat(got.subList(0, 12)).as("开户单两页接得上").isEqualTo(want);
    assertThat(total).isEqualTo(jdbc.queryForObject("SELECT COUNT(*) FROM mt_open_order", Long.class));
    JsonNode manual = body(getAs("/api/admin/mt/open/orders?status=MANUAL&size=50", OFFICE_IP, c).andExpect(status().isOk()));
    Set<Long> ids = new HashSet<>();
    manual.get("items").forEach(n -> ids.add(n.get("id").asLong()));
    assertThat(ids).contains(opens.get(0), opens.get(1)).doesNotContain(opens.get(5));
    assertThat(manual.get("stats").get("manual").asLong()).isEqualTo(jdbc.queryForObject("SELECT COUNT(*) FROM mt_open_order WHERE status = 'MANUAL'", Long.class));
    getAs("/api/admin/mt/open/orders?status=NOPE", OFFICE_IP, c).andExpect(status().isBadRequest());

    got.clear();
    twoPages("/api/admin/mt/leverage/orders", c, "id", got);
    want.clear();
    for (int i = 11; i >= 0; i--) want.add(String.valueOf(levs.get(i)));
    assertThat(got.subList(0, 12)).as("改杠杆单两页接得上").isEqualTo(want);
    // #46 审查：改杠杆单也能按状态筛（待办链接带 ?status=MANUAL）
    JsonNode levManualPage = body(getAs("/api/admin/mt/leverage/orders?status=MANUAL&size=50", OFFICE_IP, c).andExpect(status().isOk()));
    Set<Long> levIds = new HashSet<>();
    levManualPage.get("items").forEach(n -> levIds.add(n.get("id").asLong()));
    assertThat(levIds).contains(levs.get(0), levs.get(1), levs.get(2)).doesNotContain(levs.get(5));
    levManualPage.get("items").forEach(n -> assertThat(n.get("status").asString()).isEqualTo("MANUAL"));
    assertThat(levManualPage.get("total").asLong()).isEqualTo(jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE status = 'MANUAL'", Long.class));
    getAs("/api/admin/mt/leverage/orders?status=NOPE", OFFICE_IP, c).andExpect(status().isBadRequest());

    long openManual = jdbc.queryForObject("SELECT COUNT(*) FROM mt_open_order WHERE status = 'MANUAL'", Long.class);
    long levManual = jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE status = 'MANUAL'", Long.class);
    JsonNode todos = body(getAs("/api/admin/home/todos", OFFICE_IP, c).andExpect(status().isOk()));
    List<String> titles = new ArrayList<>();
    todos.get("items").forEach(n -> {
      if ("MT_MANUAL".equals(n.get("source").asString())) titles.add(n.get("titleZh").asString() + " → " + n.get("link").asString());
    });
    assertThat(titles).containsExactlyInAnyOrder("开户单 " + openManual + " 张待人工核对（MT5 里查不到结果） → /mt5/open?status=MANUAL",
        "改杠杆单 " + levManual + " 张待人工核对（MT5 里查不到结果） → /mt5/leverage?status=MANUAL");

    // 运营（没有 SP-04 / SP-09）看不到这两条
    JsonNode opTodos = body(getAs("/api/admin/home/todos", OFFICE_IP, login(op, OFFICE_IP)).andExpect(status().isOk()));
    opTodos.get("items").forEach(n -> assertThat(n.get("source").asString()).isNotEqualTo("MT_MANUAL"));
  }

  @Test
  @DisplayName("开户单、改杠杆单人工标结果（SP-04 / SP-09 ★）：没写原因、只写空白 400 REASON_REQUIRED，单子还是待人工、不记审计")
  void manualNeedsReason() throws Exception {
    Staff cs = staff("cs", "MT5页面客服二");
    Cookie c = login(cs, OFFICE_IP);
    jdbc.update("INSERT INTO mt_open_order (order_no, customer_id, group_name, account_type_code, leverage, status, login, created_at) VALUES (?,0,'real\\\\standard','STANDARD',100,'MANUAL',?,?)",
        TAG + "RO", 950001, at(1));
    long open = lastId();
    opens.add(open);
    jdbc.update("INSERT INTO mt_leverage_order (order_no, customer_id, login, from_leverage, to_leverage, status, created_at) VALUES (?,0,?,100,200,'MANUAL',?)",
        TAG + "RL", 950002, at(1));
    long lev = lastId();
    levs.add(lev);
    long openAudit = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'mt_open_order' AND object_id = ?", Long.class, String.valueOf(open));
    long levAudit = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'mt_leverage_order' AND object_id = ?", Long.class, String.valueOf(lev));
    for (String reason : new String[] {null, "   "}) {
      Map<String, Object> b = new java.util.HashMap<>();
      b.put("status", "REFUSED");
      if (reason != null) b.put("reason", reason);
      JsonNode r1 = body(postJson("/api/admin/mt/open/orders/" + open + "/manual", OFFICE_IP, b, c).andExpect(status().isBadRequest()));
      assertThat(r1.get("code").asString()).isEqualTo("REASON_REQUIRED");
      assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id = ?", String.class, open)).isEqualTo("MANUAL");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'mt_open_order' AND object_id = ?", Long.class, String.valueOf(open))).isEqualTo(openAudit);
      JsonNode r2 = body(postJson("/api/admin/mt/leverage/orders/" + lev + "/manual", OFFICE_IP, b, c).andExpect(status().isBadRequest()));
      assertThat(r2.get("code").asString()).isEqualTo("REASON_REQUIRED");
      assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id = ?", String.class, lev)).isEqualTo("MANUAL");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'mt_leverage_order' AND object_id = ?", Long.class, String.valueOf(lev))).isEqualTo(levAudit);
    }
  }

  @Test
  @DisplayName("AC-08-02 立即同步：变更记录多一条\"手动同步\"，带点的人、时间、结果（网关在测试里没配时结果是失败，照样记）；首页待办\"MT5 提醒 N 条待处理\"只给 MT-03")
  void manualSyncIsLogged() throws Exception {
    Staff op = staff("op", "MT5页面运营四");
    Cookie c = login(op, OFFICE_IP);
    jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at) VALUES ('HIGH','SYMBOL',?,?,'','','OPEN',?)",
        TAG + "高级提醒", TAG + " high", at(1));
    alerts.add(lastId());
    var r = postJson("/api/admin/mt/sync", OFFICE_IP, Map.of(), c).andReturn();
    assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isIn(200, 409);
    long run = body(r).path("run").asLong(0);
    if (run > 0) runs.add(run);
    long deadline = System.currentTimeMillis() + 15_000;
    Long changeId = null;
    while (System.currentTimeMillis() < deadline) {
      List<Long> l = jdbc.queryForList("SELECT id FROM mt_change WHERE kind = 'SYNC' AND order_ref = ? AND handled_by = ?", Long.class, "RUN#" + run, op.id());
      if (!l.isEmpty()) {
        changeId = l.get(0);
        break;
      }
      Thread.sleep(100);
    }
    assertThat(changeId).as("立即同步跑完记了一条手动同步").isNotNull();
    changes.add(changeId);
    JsonNode page = body(getAs("/api/admin/mt/changes?size=50", OFFICE_IP, c).andExpect(status().isOk()));
    JsonNode row = null;
    for (JsonNode n : page.get("items")) if (n.get("id").asLong() == changeId) row = n;
    assertThat(row).as("变更记录里看得到").isNotNull();
    assertThat(row.get("kind").asString()).isEqualTo("SYNC");
    assertThat(row.get("by").asString()).isEqualTo(op.name());
    assertThat(row.get("after").asString()).isIn("OK", "FAILED");
    assertThat(row.get("after").asString()).isEqualTo(jdbc.queryForObject("SELECT result FROM mt_sync_run WHERE id = ?", String.class, run));

    JsonNode todos = body(getAs("/api/admin/home/todos", OFFICE_IP, c).andExpect(status().isOk()));
    long open = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE status = 'OPEN'", Long.class);
    long high = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE status = 'OPEN' AND level = 'HIGH'", Long.class);
    List<String> mt = new ArrayList<>();
    todos.get("items").forEach(n -> {
      if ("MT_ALERT".equals(n.get("source").asString())) mt.add(n.get("titleZh").asString() + " → " + n.get("link").asString());
    });
    assertThat(mt).containsExactly("MT5 提醒 " + open + " 条待处理（高级 " + high + " 条） → /mt5/alerts");
    Staff cs = staff("cs", "MT5页面客服二");
    JsonNode csTodos = body(getAs("/api/admin/home/todos", OFFICE_IP, login(cs, OFFICE_IP)).andExpect(status().isOk()));
    csTodos.get("items").forEach(n -> assertThat(n.get("source").asString()).isNotEqualTo("MT_ALERT"));
  }

  @Test
  @DisplayName("账号类型：改动原因必填（★，和页面同一条规则）；列表按 排序号、类型码 翻页，第 2 页接得上，游标对不上 400")
  void accountTypes() throws Exception {
    Staff sa = staff("sa", "MT5页面超管");
    Cookie c = login(sa, OFFICE_IP);
    String code = "ZZ" + TAG.toUpperCase();
    long auditBefore = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'mt_account_type' AND object_id = ?", Long.class, code + "A");
    var noReason = body(postJson("/api/admin/mt/account-types/" + code + "A", OFFICE_IP,
        Map.of("nameZh", "测试", "nameEn", "Test", "group", "real\\x", "tiers", List.of(100), "visible", false, "sort", 900), c).andExpect(status().isBadRequest()));
    assertThat(noReason.get("code").asString()).isEqualTo("REASON_REQUIRED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_account_type WHERE code = ?", Long.class, code + "A")).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'mt_account_type' AND object_id = ?", Long.class, code + "A")).as("被拒不写审计").isEqualTo(auditBefore);
    for (int i = 0; i < 11; i++) {
      postJson("/api/admin/mt/account-types/" + code + (char) ('A' + i), OFFICE_IP,
          Map.of("nameZh", "测试" + i, "nameEn", "Test" + i, "group", "real\\x", "tiers", List.of(100), "visible", false, "sort", 900, "reason", "e2e 翻页"), c)
          .andExpect(status().isOk());
    }
    List<String> got = new ArrayList<>();
    long total = twoPages("/api/admin/mt/account-types", c, "code", got);
    assertThat(new HashSet<>(got)).hasSize(got.size());
    assertThat(got).as("排序号 900 的排最后").endsWith(code + "I", code + "J", code + "K");
    assertThat(total).isEqualTo(jdbc.queryForObject("SELECT COUNT(*) FROM mt_account_type", Long.class));
    getAs("/api/admin/mt/account-types?size=10&after=NO_SUCH", OFFICE_IP, c).andExpect(status().isBadRequest());
  }
}
