package app.crm.funds.transfer;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.error.BizException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 超管·划转 / 互转开关（XT-05，R-06-03）：设置 › 应急开关 的"划转 / 互转"一行（{@link TransferSettings}） */
@RestController
@RequestMapping("/api/admin/settings/transfer")
public class AdminTransferSettingsController {
  public record Update(Boolean enabled, String reason) {}

  private final TransferSettings settings;

  public AdminTransferSettingsController(TransferSettings settings) {
    this.settings = settings;
  }

  @GetMapping
  @RequiresPermission("XT-05")
  public TransferSettings.Snapshot get() {
    return settings.snapshot();
  }

  @PutMapping
  @RequiresPermission("XT-05")
  public TransferSettings.Snapshot put(@RequestBody(required = false) Update b, HttpServletRequest req) {
    if (b == null || b.enabled() == null) throw new BizException(400, "BODY_REQUIRED", "请写明打开还是关掉划转");
    AdminContext ctx = AdminContext.of(req);
    return settings.update(b.enabled(), b.reason(), ctx.staffId(), ctx.name(), ctx.ip());
  }
}
