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
  private final DepositExceptionService exceptions;

  public PortalDepositController(DepositAddressService service, DepositExceptionService exceptions) {
    this.service = service;
    this.exceptions = exceptions;
  }

  /** 入金页要不要显示"等待确认，请不要重复转账"（crm-proto-gap-2 新 14）：在途（到了还没入账）的笔数，见 {@link DepositExceptionService#inTransit} */
  @GetMapping("/in-transit")
  public Map<String, Object> inTransit() {
    return Map.of("count", exceptions.inTransit(PortalCustomerId.current()));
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
