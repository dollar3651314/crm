package app.crm.identity.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.common.param.SysParams;
import app.crm.common.web.ClientIp;
import app.crm.identity.internal.PortalAuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 设置 › 应急开关里的"注册"（原型 EMER 第一项；AC-01-06，XT-05 ★）。关掉后门户注册页显示原因、发不了验证码、交不了注册；已有客户照常登录。
 * 关要写原因（最多 200 字，就是给访客看的那句话），打开不用写；开关和原因都记高危审计。
 */
@RestController
@RequestMapping("/api/admin/register")
public class AdminRegisterSwitchController {
  private final PortalAuthService auth;
  private final Audit audit;

  public AdminRegisterSwitchController(PortalAuthService auth, Audit audit) {
    this.auth = auth;
    this.audit = audit;
  }

  /** 开关现在的样子：paused = 关着；reason = 关的原因（开着是空串） */
  public record Switch(boolean paused, String reason) {}

  @GetMapping("/switch")
  @RequiresPermission("XT-05")
  public Switch get() {
    String why = auth.registerPausedReason().orElse("");
    return new Switch(!why.isEmpty(), why);
  }

  @PostMapping("/switch")
  @RequiresPermission("XT-05")
  public Map<String, Object> set(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    boolean paused = body != null && Boolean.parseBoolean(String.valueOf(body.get("paused")));
    String reason = body == null || body.get("reason") == null ? "" : String.valueOf(body.get("reason")).strip();
    if (paused && reason.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "关掉注册要写原因（访客在注册页看到的就是这句话）");
    if (reason.length() > SysParams.MAX_LEN) throw new BizException(400, "REASON_TOO_LONG", "原因最多 " + SysParams.MAX_LEN + " 个字");
    String before = auth.registerPausedReason().orElse("");
    auth.setRegisterPaused(paused, reason, ctx.staffId());
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "系统", "sys_param", SysParams.REGISTER_PAUSED, paused ? "关闭注册" : "打开注册",
        Map.of("paused", !before.isEmpty()), Map.of("paused", paused), Map.of(), ClientIp.of(req), paused ? reason : (reason.isEmpty() ? null : reason), true));
    return Map.of("paused", paused, "reason", paused ? reason : "");
  }
}
