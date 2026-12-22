package app.crm.funds.transfer;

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

/** 后台：划转记录、详情、财务标完成 / 标失败（KH-17 / ZJ-04，★ 人工处理）。 */
@RestController
@RequestMapping("/api/admin/funds/transfers")
public class AdminFundTransfersController {
  private final TransferService service;

  public AdminFundTransfersController(TransferService service) {
    this.service = service;
  }

  public record ReasonReq(String reason, Boolean confirm) {}

  @GetMapping
  @RequiresPermission("KH-17")
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after, @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to, HttpServletRequest req) {
    return service.list(AdminContext.of(req), size, after, span, from, to);
  }

  @GetMapping("/{id}")
  @RequiresPermission("KH-17")
  public Map<String, Object> detail(@PathVariable long id, HttpServletRequest req) {
    return service.detail(AdminContext.of(req), id);
  }

  @PostMapping("/{id}/mark-done")
  @RequiresPermission("ZJ-04")
  public Map<String, Object> markDone(@PathVariable long id, @RequestBody(required = false) ReasonReq body,
      HttpServletRequest req) {
    return service.markDone(AdminContext.of(req), id, reason(body));
  }

  @PostMapping("/{id}/mark-failed")
  @RequiresPermission("ZJ-04")
  public Map<String, Object> markFailed(@PathVariable long id, @RequestBody(required = false) ReasonReq body,
      HttpServletRequest req) {
    return service.markFailed(AdminContext.of(req), id, reason(body));
  }

  private static String reason(ReasonReq body) {
    if (body == null || !Boolean.TRUE.equals(body.confirm())) {
      throw new app.crm.common.error.BizException(400, "CONFIRM_REQUIRED", "请二次确认");
    }
    return body.reason();
  }
}
