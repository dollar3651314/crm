package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalFinished;
import app.crm.notify.api.Notices;
import app.crm.notify.internal.NoticeRepo;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 通知中心（第 1 批 D3a；说明书 32 的 TZ-7、TZ-8、TZ-9、E-39，流程 20 的 L23，35 的列表规范）：审批结果给员工发起人发站内信、
 * 只看自己的、标已读 / 全部标已读只插入、分页和快照号、统计卡，以及真并发（闸门 + data_lock_waits）。
 */
class NoticeCenterTest extends ApprovalTestSupport {
  @Autowired
  NoticeRepo notices;
  @Autowired
  Notices center2;
  @Autowired
  ApprovalAdminService approvals;
  @Autowired
  ApplicationEventPublisher publisher;
  @Autowired
  PlatformTransactionManager txm;

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
  }

  long noticesTo(long staffId) {
    return count("SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id = ?", staffId);
  }

  JsonNode list(Who w, String query) throws Exception {
    return getOk("/api/admin/notices" + query, w);
  }

  long badge(Who w) throws Exception {
    return getOk("/api/admin/notices/badge", w).get("unread").asLong();
  }

  /** 领取 + 通过 */
  void claimAndApprove(Who k, long id) throws Exception {
    post("/api/admin/approvals/" + id + "/claim", k).andExpect(status().isOk());
    post("/api/admin/approvals/" + id + "/approve", k).andExpect(status().isOk());
  }

  /** 直接插一条站内信（列表、分页用例用） */
  long put(long to, String type, String text) {
    notices.insert(to, type, "E-39", "{\"no\":\"" + text + "\"}", "approval", "0", "t:" + System.nanoTime() + ":" + text, LocalDateTime.ofInstant(clock.instant(),
        ZoneOffset.UTC));
    return jdbc.queryForObject("SELECT MAX(id) FROM staff_notice WHERE recipient_staff_id = ?", Long.class, to);
  }

  long putJson(long to, String json) {
    notices.insert(to, "APPROVAL", "E-39", json, "approval", "0", "t:" + System.nanoTime(), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    return jdbc.queryForObject("SELECT MAX(id) FROM staff_notice WHERE recipient_staff_id = ?", Long.class, to);
  }

  @Test
  @DisplayName("E-39 通过：员工发起人收到一条审批站内信（单号、类型中英名、结果），审核人没有；角标 1；点开标已读后角标 0，再点照样成功")
  void 通过给发起人发站内信() throws Exception {
    Who i = who("cs", "发起人N1");
    Who k = who("cs", "审核人N1");
    long id = newApproval(i);
    String no = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, id);
    claimAndApprove(k, id);
    assertThat(noticesTo(i.id())).isEqualTo(1);
    assertThat(noticesTo(k.id())).isZero();
    assertThat(badge(i)).isEqualTo(1);
    JsonNode l = list(i, "");
    assertThat(l.get("total").asLong()).isEqualTo(1);
    JsonNode n = l.get("items").get(0);
    assertThat(n.get("type").asString()).isEqualTo("APPROVAL");
    assertThat(n.get("event").asString()).isEqualTo("E-39");
    assertThat(n.get("objectType").asString()).isEqualTo("approval");
    assertThat(n.get("objectId").asString()).isEqualTo(String.valueOf(id));
    assertThat(n.get("read").asBoolean()).isFalse();
    JsonNode p = tools.jackson.databind.json.JsonMapper.builder().build().readTree(n.get("params").asString());
    assertThat(p.get("no").asString()).isEqualTo(no);
    assertThat(p.get("result").asString()).isEqualTo("APPROVED");
    assertThat(p.get("typeZh").asString()).isEqualTo("测试审批");
    assertThat(p.get("typeEn").asString()).isEqualTo("Test approval");
    assertThat(p.has("reason")).isFalse();
    long nid = n.get("id").asLong();
    post("/api/admin/notices/" + nid + "/read", i).andExpect(status().isOk());
    post("/api/admin/notices/" + nid + "/read", i).andExpect(status().isOk());
    assertThat(badge(i)).isZero();
    assertThat(count("SELECT COUNT(*) FROM notice_read WHERE notice_id = ?", nid)).isEqualTo(1);
    assertThat(list(i, "").get("items").get(0).get("read").asBoolean()).isTrue();
  }

  @Test
  @DisplayName("E-39 驳回带原因；撤回不发（发起人自己撤的）；审核没结果（原流程不过、409）不发")
  void 驳回带原因_撤回和失败不发() throws Exception {
    Who i = who("cs", "发起人N2");
    Who k = who("cs", "审核人N2");
    long a = newApproval(i);
    post("/api/admin/approvals/" + a + "/claim", k).andExpect(status().isOk());
    post("/api/admin/approvals/" + a + "/reject", k, Map.of("reason", "材料不全")).andExpect(status().isOk());
    long b = newApproval(i);
    post("/api/admin/approvals/" + b + "/withdraw", i).andExpect(status().isOk());
    long c = newApproval(i, "原流程不过", true);
    post("/api/admin/approvals/" + c + "/claim", k).andExpect(status().isOk());
    long passed = audits(c, "通过");
    post("/api/admin/approvals/" + c + "/approve", k).andExpect(status().isConflict());
    assertThat(audits(c, "通过")).as("执行失败：没有记成通过").isEqualTo(passed);
    assertThat(statusOf(c)).as("执行失败：单子留在审核中").isEqualTo("CLAIMED");
    assertThat(noticesTo(i.id())).isEqualTo(1);
    String params = jdbc.queryForObject("SELECT params_json FROM staff_notice WHERE recipient_staff_id = ?", String.class, i.id());
    assertThat(params).contains("\"result\": \"REJECTED\"").contains("材料不全");
  }

  @Test
  @DisplayName("TZ-7 / AC-32-06（员工这一侧）：发起人已禁用，审批结果不发站内信")
  void 禁用的发起人不发() throws Exception {
    Who i = who("cs", "发起人N3");
    Who k = who("cs", "审核人N3");
    long id = newApproval(i);
    jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", i.id());
    claimAndApprove(k, id);
    assertThat(statusOf(id)).isEqualTo("APPROVED");
    assertThat(noticesTo(i.id())).isZero();
  }

  @Test
  @DisplayName("站内信和审批同一个事务（K6，拒绝副作用）：通过以后事务回滚，审批没结束，站内信也没有")
  void 审批回滚站内信也回滚() throws Exception {
    Who i = who("cs", "发起人N4");
    Who k = who("cs", "审核人N4");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", k).andExpect(status().isOk());
    AdminContext ctx = new AdminContext(k.id(), k.s().name(), k.s().email(), "cs", Set.of("SP-01"), OFFICE_IP, null, false);
    new TransactionTemplate(txm).executeWithoutResult(st -> {
      approvals.approve(ctx, id);
      assertThat(count("SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id = ?", i.id())).as("事务里看得到").isEqualTo(1);
      st.setRollbackOnly();
    });
    assertThat(statusOf(id)).isEqualTo("CLAIMED");
    assertThat(noticesTo(i.id())).isZero();
  }

  @Test
  @DisplayName("只在事务里收这个事件（事务外发直接报错）；类型自己发通知的、客户发起的单不发站内信")
  void 事件的边界() throws Exception {
    Who i = who("cs", "发起人N5");
    ApprovalFinished outside = new ApprovalFinished(999_001, "APR-X", "TEST", "测试审批", "Test approval", false, "APPROVED", "STAFF", i.id(), 1L, null);
    assertThatThrownBy(() -> publisher.publishEvent(outside)).hasMessageContaining("事务");
    new TransactionTemplate(txm).executeWithoutResult(st -> {
      publisher.publishEvent(new ApprovalFinished(999_002, "APR-Y", "TEST", "测试审批", "Test approval", true, "APPROVED", "STAFF", i.id(), 1L, null));
      publisher.publishEvent(new ApprovalFinished(999_003, "APR-Z", "TEST", "测试审批", "Test approval", false, "REJECTED", "CUSTOMER", i.id(), 1L, "x"));
      publisher.publishEvent(new ApprovalFinished(999_004, "APR-W", "TEST", "测试审批", "Test approval", false, "APPROVED", "STAFF", null, 1L, null));
    });
    assertThat(noticesTo(i.id())).isZero();
    // 对照：同样的事件，员工发起、类型不自己发 → 有一条
    new TransactionTemplate(txm).executeWithoutResult(st -> publisher.publishEvent(
        new ApprovalFinished(999_005, "APR-V", "TEST", "测试审批", "Test approval", false, "APPROVED", "STAFF", i.id(), 1L, null)));
    assertThat(noticesTo(i.id())).isEqualTo(1);
  }

  @Test
  @DisplayName("只看自己的：别人的站内信标已读 404、不存在的 404；列表、角标都不含别人的")
  void 只看自己的() throws Exception {
    Who a = who("cs", "员工A");
    Who b = who("cs", "员工B");
    long na = put(a.id(), "SYSTEM", "给A的");
    put(b.id(), "SYSTEM", "给B的");
    long noticeAudits = noticeAudits(na);
    post("/api/admin/notices/" + na + "/read", b).andExpect(status().isNotFound());
    post("/api/admin/notices/99999999/read", b).andExpect(status().isNotFound());
    assertThat(noticeAudits(na)).as("标已读不记审计，被拒也不记").isEqualTo(noticeAudits);
    assertThat(count("SELECT COUNT(*) FROM notice_read WHERE notice_id = ?", na)).isZero();
    JsonNode lb = list(b, "");
    assertThat(lb.get("total").asLong()).isEqualTo(1);
    assertThat(lb.get("items").get(0).get("params").asString()).contains("给B的");
    assertThat(badge(b)).isEqualTo(1);
  }

  @Test
  @DisplayName("筛选和统计卡（LB-3：按筛选后的全部结果算）：类型、已读未读、关键字（% 按字面找）；统计卡 未读 / 今天 / 全部")
  void 筛选和统计卡() throws Exception {
    Who a = who("cs", "员工F");
    long n1 = put(a.id(), "APPROVAL", "单号甲");
    put(a.id(), "APPROVAL", "单号乙");
    put(a.id(), "SYSTEM", "系统100%");
    put(a.id(), "SYSTEM", "系统1000");
    post("/api/admin/notices/" + n1 + "/read", a).andExpect(status().isOk());
    JsonNode all = list(a, "");
    assertThat(all.get("stats").get("all").asLong()).isEqualTo(4);
    assertThat(all.get("stats").get("unread").asLong()).isEqualTo(3);
    assertThat(all.get("stats").get("today").asLong()).isEqualTo(4);
    assertThat(list(a, "?type=APPROVAL").get("total").asLong()).isEqualTo(2);
    assertThat(list(a, "?type=APPROVAL&read=unread").get("total").asLong()).isEqualTo(1);
    assertThat(list(a, "?read=read").get("total").asLong()).isEqualTo(1);
    // URL 里的 %25 MockMvc 会再编码一遍，% 的用例直接调服务（接口层只是原样转交 q）
    assertThat(center2.list(a.id(), new Notices.Query(null, null, "100%", null, null, null, null), app.crm.common.web.Paging.of(10, null)).total())
        .as("% 不是通配符").isEqualTo(1);
    assertThat(center2.list(a.id(), new Notices.Query(null, null, "10_", null, null, null, null), app.crm.common.web.Paging.of(10, null)).total())
        .as("_ 不是通配符").isZero();
    assertThat(list(a, "?q=系统&size=10").get("stats").get("all").asLong()).isEqualTo(2);
    // 页面大小、类型、已读、排序、时间不合法 → 400
    // 关键字只搜单号、类型中英文名、驳回原因（🟡5）：键名、结果代码、别的参数都不算；至少 2 个字
    long r1 = putJson(a.id(), "{\"no\":\"APR-20261210-0007\",\"type\":\"TEST\",\"typeZh\":\"测试审批\",\"typeEn\":\"Test approval\",\"result\":\"REJECTED\","
        + "\"reason\":\"材料不全\",\"other\":\"别的参数\"}");
    java.util.function.Function<String, List<Long>> hits = kw -> {
      List<Long> out = new ArrayList<>();
      for (var m : center2.list(a.id(), new Notices.Query(null, null, kw, null, null, null, null), app.crm.common.web.Paging.of(50, null)).items()) {
        out.add(((Number) m.get("id")).longValue());
      }
      return out;
    };
    assertThat(hits.apply("0007")).as("搜单号").containsExactly(r1);
    assertThat(hits.apply("测试审批")).as("搜类型中文名").containsExactly(r1);
    assertThat(hits.apply("test APPROVAL")).as("搜类型英文名，不分大小写").containsExactly(r1);
    assertThat(hits.apply("不全")).as("搜驳回原因").containsExactly(r1);
    assertThat(hits.apply("REJECTED")).as("结果代码不算").isEmpty();
    assertThat(hits.apply("typeZh")).as("键名不算").isEmpty();
    assertThat(hits.apply("别的参数")).as("别的参数不算").isEmpty();
    assertThat(hits.apply("TEST\"")).as("JSON 原文里的引号不算").isEmpty();
    for (String bad : List.of("?size=15", "?size=abc", "?size=99999999999", "?after=abc", "?after=1_99999999999999999999", "?after=-1_2", "?type=XX", "?read=maybe", "?sort=up", "?from=2025-01-01&to=2026-12-31", "?from=bad", "?q=甲",
        "?span=90d", "?span=7d&from=2026-12-01")) {
      mvc.perform(get("/api/admin/notices" + bad).with(r -> {
        r.setRemoteAddr(OFFICE_IP);
        return r;
      }).cookie(a.c())).andExpect(status().isBadRequest());
    }
  }

  @Test
  @DisplayName("默认\"全部\"（LB-2 例外，🟡6）：和角标同一口径都不限时间；快捷 今天 / 近 7 天 / 近 30 天 / 全部 按服务器日算；自定义照常最长 12 个月")
  void 默认全部和快捷时间() throws Exception {
    Who a = who("cs", "员工T");
    clock.set(T0.minus(java.time.Duration.ofDays(400)));
    put(a.id(), "SYSTEM", "四百天前");
    clock.set(T0.minus(java.time.Duration.ofDays(20)));
    put(a.id(), "SYSTEM", "二十天前");
    clock.set(T0.minus(java.time.Duration.ofDays(3)));
    put(a.id(), "SYSTEM", "三天前");
    clock.set(T0);
    put(a.id(), "SYSTEM", "今天");
    JsonNode all = list(a, "");
    assertThat(all.get("total").asLong()).isEqualTo(4);
    assertThat(all.get("stats").get("unread").asLong()).as("和角标一样").isEqualTo(badge(a)).isEqualTo(4);
    assertThat(all.get("stats").get("from").isNull()).as("不限时间时没有开始日").isTrue();
    assertThat(list(a, "?span=all").get("total").asLong()).isEqualTo(4);
    assertThat(list(a, "?span=30d").get("total").asLong()).isEqualTo(3);
    assertThat(list(a, "?span=7d").get("total").asLong()).isEqualTo(2);
    assertThat(list(a, "?span=today").get("total").asLong()).isEqualTo(1);
    String today = list(a, "?span=today").get("stats").get("to").asString();
    assertThat(list(a, "?from=" + today).get("total").asLong()).as("自定义").isEqualTo(1);
  }

  /** 按游标翻完：返回每页的 id */
  List<List<Long>> pages(Who a, String base) throws Exception {
    List<List<Long>> out = new ArrayList<>();
    String after = null;
    do {
      JsonNode p = list(a, base + (after == null ? "" : "&after=" + after));
      List<Long> ids = new ArrayList<>();
      for (JsonNode n : p.get("items")) ids.add(n.get("id").asLong());
      out.add(ids);
      after = p.get("next").isNull() ? null : p.get("next").asString();
    } while (after != null && out.size() < 50);
    return out;
  }

  @Test
  @DisplayName("分页（LB-4、LB-5、AC-35-03）：23 条同一时刻的站内信每页 10 翻 3 页，正好 23 条不重复、同一时刻按 id 倒序；翻页中间又来了 5 条，后面几页不重复不漏；最后一页 next 是 null")
  void 分页() throws Exception {
    Who a = who("cs", "员工P");
    List<Long> ids = new ArrayList<>();
    for (int k = 0; k < 23; k++) ids.add(put(a.id(), "SYSTEM", "第" + k + "条"));
    JsonNode p1 = list(a, "?size=10");
    assertThat(p1.get("total").asLong()).isEqualTo(23);
    assertThat(p1.has("asOf")).as("不再有快照号（全表最大 id 会泄露总量，运维安全审查 🟢2）").isFalse();
    for (int k = 0; k < 5; k++) put(a.id(), "SYSTEM", "后来的" + k);
    Set<Long> seen = new HashSet<>();
    List<Long> order = new ArrayList<>();
    String after = null;
    for (int pg = 1; pg <= 3; pg++) {
      JsonNode p = pg == 1 ? p1 : list(a, "?size=10&after=" + after);
      for (JsonNode n : p.get("items")) {
        assertThat(seen.add(n.get("id").asLong())).as("第 " + pg + " 页重复了").isTrue();
        order.add(n.get("id").asLong());
      }
      after = p.get("next").isNull() ? null : p.get("next").asString();
      if (pg < 3) assertThat(after).as("第 " + pg + " 页后面还有").isNotNull();
    }
    assertThat(after).as("最后一页").isNull();
    assertThat(seen).containsExactlyInAnyOrderElementsOf(ids);
    assertThat(order).as("同一时刻按 id 倒序").isSortedAccordingTo(java.util.Comparator.reverseOrder());
    assertThat(list(a, "?size=10").get("total").asLong()).as("回到第 1 页就是最新的").isEqualTo(28);
    List<Long> asc = pages(a, "?size=10&sort=asc").stream().flatMap(List::stream).toList();
    assertThat(asc).hasSize(28).isSorted();
  }

  @Test
  @DisplayName("分页遇到晚提交的行（PR #18 测试审查 🟡2，审查人的探针）：一条站内信先插入、迟迟不提交（拿到小 id），另一条后插入先提交；取完第 1 页再提交前一条，第 2 页不重复，第 1 页取的时候已经提交的一条不漏")
  void 晚提交的行不让翻页重复() throws Exception {
    Who a = who("cs", "员工L");
    List<Long> before = new ArrayList<>();
    for (int k = 0; k < 15; k++) before.add(put(a.id(), "SYSTEM", "早" + k));
    try (Connection late = dataSource.getConnection()) {
      late.setAutoCommit(false);
      try (PreparedStatement ps = late.prepareStatement("INSERT INTO staff_notice (recipient_staff_id, type, event_code, params_json, object_type, object_id,"
          + " source_key, created_at) VALUES (?, 'SYSTEM', 'E-39', '{\"no\":\"晚\"}', 'approval', '0', ?, ?)", java.sql.Statement.RETURN_GENERATED_KEYS)) {
        ps.setLong(1, a.id());
        ps.setString(2, "late:" + System.nanoTime());
        ps.setTimestamp(3, java.sql.Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)));
        ps.executeUpdate();
      }
      long y = put(a.id(), "SYSTEM", "后插先提交");
      JsonNode p1 = list(a, "?size=10");
      late.commit();
      List<Long> first = new ArrayList<>();
      for (JsonNode n : p1.get("items")) first.add(n.get("id").asLong());
      List<Long> rest = pages(a, "?size=10&after=" + p1.get("next").asString()).stream().flatMap(List::stream).toList();
      Set<Long> all = new HashSet<>(first);
      for (Long id : rest) assertThat(all.add(id)).as("第 2 页起又出现了第 1 页的 " + id).isTrue();
      List<Long> committedAtPage1 = new ArrayList<>(before);
      committedAtPage1.add(y);
      assertThat(all).as("取第 1 页时已经提交的都在，且只出现一次").containsAll(committedAtPage1);
    }
  }

  @Test
  @DisplayName("分页按 (时间, id) 走，不按 id 走（PR #18 测试审查 🟡2）：id 越大时间越早的 15 条（例如两个事务先拿时间后插入），倒序、正序每页 10 都正好 15 条、按时间排、不重复不漏")
  void 游标按时间和id() throws Exception {
    Who a = who("cs", "员工T");
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    List<Long> ids = new ArrayList<>();
    for (int k = 0; k < 15; k++) {
      notices.insert(a.id(), "SYSTEM", "E-39", "{\"no\":\"倒" + k + "\"}", "approval", "0", "inv:" + a.id() + ":" + k, now.minusMinutes(k));
      ids.add(jdbc.queryForObject("SELECT id FROM staff_notice WHERE source_key = ?", Long.class, "inv:" + a.id() + ":" + k));
    }
    // 倒序 = 时间最近的在前 = id 最小的在前
    assertThat(pages(a, "?size=10").stream().flatMap(List::stream).toList()).isEqualTo(ids);
    assertThat(pages(a, "?size=10&sort=asc").stream().flatMap(List::stream).toList()).isEqualTo(ids.reversed());
  }

  @Test
  @DisplayName("同一个事件同一人只一条（source_key，PR #18 测试审查 🟡1）：站内信已经有了（重放、补发）再通过，不是 500——审批照常通过、步骤和审计照常写，站内信还是那一条")
  void 站内信已经发过不报错() throws Exception {
    Who i = who("cs", "发起人N6");
    Who k = who("cs", "审核人N6");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", k).andExpect(status().isOk());
    String key = "E-39:approval:" + id + ":to:" + i.id();
    assertThat(notices.insert(i.id(), "APPROVAL", "E-39", "{\"no\":\"先到的\"}", "approval", String.valueOf(id), key,
        LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))).isTrue();
    post("/api/admin/approvals/" + id + "/approve", k).andExpect(status().isOk());
    assertThat(statusOf(id)).isEqualTo("APPROVED");
    assertThat(count("SELECT COUNT(*) FROM approval_step WHERE approval_id = ?", id)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = '通过'", String.valueOf(id))).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM staff_notice WHERE source_key = ?", key)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT params_json FROM staff_notice WHERE source_key = ?", String.class, key)).contains("先到的");
    assertThat(notices.insert(i.id(), "APPROVAL", "E-39", "{}", "approval", String.valueOf(id), key, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)))
        .as("重复的返回 false").isFalse();
  }

  @Test
  @DisplayName("全部标已读：只插入已读记录，返回标了几条；站内信、已读记录改删都被拒（TZ-8 只增不删）")
  void 全部标已读() throws Exception {
    Who a = who("cs", "员工R");
    for (int k = 0; k < 3; k++) put(a.id(), "SYSTEM", "R" + k);
    assertThat(body(post("/api/admin/notices/read-all", a).andExpect(status().isOk())).get("marked").asInt()).isEqualTo(3);
    assertThat(body(post("/api/admin/notices/read-all", a).andExpect(status().isOk())).get("marked").asInt()).isZero();
    assertThat(badge(a)).isZero();
    for (String sql : List.of("UPDATE staff_notice SET type = 'X' WHERE recipient_staff_id = " + a.id(), "DELETE FROM staff_notice WHERE recipient_staff_id = "
        + a.id(), "DELETE FROM notice_read WHERE staff_id = " + a.id(), "UPDATE notice_read SET read_at = NULL WHERE staff_id = " + a.id())) {
      assertThatThrownBy(() -> jdbc.execute(sql)).as(sql).hasStackTraceContaining("denied");
    }
  }

  @Test
  @DisplayName("K3 全部标已读时另一事务正在写一条新站内信（闸门卡住没提交）：全部标已读不等锁、马上做完；新站内信提交后仍是未读，角标 1")
  void 全部标已读不吞掉同时到的新通知() throws Exception {
    Who a = who("cs", "员工K3");
    put(a.id(), "SYSTEM", "旧的");
    try (Connection gate = dataSource.getConnection()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("INSERT INTO staff_notice (recipient_staff_id, type, event_code, params_json, source_key, created_at)"
          + " VALUES (?, 'SYSTEM', 'E-39', '{\"no\":\"新的\"}', ?, ?)")) {
        ps.setLong(1, a.id());
        ps.setString(2, "k3:" + System.nanoTime());
        ps.setObject(3, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        ps.execute();
      }
      Future<?> f = pool.submit(() -> center2.readAll(a.id()));
      Object marked = f.get(10, TimeUnit.SECONDS);
      assertThat(marked).isEqualTo(1);
      assertThat(lockWaits()).isZero();
      gate.commit();
    }
    assertThat(badge(a)).isEqualTo(1);
    assertThat(list(a, "?read=unread").get("items").get(0).get("params").asString()).contains("新的");
  }

  @Test
  @DisplayName("K4 同一员工同时点同一条站内信两次（闸门占住已读记录的主键）：两次都 200，已读记录只有一行")
  void 同时标同一条() throws Exception {
    Who a = who("cs", "员工K4");
    long n = put(a.id(), "SYSTEM", "点两次");
    List<Res> r = race(c -> {
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO notice_read (staff_id, notice_id, read_at) VALUES (?, ?, UTC_TIMESTAMP(3))")) {
        ps.setLong(1, a.id());
        ps.setLong(2, n);
        ps.execute();
      }
    }, () -> post("/api/admin/notices/" + n + "/read", a).andReturn(), () -> post("/api/admin/notices/" + n + "/read", a).andReturn());
    assertThat(r).containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    assertThat(count("SELECT COUNT(*) FROM notice_read WHERE notice_id = ?", n)).isEqualTo(1);
  }

  @Test
  @DisplayName("K5 领取人同时点两次\"通过\"（闸门锁审批单）：一个成功、一个被拒，发起人只收到一条站内信")
  void 同时通过两次只有一条站内信() throws Exception {
    Who i = who("cs", "发起人K5");
    Who k = who("cs", "审核人K5");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", k).andExpect(status().isOk());
    List<Res> r = race(ApprovalConcurrencyTest.GATE_APPROVAL, id, () -> post("/api/admin/approvals/" + id + "/approve", k).andReturn(),
        () -> post("/api/admin/approvals/" + id + "/approve", k).andReturn());
    assertThat(r.stream().filter(x -> x.status() == 200)).hasSize(1);
    assertThat(statusOf(id)).isEqualTo("APPROVED");
    assertThat(noticesTo(i.id())).isEqualTo(1);
  }

  /** 这条站内信相关的审计条数（标已读不记审计：被拒前后都应该一样） */
  private long noticeAudits(long noticeId) {
    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'notice' AND object_id = ?", String.valueOf(noticeId));
  }

}
