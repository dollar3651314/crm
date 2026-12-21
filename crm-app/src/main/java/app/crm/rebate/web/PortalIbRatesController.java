package app.crm.rebate.web;

import app.crm.identity.api.PortalCustomerId;
import app.crm.rebate.internal.IbPortalRatesService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** IB 门户"我每手拿多少"（第 5 批 B5-10；任务书写死 {@code GET /api/portal/ib/rates}；只给自己拿多少，不是 IB 回 404 NOT_IB） */
@RestController
public class PortalIbRatesController {
  private final IbPortalRatesService service;

  public PortalIbRatesController(IbPortalRatesService service) {
    this.service = service;
  }

  @GetMapping("/api/portal/ib/rates")
  public Map<String, Object> rates() {
    return service.rates(PortalCustomerId.current());
  }
}
