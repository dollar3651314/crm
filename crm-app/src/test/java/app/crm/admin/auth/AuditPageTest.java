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
    JsonNode opt = body(mvc.perform(get("/api/admin/audit/options").with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(f1.c())).andExpect(status().isOk()));
    assertThat(opt.get("categories").toString()).isEqualTo("[\"资金\"]");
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
        null, null, kw, null), app.crm.common.web.Paging.of(1, 10, null)).total();
    assertThat(byQ.apply("100%_")).as("搜改后内容，% _ 按字面").isEqualTo(1);
    assertThat(byQ.apply("10%超")).as("% 不是通配符").isZero();
    assertThat(byQ.apply("100__")).as("_ 不是通配符").isZero();
    assertThat(list(sa, base + "&q=" + enc("超时")).get("total").asLong()).as("搜改后内容").isEqualTo(1);
    for (String bad : List.of("&q=x", "&actor=BOSS", "&actor=STAFF:abc", "&highRisk=yes", "&size=15", "&page=0", "&sort=up")) {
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
        null, null, null, null), app.crm.common.web.Paging.of(1, 50, null));
    assertThat(page.items()).hasSize(50).allSatisfy(m -> assertThat(m.get("objectName")).isEqualTo(m.get("objectType") + "#" + m.get("objectId")));
    assertThat(calls).containsExactlyInAnyOrderEntriesOf(Map.of("a", 1, "b", 1, "c", 1));
    assertThat(ids.values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(50);
  }

  @Test
  @DisplayName("分页（AC-35-03、LB-4）：23 条同一时刻的审计每页 10 翻 3 页正好 23 条不重复；翻页中间又写进 5 条，带快照号照样不重复不漏")
  void 分页和快照号() throws Exception {
    Who sa = who("sa", "超管SA6");
    String tag = "page-" + System.nanoTime();
    for (int k = 0; k < 23; k++) write(sa, "审批", tag, "第" + k + "条", false);
    String base = "?objectType=t&objectId=" + tag + "&size=10";
    JsonNode p1 = list(sa, base + "&page=1");
    long asOf = p1.get("asOf").asLong();
    for (int k = 0; k < 5; k++) write(sa, "审批", tag, "后来的" + k, false);
    Set<Long> seen = new HashSet<>();
    List<Long> order = new ArrayList<>();
    for (int pg = 1; pg <= 3; pg++) {
      for (JsonNode it : list(sa, base + "&page=" + pg + "&asOf=" + asOf).get("items")) {
        assertThat(seen.add(it.get("id").asLong())).as("第 " + pg + " 页重复").isTrue();
        order.add(it.get("id").asLong());
        assertThat(it.get("action").asString()).startsWith("第");
      }
    }
    assertThat(seen).hasSize(23);
    assertThat(order).isSortedAccordingTo(java.util.Comparator.reverseOrder());
    List<Long> asc = new ArrayList<>();
    for (JsonNode it : list(sa, base + "&page=1&sort=asc&asOf=" + asOf).get("items")) asc.add(it.get("id").asLong());
    assertThat(asc).isSorted();
    assertThat(list(sa, base).get("total").asLong()).isEqualTo(28);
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
