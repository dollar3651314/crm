package app.crm.tradeacct.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.web.ClientIp;
import app.crm.tradeacct.internal.MtOpenService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台 MT5 开户单（B2-3）：列表、状态不明的人工核对（SP-04）、暂停开户开关。
 * 不明单只查 {@code user/get}，不重发；人工标结果也走这里并留审计。
 */
@RestController
@RequestMapping("/api/admin/mt/open")
public class AdminMtOpenController {
  private final MtOpenService open;
  private final Audit audit;

  public AdminMtOpenController(MtOpenService open, Audit audit) {
    this.open = open;
    this.audit = audit;
  }

  @GetMapping("/orders")
  @RequiresPermission("SP-01")
  public Map<String, Object> orders(@RequestParam(required = false) String status) {
    return Map.of("items", open.orders(status), "paused", open.paused());
  }

  @PostMapping("/orders/{id}/check")
  @RequiresPermission("SP-04")
  public Map<String, Object> check(@PathVariable long id, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    Map<String, Object> r = open.check(id);
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "MT5", "mt_open_order", String.valueOf(id), "核对开户结果",
        Map.of(), Map.of("status", r.get("status")), Map.of(), ClientIp.of(req), null, true));
    return r;
  }

  @PostMapping("/orders/{id}/manual")
  @RequiresPermission("SP-04")
  public Map<String, Object> manual(@PathVariable long id, @RequestBody Map<String, String> body, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    String status = body == null ? null : body.get("status");
    open.manual(id, status);
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "MT5", "mt_open_order", String.valueOf(id), "人工标开户结果",
        Map.of(), Map.of("status", status == null ? "" : status.toUpperCase()), Map.of("source", "人工核对"), ClientIp.of(req), null, true));
    return Map.of("ok", true);
  }

  @PostMapping("/pause")
  @RequiresPermission("SP-04")
  public Map<String, Object> pause(@RequestBody Map<String, Object> body, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    boolean paused = body != null && Boolean.parseBoolean(String.valueOf(body.get("paused")));
    String reason = body == null || body.get("reason") == null ? "" : String.valueOf(body.get("reason")).strip();
    open.setPaused(paused, ctx.staffId());
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "MT5", "sys_param", MtOpenService.PAUSE_KEY, paused ? "暂停开户" : "恢复开户",
        Map.of(), Map.of("paused", paused), Map.of(), ClientIp.of(req), reason.isEmpty() ? null : reason, true));
    return Map.of("paused", paused);
  }
}
