package app.crm.tradeacct.web;

import app.crm.common.web.ClientIp;
import app.crm.identity.api.PortalCustomerId;
import app.crm.mtsync.api.MtSync;
import app.crm.tradeacct.internal.MtOpenService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 门户交易账号页（B2-3，说明书 03）：开新账号、看自己的账号和最近的开户单。
 * 开户结果三态直接给客户看：成功显示登录号 + 一次性密码；不明显示“处理中，客服会联系你”，<b>不提供重试按钮</b>（防重复开户）。
 */
@RestController
@RequestMapping("/api/portal/accounts")
public class PortalAccountsController {
  private final MtOpenService open;
  private final MtSync sync;

  public PortalAccountsController(MtOpenService open, MtSync sync) {
    this.open = open;
    this.sync = sync;
  }

  public record OpenRequest(String group, Integer leverage) {}

  @GetMapping
  public Map<String, Object> list() {
    long customerId = PortalCustomerId.current();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("accounts", sync.accountsOf(customerId));
    m.put("orders", open.customerOrders(customerId));
    m.put("paused", open.paused());
    return m;
  }

  @PostMapping
  public Map<String, Object> open(@RequestBody OpenRequest req, HttpServletRequest http) {
    MtOpenService.Result r = open.open(PortalCustomerId.current(), req == null ? null : req.group(), req == null ? null : req.leverage(),
        ClientIp.of(http));
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("orderId", r.orderId());
    m.put("orderNo", r.orderNo());
    m.put("status", r.status());
    m.put("login", r.login());
    // 密码只在这里出现一次；status=UNKNOWN 时不给密码（还不知道号是不是真开出来了）
    if (r.password() != null) m.put("password", r.password());
    if (r.error() != null) m.put("message", "UNKNOWN".equals(r.status()) ? "开户处理中，客服会联系你" : "开户未成功，请联系客服");
    return m;
  }
}
