package app.crm.payment.deposit;

import app.crm.identity.api.PortalCustomerId;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 门户·资金·入金（B3-1）：只回链和地址，不带自增 id / TopUP 内部编号。 */
@RestController
@RequestMapping("/api/portal/deposit")
public class PortalDepositController {
  private final DepositAddressService service;

  public PortalDepositController(DepositAddressService service) {
    this.service = service;
  }

  @GetMapping("/address")
  public Map<String, Object> address(@RequestParam String chain) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("chain", DepositAddressService.normalize(chain));
    if (!service.enabled()) {
      m.put("enabled", false);
      m.put("reason", service.pauseReason());
      m.put("address", null);
      return m;
    }
    m.put("enabled", true);
    m.put("address", service.address(PortalCustomerId.current(), chain));
    m.put("coin", "USDT");
    return m;
  }
}
