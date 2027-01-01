package app.crm.funds.withdraw;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.funds.transfer.TransferRejudgeService;
import app.crm.recon.api.ReconDiffs;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台：资金管理 › 对账差异 · 改判已完成（ZJ-06）："出金已退回钱包后 TopUP 又付了"（第 6 批 B6-5）；"MT5 有、crm 没完成"的划转单（第 6 批 B6-6，
 * 交给 {@link TransferRejudgeService}）。差异页的其余接口在 recon 的 AdminReconController。
 */
@RestController
public class AdminWithdrawalRejudgeController {
  private final WithdrawalRejudgeService service;
  private final TransferRejudgeService transfers;
  private final ReconDiffs diffs;

  public AdminWithdrawalRejudgeController(WithdrawalRejudgeService service, TransferRejudgeService transfers, ReconDiffs diffs) {
    this.service = service;
    this.transfers = transfers;
    this.diffs = diffs;
  }

  @PostMapping("/api/admin/recon/diffs/{id}/rejudge")
  @RequiresPermission("ZJ-06")
  public Map<String, Object> rejudge(@PathVariable long id, @RequestBody ReasonBody body, HttpServletRequest req) {
    String reason = body == null ? null : body.reason();
    // 按差异类型分派用普通读即可：两个服务第一步都核数据范围（ReconDiffs.findVisible），范围外的不管分到哪边都是同一个 404 + 越权访问（crm-batch-b#1）
    if (TransferRejudgeService.handles(diffs.find(id))) return transfers.rejudge(AdminContext.of(req), id, reason);
    return service.rejudge(AdminContext.of(req), id, reason);
  }

  public record ReasonBody(String reason) {}
}
