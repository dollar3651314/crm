package app.crm.customer.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import app.crm.customer.internal.CustomerActionsService;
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
 * 第 6 批 B6-11b 客户档案：备注（KH-10）、禁用 / 解禁客户（KH-12★）。每个接口先核这位客户在数据范围内（范围外 404 + 越权访问）。
 * 解禁（R-01-16）和解禁弹窗要的禁用信息：原型、说明书在 agents main 0a9adf0（#379，Amos 12-22 已合）。
 */
@RestController
@RequestMapping("/api/admin/customers")
public class CustomerActionsController {
  public record NoteReq(String content) {}

  public record ReasonReq(String reason) {}

  private final CustomerActionsService service;

  public CustomerActionsController(CustomerActionsService service) {
    this.service = service;
  }

  @GetMapping("/{id}/notes")
  @RequiresPermission("KH-10")
  @DataScoped
  public Paging.Page<Map<String, Object>> notes(@PathVariable long id, @RequestParam(required = false) Integer size, @RequestParam(required = false) String after,
      HttpServletRequest req) {
    return service.notes(AdminContext.of(req), id, Paging.of(size, after));
  }

  @PostMapping("/{id}/notes")
  @RequiresPermission("KH-10")
  public Map<String, Object> addNote(@PathVariable long id, @RequestBody NoteReq body, HttpServletRequest req) {
    service.checkVisible(AdminContext.of(req), id, "POST /api/admin/customers/{id}/notes");
    return service.addNote(AdminContext.of(req), id, body == null ? null : body.content());
  }

  @PostMapping("/{id}/disable")
  @RequiresPermission("KH-12")
  public Map<String, Object> disable(@PathVariable long id, @RequestBody ReasonReq body, HttpServletRequest req) {
    service.checkVisible(AdminContext.of(req), id, "POST /api/admin/customers/{id}/disable");
    return service.disable(AdminContext.of(req), id, body == null ? null : body.reason());
  }

  @GetMapping("/{id}/disable-info")
  @RequiresPermission("KH-12")
  public Map<String, Object> disableInfo(@PathVariable long id, HttpServletRequest req) {
    service.checkVisible(AdminContext.of(req), id, "GET /api/admin/customers/{id}/disable-info");
    return service.disableInfo(id);
  }

  @PostMapping("/{id}/enable")
  @RequiresPermission("KH-12")
  public Map<String, Object> enable(@PathVariable long id, @RequestBody ReasonReq body, HttpServletRequest req) {
    service.checkVisible(AdminContext.of(req), id, "POST /api/admin/customers/{id}/enable");
    return service.enable(AdminContext.of(req), id, body == null ? null : body.reason());
  }
}
