package app.crm.funds.transfer;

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
 * 后台客户档案"划转 / 互转"块（B6-11c，KH-17；说明书 06-划转与互转-3 的 R-06-21～30）。KH-17 只守这两个带客户号的接口（R-06-22、23）；
 * 资金管理的全局划转列表、单子详情守 ZJ-01（{@link AdminFundTransfersController}，B6-12）。只看不处理。
 */
@RestController
@RequestMapping("/api/admin/customers/{id}/transfers")
public class AdminCustomerTransfersController {
  private final CustomerTransfersService service;

  public AdminCustomerTransfersController(CustomerTransfersService service) {
    this.service = service;
  }

  @GetMapping
  @RequiresPermission("KH-17")
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@PathVariable long id, @RequestParam(required = false) Integer size, @RequestParam(required = false) String after,
      @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to,
      @RequestParam(required = false) String type, @RequestParam(required = false) String status, @RequestParam(required = false) String q, HttpServletRequest req) {
    return service.list(AdminContext.of(req), id, size, after, span, from, to, type, status, q);
  }

  /** 按单号看详情（R-06-26 网址带单号；互转子单号打开父单） */
  @GetMapping("/no/{txNo}")
  @RequiresPermission("KH-17")
  public Map<String, Object> detailByNo(@PathVariable long id, @PathVariable String txNo, HttpServletRequest req) {
    return service.detailByNo(AdminContext.of(req), id, txNo);
  }

  @GetMapping("/{txId}")
  @RequiresPermission("KH-17")
  public Map<String, Object> detail(@PathVariable long id, @PathVariable long txId, HttpServletRequest req) {
    return service.detail(AdminContext.of(req), id, txId);
  }
}
