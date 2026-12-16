package app.crm.payment.deposit;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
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

  @GetMapping
  @RequiresPermission("XT-05")
  public Map<String, Object> get() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("enabled", service.enabled());
    m.put("reason", service.pauseReason());
    m.put("chains", DepositAddressService.CHAINS);
    return m;
  }

  @PutMapping
  @RequiresPermission("XT-05")
  public Map<String, Object> put(@RequestBody Toggle b, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    service.setEnabled(ctx.staffId(), ctx.name(), ctx.ip(), Boolean.TRUE.equals(b == null ? null : b.enabled()), b == null ? null : b.reason());
    return Map.of("enabled", service.enabled(), "reason", service.pauseReason());
  }
}
