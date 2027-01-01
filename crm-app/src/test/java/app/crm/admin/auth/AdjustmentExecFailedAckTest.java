package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.Customers;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * #346 复审 crm-review#83 🟡1（主会话 01-01 定）：调账"执行失败·可用不足"不再按金额模糊匹配"已补发"，改成有调账权限的人在详情上点"已核"、说明必填、
 * 记审计；首页待办只数没核过的。覆盖：未核的数、已核的不数、说明为空 / 太长被拒、没有调账权限被拒（被拒前后审计条数相等）、同一张点两次回 409 只记一次、
 * 两人同时点只记一次（闸门真并发）、不是执行失败的回 409。范围探测在 {@link ScopeByIdProbeTest#adjustmentAck}。
 */
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class AdjustmentExecFailedAckTest extends ApprovalTestSupport {
  static final String BASE = "/api/admin/funds/adjustments/";
  static final String ACK = "调账执行失败已核";

  @Autowired Customers customers;

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
  }

  long adjustment(String status) {
    String email = "ack-" + System.nanoTime() + "@example.test";
    long c = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Ack", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    String no = "ADJ-ACK-" + System.nanoTime() % 1_000_000_000_000L;
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, adj_direction, adj_source, created_at, updated_at)"
        + " VALUES (?, 'ADJUSTMENT', ?, ?, 100.00, 'MAIN', 'SUBTRACT', 'NORMAL', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", no, status, c);
    return count("SELECT id FROM fund_tx WHERE tx_no = ?", no);
  }

  long todo(Who w) throws Exception {
    for (JsonNode n : getOk("/api/admin/home/todos", w).get("items")) {
      if ("ADJUSTMENT_EXEC_FAILED".equals(n.get("source").asString())) return Long.parseLong(n.get("titleZh").asString().split(" ")[0]);
    }
    return 0;
  }

  long acks(long id) {
    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = ?", String.valueOf(id), ACK);
  }

  long audits() {
    return count("SELECT COUNT(*) FROM audit_log");
  }

  String code(org.springframework.test.web.servlet.ResultActions r) throws Exception {
    return body(r).path("code").asString();
  }

  @Test
  @DisplayName("主流程：执行失败的调账在待办里数；财务写说明点已核 → 记一条审计（原因 = 说明）、详情显示谁核的和说明、待办少 1；再点一次 409 ADJ_ALREADY_ACKED，审计不多")
  void ackClearsTodo() throws Exception {
    Who fn = who("fn", "财务甲");
    long id = adjustment("EXEC_FAILED");
    long before = todo(fn);
    assertThat(before).as("未核的数进去").isPositive();
    assertThat(getOk(BASE + id, fn).get("execFailedAck").isNull()).isTrue();
    JsonNode d = body(post(BASE + id + "/ack-exec-failed", fn, Map.of("note", "  已补发 ADJ-X 同金额调账  ")).andExpect(status().isOk()));
    assertThat(d.get("execFailedAck").get("actorName").asString()).isEqualTo("财务甲");
    assertThat(d.get("execFailedAck").get("reason").asString()).isEqualTo("已补发 ADJ-X 同金额调账");
    assertThat(acks(id)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT reason FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = ?", String.class,
        String.valueOf(id), ACK)).isEqualTo("已补发 ADJ-X 同金额调账");
    assertThat(todo(fn)).as("已核的不数").isEqualTo(before - 1);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE id = ? AND status = 'EXEC_FAILED'", id)).as("状态不变").isEqualTo(1);
    long a0 = audits();
    assertThat(code(post(BASE + id + "/ack-exec-failed", fn, Map.of("note", "再核一次")).andExpect(status().isConflict()))).isEqualTo("ADJ_ALREADY_ACKED");
    assertThat(audits()).as("重复点不记审计").isEqualTo(a0);
    assertThat(acks(id)).isEqualTo(1);
  }

  @Test
  @DisplayName("说明为空（空串、全空格、不传）→ 400 ADJ_ACK_NOTE_REQUIRED；超过 500 字 → 400 ADJ_ACK_NOTE_TOO_LONG；被拒前后审计条数相等、待办不变")
  void noteRequired() throws Exception {
    Who fn = who("fn", "财务乙");
    long id = adjustment("EXEC_FAILED");
    long t0 = todo(fn);
    long a0 = audits();
    assertThat(code(post(BASE + id + "/ack-exec-failed", fn, Map.of("note", "")).andExpect(status().isBadRequest()))).isEqualTo("ADJ_ACK_NOTE_REQUIRED");
    assertThat(code(post(BASE + id + "/ack-exec-failed", fn, Map.of("note", "   ")).andExpect(status().isBadRequest()))).isEqualTo("ADJ_ACK_NOTE_REQUIRED");
    assertThat(code(post(BASE + id + "/ack-exec-failed", fn, Map.of()).andExpect(status().isBadRequest()))).isEqualTo("ADJ_ACK_NOTE_REQUIRED");
    assertThat(code(post(BASE + id + "/ack-exec-failed", fn, Map.of("note", "核".repeat(501))).andExpect(status().isBadRequest())))
        .isEqualTo("ADJ_ACK_NOTE_TOO_LONG");
    assertThat(audits()).isEqualTo(a0);
    assertThat(todo(fn)).isEqualTo(t0);
  }

  @Test
  @DisplayName("没有调账权限（风控，没有 ZJ-07）→ 403，被拒前后业务审计条数相等（拦截器照常只记一条越权访问），没有已核审计")
  void noPermission() throws Exception {
    Who rk = who("rk", "风控甲");
    long id = adjustment("EXEC_FAILED");
    long b0 = count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权访问'");
    long o0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '越权访问' AND actor_type = 'STAFF' AND actor_id = ?", rk.id());
    post(BASE + id + "/ack-exec-failed", rk, Map.of("note", "核过了")).andExpect(status().isForbidden());
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action <> '越权访问'")).as("业务审计条数不变").isEqualTo(b0);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '越权访问' AND actor_type = 'STAFF' AND actor_id = ?", rk.id())).as("403 照常只记一条越权访问").isEqualTo(o0 + 1);
    assertThat(acks(id)).isZero();
  }

  @Test
  @DisplayName("不是执行失败的调账（待审、已完成）→ 409 ADJ_NOT_EXEC_FAILED，不记审计")
  void onlyExecFailed() throws Exception {
    Who fn = who("fn", "财务丙");
    for (String st : List.of("PENDING", "DONE")) {
      long id = adjustment(st);
      long a0 = audits();
      assertThat(code(post(BASE + id + "/ack-exec-failed", fn, Map.of("note", "核过了")).andExpect(status().isConflict()))).isEqualTo("ADJ_NOT_EXEC_FAILED");
      assertThat(audits()).as(st).isEqualTo(a0);
    }
  }

  @Test
  @DisplayName("两位财务同时点同一张（闸门锁住这张资金单，两个请求都排上队再放开）→ 一个 200、一个 409 ADJ_ALREADY_ACKED，只记一条已核审计")
  void concurrentAckOnce() throws Exception {
    Who a = who("fn", "财务丁");
    Who b = who("fn", "财务戊");
    long id = adjustment("EXEC_FAILED");
    var r = race("SELECT id FROM fund_tx WHERE id = ? FOR UPDATE", id,
        () -> post(BASE + id + "/ack-exec-failed", a, Map.of("note", "丁核过")).andReturn(),
        () -> post(BASE + id + "/ack-exec-failed", b, Map.of("note", "戊核过")).andReturn());
    assertThat(r).extracting(Object::toString).containsExactly("200 OK", "409 ADJ_ALREADY_ACKED");
    assertThat(acks(id)).isEqualTo(1);
  }
}
