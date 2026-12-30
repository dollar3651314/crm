package app.crm.tradeacct.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import app.crm.identity.api.PortalCustomerId;
import app.crm.mtsync.api.MtSync;
import app.crm.tradeacct.internal.AccountTypeService;
import app.crm.tradeacct.internal.MtLiveService;
import app.crm.tradeacct.internal.MtOpenService;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 门户交易账号列表的余额（crm-regression-fix-b#1 第 6 项）：划转后净值是新的（从 MT5 取）、余额还是每 10 分钟同步一次的快照（601 对 101）。
 * 现在余额和净值同一次从 MT5 取；MT5 没给余额、取不到实时数、账号不是 ACTIVE 时退回快照；MT5 里找不到的账号照旧不给余额。不起 Spring。
 */
class PortalAccountsLiveBalanceTest {
  final MtOpenService open = mock(MtOpenService.class);
  final MtSync sync = mock(MtSync.class);
  final AccountTypeService types = mock(AccountTypeService.class);
  final MtLiveService live = mock(MtLiveService.class);
  final PortalAccountsController c = new PortalAccountsController(open, sync, types, live);

  @BeforeEach
  void session() {
    MockHttpServletRequest req = new MockHttpServletRequest();
    req.setAttribute(PortalCustomerId.ATTR, 42L);
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    when(types.list(false)).thenReturn(List.of());
    when(open.customerOrders(42L)).thenReturn(List.of());
  }

  @AfterEach
  void clear() {
    RequestContextHolder.resetRequestAttributes();
  }

  static Map<String, Object> acc(long login, String balance, String status, LocalDateTime missing) {
    Map<String, Object> m = new HashMap<>();
    m.put("login", login);
    m.put("balance", new BigDecimal(balance));
    m.put("credit", BigDecimal.ZERO);
    m.put("status", status);
    m.put("missingSince", missing);
    return m;
  }

  @SuppressWarnings("unchecked")
  List<Map<String, Object>> rows() {
    return (List<Map<String, Object>>) c.list().get("accounts");
  }

  @Test
  @DisplayName("MT5 给了余额：用 MT5 的（601），不用快照（101）；净值同一次取")
  void liveBalanceWins() {
    when(sync.accountsOf(42L)).thenReturn(List.of(acc(8000008L, "101.00", "ACTIVE", null)));
    when(live.of(8000008L)).thenReturn(new MtLiveService.Live(new BigDecimal("601.00"), 0, LocalDateTime.now(), new BigDecimal("601.00")));
    Map<String, Object> r = rows().get(0);
    assertThat((BigDecimal) r.get("balance")).isEqualByComparingTo("601.00");
    assertThat((BigDecimal) r.get("equity")).isEqualByComparingTo("601.00");
  }

  @Test
  @DisplayName("MT5 没给余额 / 取不到实时数 / 账号不是 ACTIVE：退回快照；MT5 里找不到的账号不给余额")
  void fallbacks() {
    when(sync.accountsOf(42L)).thenReturn(List.of(acc(1L, "101.00", "ACTIVE", null), acc(2L, "102.00", "ACTIVE", null), acc(3L, "103.00", "DISABLED", null),
        acc(4L, "104.00", "ACTIVE", LocalDateTime.now())));
    when(live.of(1L)).thenReturn(new MtLiveService.Live(new BigDecimal("601.00"), 0, LocalDateTime.now(), null));
    when(live.of(2L)).thenReturn(null);
    when(live.of(4L)).thenReturn(new MtLiveService.Live(new BigDecimal("1.00"), 0, LocalDateTime.now(), new BigDecimal("9.00")));
    List<Map<String, Object>> r = rows();
    assertThat((BigDecimal) r.get(0).get("balance")).isEqualByComparingTo("101.00");
    assertThat((BigDecimal) r.get(1).get("balance")).isEqualByComparingTo("102.00");
    assertThat((BigDecimal) r.get(2).get("balance")).isEqualByComparingTo("103.00");
    assertThat(r.get(3).get("balance")).as("MT5 里找不到的账号").isNull();
  }
}
