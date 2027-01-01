package app.crm.recon.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.error.BizException;
import app.crm.recon.internal.RestoreOrphanService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台：资金管理 › 恢复核对 ›「恢复后孤儿差异」块（第 7 批 B7-5，R-43-08；权限点 ZJ-06 同恢复核对页；登记在 adminEndpoints.json）。
 * 导入 TopUP 付款清单、比对到账；差异的领取、扣回、补单、标已处理照旧在差异页（B6-3）。
 */
@RestController
@RequestMapping("/api/admin/funds/restore-check/orphans")
public class AdminRestoreOrphanController {
  private final RestoreOrphanService service;
  /**
   * 正在导入的员工（crm-a-batch#1#6：每个账号同时只能有一个上传在进行，后台这个导入也算）。
   * 只在这一个 crm-app 实例里有效（内存集合，crm-a-batch#1#11 / #304 复审 🟢3）：现在生产是单实例；以后多实例时同一员工打到两个实例还能各传一个，要换成 Redis 键或库里的锁
   */
  private final Set<Long> importing = ConcurrentHashMap.newKeySet();

  public AdminRestoreOrphanController(RestoreOrphanService service) {
    this.service = service;
  }

  @GetMapping
  @RequiresPermission("ZJ-06")
  @DataScoped
  public Map<String, Object> page(HttpServletRequest req) {
    return service.page(AdminContext.of(req));
  }

  public record ImportReq(String fileName, String content) {}

  /** 导入 TopUP 后台导出的付款清单（CSV 原文，最大 2 MB；★ 导入记高危审计） */
  @PostMapping("/import")
  @RequiresPermission("ZJ-06")
  @DataScoped
  public Map<String, Object> importPayouts(@RequestBody(required = false) ImportReq body, HttpServletRequest req) {
    ImportReq b = body == null ? new ImportReq(null, null) : body;
    AdminContext ctx = AdminContext.of(req);
    // 同一个员工同时只导入一份（crm-a-batch#1#6）：第二个立刻 409，不排队。请求体此前已由 Nginx 整个收下（2 MB 以内、全站同时 2 个），
    // 这里管的是同一个人在两个标签页同时点导入、同时占着导入处理
    if (!importing.add(ctx.staffId())) throw new BizException(409, "UPLOAD_IN_PROGRESS", "上一次导入还没完成，请等它结束再导入");
    try {
      return service.importPayouts(ctx, b.fileName(), b.content());
    } finally {
      importing.remove(ctx.staffId());
    }
  }

  /** 比对恢复点之后的 TopUP 到账（按天拉全部客户） */
  @PostMapping("/scan-arrivals")
  @RequiresPermission("ZJ-06")
  @DataScoped
  public Map<String, Object> scanArrivals(HttpServletRequest req) {
    return service.scanArrivals(AdminContext.of(req));
  }

  /** 比对恢复点之后的 MT5 余额成交（B7-5 ②：只读夜间链整天补拉的结果，没拉完的天列出来） */
  @PostMapping("/scan-deals")
  @RequiresPermission("ZJ-06")
  @DataScoped
  public Map<String, Object> scanDeals(HttpServletRequest req) {
    return service.scanDeals(AdminContext.of(req));
  }
}
