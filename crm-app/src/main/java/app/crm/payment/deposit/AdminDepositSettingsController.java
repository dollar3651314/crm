package app.crm.payment.deposit;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.error.BizException;
import app.crm.common.param.SysParams;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 超管·入金开关（SA-07、XT-05，★）。 */
@RestController
@RequestMapping("/api/admin/settings/deposit")
public class AdminDepositSettingsController {
  public record Toggle(Boolean enabled, String reason) {}

  private final DepositAddressService service;

  public AdminDepositSettingsController(DepositAddressService service) {
    this.service = service;
  }

  public record View(boolean enabled, String reason, java.util.List<String> chains) {}

  @GetMapping
  @RequiresPermission("XT-05")
  public View get() {
    return new View(service.enabled(), service.pauseReason(), DepositAddressService.CHAINS);
  }

  @PutMapping
  @RequiresPermission("XT-05")
  public View put(@RequestBody Toggle b, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    String reason = b == null || b.reason() == null ? "" : b.reason().strip();
    if (reason.length() > SysParams.MAX_LEN) throw new BizException(400, "REASON_TOO_LONG", "原因最多 " + SysParams.MAX_LEN + " 个字");
    service.setEnabled(ctx.staffId(), ctx.name(), ctx.ip(), Boolean.TRUE.equals(b == null ? null : b.enabled()), reason);
    return get();
  }
}
