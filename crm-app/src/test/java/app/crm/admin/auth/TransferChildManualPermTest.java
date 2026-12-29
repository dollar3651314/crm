package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.arch.LeftoverRowsGuard;
import app.crm.arch.TestRows;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

/**
 * crm-transfer-child-manual#1：互转子单的标完成 / 标失败沿用财务已有的人工处理权限点 ZJ-04（★），和钱包 ↔ MT5 单同一个接口。
 *
 * <p>7 个预置角色逐个真登录调两个接口，两个方向都核：有 ZJ-04 的过权限检查（单号不存在 → 404），没有的 403 FORBIDDEN、记一条"越权访问"、
 * 业务审计一条不多。是不是有 ZJ-04 取自本人的 {@code /api/admin/me}，不在用例里写死哪个角色有；至少要有一个角色有、一个角色没有。
 * 用不存在的单号：只核权限检查本身（钱、单、父单推进在 {@code TransferChildManualDbTest}）。
 */
class TransferChildManualPermTest extends ApprovalTestSupport {
  static final List<String> PRESETS = List.of("sa", "cs", "op", "fn", "rk", "sl", "slm");
  static final long NO_SUCH = 987_654_321_013L;

  static LeftoverRowsGuard.Marks marks;

  @BeforeAll
  static void markRows() {
    marks = TestRows.mark();
  }

  @AfterAll
  static void deleteRows() {
    LeftoverRowsGuard.Leftover left = TestRows.deleteSince(marks);
    if (left != null) {
      assertThat(left.counts().values()).as("清理后本类在 customer、staff、fund_tx 一行不留").allMatch(n -> n == 0);
      assertThat(left.activeFundTx()).isEmpty();
    }
  }

  boolean has(Who w, String perm) throws Exception {
    for (JsonNode p : getOk("/api/admin/me", w).get("perms")) if (perm.equals(p.asString())) return true;
    return false;
  }

  long denials(Who w) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", Long.class, w.id());
  }

  long businessAudits(Who w) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action IN ('资金单标完成', '资金单标失败')",
        Long.class, w.id());
  }

  @Test
  @DisplayName("crm-transfer-child-manual#1 非财务被拒：7 个预置角色真登录调标完成 / 标失败——有 ZJ-04 的放行（不存在的单 404），没有的 403、记越权访问、不写业务审计")
  void 只有人工处理权限点能标() throws Exception {
    List<String> bad = new ArrayList<>();
    List<String> allowed = new ArrayList<>();
    List<String> refused = new ArrayList<>();
    for (String role : PRESETS) {
      Who w = who(role, "互转人工" + role);
      boolean zj04 = has(w, "ZJ-04");
      (zj04 ? allowed : refused).add(role);
      for (String act : List.of("mark-done", "mark-failed")) {
        long deniedBefore = denials(w);
        long auditsBefore = businessAudits(w);
        MockHttpServletResponse r = post("/api/admin/funds/transfers/" + NO_SUCH + "/" + act, w, Map.of("reason", "MT5 里核过", "confirm", true))
            .andReturn().getResponse();
        JsonNode b = JSON.readTree(r.getContentAsString());
        if (zj04) {
          if (r.getStatus() != 404 || !"FUND_TX_NOT_FOUND".equals(b.path("code").asString())) bad.add(role + " " + act + "：该放行（404），实际 " + r.getStatus() + " " + b);
          if (denials(w) != deniedBefore) bad.add(role + " " + act + "：放行的不该记越权访问");
        } else {
          if (r.getStatus() != 403 || !"FORBIDDEN".equals(b.path("code").asString())) bad.add(role + " " + act + "：该拒（403），实际 " + r.getStatus() + " " + b);
          if (denials(w) != deniedBefore + 1) bad.add(role + " " + act + "：没记\"越权访问\"");
        }
        if (businessAudits(w) != auditsBefore) bad.add(role + " " + act + "：多了业务审计");
      }
    }
    assertThat(bad).isEmpty();
    assertThat(allowed).as("财务、超管有 ZJ-04").contains("fn", "sa");
    assertThat(refused).as("至少有一个角色没有 ZJ-04（不然没核到拒的方向）").isNotEmpty().doesNotContain("fn", "sa");
  }
}
