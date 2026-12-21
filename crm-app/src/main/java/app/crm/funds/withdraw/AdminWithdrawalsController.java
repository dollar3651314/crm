package app.crm.funds.withdraw;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 后台：资金管理·出金列表 / 详情（B4-1；路径写死，登记在 adminEndpoints.json）。 */
@RestController
@RequestMapping("/api/admin/funds/withdrawals")
public class AdminWithdrawalsController {
  private final WithdrawalPayoutService service;

  public AdminWithdrawalsController(WithdrawalPayoutService service) {
    this.service = service;
  }

  @GetMapping
  @RequiresPermission("KH-17")
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after, @RequestParam(required = false) String status,
      @RequestParam(required = false) String chain, @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to, HttpServletRequest req) {
    return service.adminList(AdminContext.of(req), size, after, status, chain, span, from, to);
  }

  @GetMapping("/{id}")
  @RequiresPermission("KH-17")
  public Map<String, Object> detail(@PathVariable long id, HttpServletRequest req) {
    // 数据范围在列表已经过滤；详情沿用同一套范围（看不到的按不存在）
    return service.adminDetail(id, AdminContext.of(req));
  }

  public record RefundReq(String reason, String manualCheckResult) {}

  /** B4-5：付款失败/关闭/不明满 24 小时且核实后，财务退回钱包（ZJ-05，★）。 */
  @PostMapping("/{id}/refund")
  @RequiresPermission("ZJ-05")
  public Map<String, Object> refund(@PathVariable long id, @RequestBody(required = false) RefundReq body,
      HttpServletRequest req) {
    RefundReq b = body == null ? new RefundReq(null, null) : body;
    return service.refund(id, b.reason(), b.manualCheckResult(), AdminContext.of(req));
  }
}
