package app.crm.admin.auth;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.approval.api.ApprovalCenter;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * 审批中心用例的共用件（第 1 批 D2）：用测试审批类型 TEST 驱动框架。员工都用预置角色：客服 cs、运营 op、财务 fn 有 SP-01（V3 的默认权限点），
 * 风控 rk 没有。登录过的员工带着 Cookie（{@link Who}）；时钟拨过 30 分钟（会话空闲超时）后要 {@link #relogin} 一次。
 */
abstract class ApprovalTestSupport extends ConcurrencySupport {
  /**
   * 每个用例开始前把以前用例留下的单"收起来"：没结束的标成已撤回，所有已结束的结束时刻拨到 2000 年。
   * 列表一次最多 500 张、按截止 / 结束时刻排，本机库里攒多了以后本用例建的单会被挤出去（CI 每次是新库不会，本机跑过变异测试后会）；
   * 定时释放（releaseExpired）也不会去碰别的用例留下的单。只动测试库的审批表，审计不动。
   */
  @BeforeEach
  void stowOldApprovals() {
    jdbc.update("UPDATE approval SET status = 'WITHDRAWN', claimed_by = NULL, claimed_by_name = NULL, claimed_at = NULL, finished_at = '2000-01-01 00:00:00'"
        + " WHERE status IN ('PENDING', 'CLAIMED', 'SUSPENDED')");
    jdbc.update("UPDATE approval SET finished_at = '2000-01-01 00:00:00' WHERE finished_at > '2000-01-01 00:00:00'");
  }

  @Autowired
  ApprovalCenter center;

  /** 一位登录了的员工 */
  record Who(Staff s, Cookie c) {
    long id() {
      return s.id();
    }
  }

  Who who(String role, String name) throws Exception {
    Staff s = staff(role, name);
    return new Who(s, login(s, OFFICE_IP));
  }

  /** 时钟拨过之后重新登录（会话空闲 30 分钟失效；2FA 码按新时刻算） */
  Who relogin(Who w) throws Exception {
    return new Who(w.s(), login(w.s(), OFFICE_IP));
  }

  @Autowired
  app.crm.common.dispatch.AfterCommitDispatcher dispatcher;

  /** crm-async-dispatch#1：审批通过后发 TopUP / MT5 交给了发送线程，请求返回后等它做完再看结果（只等、不改断言） */
  ResultActions post(String path, Who by, Map<String, ?> body) throws Exception {
    ResultActions r = postJson(path, OFFICE_IP, body, by.c());
    app.crm.testsupport.DispatchIdle.await(dispatcher);
    return r;
  }

  ResultActions post(String path, Who by) throws Exception {
    return post(path, by, Map.of());
  }

  JsonNode getOk(String path, Who by) throws Exception {
    return body(mvc.perform(get(path).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(by.c())).andExpect(status().isOk()));
  }

  /** 发起人新建一张测试审批单，返回单子的 id */
  long newApproval(Who by, String summary, boolean failOnApprove) throws Exception {
    return body(post("/api/admin/approvals/test", by, Map.of("summary", summary, "failOnApprove", failOnApprove)).andExpect(status().isOk())).get("id").asLong();
  }

  long newApproval(Who by) throws Exception {
    return newApproval(by, "测试单 " + System.nanoTime() % 1_000_000, false);
  }

  String statusOf(long id) {
    return jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, id);
  }

  Long claimedBy(long id) {
    return jdbc.queryForObject("SELECT claimed_by FROM approval WHERE id = ?", Long.class, id);
  }

  long steps(long id) {
    return count("SELECT COUNT(*) FROM approval_step WHERE approval_id = ?", id);
  }

  long audits(long id) {
    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ?", String.valueOf(id));
  }

  long audits(long id, String action) {
    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = ?", String.valueOf(id), action);
  }

  /** 这张单最近一条"释放"审计的原因（after.why） */
  String lastReleaseWhy(long id) {
    return jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(after_json, '$.why')) FROM audit_log WHERE object_type = 'approval' AND object_id = ?"
        + " AND action = '释放' ORDER BY id DESC LIMIT 1", String.class, String.valueOf(id));
  }

  /** 列表里这张单的那一行（没有返回 null） */
  JsonNode rowIn(JsonNode list, long id) {
    for (JsonNode r : list.get("rows")) if (r.get("id").asLong() == id) return r;
    return null;
  }
}
