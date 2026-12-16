package app.crm.tradeacct.web;

import app.crm.common.web.ClientIp;
import app.crm.identity.api.PortalCustomerId;
import app.crm.mtsync.api.MtSync;
import app.crm.tradeacct.internal.AccountTypeService;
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
 * 门户交易账号页（B2-3）。第 2 轮 🔴1/🟡2：回应只给客户能用的东西——登录号、状态、账号类型名；
 * 不返回开户单自增 id、OPN 单号、初始密码（密码由客户自己在门户设，页面由我方做）。
 */
@RestController
@RequestMapping("/api/portal/accounts")
public class PortalAccountsController {
  private final MtOpenService open;
  private final MtSync sync;
  private final AccountTypeService types;

  public PortalAccountsController(MtOpenService open, MtSync sync, AccountTypeService types) {
    this.open = open;
    this.sync = sync;
    this.types = types;
  }

  public record OpenRequest(String type, Integer leverage) {}

  @GetMapping("/types")
  public Map<String, Object> types() {
    return Map.of("items", types.list(true).stream().map(types::view).toList());
  }

  @GetMapping
  public Map<String, Object> list() {
    long customerId = PortalCustomerId.current();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("accounts", sync.accountsOf(customerId));
    m.put("orders", open.customerOrders(customerId).stream().map(r -> {
      Map<String, Object> o = new LinkedHashMap<>();
      o.put("type", r.get("type"));
      o.put("status", r.get("status"));
      o.put("login", r.get("login"));
      o.put("createdAt", r.get("createdAt"));
      o.put("message", switch (String.valueOf(r.get("status"))) {
        case "DONE" -> "已开户";
        case "REFUSED" -> "开户未成功";
        default -> "处理中";
      });
      return o;
    }).toList());
    m.put("paused", open.paused());
    return m;
  }

  @PostMapping
  public Map<String, Object> open(@RequestBody OpenRequest req, HttpServletRequest http) {
    MtOpenService.Result r = open.openByType(PortalCustomerId.current(), req == null ? null : req.type(), req == null ? null : req.leverage(),
        ClientIp.of(http));
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("status", r.status());
    m.put("login", r.login());
    m.put("message", "DONE".equals(r.status()) ? "开户成功" : "UNKNOWN".equals(r.status()) ? "开户处理中，客服会联系你" : "开户未成功，请联系客服");
    return m;
  }
}
