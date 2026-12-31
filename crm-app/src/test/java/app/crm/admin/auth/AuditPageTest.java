package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * 审计日志页（第 1 批 D3a；说明书 33 的 SJ-8、AC-33-03，35 的 LB-2～LB-5、AC-35-01～03）：数据范围（超管全部、别人只看资金类）、
 * 筛选、关键字、统计卡、默认近 30 天和最长 12 个月、分页 + 快照号。每个用例用自己的对象号 / 关键字隔开别的用例写的审计。
 */
class AuditPageTest extends ApprovalTestSupport {
  @Autowired
  Audit audit;
  @Autowired
  app.crm.common.audit.AuditQuery auditQuery;
  @Autowired
  app.crm.common.web.PerStaffGate gate;

  /** 写一条审计（经办人是这位员工） */
  void write(Who by, String category, String objectId, String action, boolean highRisk) {
    audit.write(new Entry(Actor.staff(by.id(), by.s().name()), category, "t", objectId, action, Map.of("v", 1), Map.of("v", 2), null, OFFICE_IP, "原因" + objectId,
        highRisk));
  }

  ResultActions getAudit(Who w, String query) throws Exception {
    return mvc.perform(get("/api/admin/audit" + query).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(w.c()));
  }

  JsonNode list(Who w, String query) throws Exception {
    return body(getAudit(w, query).andExpect(status().isOk()));
  }

  ResultActions getOptions(Who w, String query) throws Exception {
    return mvc.perform(get("/api/admin/audit/options" + query).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(w.c()));
  }

  JsonNode options(Who w, String query) throws Exception {
    return body(getOptions(w, query).andExpect(status().isOk()));
  }

  /** 筛选项里的经办人值（STAFF:12 ……）和动作 */
  static List<String> actorValues(JsonNode opt) {
    List<String> out = new ArrayList<>();
    for (JsonNode a : opt.get("actors")) out.add(a.get("value").asString());
    return out;
  }

  static List<String> actions(JsonNode opt) {
    List<String> out = new ArrayList<>();
    for (JsonNode a : opt.get("actions")) out.add(a.asString());
    return out;
  }

  /** MockMvc 会把 URL 模板再编码一遍，这里原样拼（真浏览器发的是编码过的，Tomcat 解码一次，效果一样） */
  static String enc(String s) {
    return s;
  }

  @Test
  @DisplayName("AC-33-03：财务 F1 只看到\"资金\"类，筛别的类别也没有结果；超管 SA1 全部都有；没有 XT-08 的 403")
  void AC_33_03_数据范围() throws Exception {
    Who sa = who("sa", "超管SA1");
    Who f1 = who("fn", "财务F1");
    Who cs = who("cs", "客服C1");
    String tag = "ac3303-" + System.nanoTime();
    write(sa, "资金", tag, "调账", true);
    write(sa, "审批", tag, "通过", false);
    write(sa, "账号与权限", tag, "新建员工", true);
    JsonNode s = list(sa, "?objectType=t&objectId=" + tag);
    assertThat(s.get("total").asLong()).isEqualTo(3);
    JsonNode f = list(f1, "?objectType=t&objectId=" + tag);
    assertThat(f.get("total").asLong()).isEqualTo(1);
    assertThat(f.get("items").get(0).get("category").asString()).isEqualTo("资金");
    assertThat(list(f1, "?objectType=t&objectId=" + tag + "&category=" + enc("审批")).get("total").asLong()).isZero();
    assertThat(list(f1, "?objectType=t&objectId=" + tag + "&highRisk=true").get("stats").get("highRisk").asLong()).isEqualTo(1);
    getAudit(cs, "").andExpect(status().isForbidden());
    JsonNode opt = options(f1, "");
    assertThat(opt.get("categories").toString()).isEqualTo("[\"资金\"]");
    // 筛选项的数据范围（PR #18 测试审查 🟡3：原来去掉范围也全绿）：只在别的类别出现过的经办人、动作，财务的下拉里没有；超管有
    Who only = who("cs", "只办审批的客服O1");
    String act = "只在审批里的动作";
    write(only, "审批", tag, act, false);
    write(only, "账号与权限", tag, act, false);
    JsonNode fo = options(f1, "?span=all");
    assertThat(actorValues(fo)).doesNotContain("STAFF:" + only.id()).contains("STAFF:" + sa.id());
    assertThat(actions(fo)).doesNotContain(act).contains("调账");
    JsonNode so = options(sa, "?span=all");
    assertThat(actorValues(so)).contains("STAFF:" + only.id());
    assertThat(actions(so)).contains(act);
  }

  @Test
  @DisplayName("数据范围对任意筛选组合都成立（机器检查 M5 的动态部分）：财务用 60 组随机筛选查，结果里一条资金以外的类别都没有")
  void 数据范围随机筛选() throws Exception {
    Who sa = who("sa", "超管SA2");
    Who f1 = who("fn", "财务F2");
    String tag = "scope-" + System.nanoTime();
    for (String c : List.of("资金", "审批", "系统", "账号与权限", "证件查看")) write(sa, c, tag, "动作" + c, c.length() % 2 == 0);
    Random rnd = new Random(20261210);
    List<String> cats = List.of("", "资金", "审批", "系统", "证件查看", "不存在");
    List<String> hr = List.of("", "true", "false");
    List<String> qs = List.of("", "原因", tag, "动作");
    for (int k = 0; k < 60; k++) {
      StringBuilder q = new StringBuilder("?size=50");
      String c = cats.get(rnd.nextInt(cats.size()));
      if (!c.isEmpty()) q.append("&category=").append(enc(c));
      String h = hr.get(rnd.nextInt(hr.size()));
      if (!h.isEmpty()) q.append("&highRisk=").append(h);
      String kw = qs.get(rnd.nextInt(qs.size()));
      if (!kw.isEmpty()) q.append("&q=").append(enc(kw));
      if (rnd.nextBoolean()) q.append("&actor=STAFF:").append(sa.id());
      if (rnd.nextBoolean()) q.append("&objectType=t&objectId=").append(tag);
      if (rnd.nextBoolean()) q.append("&sort=asc");
      JsonNode r = list(f1, q.toString());
      for (JsonNode it : r.get("items")) assertThat(it.get("category").asString()).as(q.toString()).isEqualTo("资金");
      assertThat(r.get("stats").get("idViews").asLong()).as(q.toString()).isZero();
    }
    // 筛选项也守范围（🟡3）：各种时间范围下，财务的动作里都没有只在别的类别出现的
    for (String span : List.of("", "?span=all", "?span=today", "?span=7d", "?span=30d")) {
      JsonNode o = options(f1, span);
      assertThat(o.get("categories").toString()).as(span).isEqualTo("[\"资金\"]");
      assertThat(actions(o)).as(span).doesNotContain("动作审批", "动作系统", "动作账号与权限", "动作证件查看");
    }
  }

  @Test
  @DisplayName("筛选（SJ-8）：经办人、对象、动作、高危、关键字（搜经办人、对象号、动作、原因、改前改后；% 和 _ 按字面找；至少 2 个字）")
  void 筛选和关键字() throws Exception {
    Who sa = who("sa", "超管SA3");
    Who x = who("cs", "经办人X");
    String tag = "flt-" + System.nanoTime();
    write(x, "审批", tag, "领取", false);
    write(x, "审批", tag, "通过", true);
    write(sa, "系统", tag, "改参数", true);
    audit.write(new Entry(Actor.system(), "审批", "t", tag, "释放领取", null, Map.of("why", "100%_超时"), null, null, null, false));
    String base = "?objectType=t&objectId=" + tag;
    assertThat(list(sa, base).get("total").asLong()).isEqualTo(4);
    assertThat(list(sa, base + "&actor=STAFF:" + x.id()).get("total").asLong()).isEqualTo(2);
    assertThat(list(sa, base + "&actor=SYSTEM").get("total").asLong()).isEqualTo(1);
    assertThat(list(sa, base + "&action=" + enc("通过")).get("total").asLong()).isEqualTo(1);
    assertThat(list(sa, base + "&highRisk=true").get("total").asLong()).isEqualTo(2);
    assertThat(list(sa, base + "&highRisk=false").get("total").asLong()).isEqualTo(2);
    assertThat(list(sa, "?q=" + enc(tag)).get("total").asLong()).as("搜对象号").isEqualTo(4);
    assertThat(list(sa, base + "&q=" + enc("经办人X")).get("total").asLong()).as("搜经办人").isEqualTo(2);
    // URL 里的 %25 MockMvc 会再编码一遍，% _ 的用例直接调查询（接口层只是原样转交 q）
    var v = new app.crm.common.audit.AuditQuery.Viewer(true);
    java.util.function.Function<String, Long> byQ = kw -> auditQuery.list(v, new app.crm.common.audit.AuditQuery.Filter(null, null, "t", tag, null, null, null,
        null, null, kw, null), app.crm.common.web.Paging.of(10, null)).total();
    assertThat(byQ.apply("100%_")).as("搜改后内容，% _ 按字面").isEqualTo(1);
    assertThat(byQ.apply("10%超")).as("% 不是通配符").isZero();
    assertThat(byQ.apply("100__")).as("_ 不是通配符").isZero();
    assertThat(list(sa, base + "&q=" + enc("超时")).get("total").asLong()).as("搜改后内容").isEqualTo(1);
    for (String bad : List.of("&q=x", "&actor=BOSS", "&actor=STAFF:abc", "&highRisk=yes", "&size=15", "&after=0", "&sort=up")) {
      getAudit(sa, base + bad).andExpect(status().isBadRequest());
    }
    getAudit(sa, "?objectId=" + tag).andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("统计卡（SJ-8、LB-3）：记录、今天、高危操作、看证件都按筛选后的全部结果算，不是只算这一页")
  void 统计卡按全部结果() throws Exception {
    Who sa = who("sa", "超管SA4");
    String tag = "kpi-" + System.nanoTime();
    for (int k = 0; k < 12; k++) write(sa, k < 3 ? "证件查看" : "审批", tag, "动作" + k, k % 4 == 0);
    clock.set(T0.minus(java.time.Duration.ofDays(2)));
    write(sa, "审批", tag, "前天的", false);
    clock.set(T0);
    JsonNode r = list(sa, "?objectType=t&objectId=" + tag + "&size=10");
    assertThat(r.get("items").size()).isEqualTo(10);
    assertThat(r.get("stats").get("records").asLong()).isEqualTo(13);
    assertThat(r.get("stats").get("today").asLong()).isEqualTo(12);
    assertThat(r.get("stats").get("highRisk").asLong()).isEqualTo(3);
    assertThat(r.get("stats").get("idViews").asLong()).isEqualTo(3);
  }

  @Test
  @DisplayName("时间（LB-2、AC-35-02）：默认近 30 天；自定义 2025-12-01～2026-12-09 超过 12 个月 400；正好 12 个月可以；开始晚于结束 400")
  void 时间范围() throws Exception {
    Who sa = who("sa", "超管SA5");
    String tag = "time-" + System.nanoTime();
    clock.set(T0.minus(java.time.Duration.ofDays(40)));
    write(sa, "审批", tag, "四十天前", false);
    clock.set(T0);
    write(sa, "审批", tag, "今天", false);
    String base = "?objectType=t&objectId=" + tag;
    assertThat(list(sa, base).get("total").asLong()).isEqualTo(1);
    String today = list(sa, base).get("stats").get("to").asString();
    String from = java.time.LocalDate.parse(today).minusDays(45).toString();
    assertThat(list(sa, base + "&from=" + from + "&to=" + today).get("total").asLong()).isEqualTo(2);
    JsonNode e = body(getAudit(sa, "?from=2025-12-01&to=2026-12-09").andExpect(status().isBadRequest()));
    assertThat(e.get("code").asString()).isEqualTo("RANGE_TOO_LONG");
    getAudit(sa, "?from=2025-12-09&to=2026-12-09").andExpect(status().isOk());
    getAudit(sa, "?from=2026-12-09&to=2026-12-08").andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("快捷时间（LB-2，🟡3）：今天 / 近 7 天 / 近 30 天按服务器日算；\"全部\" = 最近 12 个月（受 12 个月上限）；和自定义日期一起给、或不认识的 400")
  void 快捷时间() throws Exception {
    Who sa = who("sa", "超管SA8");
    String tag = "span-" + System.nanoTime();
    for (int d : new int[] {400, 200, 20, 7, 6, 3, 0}) {
      clock.set(T0.minus(java.time.Duration.ofDays(d)));
      write(sa, "审批", tag, d + "天前", false);
    }
    clock.set(T0);
    String base = "?objectType=t&objectId=" + tag;
    assertThat(list(sa, base).get("total").asLong()).as("默认近 30 天").isEqualTo(5);
    assertThat(list(sa, base + "&span=30d").get("total").asLong()).isEqualTo(5);
    assertThat(list(sa, base + "&span=7d").get("total").asLong()).as("近 7 天含今天：6 天前在、7 天前不在").isEqualTo(3);
    assertThat(list(sa, base + "&span=today").get("total").asLong()).isEqualTo(1);
    JsonNode all = list(sa, base + "&span=all");
    assertThat(all.get("total").asLong()).as("全部 = 最近 12 个月，400 天前的不在").isEqualTo(6);
    String to = all.get("stats").get("to").asString();
    assertThat(all.get("stats").get("from").asString()).isEqualTo(java.time.LocalDate.parse(to).minusMonths(12).toString());
    for (String bad : List.of("&span=90d", "&span=7d&from=2026-12-01", "&span=all&to=2026-12-01")) {
      getAudit(sa, base + bad).andExpect(status().isBadRequest());
    }
  }

  @Test
  @DisplayName("对象显示名（🔴1）：员工写名字、审批单写 APR- 单号、角色写角色名；只看资金类的人只拿到单号、拿不到员工名和角色名；没有登记的类型、查不到的编号是 null")
  void 对象显示名() throws Exception {
    Who sa = who("sa", "超管SA9");
    Who f1 = who("fn", "财务F9");
    Who x = who("cs", "被改的员工X9");
    long apr = newApproval(sa);
    String no = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, apr);
    long role = roleId("cs");
    String tag = "name-" + System.nanoTime();
    Actor by = Actor.staff(sa.id(), sa.s().name());
    for (String c : List.of("资金", "审批")) {
      audit.write(new Entry(by, c, "staff", String.valueOf(x.id()), tag, null, null, null, null, null, false));
      audit.write(new Entry(by, c, "approval", String.valueOf(apr), tag, null, null, null, null, null, false));
      audit.write(new Entry(by, c, "role", String.valueOf(role), tag, null, null, null, null, null, false));
      audit.write(new Entry(by, c, "approval", "99999999", tag, null, null, null, null, null, false));
      audit.write(new Entry(by, c, "t", "1", tag, null, null, null, null, null, false));
    }
    Map<String, String> s = new java.util.HashMap<>();
    for (JsonNode it : list(sa, "?category=" + enc("审批") + "&action=" + tag).get("items")) {
      s.put(it.get("objectType").asString() + ":" + it.get("objectId").asString(), it.get("objectName").isNull() ? null : it.get("objectName").asString());
    }
    assertThat(s).containsEntry("staff:" + x.id(), "被改的员工X9").containsEntry("approval:" + apr, no).containsEntry("role:" + role, "客服")
        .containsEntry("approval:99999999", null).containsEntry("t:1", null);
    Map<String, String> f = new java.util.HashMap<>();
    for (JsonNode it : list(f1, "?action=" + tag).get("items")) {
      f.put(it.get("objectType").asString() + ":" + it.get("objectId").asString(), it.get("objectName").isNull() ? null : it.get("objectName").asString());
    }
    assertThat(f).hasSize(5).containsEntry("approval:" + apr, no).containsEntry("staff:" + x.id(), null).containsEntry("role:" + role, null);
  }

  @Test
  @DisplayName("资金类名字规则（Amos 2026-12-11，一条规则）：只看资金类的财务看得到资金类记录的经办人名字（每行 actorName、筛选项里的经办人），"
      + "看不到别处的员工名、角色名（对象名是 null；改前改后、附带信息里白名单以外的值换成\"已隐藏\"，金额、币种、状态照给）；关键字搜不到藏起来的名字；超管什么都看得到")
  void 资金类名字规则() throws Exception {
    Who sa = who("sa", "超管SA8");
    Who f1 = who("fn", "财务F8");
    Who x = who("cs", "被改的员工X8");
    Who by = who("fn", "经办人A8");
    long role = roleId("cs");
    String tag = "funds-" + System.nanoTime();
    Actor actor = Actor.staff(by.id(), by.s().name());
    Map<String, Object> before = new java.util.LinkedHashMap<>();
    before.put("role", "客服");
    before.put("name", "被改的员工X8");
    before.put("amount", 100);
    audit.write(new Entry(actor, "资金", "staff", String.valueOf(x.id()), tag, before, Map.of("status", "DONE", "toRole", "超管"),
        Map.of("currency", "USD", "operator", "隐藏的人Q8"), OFFICE_IP, "原因" + tag, false));
    audit.write(new Entry(actor, "资金", "role", String.valueOf(role), tag, null, null, null, OFFICE_IP, null, false));
    JsonNode items = list(f1, "?action=" + tag).get("items");
    assertThat(items).hasSize(2);
    for (JsonNode it : items) {
      assertThat(it.get("actorName").asString()).isEqualTo("经办人A8");
      assertThat(it.get("objectName").isNull()).as("对象名不给").isTrue();
    }
    JsonNode row = items.get(1).get("objectType").asString().equals("staff") ? items.get(1) : items.get(0);
    JsonNode b = JSON.readTree(row.get("before").asString());
    assertThat(b.get("role").asString()).isEqualTo(app.crm.common.audit.AuditQuery.HIDDEN);
    assertThat(b.get("name").asString()).isEqualTo(app.crm.common.audit.AuditQuery.HIDDEN);
    assertThat(b.get("amount").asInt()).isEqualTo(100);
    JsonNode a = JSON.readTree(row.get("after").asString());
    assertThat(a.get("status").asString()).isEqualTo("DONE");
    assertThat(a.get("toRole").asString()).isEqualTo(app.crm.common.audit.AuditQuery.HIDDEN);
    JsonNode e = JSON.readTree(row.get("extra").asString());
    assertThat(e.get("currency").asString()).isEqualTo("USD");
    assertThat(e.get("operator").asString()).isEqualTo(app.crm.common.audit.AuditQuery.HIDDEN);
    assertThat(row.toString()).doesNotContain("被改的员工X8").doesNotContain("隐藏的人Q8").doesNotContain("\"超管\"");
    // 筛选项：资金类记录的经办人连名字一起给
    boolean found = false;
    for (JsonNode o : options(f1, "").get("actors")) {
      if (o.get("value").asString().equals("STAFF:" + by.id())) {
        found = true;
        assertThat(o.get("name").asString()).isEqualTo("经办人A8");
      }
    }
    assertThat(found).isTrue();
    // 关键字：财务搜藏起来的名字搜不到；搜经办人名字、原因照常
    assertThat(list(f1, "?action=" + tag + "&q=" + enc("被改的员工X8")).get("items")).isEmpty();
    assertThat(list(f1, "?action=" + tag + "&q=" + enc("隐藏的人Q8")).get("items")).isEmpty();
    assertThat(list(f1, "?action=" + tag + "&q=" + enc("经办人A8")).get("items")).hasSize(2);
    assertThat(list(f1, "?action=" + tag + "&q=" + enc("原因" + tag)).get("items")).hasSize(1);
    // 超管：原样、对象名都有、关键字能搜改前改后
    JsonNode s = list(sa, "?action=" + tag + "&objectType=staff").get("items").get(0);
    assertThat(s.get("objectName").asString()).isEqualTo("被改的员工X8");
    assertThat(JSON.readTree(s.get("before").asString()).get("name").asString()).isEqualTo("被改的员工X8");
    assertThat(JSON.readTree(s.get("extra").asString()).get("operator").asString()).isEqualTo("隐藏的人Q8");
    assertThat(list(sa, "?action=" + tag + "&q=" + enc("被改的员工X8")).get("items")).hasSize(1);
    // 不是 JSON 对象的整个藏起来；null 还是 null
    assertThat(app.crm.common.audit.AuditQuery.fundsView("[\"张三\"]")).isEqualTo("\"" + app.crm.common.audit.AuditQuery.HIDDEN + "\"");
    assertThat(app.crm.common.audit.AuditQuery.fundsView(null)).isNull();
    // 反例（PR #20 审查 🟡1）：白名单字段里套的对象、数组、自由文字（含名字）都换成"已隐藏"；why 不在白名单；短值（大写枚举、单号、金额、时间、数字、布尔、null）照给
    String h = app.crm.common.audit.AuditQuery.HIDDEN;
    JsonNode v = JSON.readTree(app.crm.common.audit.AuditQuery.fundsView("{\"status\":{\"by\":\"张三\"},\"type\":[\"李四\"],\"why\":\"王五说的\","
        + "\"no\":\"赵六\",\"currency\":\"usd 钱七\",\"deadline\":\"2026-12-11T10:00:00\",\"amount\":\"100.50\",\"left\":3,\"approvalsReleased\":true,"
        + "\"suspendId\":null,\"sessionsRevoked\":\"A" + "B".repeat(40) + "\"}"));
    // why 不在白名单：就算是短的大写串（拼音名字）也藏
    assertThat(JSON.readTree(app.crm.common.audit.AuditQuery.fundsView("{\"why\":\"ZHANGSAN\",\"type\":\"ZHANGSAN\"}")).toString())
        .isEqualTo("{\"why\":\"" + h + "\",\"type\":\"ZHANGSAN\"}");
    for (String k : List.of("status", "type", "why", "no", "currency", "sessionsRevoked")) assertThat(v.get(k).asString()).as(k).isEqualTo(h);
    assertThat(v.get("deadline").asString()).isEqualTo("2026-12-11T10:00:00");
    assertThat(v.get("amount").asString()).isEqualTo("100.50");
    assertThat(v.get("left").asInt()).isEqualTo(3);
    assertThat(v.get("approvalsReleased").asBoolean()).isTrue();
    assertThat(v.get("suspendId").isNull()).isTrue();
    assertThat(v.toString()).doesNotContain("张三").doesNotContain("李四").doesNotContain("王五").doesNotContain("赵六").doesNotContain("钱七");
  }

  @Test
  @DisplayName("资金类白名单按字段限定值的形状、字段名也过滤（遗留资金 A 第 4 条，PR #20 复审 🟢2）：金额只许数字、状态只许大写枚举、编号只许整数、截止时间只许时间；"
      + "中文、带空格 / @ 的字段名并成一项\"其他字段\"，名字不出去")
  void 白名单按字段限定形状() {
    String h = app.crm.common.audit.AuditQuery.HIDDEN;
    String hk = app.crm.common.audit.AuditQuery.HIDDEN_KEYS;
    // 老规则的短值里、形状不对的：金额写成单号样、状态写成数字、编号写成字母、件数写成字符串、截止时间写成单号、单号写成带冒号的
    JsonNode v = JSON.readTree(app.crm.common.audit.AuditQuery.fundsView("{\"amount\":\"ZHANGSAN\",\"actualAmount\":\"DEP-01\",\"status\":\"100\","
        + "\"type\":1,\"suspendId\":\"LISI\",\"reconDiffId\":1.5,\"left\":\"WANGWU\",\"deadline\":\"ZHAOLIU\",\"no\":\"A:B\","
        + "\"currency\":true,\"direction\":\"2026-12-11\",\"debtAmount\":false}"));
    for (String k : List.of("amount", "actualAmount", "status", "type", "suspendId", "reconDiffId", "left", "deadline", "no", "currency", "direction", "debtAmount")) {
      assertThat(v.get(k).asString()).as(k).isEqualTo(h);
    }
    // 形状对的照给：金额数字 / 字符串、枚举、整数编号（数字或数字串）、时间两种写法、单号
    JsonNode ok = JSON.readTree(app.crm.common.audit.AuditQuery.fundsView("{\"amount\":\"-100.50\",\"actualAmount\":30,\"debtAmount\":70.5,"
        + "\"status\":\"PAYOUT_UNKNOWN\",\"source\":\"CLAWBACK\",\"suspendId\":12,\"reconDiffId\":\"34\",\"deadline\":\"2026-12-13 10:00\","
        + "\"no\":\"WD-20261213-0001\",\"sessionsRevoked\":2}"));
    assertThat(ok.get("amount").asString()).isEqualTo("-100.50");
    assertThat(ok.get("actualAmount").asInt()).isEqualTo(30);
    assertThat(ok.get("debtAmount").asDouble()).isEqualTo(70.5);
    assertThat(ok.get("status").asString()).isEqualTo("PAYOUT_UNKNOWN");
    assertThat(ok.get("source").asString()).isEqualTo("CLAWBACK");
    assertThat(ok.get("suspendId").asInt()).isEqualTo(12);
    assertThat(ok.get("reconDiffId").asString()).isEqualTo("34");
    assertThat(ok.get("deadline").asString()).as("截止时间带空格的写法（ApprovalCenter.wall）以前算不上短值、一直被藏").isEqualTo("2026-12-13 10:00");
    assertThat(ok.get("no").asString()).isEqualTo("WD-20261213-0001");
    assertThat(ok.get("sessionsRevoked").asInt()).isEqualTo(2);
    assertThat(ok.has(hk)).isFalse();
    // 字段名：代码里的英文小驼峰名留着（值藏）；中文、带空格、带 @、大写开头、太长的、冒充"其他字段"的，都并成一项
    JsonNode keys = JSON.readTree(app.crm.common.audit.AuditQuery.fundsView("{\"张三\":1,\"Li Si\":2,\"wang@x.test\":3,\"Zhaoliu\":4,"
        + "\"a" + "b".repeat(40) + "\":5,\"" + hk + "\":\"钱七\",\"customerNo\":\"C1\",\"amount\":\"1.00\"}"));
    assertThat(keys.toString()).doesNotContain("张三").doesNotContain("Li Si").doesNotContain("wang@").doesNotContain("Zhaoliu").doesNotContain("bbbb")
        .doesNotContain("钱七");
    assertThat(keys.get("customerNo").asString()).isEqualTo(h);
    assertThat(keys.get("amount").asString()).isEqualTo("1.00");
    assertThat(keys.get(hk).asString()).isEqualTo(h);
    assertThat(keys.size()).as("customerNo、amount、其他字段 三项").isEqualTo(3);
    // 没有要并的字段名时不多出"其他字段"
    assertThat(JSON.readTree(app.crm.common.audit.AuditQuery.fundsView("{\"why\":\"x\"}")).has(hk)).isFalse();
  }

  @Test
  @DisplayName("对象显示名批量查（🔴1，不按行逐条查）：一页 50 行、三种类型，每种类型只查一次")
  void 对象显示名批量查() {
    String tag = "batch-" + System.nanoTime();
    Actor by = Actor.system();
    for (int k = 0; k < 50; k++) {
      audit.write(new Entry(by, "审批", List.of("a", "b", "c").get(k % 3), String.valueOf(k), tag, null, null, null, null, null, false));
    }
    Map<String, Integer> calls = new java.util.HashMap<>();
    Map<String, Integer> ids = new java.util.HashMap<>();
    List<app.crm.common.audit.AuditObjectNames> fake = new ArrayList<>();
    for (String t : List.of("a", "b", "c")) {
      fake.add(new app.crm.common.audit.AuditObjectNames() {
        public String objectType() {
          return t;
        }

        public Map<String, String> names(java.util.Collection<String> in, boolean superAdmin) {
          calls.merge(t, 1, Integer::sum);
          ids.merge(t, in.size(), Integer::sum);
          Map<String, String> out = new java.util.HashMap<>();
          for (String i : in) out.put(i, t + "#" + i);
          return out;
        }
      });
    }
    var q = new app.crm.common.audit.AuditQuery(jdbc, clock, fake);
    var page = q.list(new app.crm.common.audit.AuditQuery.Viewer(true), new app.crm.common.audit.AuditQuery.Filter(null, null, null, null, tag, null, null,
        null, null, null, null), app.crm.common.web.Paging.of(50, null));
    assertThat(page.items()).hasSize(50).allSatisfy(m -> assertThat(m.get("objectName")).isEqualTo(m.get("objectType") + "#" + m.get("objectId")));
    assertThat(calls).containsExactlyInAnyOrderEntriesOf(Map.of("a", 1, "b", 1, "c", 1));
    assertThat(ids.values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(50);
  }

  /** 按游标翻完：每页的 id */
  List<List<Long>> pages(Who w, String base) throws Exception {
    List<List<Long>> out = new ArrayList<>();
    String after = null;
    do {
      JsonNode p = list(w, base + (after == null ? "" : "&after=" + after));
      List<Long> ids = new ArrayList<>();
      for (JsonNode n : p.get("items")) ids.add(n.get("id").asLong());
      out.add(ids);
      after = p.get("next").isNull() ? null : p.get("next").asString();
    } while (after != null && out.size() < 50);
    return out;
  }

  @Test
  @DisplayName("分页（AC-35-03、LB-4）：23 条同一时刻的审计每页 10 翻 3 页正好 23 条不重复；翻页中间又写进 5 条，后面几页照样不重复不漏；正序也对；不再返回快照号")
  void 分页() throws Exception {
    Who sa = who("sa", "超管SA6");
    String tag = "page-" + System.nanoTime();
    for (int k = 0; k < 23; k++) write(sa, "审批", tag, "第" + k + "条", false);
    String base = "?objectType=t&objectId=" + tag + "&size=10";
    JsonNode p1 = list(sa, base);
    assertThat(p1.has("asOf")).as("快照号去掉了（运维安全审查 🟢2）").isFalse();
    for (int k = 0; k < 5; k++) write(sa, "审批", tag, "后来的" + k, false);
    Set<Long> seen = new HashSet<>();
    List<Long> order = new ArrayList<>();
    String after = null;
    for (int pg = 1; pg <= 3; pg++) {
      JsonNode p = pg == 1 ? p1 : list(sa, base + "&after=" + after);
      for (JsonNode it : p.get("items")) {
        assertThat(seen.add(it.get("id").asLong())).as("第 " + pg + " 页重复").isTrue();
        order.add(it.get("id").asLong());
        assertThat(it.get("action").asString()).startsWith("第");
      }
      after = p.get("next").isNull() ? null : p.get("next").asString();
    }
    assertThat(after).isNull();
    assertThat(seen).hasSize(23);
    assertThat(order).isSortedAccordingTo(java.util.Comparator.reverseOrder());
    List<Long> asc = pages(sa, base + "&sort=asc").stream().flatMap(List::stream).toList();
    assertThat(asc).hasSize(28).isSorted();
    assertThat(list(sa, base).get("total").asLong()).isEqualTo(28);
  }

  @Test
  @DisplayName("分页遇到晚提交的审计（PR #18 测试审查 🟡2 的探针）：一条先插入不提交、另一条后插入先提交；取完第 1 页再提交，第 2 页不重复、第 1 页时已提交的不漏")
  void 晚提交的行不让翻页重复() throws Exception {
    Who sa = who("sa", "超管SA9");
    String tag = "late-" + System.nanoTime();
    for (int k = 0; k < 15; k++) write(sa, "审批", tag, "早" + k, false);
    try (java.sql.Connection late = dataSource.getConnection()) {
      late.setAutoCommit(false);
      try (java.sql.PreparedStatement ps = late.prepareStatement("INSERT INTO audit_log (actor_type, actor_id, actor_name, at_utc, category, object_type,"
          + " object_id, action, high_risk) VALUES ('STAFF', ?, '晚', ?, '审批', 't', ?, '晚提交', 0)")) {
        ps.setLong(1, sa.id());
        ps.setTimestamp(2, java.sql.Timestamp.valueOf(java.time.LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC)));
        ps.setString(3, tag);
        ps.executeUpdate();
      }
      write(sa, "审批", tag, "后插先提交", false);
      String base = "?objectType=t&objectId=" + tag + "&size=10";
      JsonNode p1 = list(sa, base);
      late.commit();
      Set<Long> all = new HashSet<>();
      for (JsonNode n : p1.get("items")) all.add(n.get("id").asLong());
      for (Long id : pages(sa, base + "&after=" + p1.get("next").asString()).stream().flatMap(List::stream).toList()) {
        assertThat(all.add(id)).as("第 2 页起又出现了第 1 页的 " + id).isTrue();
      }
      List<Long> committed = jdbc.queryForList("SELECT id FROM audit_log WHERE object_type = 't' AND object_id = ? AND action <> '晚提交'", Long.class, tag);
      assertThat(committed).hasSize(16);
      assertThat(all).as("取第 1 页时已经提交的都在").containsAll(committed);
    }
  }

  @Test
  @DisplayName("分页按 (时间, id) 走，不按 id 走（PR #18 测试审查 🟡2）：id 越大时间越早的 15 条，倒序、正序每页 10 都正好 15 条、按时间排、不重复不漏")
  void 游标按时间和id() throws Exception {
    Who sa = who("sa", "超管SA11");
    String tag = "inv-" + System.nanoTime();
    java.time.LocalDateTime now = java.time.LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
    List<Long> ids = new ArrayList<>();
    for (int k = 0; k < 15; k++) {
      jdbc.update("INSERT INTO audit_log (actor_type, actor_id, actor_name, at_utc, category, object_type, object_id, action, high_risk)"
          + " VALUES ('STAFF', ?, '倒', ?, '审批', 't', ?, '倒序', 0)", sa.id(), java.sql.Timestamp.valueOf(now.minusMinutes(k)), tag);
      ids.add(jdbc.queryForObject("SELECT MAX(id) FROM audit_log WHERE object_type = 't' AND object_id = ?", Long.class, tag));
    }
    String base = "?objectType=t&objectId=" + tag + "&size=10";
    assertThat(pages(sa, base).stream().flatMap(List::stream).toList()).isEqualTo(ids);
    assertThat(pages(sa, base + "&sort=asc").stream().flatMap(List::stream).toList()).isEqualTo(ids.reversed());
  }

  @Test
  @DisplayName("坏参数一律 400、不是 500（PR #18 测试审查 🟡5、🟢6）：每页条数不是数字或超过整数、翻页位置乱写、经办人编号 19 位、类别 / 对象类型 / 动作超过 50 个字、对象编号超过 64 个字")
  void 坏参数都是400() throws Exception {
    Who sa = who("sa", "超管SA10");
    String long51 = "字".repeat(51);
    for (String bad : List.of("?size=abc", "?size=99999999999", "?after=abc", "?after=1_99999999999999999999", "?after=1_", "?after=-5_3",
        "?actor=STAFF:9999999999999999999", "?actor=STAFF:", "?category=" + long51, "?objectType=" + long51, "?action=" + long51,
        "?objectType=t&objectId=" + "x".repeat(65), "?highRisk=TRUE", "?sort=ASC", "?span=90d", "?from=2026-02-30")) {
      JsonNode e = body(getAudit(sa, bad).andExpect(status().isBadRequest()));
      assertThat(e.get("code").asString()).as(bad).isNotEqualTo("INTERNAL");
    }
    for (String bad : List.of("?span=90d", "?from=bad", "?span=7d&from=2026-12-01")) getOptions(sa, bad).andExpect(status().isBadRequest());
    getAudit(sa, "?category=" + "字".repeat(50)).andExpect(status().isOk());
    getAudit(sa, "?actor=STAFF:999999999999999999").andExpect(status().isOk());
  }

  @Test
  @DisplayName("每人同一种审计查询同时只跑一个（运维安全审查 🟢6）：同一个人的列表在跑，第二个列表排队，等不到回 429 BUSY；筛选项、别人的列表不受影响")
  void 每人同时只跑一个() throws Exception {
    Who sa = who("sa", "超管SA11");
    Who sb = who("sa", "超管SA12");
    gate.waitFor(java.time.Duration.ofMillis(300));
    try {
      var started = new java.util.concurrent.CountDownLatch(1);
      var release = new java.util.concurrent.CountDownLatch(1);
      var held = java.util.concurrent.Executors.newSingleThreadExecutor();
      var f = held.submit(() -> gate.run(sa.id(), "audit", () -> {
        started.countDown();
        try {
          release.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return null;
      }));
      assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      JsonNode busy = body(getAudit(sa, "").andExpect(status().isTooManyRequests()));
      assertThat(busy.get("code").asString()).isEqualTo("BUSY");
      options(sa, "");
      list(sb, "");
      release.countDown();
      f.get(5, java.util.concurrent.TimeUnit.SECONDS);
      held.shutdown();
      list(sa, "");
    } finally {
      gate.waitFor(java.time.Duration.ofSeconds(app.crm.common.audit.AuditQuery.TIMEOUT_SECONDS + 1));
    }
  }

  @Test
  @DisplayName("列表每行带齐 SJ-1 的字段：时间（服务器时间到秒）、经办人类型和名字、类别、对象、动作、改前改后、原因、来源 IP、是否高危")
  void 字段齐全() throws Exception {
    Who sa = who("sa", "超管SA7");
    String tag = "row-" + System.nanoTime();
    write(sa, "审批", tag, "通过", true);
    JsonNode it = list(sa, "?objectType=t&objectId=" + tag).get("items").get(0);
    assertThat(it.get("at").asString()).matches("\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d");
    assertThat(it.get("actorType").asString()).isEqualTo("STAFF");
    assertThat(it.get("actorId").asLong()).isEqualTo(sa.id());
    assertThat(it.get("actorName").asString()).isEqualTo("超管SA7");
    assertThat(it.get("before").asString()).contains("\"v\": 1");
    assertThat(it.get("after").asString()).contains("\"v\": 2");
    assertThat(it.get("reason").asString()).isEqualTo("原因" + tag);
    assertThat(it.get("ip").asString()).isEqualTo(OFFICE_IP);
    assertThat(it.get("highRisk").asBoolean()).isTrue();
  }
}
