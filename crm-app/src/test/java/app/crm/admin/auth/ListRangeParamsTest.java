package app.crm.admin.auth;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 第 6 批 B6-9 列表默认近 30 天（LB-2、AC-35-06）"前端显式发"的接口：真的把 span / from / to 收进来交给后端筛
 * （坏 span 400 BAD_RANGE、自定义超 12 个月 400 RANGE_TOO_LONG、带 span 时 stats 回起止、不带不回）。
 * 后端筛的边界在各自的 DbTest（客户 CustomerProfileDbTest、资金 FundsListRangeDbTest）；这里只证接口没把参数丢掉。
 */
class ListRangeParamsTest extends AdminTestSupport {
  static final List<String> LISTS = List.of(
      "/api/admin/customers?size=10",
      "/api/admin/funds/transfers?size=20",
      "/api/admin/funds/withdrawals?size=20",
      "/api/admin/funds/adjustments?size=20",
      "/api/admin/funds/deposit-exceptions?size=20",
      "/api/admin/recon/diffs?size=20",
      "/api/admin/approvals?tab=mine",
      "/api/admin/approvals?tab=all",
      "/api/admin/commission/items?size=20",
      "/api/admin/commission/settlements?size=20",
      "/api/admin/commission/withdrawals?size=20",
      "/api/admin/ib/applications?size=20",
      "/api/admin/mt/alerts?size=20",
      "/api/admin/mt/changes?size=20",
      "/api/admin/risk/restrictions?size=20",
      "/api/admin/ib/list?size=20");

  @Test
  @DisplayName("B6-9 LB-2：客户（L1）、资金流水四张表（L2）、对账差异（L3）、审批中心两个标签（L4）、佣金明细（L5）、日结单（L6）、提佣单（L7）、IB 申请（L8）、MT5 提醒（L9）、MT5 变更记录（L10）、风控限制（L14）、IB 列表（L19，默认全部）的列表接口收 span / from / to：坏 span 400、超 12 个月 400、span=30d 时 stats 回起止、不带时不回")
  void listsTakeRange() throws Exception {
    Cookie sa = login(staff("sa", "范围超管"), OFFICE_IP);
    for (String u : LISTS) {
      // 审批中心不是分页列表，起止回在顶层（和 rows、now 并列）
      String at = u.startsWith("/api/admin/approvals?") ? "$" : "$.stats";
      getAs(u + "&span=90d", OFFICE_IP, sa).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_RANGE"));
      getAs(u + "&from=2024-01-01&to=2026-01-01", OFFICE_IP, sa).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("RANGE_TOO_LONG"));
      getAs(u + "&span=30d", OFFICE_IP, sa).andExpect(status().isOk()).andExpect(jsonPath(at + ".to").exists()).andExpect(jsonPath(at + ".from").exists());
      getAs(u, OFFICE_IP, sa).andExpect(status().isOk()).andExpect(jsonPath(at + ".to").doesNotExist());
    }
  }

  @Test
  @DisplayName("B6-9f LB-2：员工（L11，默认全部，LB-2 例外）的接口收 span / from / to：坏 span 400、超 12 个月 400；span=30d、全部、不带都 200（返回体还是数组，没有起止）")
  void staffTakesRange() throws Exception {
    Cookie sa = login(staff("sa", "范围超管"), OFFICE_IP);
    getAs("/api/admin/staff?span=90d", OFFICE_IP, sa).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_RANGE"));
    getAs("/api/admin/staff?from=2024-01-01&to=2026-01-01", OFFICE_IP, sa).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("RANGE_TOO_LONG"));
    for (String q : List.of("?span=30d", "?span=all", "")) getAs("/api/admin/staff" + q, OFFICE_IP, sa).andExpect(status().isOk()).andExpect(jsonPath("$").isArray());
  }
}
