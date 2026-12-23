package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.approval.api.ApprovalFinished;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import tools.jackson.databind.JsonNode;

/**
 * 审批中心（说明书 16，第 1 批 D2）：用测试审批类型 TEST 驱动——领取、30 分钟释放、截止时间、通过 / 驳回、撤回、挂起、本人校验、
 * 原流程不过留在审核中，员工被禁用 / 改角色 / 角色改了权限点时释放手上的单。每个被拒的请求都核对副作用（状态、领取人、审批步骤、审计条数）。
 * 时刻：T0 = 2026-12-09 08:00:00 UTC = 服务器时间 12-09 10:00:00（12 月 GMT+2），正好是 AC-16-53 的"12-09 10:00:00 生成"。
 */
@RecordApplicationEvents
class ApprovalCenterTest extends ApprovalTestSupport {
  @Autowired
  ApplicationEvents events;

  List<ApprovalFinished> finished(long id) {
    return events.stream(ApprovalFinished.class).filter(e -> e.approvalId() == id).toList();
  }

  @Test
  @DisplayName("主路径：客服 I 新建测试单 → 待领取（截止 = 生成 + 24 小时）→ 客服 K1 领取 → 通过：已通过、一条审批步骤、审计 新建 / 领取 / 通过，发出结果事件（D3 接通知）")
  void 主路径() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "审批人K1");
    long id = newApproval(i, "测试：主路径", false);
    var row = jdbc.queryForMap("SELECT approval_no, status, initiator_type, initiator_id, deadline_at_utc, created_at FROM approval WHERE id = ?", id);
    assertThat((String) row.get("approval_no")).matches("APR-261209-\\d{6,}");
    assertThat(row.get("status")).isEqualTo("PENDING");
    assertThat(row.get("initiator_type")).isEqualTo("STAFF");
    assertThat(((Number) row.get("initiator_id")).longValue()).isEqualTo(i.id());
    assertThat(Duration.between(((java.time.LocalDateTime) row.get("created_at")), (java.time.LocalDateTime) row.get("deadline_at_utc"))).isEqualTo(Duration.ofHours(24));

    post("/api/admin/approvals/" + id + "/claim", k1).andExpect(status().isOk()).andExpect(jsonPath("$.claimed").value(true));
    assertThat(statusOf(id)).isEqualTo("CLAIMED");
    assertThat(claimedBy(id)).isEqualTo(k1.id());
    JsonNode d = getOk("/api/admin/approvals/" + id, k1);
    assertThat(d.get("claimedByMe").asBoolean()).isTrue();
    assertThat(d.get("claimUntil").asString()).isEqualTo("2026-12-09 10:30:00");

    post("/api/admin/approvals/" + id + "/approve", k1).andExpect(status().isOk());
    assertThat(statusOf(id)).isEqualTo("APPROVED");
    assertThat(steps(id)).isOne();
    assertThat(jdbc.queryForList("SELECT action FROM audit_log WHERE object_type = 'approval' AND object_id = ? ORDER BY id", String.class, String.valueOf(id)))
        .containsExactly("新建", "领取", "通过");
    assertThat(jdbc.queryForObject("SELECT category FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = '通过'", String.class,
        String.valueOf(id))).isEqualTo("审批");
    assertThat(finished(id)).singleElement().satisfies(e -> {
      assertThat(e.result()).isEqualTo("APPROVED");
      assertThat(e.reviewerId()).isEqualTo(k1.id());
      assertThat(e.initiatorId()).isEqualTo(i.id());
    });
    // 已结束的单：再领、再审都拒，什么都不变
    long a = audits(id);
    post("/api/admin/approvals/" + id + "/claim", k1).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("FINISHED"));
    post("/api/admin/approvals/" + id + "/reject", k1, Map.of("reason", "再驳回")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("FINISHED"));
    assertThat(statusOf(id)).isEqualTo("APPROVED");
    assertThat(steps(id)).isOne();
    assertThat(audits(id)).isEqualTo(a);
  }

  @Test
  @DisplayName("AC-16-53 截止时间（12-09 10:00:00 生成，截止 12-10 10:00:00）：06:00:00 正好剩 4 小时不标；06:00:01 标橙；10:00:00 正好到截止标橙、不算超时；10:00:01 标红、已超时")
  void AC_16_53_截止时间标橙标红() throws Exception {
    Who i = who("cs", "发起人I");
    long id = newApproval(i);
    Who k1 = who("op", "审批人K1");
    // 边界逐个时刻（C106）：服务器时间 = UTC + 2
    Object[][] cases = {
        {"2026-12-10T04:00:00Z", "NORMAL", 4 * 3600L, "2026-12-10 06:00:00"},
        {"2026-12-10T04:00:01Z", "ORANGE", 4 * 3600L - 1, "2026-12-10 06:00:01"},
        {"2026-12-10T08:00:00Z", "ORANGE", 0L, "2026-12-10 10:00:00"},
        {"2026-12-10T08:00:01Z", "RED", -1L, "2026-12-10 10:00:01"},
    };
    for (int n = 0; n < cases.length; n++) {
      Object[] c = cases[n];
      clock.set(Instant.parse((String) c[0]));
      // 拨过 30 分钟会话空闲失效，重新登录；同一个 30 秒里不重登（2FA 码一个时间步只能用一次）
      if (n % 2 == 0) k1 = relogin(k1);
      JsonNode list = getOk("/api/admin/approvals?tab=all", k1);
      // 这份列表按哪一刻算的（服务器时间），页面表头写"截至 HH:MM"（PR #17 测试审查 🟢4）
      assertThat(list.get("now").asString()).as("%s 时列表的 now", c[0]).isEqualTo(c[3]);
      JsonNode row = rowIn(list, id);
      assertThat(row).as("列表里有这张单（%s）", c[0]).isNotNull();
      assertThat(row.get("due").get("state").asString()).as("%s 时的颜色", c[0]).isEqualTo(c[1]);
      assertThat(row.get("due").get("seconds").asLong()).as("%s 时剩余秒数", c[0]).isEqualTo((Long) c[2]);
      assertThat(row.get("due").get("deadline").asString()).isEqualTo("2026-12-10 10:00:00");
    }
    // 已结束的单不再有截止
    // 和上一次登录在同一个 30 秒里，会话还有效，不重登（2FA 码一个时间步只能用一次）
    clock.set(Instant.parse("2026-12-10T08:00:02Z"));
    post("/api/admin/approvals/" + id + "/claim", k1).andExpect(status().isOk());
    post("/api/admin/approvals/" + id + "/approve", k1).andExpect(status().isOk());
    assertThat(rowIn(getOk("/api/admin/approvals?tab=all", k1), id).get("due").isNull()).isTrue();
  }

  @Test
  @DisplayName("AC-16-54 领取后 30 分钟没提交：正好 30:00.000 再点通过 → 409\"已被释放，请重新领取\"，单子回到待领取（不依赖定时任务），没有审批步骤，记一条系统释放审计；29:59.999 时还能通过")
  void AC_16_54_领取30分钟后被释放() throws Exception {
    Who i = who("cs", "发起人I");
    Who f1 = who("fn", "财务F1");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", f1).andExpect(status().isOk());
    long auditsBefore = audits(id);
    clock.set(T0.plus(Duration.ofMinutes(30)));
    f1 = relogin(f1);
    post("/api/admin/approvals/" + id + "/approve", f1).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CLAIM_EXPIRED"))
        .andExpect(jsonPath("$.message").value("已被释放，请重新领取"));
    assertThat(statusOf(id)).isEqualTo("PENDING");
    assertThat(claimedBy(id)).isNull();
    assertThat(steps(id)).isZero();
    assertThat(audits(id)).isEqualTo(auditsBefore + 1);
    assertThat(audits(id, "通过")).isZero();
    assertThat(lastReleaseWhy(id)).isEqualTo("TIMEOUT");
    assertThat(jdbc.queryForObject("SELECT actor_type FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = '释放'", String.class,
        String.valueOf(id))).isEqualTo("SYSTEM");
    assertThat(finished(id)).isEmpty();
    // 详情里显示待领取、能重新领取
    JsonNode d = getOk("/api/admin/approvals/" + id, f1);
    assertThat(d.get("status").asString()).isEqualTo("PENDING");
    assertThat(d.get("canAct").asBoolean()).isTrue();

    // 重新领取，29:59.999 时提交照常通过
    post("/api/admin/approvals/" + id + "/claim", f1).andExpect(status().isOk());
    clock.set(T0.plus(Duration.ofMinutes(60)).minusMillis(1));
    f1 = relogin(f1);
    post("/api/admin/approvals/" + id + "/approve", f1).andExpect(status().isOk());
    assertThat(statusOf(id)).isEqualTo("APPROVED");
  }

  @Test
  @DisplayName("AC-16-54 定时释放：29:59.999 时不放，正好 30:00.000 放回待领取（系统、TIMEOUT）；之后原领取人点通过 → 409 已被释放，不重复记释放")
  void AC_16_54_定时任务释放() throws Exception {
    Who i = who("cs", "发起人I");
    Who f1 = who("fn", "财务F1");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", f1).andExpect(status().isOk());
    clock.set(T0.plus(Duration.ofMinutes(30)).minusMillis(1));
    center.releaseExpired();
    assertThat(statusOf(id)).isEqualTo("CLAIMED");
    clock.set(T0.plus(Duration.ofMinutes(30)));
    center.releaseExpired();
    assertThat(statusOf(id)).isEqualTo("PENDING");
    assertThat(lastReleaseWhy(id)).isEqualTo("TIMEOUT");
    long releases = audits(id, "释放");
    assertThat(releases).isOne();
    f1 = relogin(f1);
    post("/api/admin/approvals/" + id + "/approve", f1).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CLAIM_EXPIRED"));
    assertThat(audits(id, "释放")).isEqualTo(releases);
    assertThat(statusOf(id)).isEqualTo("PENDING");
    assertThat(steps(id)).isZero();
  }

  @Test
  @DisplayName("AC-16-56 驳回原因留空、只有空格、只有看不见的字（全角空格 + 变体选择符）都不让提交：400，单子还在审核中、领取人不变、没有审批步骤、审计不变；写了原因才驳回，原因存进单子和步骤")
  void AC_16_56_驳回原因必填() throws Exception {
    Who i = who("cs", "发起人I");
    Who f1 = who("fn", "财务F1");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", f1).andExpect(status().isOk());
    long a = audits(id);
    for (String bad : new String[] {"", "   ", "　️", "\n\n"}) {
      post("/api/admin/approvals/" + id + "/reject", f1, Map.of("reason", bad)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("REASON_REQUIRED"));
      assertThat(statusOf(id)).isEqualTo("CLAIMED");
      assertThat(claimedBy(id)).isEqualTo(f1.id());
      assertThat(steps(id)).isZero();
      assertThat(audits(id)).isEqualTo(a);
    }
    post("/api/admin/approvals/" + id + "/reject", f1, Map.of()).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("REASON_REQUIRED"));
    assertThat(statusOf(id)).isEqualTo("CLAIMED");
    assertThat(audits(id)).isEqualTo(a);

    post("/api/admin/approvals/" + id + "/reject", f1, Map.of("reason", "  证件照片模糊\n请重新上传  ")).andExpect(status().isOk());
    assertThat(statusOf(id)).isEqualTo("REJECTED");
    assertThat(jdbc.queryForObject("SELECT result_reason FROM approval WHERE id = ?", String.class, id)).isEqualTo("证件照片模糊\n请重新上传");
    assertThat(jdbc.queryForObject("SELECT reason FROM approval_step WHERE approval_id = ?", String.class, id)).isEqualTo("证件照片模糊\n请重新上传");
    assertThat(jdbc.queryForObject("SELECT reason FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = '驳回'", String.class,
        String.valueOf(id))).isEqualTo("证件照片模糊\n请重新上传");
    assertThat(finished(id)).singleElement().satisfies(e -> assertThat(e.reason()).isEqualTo("证件照片模糊\n请重新上传"));
  }

  @Test
  @DisplayName("写进审计的字段喂坏值：驳回原因、测试单\"审什么\"、挂起原因带控制字符 / 方向控制符 / 零宽字符 / 叠字 → 400 BAD_CHAR；超长 → TOO_LONG；都不落库、审计不变。HTML、引号、SQL 片段原样存（不转义、不拼 SQL）")
  void 坏值() throws Exception {
    Who i = who("cs", "发起人I");
    Who f1 = who("fn", "财务F1");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", f1).andExpect(status().isOk());
    long a = audits(id);
    String[] badChars = {"原因‮反过来", "原因\u0007响铃", "原因\u001B[31m红", "原因​零宽", "原因 分段", "á̂̃̄叠字"};
    for (String bad : badChars) {
      post("/api/admin/approvals/" + id + "/reject", f1, Map.of("reason", bad)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("REASON_BAD_CHAR"));
    }
    post("/api/admin/approvals/" + id + "/reject", f1, Map.of("reason", "字".repeat(501))).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("REASON_TOO_LONG"));
    assertThat(statusOf(id)).isEqualTo("CLAIMED");
    assertThat(steps(id)).isZero();
    assertThat(audits(id)).isEqualTo(a);
    // 500 个字（😀 按 1 个字算）刚好可以
    String ok500 = "😀".repeat(500);
    long approvalsBefore = count("SELECT COUNT(*) FROM approval WHERE initiator_type = 'STAFF' AND initiator_id = ?", i.id());
    for (String bad : new String[] {"审‮什么", "审\u0000什么", "审什么\n第二行", "", "　"}) {
      post("/api/admin/approvals/test", i, Map.of("summary", bad)).andExpect(status().isBadRequest());
    }
    post("/api/admin/approvals/test", i, Map.of("summary", "字".repeat(201))).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SUMMARY_TOO_LONG"));
    assertThat(count("SELECT COUNT(*) FROM approval WHERE initiator_type = 'STAFF' AND initiator_id = ?", i.id())).isEqualTo(approvalsBefore);
    for (String bad : new String[] {"风控‮", "", "字".repeat(201)}) {
      post("/api/admin/approvals/" + id + "/test-suspend", i, Map.of("reason", bad)).andExpect(status().isBadRequest());
    }
    assertThat(count("SELECT COUNT(*) FROM approval_suspend WHERE approval_id = ?", id)).isZero();
    assertThat(statusOf(id)).isEqualTo("CLAIMED");
    assertThat(audits(id)).isEqualTo(a);

    String html = "<script>alert('x')</script> \"; DROP TABLE approval; --";
    long id2 = newApproval(i, html, false);
    assertThat(jdbc.queryForObject("SELECT summary FROM approval WHERE id = ?", String.class, id2)).isEqualTo(html);
    assertThat(jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(after_json, '$.summary')) FROM audit_log WHERE object_type = 'approval' AND object_id = ?"
        + " AND action = '新建'", String.class, String.valueOf(id2))).isEqualTo(html);
    post("/api/admin/approvals/" + id + "/reject", f1, Map.of("reason", ok500)).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT reason FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = '驳回'", String.class,
        String.valueOf(id))).isEqualTo(ok500);
  }

  @Test
  @DisplayName("AC-16-02 F1 领取后 F2 打开：只读\"F1 审核中\"；F2 领取、通过、驳回、放弃领取都被拒，单子还是 F1 的，审计不变")
  void AC_16_02_别人领了只读() throws Exception {
    Who i = who("cs", "发起人I");
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", f1).andExpect(status().isOk());
    long a = audits(id);
    JsonNode d = getOk("/api/admin/approvals/" + id, f2);
    assertThat(d.get("canAct").asBoolean()).isFalse();
    assertThat(d.get("why").asString()).isEqualTo("CLAIMED_BY_OTHER");
    assertThat(d.get("claimedByName").asString()).isEqualTo("财务F1");
    post("/api/admin/approvals/" + id + "/claim", f2).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ALREADY_CLAIMED"))
        .andExpect(jsonPath("$.by").value("财务F1"));
    post("/api/admin/approvals/" + id + "/approve", f2).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ALREADY_CLAIMED"));
    post("/api/admin/approvals/" + id + "/reject", f2, Map.of("reason", "抢着驳回")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ALREADY_CLAIMED"));
    post("/api/admin/approvals/" + id + "/release", f2).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NOT_CLAIMED"));
    assertThat(claimedBy(id)).isEqualTo(f1.id());
    assertThat(statusOf(id)).isEqualTo("CLAIMED");
    assertThat(steps(id)).isZero();
    assertThat(audits(id)).isEqualTo(a);
    // F1 再点领取：已经是自己的，不重复记
    post("/api/admin/approvals/" + id + "/claim", f1).andExpect(status().isOk()).andExpect(jsonPath("$.claimed").value(false));
    assertThat(audits(id)).isEqualTo(a);
    // 别人领着、已满 30 分钟：F2 能领（先系统释放，再领）
    clock.set(T0.plus(Duration.ofMinutes(30)));
    f2 = relogin(f2);
    post("/api/admin/approvals/" + id + "/claim", f2).andExpect(status().isOk());
    assertThat(claimedBy(id)).isEqualTo(f2.id());
    assertThat(jdbc.queryForList("SELECT action FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND id > (SELECT MAX(id) FROM audit_log"
        + " WHERE object_type = 'approval' AND object_id = ? AND action = '领取' AND actor_type = 'STAFF' AND actor_id = ?) ORDER BY id", String.class, String.valueOf(id), String.valueOf(id),
        f1.id())).containsExactly("释放", "领取");
  }

  @Test
  @DisplayName("AC-16-57 不能审自己发起的单：非管理员发起人领取 403\"不能审自己发起的单\"，单子、审计、提醒都不变；角标不算自己发起的。"
      + "Amos 12-23 改：管理员（超管）自己发起的可以自己领取、通过、驳回，审计标\"管理员单人完成\"，通过发高级提醒")
  void AC_16_57_不能审自己发起的单() throws Exception {
    Who o1 = who("op", "运营O1");
    Who sa1 = who("sa", "超管SA1");
    Who o2 = who("op", "运营O2");
    long badgeBefore = getOk("/api/admin/approvals/badge", o1).get("n").asLong();
    long mine = newApproval(o1);
    assertThat(getOk("/api/admin/approvals/badge", o1).get("n").asLong()).as("自己发起的不算进角标").isEqualTo(badgeBefore);
    long a = audits(mine);
    long alerts = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Long.class);
    post("/api/admin/approvals/" + mine + "/claim", o1).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SELF_INITIATED"))
        .andExpect(jsonPath("$.message").value("不能审自己发起的单"));
    assertThat(statusOf(mine)).isEqualTo("PENDING");
    assertThat(claimedBy(mine)).isNull();
    assertThat(audits(mine)).isEqualTo(a);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Long.class)).isEqualTo(alerts);
    assertThat(getOk("/api/admin/approvals/" + mine, o1).get("why").asString()).isEqualTo("SELF_INITIATED");
    post("/api/admin/approvals/" + mine + "/claim", o2).andExpect(status().isOk());
    post("/api/admin/approvals/" + mine + "/approve", o2).andExpect(status().isOk());
    assertThat(afterOf(mine, "通过")).doesNotContain("管理员单人完成");
    String mineNo = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, mine);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ?", Long.class, "ADMIN_ALONE:" + mineNo)).as("别人审的不发").isZero();

    // 超管审别人发起的：照常两个人，不标"管理员单人完成"、不发提醒
    long other = newApproval(o1);
    post("/api/admin/approvals/" + other + "/claim", sa1).andExpect(status().isOk());
    post("/api/admin/approvals/" + other + "/approve", sa1).andExpect(status().isOk());
    assertThat(afterOf(other, "领取")).doesNotContain("管理员单人完成");
    assertThat(afterOf(other, "通过")).doesNotContain("管理员单人完成");
    String otherNo = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, other);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ?", Long.class, "ADMIN_ALONE:" + otherNo)).as("超管审别人的不发").isZero();

    long saOwn = newApproval(sa1);
    JsonNode d = getOk("/api/admin/approvals/" + saOwn, sa1);
    assertThat(d.get("canAct").asBoolean()).isTrue();
    post("/api/admin/approvals/" + saOwn + "/claim", sa1).andExpect(status().isOk());
    post("/api/admin/approvals/" + saOwn + "/approve", sa1).andExpect(status().isOk());
    assertThat(statusOf(saOwn)).isEqualTo("APPROVED");
    assertThat(afterOf(saOwn, "领取")).contains("管理员单人完成");
    assertThat(afterOf(saOwn, "通过")).contains("管理员单人完成");
    String saNo = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, saOwn);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ? AND level = 'HIGH'", Long.class, "ADMIN_ALONE:" + saNo)).isEqualTo(1);

    long saRej = newApproval(sa1);
    post("/api/admin/approvals/" + saRej + "/claim", sa1).andExpect(status().isOk());
    post("/api/admin/approvals/" + saRej + "/reject", sa1, Map.of("reason", "自己撤掉")).andExpect(status().isOk());
    assertThat(statusOf(saRej)).isEqualTo("REJECTED");
    assertThat(afterOf(saRej, "驳回")).contains("管理员单人完成");
    String rejNo = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, saRej);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ?", Long.class, "ADMIN_ALONE:" + rejNo)).as("驳回不发提醒").isZero();
  }

  @Test
  @DisplayName("#169 复审（顺带补）：超管自己发起、领取后被降级成运营再点通过 → 403 SELF_INITIATED（按当时的身份判，不是领取时的），单子仍是审核中、不发管理员单人完成提醒、没有通过审计")
  void 超管领取后被降级不能再自审() throws Exception {
    Who sa = who("sa", "超管SA降级");
    long id = newApproval(sa);
    post("/api/admin/approvals/" + id + "/claim", sa).andExpect(status().isOk());
    String no = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, id);
    long alerts = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Long.class);
    long passes = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = '通过'", Long.class,
        String.valueOf(id));
    // 领取之后被降级（运营 op 照样有测试类型的审核权限，所以领取没被释放）
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", roleId("op"), sa.id());
    post("/api/admin/approvals/" + id + "/approve", sa).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SELF_INITIATED"));
    assertThat(statusOf(id)).isEqualTo("CLAIMED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Long.class)).as("提醒不多").isEqualTo(alerts);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ?", Long.class, "ADMIN_ALONE:" + no)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = '通过'", Long.class,
        String.valueOf(id))).isEqualTo(passes);
  }

  /** 这张单最近一条某动作的审计 after */
  String afterOf(long id, String action) {
    return jdbc.queryForObject("SELECT CAST(after_json AS CHAR) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = ? ORDER BY id DESC LIMIT 1",
        String.class, String.valueOf(id), action);
  }


  @Test
  @DisplayName("AC-16-03 撤回：发起人在待领取时撤回 → 已撤回；审批人再点领取 → 409\"单子已撤回\"；已被领取时撤不回（测试类型默认规则）；不是发起人撤不了。被拒都不改状态、不记审计")
  void AC_16_03_撤回() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    long id = newApproval(i);
    long a = audits(id);
    post("/api/admin/approvals/" + id + "/withdraw", k1).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("NOT_INITIATOR"));
    assertThat(statusOf(id)).isEqualTo("PENDING");
    assertThat(audits(id)).isEqualTo(a);
    post("/api/admin/approvals/" + id + "/withdraw", i).andExpect(status().isOk());
    assertThat(statusOf(id)).isEqualTo("WITHDRAWN");
    assertThat(finished(id)).singleElement().satisfies(e -> assertThat(e.result()).isEqualTo("WITHDRAWN"));
    long b = audits(id);
    post("/api/admin/approvals/" + id + "/claim", k1).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("WITHDRAWN"))
        .andExpect(jsonPath("$.message").value("单子已撤回"));
    post("/api/admin/approvals/" + id + "/withdraw", i).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("WITHDRAWN"));
    assertThat(statusOf(id)).isEqualTo("WITHDRAWN");
    assertThat(audits(id)).isEqualTo(b);
    assertThat(getOk("/api/admin/approvals/" + id, k1).get("why").asString()).isEqualTo("WITHDRAWN");

    long id2 = newApproval(i);
    post("/api/admin/approvals/" + id2 + "/claim", k1).andExpect(status().isOk());
    long c = audits(id2);
    post("/api/admin/approvals/" + id2 + "/withdraw", i).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NOT_WITHDRAWABLE"));
    assertThat(statusOf(id2)).isEqualTo("CLAIMED");
    assertThat(claimedBy(id2)).isEqualTo(k1.id());
    assertThat(audits(id2)).isEqualTo(c);
    assertThat(getOk("/api/admin/approvals/" + id2, i).get("canWithdraw").asBoolean()).isFalse();
  }

  @Test
  @DisplayName("AC-16-55 挂起：审核中的单加挂起原因 → 已挂起、领取人被释放；不能领取、不能通过；两个原因撤掉一个还挂着，全部撤掉回到待领取，要重新领取")
  void AC_16_55_挂起() throws Exception {
    Who i = who("cs", "发起人I");
    Who f1 = who("fn", "财务F1");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", f1).andExpect(status().isOk());
    long s1 = body(post("/api/admin/approvals/" + id + "/test-suspend", i, Map.of("reason", "风控限制出金")).andExpect(status().isOk())).get("suspendId").asLong();
    assertThat(statusOf(id)).isEqualTo("SUSPENDED");
    assertThat(claimedBy(id)).isNull();
    assertThat(lastReleaseWhy(id)).isEqualTo("SUSPENDED");
    // 挂起原因可以换行（Amos 2026-12-11 后台原因规则）：\r\n 存成 \n
    long s2 = body(post("/api/admin/approvals/" + id + "/test-suspend", i, Map.of("reason", "入金冲正\r\n第二行")).andExpect(status().isOk())).get("suspendId").asLong();
    assertThat(jdbc.queryForObject("SELECT reason FROM approval_suspend WHERE id = ?", String.class, s2)).isEqualTo("入金冲正\n第二行");
    long a = audits(id);
    JsonNode row = rowIn(getOk("/api/admin/approvals?tab=all", f1), id);
    assertThat(row.get("status").asString()).isEqualTo("SUSPENDED");
    assertThat(row.get("why").asString()).isEqualTo("SUSPENDED");
    assertThat(getOk("/api/admin/approvals/" + id, f1).get("suspends")).hasSize(2);
    post("/api/admin/approvals/" + id + "/claim", f1).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SUSPENDED"));
    post("/api/admin/approvals/" + id + "/approve", f1).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SUSPENDED"));
    assertThat(statusOf(id)).isEqualTo("SUSPENDED");
    assertThat(audits(id)).isEqualTo(a);
    post("/api/admin/approvals/" + id + "/test-unsuspend/" + s1, i).andExpect(status().isOk()).andExpect(jsonPath("$.left").value(1));
    assertThat(statusOf(id)).isEqualTo("SUSPENDED");
    long a2 = audits(id);
    post("/api/admin/approvals/" + id + "/test-unsuspend/" + s1, i).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SUSPEND_NOT_FOUND"));
    assertThat(statusOf(id)).isEqualTo("SUSPENDED");
    assertThat(audits(id)).as("重复解除被拒，不记审计").isEqualTo(a2);
    post("/api/admin/approvals/" + id + "/test-unsuspend/" + s2, i).andExpect(status().isOk()).andExpect(jsonPath("$.left").value(0));
    assertThat(statusOf(id)).isEqualTo("PENDING");
    assertThat(claimedBy(id)).isNull();
    post("/api/admin/approvals/" + id + "/claim", f1).andExpect(status().isOk());
  }

  @Test
  @DisplayName("AC-16-52 批量领取：勾 4 张、其中 1 张 K2 已领 → 领到 3 张、跳过 1 张；K2 那张还是 K2 的")
  void AC_16_52_批量领取() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    Who k2 = who("cs", "客服K2");
    long[] ids = {newApproval(i), newApproval(i), newApproval(i), newApproval(i)};
    post("/api/admin/approvals/" + ids[2] + "/claim", k2).andExpect(status().isOk());
    long a = audits(ids[2]);
    JsonNode r = body(post("/api/admin/approvals/claim-batch", k1, Map.of("ids", List.of(ids[3], ids[0], ids[1], ids[2]))).andExpect(status().isOk()));
    assertThat(r.get("claimed").asInt()).isEqualTo(3);
    assertThat(r.get("skipped").asInt()).isEqualTo(1);
    assertThat(claimedBy(ids[0])).isEqualTo(k1.id());
    assertThat(claimedBy(ids[1])).isEqualTo(k1.id());
    assertThat(claimedBy(ids[3])).isEqualTo(k1.id());
    assertThat(claimedBy(ids[2])).isEqualTo(k2.id());
    assertThat(audits(ids[2])).isEqualTo(a);
    long all = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval'");
    post("/api/admin/approvals/claim-batch", k1, Map.of("ids", List.of())).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("IDS_REQUIRED"));
    assertThat(claimedBy(ids[2])).isEqualTo(k2.id());
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval'")).as("空的批量领取被拒，不记审计").isEqualTo(all);
    // {"ids":[null]}：以前排序抛空指针回 500（PR #17 运维安全审查 🟢6）
    java.util.List<Long> withNull = new java.util.ArrayList<>();
    withNull.add(null);
    withNull.add(ids[3]);
    post("/api/admin/approvals/claim-batch", k1, Map.of("ids", withNull)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("IDS_INVALID"));
    assertThat(claimedBy(ids[2])).isEqualTo(k2.id());
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval'")).as("带空单号的批量领取被拒，不记审计").isEqualTo(all);
  }

  @Test
  @DisplayName("R-16-08 通过时原流程这一刻不过（测试类型 failOnApprove）：409 HANDLER_REJECTED 带原因，整个回滚——单子留在审核中、领取人不变、没有审批步骤、没有\"通过\"审计、不发结果事件")
  void 原流程不过留在审核中() throws Exception {
    Who i = who("cs", "发起人I");
    Who f1 = who("fn", "财务F1");
    long id = newApproval(i, "余额会变的单", true);
    post("/api/admin/approvals/" + id + "/claim", f1).andExpect(status().isOk());
    long a = audits(id);
    post("/api/admin/approvals/" + id + "/approve", f1).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("HANDLER_REJECTED"))
        .andExpect(jsonPath("$.why").value("TEST_CHECK_FAILED"));
    assertThat(statusOf(id)).isEqualTo("CLAIMED");
    assertThat(claimedBy(id)).isEqualTo(f1.id());
    assertThat(steps(id)).isZero();
    assertThat(audits(id)).isEqualTo(a);
    assertThat(finished(id)).isEmpty();
    // 驳回照样可以
    post("/api/admin/approvals/" + id + "/reject", f1, Map.of("reason", "余额不足")).andExpect(status().isOk());
    assertThat(statusOf(id)).isEqualTo("REJECTED");
  }

  @Test
  @DisplayName("放弃领取：领取人放弃 → 待领取（审计 释放 MANUAL）；没领的人放弃 → 409 NOT_CLAIMED，不变")
  void 放弃领取() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    Who k2 = who("cs", "客服K2");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", k1).andExpect(status().isOk());
    long a = audits(id);
    post("/api/admin/approvals/" + id + "/release", k2).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NOT_CLAIMED"));
    assertThat(claimedBy(id)).isEqualTo(k1.id());
    assertThat(audits(id)).isEqualTo(a);
    post("/api/admin/approvals/" + id + "/release", k1).andExpect(status().isOk());
    assertThat(statusOf(id)).isEqualTo("PENDING");
    assertThat(lastReleaseWhy(id)).isEqualTo("MANUAL");
  }

  @Test
  @DisplayName("R-14-09 领取人被禁用：手上审核中的单同一事务放回待领取（审计 释放 STAFF_DISABLED，禁用审计带 approvalsReleased）；别人领的不动")
  void 禁用员工时释放() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    Who k2 = who("cs", "客服K2");
    Who sa = who("sa", "超管SA");
    long a1 = newApproval(i);
    long a2 = newApproval(i);
    long other = newApproval(i);
    post("/api/admin/approvals/" + a1 + "/claim", k1).andExpect(status().isOk());
    post("/api/admin/approvals/" + a2 + "/claim", k1).andExpect(status().isOk());
    post("/api/admin/approvals/" + other + "/claim", k2).andExpect(status().isOk());
    post("/api/admin/staff/" + k1.id() + "/disable", sa, Map.of("reason", "离职", "confirm", true)).andExpect(status().isOk());
    assertThat(List.of(statusOf(a1), statusOf(a2))).containsOnly("PENDING");
    assertThat(lastReleaseWhy(a1)).isEqualTo("STAFF_DISABLED");
    assertThat(claimedBy(other)).isEqualTo(k2.id());
    assertThat(jdbc.queryForObject("SELECT JSON_EXTRACT(after_json, '$.approvalsReleased') FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND action = '禁用'",
        Integer.class, String.valueOf(k1.id()))).isEqualTo(2);
  }

  @Test
  @DisplayName("R-14-08 改领取人的角色：新角色没有 SP-01（风控）→ 手上的单释放（PERM_CHANGED）；新角色也能审（运营）→ 不动")
  void 改角色时释放() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    Who k2 = who("cs", "客服K2");
    Who sa = who("sa", "超管SA");
    long a1 = newApproval(i);
    long a2 = newApproval(i);
    post("/api/admin/approvals/" + a1 + "/claim", k1).andExpect(status().isOk());
    post("/api/admin/approvals/" + a2 + "/claim", k2).andExpect(status().isOk());
    post("/api/admin/staff/" + k2.id() + "/role", sa, Map.of("roleId", roleId("op"), "reason", "转岗", "confirm", true)).andExpect(status().isOk());
    assertThat(claimedBy(a2)).as("运营也有 SP-01，能审测试类型").isEqualTo(k2.id());
    post("/api/admin/staff/" + k1.id() + "/role", sa, Map.of("roleId", roleId("rk"), "reason", "转岗", "confirm", true)).andExpect(status().isOk());
    assertThat(statusOf(a1)).isEqualTo("PENDING");
    assertThat(lastReleaseWhy(a1)).isEqualTo("PERM_CHANGED");
    assertThat(jdbc.queryForObject("SELECT JSON_EXTRACT(after_json, '$.approvalsReleased') FROM audit_log WHERE object_type = 'staff' AND object_id = ? AND action = '改角色'"
        + " ORDER BY id DESC LIMIT 1", Integer.class, String.valueOf(k1.id()))).isEqualTo(1);
  }

  @Test
  @DisplayName("R-14-08 角色去掉 SP-01：用这个角色的员工手上的单同一事务释放；只改别的权限点不动")
  void 编辑角色权限点时释放() throws Exception {
    Who i = who("cs", "发起人I");
    Who sa = who("sa", "超管SA");
    long role = body(post("/api/admin/roles", sa, Map.of("name", "审批员" + System.nanoTime() % 1_000_000, "dataScope", "ALL", "perms", List.of("SP-01", "KH-01"),
        "reason", "测试", "confirm", true)).andExpect(status().isOk())).get("id").asLong();
    Staff t = staff("cs", "审批员T");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, t.id());
    Who tw = new Who(t, login(t, OFFICE_IP));
    long a1 = newApproval(i);
    post("/api/admin/approvals/" + a1 + "/claim", tw).andExpect(status().isOk());
    String name = jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, role);
    int v = jdbc.queryForObject("SELECT version FROM role WHERE id = ?", Integer.class, role);
    post("/api/admin/roles/" + role, sa, Map.of("name", name, "dataScope", "ALL", "perms", List.of("SP-01", "KH-01", "KH-02"), "version", v, "reason", "加权限",
        "confirm", true)).andExpect(status().isOk());
    assertThat(claimedBy(a1)).isEqualTo(t.id());
    post("/api/admin/roles/" + role, sa, Map.of("name", name, "dataScope", "ALL", "perms", List.of("KH-01"), "version", v + 1, "reason", "收权限", "confirm", true))
        .andExpect(status().isOk());
    assertThat(statusOf(a1)).isEqualTo("PENDING");
    assertThat(lastReleaseWhy(a1)).isEqualTo("PERM_CHANGED");
  }

  @Test
  @DisplayName("权限：没有 SP-01 的员工（风控）看不到审批中心（403，记越权访问）；列表只列自己能审的类型；\"我的待办\" = 待领取 + 自己领取的，别人领的、已结束的只在\"全部\"")
  void 权限和两个标签() throws Exception {
    Who rk = who("rk", "风控R");
    long denied = count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", rk.id());
    mvcGet("/api/admin/approvals", rk).andExpect(status().isForbidden());
    post("/api/admin/approvals/test", rk, Map.of("summary", "x")).andExpect(status().isForbidden());
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", rk.id())).isEqualTo(denied + 2);
    assertThat(count("SELECT COUNT(*) FROM approval WHERE initiator_type = 'STAFF' AND initiator_id = ?", rk.id())).isZero();

    // 截止时间最早的排最前（"我的待办"按截止近 → 远）：先把时钟拨早一天建单，免得被别的用例的单挤出前 500 条
    clock.set(T0.minus(Duration.ofDays(1)));
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    Who k2 = who("cs", "客服K2");
    long pending = newApproval(i);
    long mineClaimed = newApproval(i);
    long othersClaimed = newApproval(i);
    long done = newApproval(i);
    post("/api/admin/approvals/" + mineClaimed + "/claim", k1).andExpect(status().isOk());
    post("/api/admin/approvals/" + othersClaimed + "/claim", k2).andExpect(status().isOk());
    post("/api/admin/approvals/" + done + "/claim", k1).andExpect(status().isOk());
    post("/api/admin/approvals/" + done + "/approve", k1).andExpect(status().isOk());
    JsonNode mine = getOk("/api/admin/approvals?tab=mine", k1);
    assertThat(rowIn(mine, pending)).isNotNull();
    assertThat(rowIn(mine, mineClaimed).get("claimedByMe").asBoolean()).isTrue();
    assertThat(rowIn(mine, othersClaimed)).isNull();
    assertThat(rowIn(mine, done)).isNull();
    assertThat(mine.get("types")).anySatisfy(t -> assertThat(t.get("type").asString()).isEqualTo("TEST"));
    assertThat(mine.get("canCreateTest").asBoolean()).isTrue();
    JsonNode all = getOk("/api/admin/approvals?tab=all", k1);
    assertThat(rowIn(all, othersClaimed).get("why").asString()).isEqualTo("CLAIMED_BY_OTHER");
    assertThat(rowIn(all, done).get("status").asString()).isEqualTo("APPROVED");
    mvcGet("/api/admin/approvals?tab=x", k1).andExpect(status().isBadRequest());
    // 详情：看不到这种类型、又不是发起人 → 404
    mvcGet("/api/admin/approvals/" + pending, rk).andExpect(status().isForbidden());
    mvcGet("/api/admin/approvals/999999999", k1).andExpect(status().isNotFound());
  }

  org.springframework.test.web.servlet.ResultActions mvcGet(String path, Who by) throws Exception {
    return getAs(path, OFFICE_IP, by.c());
  }

  @Test
  @DisplayName("审批步骤只增（和审计一样）：运行账号（crm-app 连库的账号）改、删审批步骤都被拒绝；有权限的迁移账号改、删也被触发器拦（PR #17 运维安全审查 🟡5）；步骤原样")
  void 审批步骤只增() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", k1).andExpect(status().isOk());
    post("/api/admin/approvals/" + id + "/reject", k1, Map.of("reason", "资料不全")).andExpect(status().isOk());
    assertThat(steps(id)).isEqualTo(1);
    for (String sql : List.of("UPDATE approval_step SET result = 'APPROVED' WHERE approval_id = " + id, "DELETE FROM approval_step WHERE approval_id = " + id)) {
      assertThatThrownBy(() -> jdbc.execute(sql)).as(sql).hasStackTraceContaining("denied");
    }
    assertThat(jdbc.queryForObject("SELECT result FROM approval_step WHERE approval_id = ?", String.class, id)).isEqualTo("REJECTED");
    // 第二道：迁移账号（有 UPDATE、DELETE 权限）逐行改、删，被两个触发器拦（回滚到旧镜像、旧镜像给运行账号补上 UPDATE / DELETE 时也一样）
    try (java.sql.Connection c = java.sql.DriverManager.getConnection(dbUrl, migrateUser, migratePassword); java.sql.Statement st = c.createStatement()) {
      try (var rs = st.executeQuery("SELECT COUNT(*) FROM information_schema.triggers WHERE event_object_table = 'approval_step' AND trigger_schema = DATABASE()")) {
        rs.next();
        assertThat(rs.getInt(1)).isEqualTo(2);
      }
      assertThatThrownBy(() -> st.executeUpdate("UPDATE approval_step SET result = 'APPROVED' WHERE approval_id = " + id)).hasMessageContaining("append-only");
      assertThatThrownBy(() -> st.executeUpdate("DELETE FROM approval_step WHERE approval_id = " + id)).hasMessageContaining("append-only");
    }
    assertThat(jdbc.queryForObject("SELECT result FROM approval_step WHERE approval_id = ?", String.class, id)).isEqualTo("REJECTED");
    assertThat(steps(id)).isEqualTo(1);
  }

  @org.springframework.beans.factory.annotation.Value("${spring.datasource.url}")
  String dbUrl;
  @org.springframework.beans.factory.annotation.Value("${spring.flyway.user}")
  String migrateUser;
  @org.springframework.beans.factory.annotation.Value("${spring.flyway.password:}")
  String migratePassword;

  @Test
  @DisplayName("测试单截止选项（产品审查 PR #17 🟡3）：24 小时后（默认，不传也是）→ 平常；3 小时后 → 橙；1 小时前已超时 → 红。截止写进新建审计")
  void 测试单截止选项() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "审批人K1");
    Object[][] cases = {{null, 24 * 60L, "NORMAL"}, {1440, 24 * 60L, "NORMAL"}, {180, 180L, "ORANGE"}, {-60, -60L, "RED"}};
    for (Object[] c : cases) {
      Map<String, Object> body = new java.util.HashMap<>(Map.of("summary", "截止 " + c[0]));
      if (c[0] != null) body.put("deadlineMinutes", c[0]);
      long id = body(post("/api/admin/approvals/test", i, body).andExpect(status().isOk())).get("id").asLong();
      var row = jdbc.queryForMap("SELECT deadline_at_utc, created_at FROM approval WHERE id = ?", id);
      assertThat(Duration.between((java.time.LocalDateTime) row.get("created_at"), (java.time.LocalDateTime) row.get("deadline_at_utc")))
          .as("%s 分钟", c[0]).isEqualTo(Duration.ofMinutes((Long) c[1]));
      assertThat(rowIn(getOk("/api/admin/approvals?tab=all", k1), id).get("due").get("state").asString()).as("%s 分钟的颜色", c[0]).isEqualTo(c[2]);
      assertThat(jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(after_json, '$.deadline')) FROM audit_log WHERE object_type = 'approval' AND object_id = ?"
          + " AND action = '新建'", String.class, String.valueOf(id))).isNotBlank();
    }
  }

  @Test
  @DisplayName("测试单截止喂坏值：不是 1440 / 180 / -60 的（60、0、1439、1441、-59、-61、很大、很小、小数、字符串）都 400 BAD_DEADLINE（1440.5、\"180\" 不让 Jackson 悄悄转成整数），不建单、不记审计、不占单号")
  void 测试单截止坏值() throws Exception {
    Who i = who("cs", "发起人I");
    // 单号分配是 REQUIRES_NEW（回滚也不退号）：坏值之前先建一张记下单号，坏值之后再建一张，单号必须正好是下一个（PR #17 测试审查 🟢1）
    long lastGood = newApproval(i);
    String lastNo = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, lastGood);
    long before = count("SELECT COUNT(*) FROM approval WHERE initiator_type = 'STAFF' AND initiator_id = ?", i.id());
    long auditsBefore = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval'");
    long noBefore = count("SELECT COUNT(*) FROM approval");
    for (Object bad : new Object[] {60, 0, 1439, 1441, -59, -61, 1, -1, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
      post("/api/admin/approvals/test", i, Map.of("summary", "坏截止", "deadlineMinutes", bad)).andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("BAD_DEADLINE"));
    }
    for (Object bad : new Object[] {"abc", "1440", "180", 1440.5, 180.0, -60.4, 99999999999L, List.of(1440), Map.of("m", 1440), true}) {
      post("/api/admin/approvals/test", i, Map.of("summary", "坏截止", "deadlineMinutes", bad)).andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("BAD_DEADLINE"));
    }
    assertThat(count("SELECT COUNT(*) FROM approval WHERE initiator_type = 'STAFF' AND initiator_id = ?", i.id())).isEqualTo(before);
    assertThat(count("SELECT COUNT(*) FROM approval")).isEqualTo(noBefore);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval'")).isEqualTo(auditsBefore);
    // 对照：好的值能建，单号正好是坏值之前那张的下一个（坏值没占号）
    long next = body(post("/api/admin/approvals/test", i, Map.of("summary", "好截止", "deadlineMinutes", 180)).andExpect(status().isOk())).get("id").asLong();
    String nextNo = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, next);
    String prefix = lastNo.substring(0, lastNo.lastIndexOf('-') + 1);
    assertThat(nextNo).as("坏值之前最后一张是 %s", lastNo).startsWith(prefix);
    assertThat(Long.parseLong(nextNo.substring(prefix.length()))).as("单号连续（%s → %s）", lastNo, nextNo)
        .isEqualTo(Long.parseLong(lastNo.substring(prefix.length())) + 1);
  }

  @Test
  @DisplayName("\"我的待办\"标签数（产品审查 PR #17 🟡6）= 能领的 + 我领取着的；菜单角标 n 只数能领的；自己发起的、别人领的、已结束的都不算")
  void 我的待办数() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "审批人K1");
    Who k2 = who("cs", "审批人K2");
    newApproval(i);
    newApproval(i);
    long mineClaimed = newApproval(i);
    long othersClaimed = newApproval(i);
    long done = newApproval(i);
    newApproval(k1); // K1 自己发起的：不算
    post("/api/admin/approvals/" + mineClaimed + "/claim", k1).andExpect(status().isOk());
    post("/api/admin/approvals/" + othersClaimed + "/claim", k2).andExpect(status().isOk());
    post("/api/admin/approvals/" + done + "/claim", k1).andExpect(status().isOk());
    post("/api/admin/approvals/" + done + "/approve", k1).andExpect(status().isOk());
    JsonNode b = getOk("/api/admin/approvals/badge", k1);
    assertThat(b.get("n").asLong()).as("角标：能领的").isEqualTo(2);
    assertThat(b.get("mine").asLong()).as("我的待办：能领的 + 我领取着的").isEqualTo(3);
    JsonNode b2 = getOk("/api/admin/approvals/badge", k2);
    assertThat(b2.get("n").asLong()).isEqualTo(3);
    assertThat(b2.get("mine").asLong()).isEqualTo(4);
  }
}
