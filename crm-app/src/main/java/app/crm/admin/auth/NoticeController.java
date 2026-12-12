package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.LoginOnly;
import app.crm.common.web.Paging;
import app.crm.common.web.Paging.Page;
import app.crm.notify.api.Notices;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 通知中心（L23，顶栏铃铛；说明书 32 的 TZ-8、TZ-9；第 1 批 D3a）。登录了就能用（每位员工都有自己的通知中心，说明书 16），只看自己的。
 * 测试管理员（只在测试环境，员工号 0）不在允许列表里，调这些接口 403。
 */
@RestController
@LoginOnly
class NoticeController {
  private final Notices notices;

  NoticeController(Notices notices) {
    this.notices = notices;
  }

  @NoDataScope("站内信按收件员工本人过滤（staff_id = 自己），与客户数据范围无关")
  @GetMapping("/api/admin/notices")
  Page<Map<String, Object>> list(@RequestParam(required = false) String type, @RequestParam(required = false) String read,
      @RequestParam(required = false) String q, @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to,
      @RequestParam(required = false) String sort, @RequestParam(required = false) Integer size, @RequestParam(required = false) String after,
      HttpServletRequest req) {
    return notices.list(AdminContext.of(req).staffId(), new Notices.Query(type, read, q, span, from, to, sort), Paging.of(size, after));
  }

  @GetMapping("/api/admin/notices/badge")
  Map<String, Object> badge(HttpServletRequest req) {
    return Map.of("unread", notices.unread(AdminContext.of(req).staffId()));
  }

  @PostMapping("/api/admin/notices/{id}/read")
  Map<String, Object> read(@PathVariable long id, HttpServletRequest req) {
    notices.markRead(AdminContext.of(req).staffId(), id);
    return Map.of("ok", true);
  }

  @PostMapping("/api/admin/notices/read-all")
  Map<String, Object> readAll(HttpServletRequest req) {
    return Map.of("marked", notices.readAll(AdminContext.of(req).staffId()));
  }
}
