package app.crm.recon.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.Perms;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import app.crm.recon.api.DailyReportRow;
import app.crm.recon.internal.DailyReportService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 后台：日报（第 3 批 B3-7，ZJ-02，按服务器日；统计卡随列表返回）。 */
@RestController
@RequestMapping("/api/admin/reports")
public class AdminDailyReportsController {
  private final DailyReportService service;

  public AdminDailyReportsController(DailyReportService service) {
    this.service = service;
  }

  @GetMapping("/daily")
  @RequiresPermission(Perms.ZJ_02)
  @DataScoped
  public Paging.Page<DailyReportRow> daily(@RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after, @RequestParam(required = false) String span,
      @RequestParam(required = false) String from, @RequestParam(required = false) String to, HttpServletRequest req) {
    return service.daily(AdminContext.of(req), size, after, span, from, to);
  }
}
