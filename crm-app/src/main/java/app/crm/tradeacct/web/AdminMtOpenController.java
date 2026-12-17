package app.crm.tradeacct.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.web.ClientIp;
import app.crm.common.web.Paging;
import app.crm.tradeacct.internal.MtOpenService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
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

  @NoDataScope("开户单：审批/核对队列按单据状态取，审核人不按客户数据范围")
  @GetMapping("/orders")
  @RequiresPermission("SP-01")
  public Paging.Page<Map<String, Object>> orders(@RequestParam(required = false) String status, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after) {
    Paging p = Paging.of(size, after);
    List<Map<String, Object>> rows = open.orders(status, p, p.fetch());
    boolean more = rows.size() > p.size();
    List<Map<String, Object>> items = more ? rows.subList(0, p.size()) : rows;
    // 游标是 Paging 的"毫秒_编号"（以前只回 id，第 2 页 400）
    String next = null;
    if (more && !items.isEmpty()) {
      Map<String, Object> last = items.get(items.size() - 1);
      next = new Paging.Cursor((java.time.LocalDateTime) last.get("createdAt"), ((Number) last.get("id")).longValue()).encode();
    }
    return new Paging.Page<>(items, open.countOrders(status), p.size(), next,
        Map.of("paused", open.manualPaused(), "connected", open.gatewayConnected(), "manual", open.countOrders("MANUAL"), "unknown", open.countOrders("UNKNOWN")));
  }

  @PostMapping("/orders/{id}/check")
  @RequiresPermission("SP-04")
  public Map<String, Object> check(@PathVariable long id, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    Map<String, Object> r = open.check(id);
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "风控", "mt_open_order", String.valueOf(id), "核对开户结果",
        Map.of(), Map.of("status", r.get("status")), Map.of(), ClientIp.of(req), null, true));
    return r;
  }

  @PostMapping("/orders/{id}/manual")
  @RequiresPermission("SP-04")
  public Map<String, Object> manual(@PathVariable long id, @RequestBody Map<String, String> body, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    String status = body == null ? null : body.get("status");
    // SP-04 / SP-09 是 ★：原因必填、写进审计（后台 MT5 页面第 2 批加，和页面同一条规则）
    String reason = body == null || body.get("reason") == null ? "" : body.get("reason").strip();
    if (reason.isEmpty()) throw new app.crm.common.error.BizException(400, "REASON_REQUIRED", "人工标结果要写原因");
    open.manual(id, status);
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "风控", "mt_open_order", String.valueOf(id), "人工标开户结果",
        Map.of(), Map.of("status", status == null ? "" : status.toUpperCase()), Map.of("source", "人工核对"), ClientIp.of(req), reason, true));
    return Map.of("ok", true);
  }

  /** 设置 › 应急开关读"开户"现在开着还是关着（XT-05；原来只在开户单列表的统计里给，要 SP-01） */
  @GetMapping("/pause")
  @RequiresPermission("XT-05")
  public PauseState pauseState() {
    return new PauseState(open.manualPaused());
  }

  /** 开户的应急开关：paused = 关着（暂停自动开户） */
  public record PauseState(boolean paused) {}

  @PostMapping("/pause")
  @RequiresPermission("XT-05")
  public Map<String, Object> pause(@RequestBody Map<String, Object> body, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    boolean paused = body != null && Boolean.parseBoolean(String.valueOf(body.get("paused")));
    String reason = body == null || body.get("reason") == null ? "" : String.valueOf(body.get("reason")).strip();
    if (reason.isEmpty()) throw new app.crm.common.error.BizException(400, "REASON_REQUIRED", "暂停/恢复开户要写原因");
    open.setPaused(paused, ctx.staffId());
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "风控", "sys_param", MtOpenService.PAUSE_KEY, paused ? "暂停开户" : "恢复开户",
        Map.of(), Map.of("paused", paused), Map.of("reason", reason), ClientIp.of(req), reason, true));
    return Map.of("paused", paused);
  }
}
