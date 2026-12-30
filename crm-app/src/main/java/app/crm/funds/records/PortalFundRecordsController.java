package app.crm.funds.records;

import app.crm.identity.api.PortalCustomerId;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 门户「资金记录」（L16）和入金页"最近入金"（crm-funds-list#1）：只看自己的资金单，见 {@link FundRecordsService}。
 * 参数：span（today / 7d / 30d / all）或 from / to（服务器日，最长 12 个月），默认近 30 天；kind 类型、state 状态、q 搜索（交易哈希、MT5 账号；crm-proto-gap-2 H1）（都可空）。
 */
@RestController
@RequestMapping("/api/portal/fund-records")
public class PortalFundRecordsController {
  private final FundRecordsService service;

  public PortalFundRecordsController(FundRecordsService service) {
    this.service = service;
  }

  @GetMapping
  public Map<String, Object> list(@RequestParam(required = false) String span, @RequestParam(required = false) String from,
      @RequestParam(required = false) String to, @RequestParam(required = false) String kind,
      @RequestParam(required = false) String state, @RequestParam(required = false) String q) {
    return service.list(PortalCustomerId.current(), span, from, to, kind, state, q);
  }
}
