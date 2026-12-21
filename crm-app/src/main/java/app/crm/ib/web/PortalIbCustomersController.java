package app.crm.ib.web;

import app.crm.ib.internal.IbPortalCustomersService;
import app.crm.identity.api.PortalCustomerId;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** IB 门户"名下客户"（第 5 批 B5-10；任务书写死 {@code GET /api/portal/ib/customers}；客户只给打码，不是 IB 回 404 NOT_IB） */
@RestController
public class PortalIbCustomersController {
  private final IbPortalCustomersService service;

  public PortalIbCustomersController(IbPortalCustomersService service) {
    this.service = service;
  }

  @GetMapping("/api/portal/ib/customers")
  public Map<String, Object> customers() {
    return service.customers(PortalCustomerId.current());
  }
}
