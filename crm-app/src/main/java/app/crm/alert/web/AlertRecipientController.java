package app.crm.alert.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.Perms;
import app.crm.admin.api.RequiresPermission;
import app.crm.alert.internal.AlertRecipientService;
import app.crm.common.web.ClientIp;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 设置 › 提醒邮箱（D4-c）。全部要 XT-04（★，只有超管能分配）；安全类收件人只读，来自环境变量，
 * 页面只显示不改（技术方案 09 的 9.3）。
 */
@RestController
@RequestMapping("/api/admin/alert-recipients")
class AlertRecipientController {
  record AddReq(String category, String email) {}

  private final AlertRecipientService service;

  AlertRecipientController(AlertRecipientService service) {
    this.service = service;
  }

  @RequiresPermission(Perms.XT_04)
  @GetMapping
  Map<String, Object> list() {
    return service.view();
  }

  @RequiresPermission(Perms.XT_04)
  @PostMapping
  Map<String, Object> add(@RequestBody AddReq r, HttpServletRequest req) {
    return service.add(r.category(), r.email(), AdminContext.of(req), ClientIp.of(req));
  }

  @RequiresPermission(Perms.XT_04)
  @DeleteMapping("/{id}")
  Map<String, Object> delete(@PathVariable long id, HttpServletRequest req) {
    service.delete(id, AdminContext.of(req), ClientIp.of(req));
    return Map.of("ok", true);
  }

  @RequiresPermission(Perms.XT_04)
  @PostMapping("/{id}/retry")
  Map<String, Object> retry(@PathVariable long id, HttpServletRequest req) {
    return service.retry(id, AdminContext.of(req), ClientIp.of(req));
  }
}
