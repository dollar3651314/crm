package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.ratelimit.FixedWindowLimiter;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** 限流服务（Redis）出故障（技术方案 11.7）：登录照常放行（账号锁定照常），发验证码不放行、提示"系统繁忙，请稍后再试"。 */
// @MockitoBean 让它另起一套 Spring 上下文：服务器命令令牌文件也要另用一个，不然会覆盖 AdminTestSupport 那套上下文的令牌（见 AdminTestSupport）
@TestPropertySource(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-redis-down", "crm.security-alert-emails=ops-redisdown@example.test"})
class RedisDownTest extends AdminTestSupport {
  @MockitoBean
  FixedWindowLimiter limiter;

  @BeforeEach
  void down() {
    when(limiter.hit(anyString(), anyLong(), any())).thenThrow(new FixedWindowLimiter.Unavailable(new RuntimeException("down")));
    when(limiter.once(anyString(), any())).thenThrow(new FixedWindowLimiter.Unavailable(new RuntimeException("down")));
  }

  @Test
  @DisplayName("Redis 挂了：登录照常（没有按 IP 的限次），重新绑定发验证码被拒、提示系统繁忙")
  void redis挂了() throws Exception {
    Staff sa1 = staff("sa", "SA1");
    Staff f9 = staff("fn", "F9");
    var saC = login(sa1, OFFICE_IP);
    postJson("/api/admin/staff/" + f9.id() + "/reset-2fa", OFFICE_IP, Map.of("reason", "手机丢了", "confirm", true), saC).andExpect(status().isOk());
    String ticket = passwordStep(f9, OFFICE_IP).get("ticket").asString();
    String codes = "SELECT COUNT(*) FROM mail_outbox WHERE kind = 'STAFF_CODE' AND to_addr = ?";
    long before = jdbc.queryForObject(codes, Long.class, f9.email());
    String alerts = "SELECT COUNT(*) FROM mail_outbox WHERE kind = 'CODE_LIMITER_DOWN' AND to_addr = 'ops-redisdown@example.test' AND body LIKE '%员工邮箱验证码%'";
    long alerts0 = jdbc.queryForObject(alerts, Long.class);
    postJson("/api/admin/auth/rebind/send-code", OFFICE_IP, Map.of("ticket", ticket)).andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.message").value("系统繁忙，请稍后再试"));
    // 被拒（503）也要核副作用：没发验证码（PR #13 测试审查 🟡2：isXxx() 都算被拒）
    assertThat(jdbc.queryForObject(codes, Long.class, f9.email())).isEqualTo(before);
    // crm-batch-b#1（遗留 资金 B7）：同时发"验证码限流服务不可用"告警，另开事务写发件箱（503 回滚不带走它）；再点一次 10 分钟内不再发
    assertThat(jdbc.queryForObject(alerts, Long.class)).isEqualTo(alerts0 + 1);
    postJson("/api/admin/auth/rebind/send-code", OFFICE_IP, Map.of("ticket", ticket)).andExpect(status().isServiceUnavailable());
    assertThat(jdbc.queryForObject(alerts, Long.class)).as("10 分钟内同一路径只发一封").isEqualTo(alerts0 + 1);
  }
}
