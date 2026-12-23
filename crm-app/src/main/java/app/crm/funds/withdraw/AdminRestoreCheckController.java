package app.crm.funds.withdraw;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台：资金管理 › 恢复核对（第 7 批 B7-3；权限点 ZJ-06，任务书 -5 Q4 复用；登记在 adminEndpoints.json）。
 * 看、下结论都要 ZJ-06；数据范围照出金列表（看不到的单按不存在）。
 */
@RestController
@RequestMapping("/api/admin/funds/restore-check")
public class AdminRestoreCheckController {
  private final RestoreCheckService service;

  public AdminRestoreCheckController(RestoreCheckService service) {
    this.service = service;
  }

  @GetMapping
  @RequiresPermission("ZJ-06")
  @DataScoped
  public Map<String, Object> page(HttpServletRequest req) {
    return service.page(AdminContext.of(req));
  }

  public record VerdictReq(String verdict, String topupRef, String checkedAt, String txHash, String note) {}

  /** 待财务确认的出金下结论：PAID / FAILED / RESEND（★ 核对结论） */
  @PostMapping("/withdrawals/{id}/verdict")
  @RequiresPermission("ZJ-06")
  public Map<String, Object> verdict(@PathVariable long id, @RequestBody(required = false) VerdictReq body, HttpServletRequest req) {
    VerdictReq b = body == null ? new VerdictReq(null, null, null, null, null) : body;
    return service.verdict(id, b.verdict(), b.topupRef(), b.checkedAt(), b.txHash(), b.note(), AdminContext.of(req));
  }

  public record CheckReq(String note) {}

  /** 其他几类（审批中 / 等执行 / 划转）标已核对（★ 核对结论，只记录不改单） */
  @PostMapping("/items/{id}/checked")
  @RequiresPermission("ZJ-06")
  public Map<String, Object> checked(@PathVariable long id, @RequestBody(required = false) CheckReq body, HttpServletRequest req) {
    return service.markChecked(id, body == null ? null : body.note(), AdminContext.of(req));
  }
}
