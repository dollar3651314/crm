package app.crm.recon.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import app.crm.recon.internal.ReconDiffService;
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
 * 后台：资金管理 › 对账差异（第 6 批 B6-3；看 ZJ-09，处理 ZJ-06 高危）。领取、放回、认领、标已处理都记审计、标高危；
 * 从差异发起扣回调账走现成的 {@code POST /api/admin/funds/adjustments}（ZJ-07，带差异编号）。
 */
@RestController
@RequestMapping("/api/admin/recon/diffs")
public class AdminReconController {
  private final ReconDiffService service;

  public AdminReconController(ReconDiffService service) {
    this.service = service;
  }

  @GetMapping
  @RequiresPermission("ZJ-09")
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after,
      @RequestParam(required = false) String status, @RequestParam(required = false) String party, @RequestParam(required = false) String type,
      @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to,
      @RequestParam(required = false) String q, @RequestParam(required = false) String day, HttpServletRequest req) {
    return service.list(AdminContext.of(req), size, after, status, party, type, span, from, to, q, day);
  }

  @PostMapping("/{id}/claim")
  @RequiresPermission("ZJ-06")
  public Map<String, Object> claim(@PathVariable long id, HttpServletRequest req) {
    return service.claim(AdminContext.of(req), id);
  }

  @PostMapping("/{id}/release")
  @RequiresPermission("ZJ-06")
  public Map<String, Object> release(@PathVariable long id, HttpServletRequest req) {
    return service.release(AdminContext.of(req), id);
  }

  @PostMapping("/{id}/acknowledge")
  @RequiresPermission("ZJ-06")
  public Map<String, Object> acknowledge(@PathVariable long id, @RequestBody ReasonBody body, HttpServletRequest req) {
    return service.acknowledge(AdminContext.of(req), id, body == null ? null : body.reason());
  }

  @PostMapping("/{id}/close")
  @RequiresPermission("ZJ-06")
  public Map<String, Object> close(@PathVariable long id, @RequestBody ReasonBody body, HttpServletRequest req) {
    return service.close(AdminContext.of(req), id, body == null ? null : body.reason());
  }

  public record ReasonBody(String reason) {}
}
