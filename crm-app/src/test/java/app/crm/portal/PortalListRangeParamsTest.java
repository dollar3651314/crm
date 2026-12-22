package app.crm.portal;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 第 6 批 B6-9g 列表默认近 30 天（LB-2、AC-35-06）IB 门户"前端显式发"的接口：真的把 span / from / to 收进来交给后端筛。
 * 后端筛的边界在 {@code ListRangeDbTest}；这里只证接口没把参数丢掉（同管理后台的 {@code ListRangeParamsTest}）。
 */
class PortalListRangeParamsTest extends PortalTestSupport {

  @Test
  @DisplayName("B6-9g LB-2：IB 门户佣金明细（L18）收 span / from / to：坏 span 400、超 12 个月 400、span=30d 时 stats 回起止、不带时不回")
  void commissionsTakeRange() throws Exception {
    String email = uniqueEmail("b69g-ib");
    long id = seedVerifiedCustomer(email, PASSWORD, "SG", LocalDateTime.of(2026, 12, 1, 0, 0));
    jdbc.update("INSERT INTO ib_node (customer_id, level, status, became_ib_at_utc, created_at) VALUES (?, 1, 'ACTIVE', NOW(3), NOW(3))", id);
    Cookie s = postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
    String u = "/api/portal/ib/commissions?size=20";
    getAs(u + "&span=90d", s).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_RANGE"));
    getAs(u + "&from=2024-01-01&to=2026-01-01", s).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("RANGE_TOO_LONG"));
    getAs(u + "&span=30d", s).andExpect(status().isOk()).andExpect(jsonPath("$.stats.to").exists()).andExpect(jsonPath("$.stats.from").exists());
    getAs(u + "&span=all", s).andExpect(status().isOk()).andExpect(jsonPath("$.stats.from").exists());
    getAs(u, s).andExpect(status().isOk()).andExpect(jsonPath("$.stats.to").doesNotExist());
  }
}
