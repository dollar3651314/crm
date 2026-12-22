package app.crm.payment.deposit;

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

/** 后台：资金管理 · 入金回调待财务（AC-04-07；ZJ-03）。 */
@RestController
@RequestMapping("/api/admin/funds/deposit-exceptions")
public class AdminDepositExceptionsController {
  private final DepositExceptionService service;

  public AdminDepositExceptionsController(DepositExceptionService service) {
    this.service = service;
  }

  @GetMapping
  @RequiresPermission("ZJ-03")
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after, @RequestParam(required = false) String status, @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to, HttpServletRequest req) {
    return service.list(AdminContext.of(req), size, after, status, span, from, to);
  }

  @PostMapping("/{id}/claim")
  @RequiresPermission("ZJ-03")
  public Map<String, Object> claim(@PathVariable long id, HttpServletRequest req) {
    return service.claim(AdminContext.of(req), id);
  }

  @PostMapping("/{id}/not-credit")
  @RequiresPermission("ZJ-03")
  public Map<String, Object> notCredit(@PathVariable long id, @RequestBody NoteBody body, HttpServletRequest req) {
    service.notCredit(AdminContext.of(req), id, body.reason());
    return Map.of("id", id, "financeStatus", "NOT_CREDITED");
  }

  @PostMapping("/{id}/adjustment")
  @RequiresPermission("ZJ-03")
  public Map<String, Object> adjustment(@PathVariable long id, @RequestBody NoteBody body, HttpServletRequest req) {
    long fundTxId = service.createAdjustment(AdminContext.of(req), id, body.reason());
    return Map.of("id", id, "financeStatus", "ADJUSTED", "adjustmentFundTxId", fundTxId);
  }

  public record NoteBody(String reason) {}
}
