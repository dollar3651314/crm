package app.crm.recon.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import app.crm.recon.internal.ReconBatchService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台：资金管理 › 对账差异 上方的对账批次（第 6 批 B6-3，W⑬-1 第 3 步；看 ZJ-09，只读）。数据范围见 {@link ReconBatchService}。
 * 重跑（{@code POST .../batches/{day}/{party}/rerun}）记在待统一修复清单，现在用 {@code crm nightly rerun <D> --from 3}。
 */
@RestController
@RequestMapping("/api/admin/recon/batches")
public class AdminReconBatchController {
  private final ReconBatchService service;

  public AdminReconBatchController(ReconBatchService service) {
    this.service = service;
  }

  @GetMapping
  @RequiresPermission("ZJ-09")
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after,
      HttpServletRequest req) {
    return service.list(AdminContext.of(req), size, after);
  }
}
