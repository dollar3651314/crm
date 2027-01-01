package app.crm.funds.withdraw;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.error.BizException;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 超管·出金设置（XT-05）：开关、单笔下限 / 上限、每日上限、补单限制时长、每分钟次数、改邮箱后禁止出金时长（B7-7）。 */
@RestController
@RequestMapping("/api/admin/settings/withdraw")
public class AdminWithdrawSettingsController {
  /** 三个金额字段按严格写法解析（crm-accept-fix#1，{@link app.crm.common.money.Amounts.Strict}） */
  public record Update(Boolean enabled, @tools.jackson.databind.annotation.JsonDeserialize(using = app.crm.common.money.Amounts.Strict.class) BigDecimal min, @tools.jackson.databind.annotation.JsonDeserialize(using = app.crm.common.money.Amounts.Strict.class) BigDecimal maxPerTx,
      @tools.jackson.databind.annotation.JsonDeserialize(using = app.crm.common.money.Amounts.Strict.class) BigDecimal maxPerDay,
      Integer makeupHoldHours, Integer ratePerMinute, Integer emailChangeHoldHours, String reason) {}

  private final WithdrawSettings settings;

  public AdminWithdrawSettingsController(WithdrawSettings settings) {
    this.settings = settings;
  }

  @GetMapping
  @RequiresPermission("XT-05")
  public WithdrawSettings.Snapshot get() {
    return settings.snapshot();
  }

  @PutMapping
  @RequiresPermission("XT-05")
  public WithdrawSettings.Snapshot put(@RequestBody(required = false) Update b, HttpServletRequest req) {
    if (b == null) throw new BizException(400, "BODY_REQUIRED", "请填写出金设置");
    AdminContext ctx = AdminContext.of(req);
    WithdrawSettings.Snapshot cur = settings.snapshot();
    return settings.update(
        b.enabled() == null ? cur.enabled() : b.enabled(),
        b.min() == null ? cur.min() : b.min(),
        b.maxPerTx() == null ? cur.maxPerTx() : b.maxPerTx(),
        b.maxPerDay() == null ? cur.maxPerDay() : b.maxPerDay(),
        b.makeupHoldHours() == null ? cur.makeupHoldHours() : b.makeupHoldHours(),
        b.ratePerMinute() == null ? cur.ratePerMinute() : b.ratePerMinute(),
        b.emailChangeHoldHours() == null ? cur.emailChangeHoldHours() : b.emailChangeHoldHours(),
        b.reason() == null ? "" : b.reason().strip(), ctx.staffId(), ctx.name(), ctx.ip());
  }
}
