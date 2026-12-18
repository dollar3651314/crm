package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 审批中心的真并发（第 1 批 D2）：闸门 + performance_schema.data_lock_waits（{@link ConcurrencySupport}），不靠睡。
 * 闸门放开后两个请求谁先拿到锁不固定（InnoDB 一般按排队先后），断言只看不变量和"允许的结果集合"；每一处加锁读都有一个用例在
 * "去掉锁 / 换成普通读"时失败（变异结果写在 PR 描述里）。全局锁顺序：角色行 → 角色权限点 → 员工行 → 业务单 → 审批单 → 挂起原因。
 */
class ApprovalConcurrencyTest extends ApprovalTestSupport {

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
  }

  static final String GATE_APPROVAL = "SELECT id FROM approval WHERE id = ? FOR UPDATE";
  static final String GATE_ROLE = "SELECT id FROM role WHERE id = ? FOR UPDATE";

  /** 超管新建一个带 SP-01 的角色，再放一位员工进去（返回这位员工，已登录） */
  record Custom(long role, Who t) {
  }

  Custom reviewerInNewRole(Who sa) throws Exception {
    long role = body(post("/api/admin/roles", sa, Map.of("name", "审批员" + System.nanoTime() % 1_000_000, "dataScope", "ALL", "perms", List.of("SP-01", "KH-01"),
        "reason", "测试", "confirm", true)).andExpect(status().isOk())).get("id").asLong();
    Staff t = staff("cs", "审批员T");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, t.id());
    return new Custom(role, new Who(t, login(t, OFFICE_IP)));
  }

  Map<String, Object> dropSp01(long role) {
    String name = jdbc.queryForObject("SELECT name FROM role WHERE id = ?", String.class, role);
    int v = jdbc.queryForObject("SELECT version FROM role WHERE id = ?", Integer.class, role);
    return Map.of("name", name, "dataScope", "ALL", "perms", List.of("KH-01"), "version", v, "reason", "收回审批权限", "confirm", true);
  }

  @Test
  @DisplayName("两个人同时领取同一张单（锁审批单 FOR UPDATE OF a）：一个成功、一个 409\"某某审核中\"（不是 STATE_CHANGED）；领取人是成功的那个，只有一条领取审计")
  void 两个人同时领取同一张单() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    Who k2 = who("cs", "客服K2");
    long id = newApproval(i);
    List<Res> r = race(GATE_APPROVAL, id, () -> post("/api/admin/approvals/" + id + "/claim", k1).andReturn(),
        () -> post("/api/admin/approvals/" + id + "/claim", k2).andReturn());
    assertThat(r).as("一个成功、一个被拒为已被领取").containsExactlyInAnyOrder(new Res(200, "OK"), new Res(409, "ALREADY_CLAIMED"));
    long winner = r.get(0).status() == 200 ? k1.id() : k2.id();
    assertThat(statusOf(id)).isEqualTo("CLAIMED");
    assertThat(claimedBy(id)).isEqualTo(winner);
    assertThat(audits(id, "领取")).isEqualTo(1);
    assertThat(audits(id, "释放")).isZero();
  }

  @Test
  @DisplayName("两个人同时批量领取同两张单、勾选顺序相反（K1 勾 [a, b]、K2 勾 [b, a]）：按单号从小到大逐张加锁，不死锁；没有 STATE_CHANGED，每张单只有一个领取人、一条领取审计")
  void 批量领取顺序相反不死锁() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    Who k2 = who("cs", "客服K2");
    long a = newApproval(i);
    long b = newApproval(i);
    List<Res> r = race(GATE_APPROVAL, a, () -> post("/api/admin/approvals/claim-batch", k1, Map.of("ids", List.of(a, b))).andReturn(),
        () -> post("/api/admin/approvals/claim-batch", k2, Map.of("ids", List.of(b, a))).andReturn());
    assertThat(r).as("两个批量领取都正常返回（领不到的跳过）").containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    for (long id : List.of(a, b)) {
      assertThat(statusOf(id)).isEqualTo("CLAIMED");
      assertThat(claimedBy(id)).isIn(k1.id(), k2.id());
      assertThat(audits(id, "领取")).isEqualTo(1);
    }
  }

  @Test
  @DisplayName("超管收回角色的 SP-01（先排队）和这个角色下的 T 领取（后排队）同时进行：领取等角色锁、看到新权限 → 404 NOT_FOUND（看不到这种单了，PR #17 运维安全审查 🟡1）；不变量：没有 SP-01 的人手上没有单")
  void 收回权限先于领取() throws Exception {
    Who i = who("cs", "发起人I");
    Who sa = who("sa", "超管SA");
    Custom c = reviewerInNewRole(sa);
    long id = newApproval(i);
    Map<String, Object> edit = dropSp01(c.role());
    long claimAudits = audits(id, "领取");
    List<Res> r = race(GATE_ROLE, c.role(), () -> post("/api/admin/roles/" + c.role(), sa, edit).andReturn(),
        () -> post("/api/admin/approvals/" + id + "/claim", c.t()).andReturn());
    assertThat(r.get(0)).as("编辑角色成功").isEqualTo(new Res(200, "OK"));
    assertThat(r.get(1)).as("领取：等编辑角色提交后被拒；或者先拿到锁、领到后被编辑角色释放").isIn(new Res(404, "NOT_FOUND"), new Res(200, "OK"));
    assertThat(jdbc.queryForList("SELECT perm_code FROM role_permission WHERE role_id = ?", String.class, c.role())).containsExactly("KH-01");
    assertThat(claimedBy(id)).as("不变量：没有 SP-01 的人手上没有单（结果 %s）", r).isNull();
    assertThat(statusOf(id)).isEqualTo("PENDING");
    if (r.get(1).status() == 404) assertThat(audits(id, "领取")).as("被拒的领取没有审计").isEqualTo(claimAudits);
    else assertThat(lastReleaseWhy(id)).isEqualTo("PERM_CHANGED");
  }

  @Test
  @DisplayName("角色下的 T 领取（先排队）和超管收回这个角色的 SP-01（后排队）同时进行：领取先拿共享锁、领到；编辑角色等它提交后把单释放（PERM_CHANGED）；不变量同上")
  void 领取先于收回权限() throws Exception {
    Who i = who("cs", "发起人I");
    Who sa = who("sa", "超管SA");
    Custom c = reviewerInNewRole(sa);
    long id = newApproval(i);
    Map<String, Object> edit = dropSp01(c.role());
    List<Res> r = race(GATE_ROLE, c.role(), () -> post("/api/admin/approvals/" + id + "/claim", c.t()).andReturn(),
        () -> post("/api/admin/roles/" + c.role(), sa, edit).andReturn());
    assertThat(r.get(1)).as("编辑角色成功").isEqualTo(new Res(200, "OK"));
    assertThat(r.get(0)).isIn(new Res(200, "OK"), new Res(404, "NOT_FOUND"));
    assertThat(claimedBy(id)).as("不变量：没有 SP-01 的人手上没有单（结果 %s）", r).isNull();
    assertThat(statusOf(id)).isEqualTo("PENDING");
    if (r.get(0).status() == 200) {
      assertThat(lastReleaseWhy(id)).isEqualTo("PERM_CHANGED");
      assertThat(jdbc.queryForObject("SELECT JSON_EXTRACT(after_json, '$.approvalsReleased') FROM audit_log WHERE object_type = 'role' AND object_id = ?"
          + " AND action = '编辑角色' ORDER BY id DESC LIMIT 1", Integer.class, String.valueOf(c.role()))).isEqualTo(1);
    }
  }

  @Test
  @DisplayName("超管禁用 T（先排队）和 T 领取（后排队）同时进行：领取等角色锁、再锁员工行看到已禁用 → 401；不变量：已禁用的人手上没有单，没有领取审计")
  void 禁用先于领取() throws Exception {
    Who i = who("cs", "发起人I");
    Who sa = who("sa", "超管SA");
    Custom c = reviewerInNewRole(sa);
    long id = newApproval(i);
    List<Res> r = race(GATE_ROLE, c.role(), () -> post("/api/admin/staff/" + c.t().id() + "/disable", sa, req()).andReturn(),
        () -> post("/api/admin/approvals/" + id + "/claim", c.t()).andReturn());
    assertThat(r.get(0)).as("禁用成功").isEqualTo(new Res(200, "OK"));
    assertThat(r.get(1)).isIn(new Res(401, "UNAUTHORIZED"), new Res(200, "OK"));
    assertThat(jdbc.queryForObject("SELECT status FROM staff WHERE id = ?", String.class, c.t().id())).isEqualTo("DISABLED");
    assertThat(claimedBy(id)).as("不变量：已禁用的人手上没有单（结果 %s）", r).isNull();
    assertThat(statusOf(id)).isEqualTo("PENDING");
    if (r.get(1).status() == 401) assertThat(audits(id)).as("被拒的领取没有审计（只有新建那一条）").isEqualTo(1);
    else assertThat(lastReleaseWhy(id)).isEqualTo("STAFF_DISABLED");
  }

  @Test
  @DisplayName("T 领取（先排队）和超管禁用 T（后排队）同时进行：领取先领到；禁用等它提交后锁住 T 手上的单（加锁读，不是事务开始时的快照）并释放（STAFF_DISABLED）")
  void 领取先于禁用() throws Exception {
    Who i = who("cs", "发起人I");
    Who sa = who("sa", "超管SA");
    Custom c = reviewerInNewRole(sa);
    long id = newApproval(i);
    List<Res> r = race(GATE_ROLE, c.role(), () -> post("/api/admin/approvals/" + id + "/claim", c.t()).andReturn(),
        () -> post("/api/admin/staff/" + c.t().id() + "/disable", sa, req()).andReturn());
    assertThat(r.get(1)).as("禁用成功").isEqualTo(new Res(200, "OK"));
    assertThat(r.get(0)).isIn(new Res(200, "OK"), new Res(401, "UNAUTHORIZED"));
    assertThat(claimedBy(id)).as("不变量：已禁用的人手上没有单（结果 %s）", r).isNull();
    assertThat(statusOf(id)).isEqualTo("PENDING");
    if (r.get(0).status() == 200) assertThat(lastReleaseWhy(id)).isEqualTo("STAFF_DISABLED");
  }

  @Test
  @DisplayName("AC-16-54 正好 30:00.000 时领取人点通过、定时释放同时跑：只放回一次（一条释放审计、经办人系统）；通过 → 409 CLAIM_EXPIRED，没有审批步骤，单子待领取")
  void AC_16_54_通过和定时释放同时进行() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", k1).andExpect(status().isOk());
    clock.set(T0.plus(Duration.ofMinutes(30)));
    Who k = relogin(k1);
    List<Res> r = race(GATE_APPROVAL, id, () -> post("/api/admin/approvals/" + id + "/approve", k).andReturn(), () -> center.releaseExpired());
    assertThat(r).containsExactly(new Res(409, "CLAIM_EXPIRED"), new Res(200, "OK"));
    assertThat(statusOf(id)).isEqualTo("PENDING");
    assertThat(claimedBy(id)).isNull();
    assertThat(steps(id)).isZero();
    assertThat(audits(id, "释放")).as("只放回一次").isEqualTo(1);
    assertThat(audits(id, "通过")).isZero();
    assertThat(lastReleaseWhy(id)).isEqualTo("TIMEOUT");
  }

  @Test
  @DisplayName("K1 领取和发起人撤回同时进行：要么领到、撤回 409 已领取不能撤回；要么撤回成功、领取 409 单子已撤回；不会\"已撤回的单有领取人\"")
  void 领取和撤回同时进行() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    long id = newApproval(i);
    List<Res> r = race(GATE_APPROVAL, id, () -> post("/api/admin/approvals/" + id + "/claim", k1).andReturn(),
        () -> post("/api/admin/approvals/" + id + "/withdraw", i).andReturn());
    assertThat(r).as("结果 %s", r).isIn(List.of(new Res(200, "OK"), new Res(409, "NOT_WITHDRAWABLE")), List.of(new Res(409, "WITHDRAWN"), new Res(200, "OK")));
    if (r.get(0).status() == 200) {
      assertThat(statusOf(id)).isEqualTo("CLAIMED");
      assertThat(claimedBy(id)).isEqualTo(k1.id());
      assertThat(audits(id, "撤回")).isZero();
    } else {
      assertThat(statusOf(id)).isEqualTo("WITHDRAWN");
      assertThat(claimedBy(id)).isNull();
      assertThat(audits(id, "领取")).isZero();
    }
  }

  @Test
  @DisplayName("领取人点通过和挂起同时进行：要么通过、挂起 409 已结束（没有挂起原因）；要么挂起、通过 409 已挂起（没有审批步骤）；不会\"已通过的单还挂着\"")
  void 通过和挂起同时进行() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    Who k2 = who("cs", "客服K2");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", k1).andExpect(status().isOk());
    List<Res> r = race(GATE_APPROVAL, id, () -> post("/api/admin/approvals/" + id + "/approve", k1).andReturn(),
        () -> post("/api/admin/approvals/" + id + "/test-suspend", k2, Map.of("reason", "风控复核")).andReturn());
    assertThat(r).as("结果 %s", r).isIn(List.of(new Res(200, "OK"), new Res(409, "FINISHED")), List.of(new Res(409, "SUSPENDED"), new Res(200, "OK")));
    long suspends = count("SELECT COUNT(*) FROM approval_suspend WHERE approval_id = ?", id);
    if (r.get(0).status() == 200) {
      assertThat(statusOf(id)).isEqualTo("APPROVED");
      assertThat(suspends).isZero();
      assertThat(steps(id)).isEqualTo(1);
    } else {
      assertThat(statusOf(id)).isEqualTo("SUSPENDED");
      assertThat(suspends).isEqualTo(1);
      assertThat(steps(id)).isZero();
      assertThat(lastReleaseWhy(id)).isEqualTo("SUSPENDED");
    }
  }

  @Test
  @DisplayName("一张单挂着两个原因，两人同时各解除一个（锁审批单后加锁读挂起原因）：两个都成功，最后没有挂着的原因、单子回到待领取；两条解除审计，一条还剩 1、一条还剩 0")
  void 同时解除两个挂起原因() throws Exception {
    Who i = who("cs", "发起人I");
    Who k1 = who("cs", "客服K1");
    Who k2 = who("cs", "客服K2");
    long id = newApproval(i);
    long s1 = body(post("/api/admin/approvals/" + id + "/test-suspend", k1, Map.of("reason", "原因一")).andExpect(status().isOk())).get("suspendId").asLong();
    long s2 = body(post("/api/admin/approvals/" + id + "/test-suspend", k1, Map.of("reason", "原因二")).andExpect(status().isOk())).get("suspendId").asLong();
    List<Res> r = race(GATE_APPROVAL, id, () -> post("/api/admin/approvals/" + id + "/test-unsuspend/" + s1, k1).andReturn(),
        () -> post("/api/admin/approvals/" + id + "/test-unsuspend/" + s2, k2).andReturn());
    assertThat(r).containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    assertThat(count("SELECT COUNT(*) FROM approval_suspend WHERE approval_id = ? AND removed_at_utc IS NULL", id)).isZero();
    assertThat(statusOf(id)).as("全部解除后回到待领取").isEqualTo("PENDING");
    assertThat(jdbc.queryForList("SELECT CAST(JSON_EXTRACT(after_json, '$.left') AS SIGNED) FROM audit_log WHERE object_type = 'approval' AND object_id = ?"
        + " AND action = '解除挂起' ORDER BY id", Long.class, String.valueOf(id))).containsExactly(1L, 0L);
  }

  @Test
  @DisplayName("锁顺序：领取时先锁角色行（共享锁）——别人锁着这个角色（例如正在编辑）时，领取排队等，不先去锁员工行和审批单")
  void 领取先等角色锁() throws Exception {
    Who i = who("cs", "发起人I");
    Who sa = who("sa", "超管SA");
    Custom c = reviewerInNewRole(sa);
    long id = newApproval(i);
    long other = newApproval(i);
    // 第一个请求（领取）必须在闸门（角色行）上排队；第二个请求领另一张单的人不在这个角色，不用等
    Who k2 = who("cs", "客服K2");
    List<Res> r = race(GATE_ROLE, c.role(), () -> post("/api/admin/approvals/" + id + "/claim", c.t()).andReturn(),
        () -> post("/api/admin/approvals/" + other + "/claim", k2).andReturn());
    assertThat(r).containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    assertThat(claimedBy(id)).isEqualTo(c.t().id());
    assertThat(claimedBy(other)).isEqualTo(k2.id());
  }

  @Test
  @DisplayName("批量领取 vs 编辑角色释放多人的单（PR #17 测试审查 🟡1，锁顺序不一致第 3 次）：角色 R 下 T1（员工号小）领着单号大的 high、T2 领着 low；"
      + "超管收回 R 的 SP-01（先排队、等在 high 上）和 K 批量领取 [low, high]（后排队）同时进行。编辑角色一次按单号锁住 R 的人手上所有的单（low → high），"
      + "和批量领取同顺序，不死锁：两边都 200，没有 STATE_CHANGED；T1、T2 手上没有单，两张单都归 K 或待领取")
  void 批量领取和编辑角色释放多人的单() throws Exception {
    batchVsRoleEdit(true);
  }

  @Test
  @DisplayName("同上，闸门放在 low 上、K 勾选顺序是 [high, low]：编辑角色先排队等 low，K 后排队。批量领取在服务端按单号从小到大锁（先 low 后 high），"
      + "排在编辑角色后面、不会先拿 high；如果批量领取倒着锁（先 high），编辑角色拿到 low 后等 high、K 拿着 high 等 low → 死锁（PR #17 测试审查 X20）")
  void 批量领取倒序勾选和编辑角色() throws Exception {
    batchVsRoleEdit(false);
  }

  /** gateOnHigh：闸门锁 high、K 勾 [low, high]（抓编辑角色按员工号逐个锁）；否则闸门锁 low、K 勾 [high, low]（抓批量领取不按从小到大锁） */
  private void batchVsRoleEdit(boolean gateOnHigh) throws Exception {
    Who i = who("cs", "发起人I");
    Who sa = who("sa", "超管SA");
    Who k = who("cs", "客服K");
    Custom c = reviewerInNewRole(sa);
    Who t1 = c.t();
    Staff t2s = staff("cs", "审批员T2");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", c.role(), t2s.id());
    Who t2 = new Who(t2s, login(t2s, OFFICE_IP));
    assertThat(t1.id()).as("T1 的员工号比 T2 小（旧代码按员工号逐个释放）").isLessThan(t2.id());
    long low = newApproval(i);
    long high = newApproval(i);
    post("/api/admin/approvals/" + high + "/claim", t1).andExpect(status().isOk());
    post("/api/admin/approvals/" + low + "/claim", t2).andExpect(status().isOk());
    Map<String, Object> edit = dropSp01(c.role());
    List<Long> ticked = gateOnHigh ? List.of(low, high) : List.of(high, low);
    List<Res> r = race(GATE_APPROVAL, gateOnHigh ? high : low, () -> post("/api/admin/roles/" + c.role(), sa, edit).andReturn(),
        () -> post("/api/admin/approvals/claim-batch", k, Map.of("ids", ticked)).andReturn());
    assertThat(r).as("不死锁：编辑角色、批量领取都成功（死锁时有一边整笔回滚成 409 STATE_CHANGED）").containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    assertThat(jdbc.queryForList("SELECT perm_code FROM role_permission WHERE role_id = ?", String.class, c.role())).containsExactly("KH-01");
    for (long id : List.of(low, high)) {
      assertThat(claimedBy(id)).as("单 %d 不在 T1、T2 手上", id).isNotIn(t1.id(), t2.id());
      if (claimedBy(id) == null) assertThat(statusOf(id)).isEqualTo("PENDING");
      else assertThat(claimedBy(id)).isEqualTo(k.id());
      assertThat(lastReleaseWhy(id)).isEqualTo("PERM_CHANGED");
    }
    assertThat(jdbc.queryForObject("SELECT JSON_EXTRACT(after_json, '$.approvalsReleased') FROM audit_log WHERE object_type = 'role' AND object_id = ?"
        + " AND action = '编辑角色' ORDER BY id DESC LIMIT 1", Integer.class, String.valueOf(c.role()))).isEqualTo(2);
  }
}
