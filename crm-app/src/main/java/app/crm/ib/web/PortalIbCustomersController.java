package app.crm.ib.web;

import app.crm.ib.internal.IbPortalCustomersService;
import app.crm.identity.api.PortalCustomerId;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** IB 门户"名下客户"（第 5 批 B5-10；任务书写死 {@code GET /api/portal/ib/customers}；客户只给打码，不是 IB 回 404 NOT_IB） */
@RestController
public class PortalIbCustomersController {
  private final IbPortalCustomersService service;

  public PortalIbCustomersController(IbPortalCustomersService service) {
    this.service = service;
  }

  @GetMapping("/api/portal/ib/customers")
  public Map<String, Object> customers(@RequestParam(required = false) String span, @RequestParam(required = false) String from,
      @RequestParam(required = false) String to, @RequestParam(required = false) String source, @RequestParam(required = false) String type) {
    // 第 6 批 B6-9g LB-2（AC-35-06 L17）：按开户时间；页面默认"全部"不带时间参数（LB-2 例外，同 L11）。crm-proto-gap-2 H2：来源、用户组（账号类型码）筛选
    return service.customers(PortalCustomerId.current(), span, from, to, source, type);
  }
}
