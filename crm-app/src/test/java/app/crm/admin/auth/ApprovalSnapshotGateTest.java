package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.approval.internal.ApprovalRepo;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 闸门：审批操作的事务里第一句就是加锁读（LockOrder 规则 15，"RR 快照早于加锁"第 7 次，crm-arch-plainread#2 修 #1）。
 * 以前 {@code lockReviewer} 在事务里先普通读员工行（peek 角色号），可重复读的快照就定在了等角色锁之前；等锁期间别人提交的改动，
 * 锁后的普通读（限制、挂起、客户状态……）全看不到。现在角色号、审批单都在事务外定位。
 * <p>做法：另一条连接先锁住审核人的角色行（事务里第一把锁）；请求排上队后，这条连接改一行"标记"员工的名字并提交；
 * 审批中心锁审批单（{@code ApprovalRepo#lockForUpdate}，在所有加锁之后）时用同一个事务普通读这行标记——必须读到新名字。
 * 变异"改回先 peek"（事务里先读员工行）时读到旧名字，用例红。
 */
@TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-approval-snapshot-gate")
class ApprovalSnapshotGateTest extends ApprovalTestSupport {
  @MockitoSpyBean
  ApprovalRepo approvals;

  final List<String> seen = new CopyOnWriteArrayList<>();

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
  }

  /** 锁审批单之后（同一事务、同一连接）普通读标记员工的名字 */
  void watch(long markerId) {
    doAnswer(inv -> {
      Object r = inv.callRealMethod();
      seen.add(jdbc.queryForObject("SELECT name FROM staff WHERE id = ?", String.class, markerId));
      return r;
    }).when(approvals).lockForUpdate(anyLong());
  }

  static void exec(Connection c, String sql, Object... args) throws Exception {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
      ps.execute();
    }
  }

  /** 闸门锁住审核人的角色行 → 发请求 → 排上队后改标记并提交 → 请求的结果 */
  Res gated(Who k, long markerId, String path) throws Exception {
    long role = jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, k.id());
    watch(markerId);
    try (Connection gate = dataSource.getConnection()) {
      gate.setAutoCommit(false);
      exec(gate, "SELECT id FROM role WHERE id = ? FOR UPDATE", role);
      Future<MvcResult> f = pool.submit(() -> post(path, k).andReturn());
      awaitQueued(1, "请求排在角色行上");
      assertThat(f.isDone()).as("闸门没放开时请求应该在等角色锁").isFalse();
      exec(gate, "UPDATE staff SET name = ? WHERE id = ?", "标记新", markerId);
      gate.commit();
      return res(f.get(30, TimeUnit.SECONDS));
    }
  }

  @Test
  @DisplayName("通过：事务里第一句就是锁角色行；等锁期间别人提交的改动，锁后的普通读看得到（快照晚于加锁）")
  void 通过的快照晚于加锁() throws Exception {
    Who i = who("cs", "发起人G1");
    Who k = who("cs", "审核人G1");
    Staff m = staff("cs", "标记旧");
    long id = newApproval(i);
    post("/api/admin/approvals/" + id + "/claim", k).andExpect(status().isOk());
    assertThat(gated(k, m.id(), "/api/admin/approvals/" + id + "/approve")).isEqualTo(new Res(200, "OK"));
    assertThat(statusOf(id)).isEqualTo("APPROVED");
    assertThat(seen).as("锁审批单后读标记：读到闸门提交的新值").isNotEmpty().allMatch("标记新"::equals);
  }

  @Test
  @DisplayName("领取：同上（领取、撤回、放弃走同一个事务外定位）")
  void 领取的快照晚于加锁() throws Exception {
    Who i = who("cs", "发起人G2");
    Who k = who("cs", "审核人G2");
    Staff m = staff("cs", "标记旧");
    long id = newApproval(i);
    assertThat(gated(k, m.id(), "/api/admin/approvals/" + id + "/claim")).isEqualTo(new Res(200, "OK"));
    assertThat(statusOf(id)).isEqualTo("CLAIMED");
    assertThat(seen).as("锁审批单后读标记：读到闸门提交的新值").isNotEmpty().allMatch("标记新"::equals);
  }
}
