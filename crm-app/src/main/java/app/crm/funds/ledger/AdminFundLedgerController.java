package app.crm.funds.ledger;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台资金管理「全部流水」「入金」（L2；crm-funds-list#1）：看要 ZJ-01（看资金流水，同划转、出金列表），数据范围按客户的销售。
 * 只读；入金同号不同额的处理照旧在「入金回调待财务」（ZJ-03）。
 */
@RestController
@RequestMapping("/api/admin/funds/ledger")
public class AdminFundLedgerController {
  private final FundLedgerService service;

  public AdminFundLedgerController(FundLedgerService service) {
    this.service = service;
  }

  @GetMapping
  @RequiresPermission("ZJ-01")
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after,
      @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to,
      @RequestParam(required = false) String type, @RequestParam(required = false) String status, @RequestParam(required = false) String q,
      HttpServletRequest req) {
    return service.list(AdminContext.of(req), size, after, span, from, to, type, status, q);
  }

  @GetMapping("/{id}")
  @RequiresPermission("ZJ-01")
  public Map<String, Object> detail(@PathVariable long id, HttpServletRequest req) {
    return service.detail(AdminContext.of(req), id);
  }
}
