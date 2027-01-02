package app.crm.ib.web;

import app.crm.ib.internal.IbOverviewService;
import app.crm.identity.api.PortalCustomerId;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 门户 IB 首页概览（界面改版 PR2）：本月佣金、近 14 天每日佣金、本月入金、本月手数较上月、名下账号数；只看自己链上，不是 IB 回 404 NOT_IB */
@RestController
public class PortalIbOverviewController {
  private final IbOverviewService service;

  public PortalIbOverviewController(IbOverviewService service) {
    this.service = service;
  }

  @GetMapping("/api/portal/ib/overview")
  public Map<String, Object> overview() {
    return service.overview(PortalCustomerId.current());
  }
}
