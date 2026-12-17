package app.crm.tradeacct.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.web.ClientIp;
import app.crm.common.web.Paging;
import app.crm.identity.api.PortalCustomerId;
import app.crm.tradeacct.internal.MtLeverageService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 门户改杠杆（B2-4）：提交进审批，查询自己的单，撤回还没人领取的待审单（AC-15-53）。
 * 列表每张单另给：{@code failReason}（失败的大白话原因分类 MT5_REFUSED / MANUAL，AC-15-06）、{@code rejectReason}（客服驳回写的原因，AC-15-04 b）、
 * {@code withdrawable}（待审且审批单还没人领取）、{@code reviewing}（待审但客服已领取或挂起：撤回按钮灰，写"客服已在处理"）。
 */
@RestController
@RequestMapping("/api/portal/leverage")
public class PortalLeverageController {
  private final MtLeverageService service;

  public PortalLeverageController(MtLeverageService service) {
    this.service = service;
  }

  public record Apply(long login, int leverage, String reason) {}

  @GetMapping
  public Map<String, Object> list() {
    Map<String, Object> m = new LinkedHashMap<>();
    // 🔴1：门户不给自增 id / LEV 单号，只给登录号、前后杠杆、状态、时间
    m.put("orders", service.orders(PortalCustomerId.current(), false, null, 50).stream().map(r -> {
      Map<String, Object> o = new LinkedHashMap<>();
      o.put("login", r.get("login"));
      o.put("from", r.get("from"));
      o.put("to", r.get("to"));
      o.put("status", r.get("status"));
      o.put("createdAt", r.get("createdAt"));
      o.put("finishedAt", r.get("finishedAt"));
      String st = String.valueOf(r.get("status"));
      String error = r.get("error") == null ? "" : String.valueOf(r.get("error"));
      o.put("failReason", "REFUSED".equals(st) ? (error.startsWith("MT5_REFUSED") ? "MT5_REFUSED" : "MANUAL") : null);
      o.put("rejectReason", "REJECTED".equals(st) ? r.get("rejectReason") : null);
      boolean pending = "PENDING".equals(st);
      o.put("withdrawable", pending && "PENDING".equals(r.get("approvalStatus")));
      o.put("reviewing", pending && !"PENDING".equals(r.get("approvalStatus")));
      return o;
    }).toList());
    return m;
  }

  @PostMapping
  public Map<String, Object> apply(@RequestBody Apply req, HttpServletRequest http) {
    Map<String, Object> r = service.apply(PortalCustomerId.current(), req.login(), req.leverage(), req.reason(), ClientIp.of(http));
    // 🔴1：提交结果只给前后杠杆和状态，不回 orderId / orderNo / approvalId
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("from", r.get("from"));
    m.put("to", r.get("to"));
    // 档位内直接改（R-15-01），档位外等审核
    boolean direct = Boolean.TRUE.equals(r.get("direct"));
    m.put("status", direct ? "PROCESSING" : "PENDING");
    m.put("message", direct ? "已提交，正在修改" : "已提交，等待审核");
    return m;
  }

  /** 撤回这个账号待审的改杠杆单（AC-15-53）：没人领取才能撤；客服已领取 409 NOT_WITHDRAWABLE；没有待审的单 / 别人的账号 404 */
  @PostMapping("/{login}/withdraw")
  public Map<String, Object> withdraw(@PathVariable long login, HttpServletRequest http) {
    service.withdraw(PortalCustomerId.current(), login, ClientIp.of(http));
    return Map.of("ok", true, "message", "已撤回");
  }
}

/** 后台改杠杆单（B2-4）：列表 SP-03 可看；状态不明人工核对 / 标结果要 SP-09。 */
@RestController
@RequestMapping("/api/admin/mt/leverage")
class AdminLeverageController {
  private final MtLeverageService service;
  private final Audit audit;

  AdminLeverageController(MtLeverageService service, Audit audit) {
    this.service = service;
    this.audit = audit;
  }

  @NoDataScope("改杠杆单：审批/核对队列按单据状态取，审核人不按客户数据范围")
  @GetMapping("/orders")
  @RequiresPermission("SP-03")
  public Paging.Page<Map<String, Object>> orders(@RequestParam(required = false) String status, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after) {
    Paging p = Paging.of(size, after);
    // #46 审查：首页待办"改杠杆单 N 张待人工核对"带 ?status=MANUAL 进来，只列待人工的（和开户单一样）
    List<Map<String, Object>> rows = service.adminOrders(status, p, p.fetch());
    boolean more = rows.size() > p.size();
    List<Map<String, Object>> items = more ? rows.subList(0, p.size()) : rows;
    // 游标是 Paging 的"毫秒_编号"（以前只回 id，第 2 页 400）
    String next = null;
    if (more && !items.isEmpty()) {
      Map<String, Object> last = items.get(items.size() - 1);
      next = new Paging.Cursor((java.time.LocalDateTime) last.get("createdAt"), ((Number) last.get("id")).longValue()).encode();
    }
    return new Paging.Page<>(items, service.countOrders(status), p.size(), next, Map.of("manual", service.countStatus("MANUAL"), "unknown", service.countStatus("UNKNOWN")));
  }

  @PostMapping("/orders/{id}/check")
  @RequiresPermission("SP-09")
  public Map<String, Object> check(@PathVariable long id, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    Map<String, Object> r = service.check(id);
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "风控", "mt_leverage_order", String.valueOf(id), "核对改杠杆结果",
        Map.of(), Map.of("status", r.get("status")), Map.of(), ClientIp.of(req), null, true));
    return r;
  }

  @PostMapping("/orders/{id}/manual")
  @RequiresPermission("SP-09")
  public Map<String, Object> manual(@PathVariable long id, @RequestBody Map<String, String> body, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    String status = body == null ? null : body.get("status");
    // SP-04 / SP-09 是 ★：原因必填、写进审计（后台 MT5 页面第 2 批加，和页面同一条规则）
    String reason = body == null || body.get("reason") == null ? "" : body.get("reason").strip();
    if (reason.isEmpty()) throw new app.crm.common.error.BizException(400, "REASON_REQUIRED", "人工标结果要写原因");
    service.manual(id, status);
    audit.write(new Entry(Actor.staff(ctx.staffId(), ctx.name()), "风控", "mt_leverage_order", String.valueOf(id), "人工标改杠杆结果",
        Map.of(), Map.of("status", status == null ? "" : status.toUpperCase()), Map.of(), ClientIp.of(req), reason, true));
    return Map.of("ok", true);
  }
}
