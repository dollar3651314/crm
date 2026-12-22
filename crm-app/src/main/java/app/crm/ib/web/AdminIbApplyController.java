package app.crm.ib.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import app.crm.ib.internal.IbApplyService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台 IB 申请（第 5 批 B5-6；说明书 07）：客户档案"升级为 IB"三步向导（KH-14 发起）、IB 申请列表和审核页三步（SP-08）。
 * 通过 / 驳回 / 领取 / 撤回走审批中心的通用接口（{@code /api/admin/approvals/...}），这里不重复。
 */
@RestController
@RequestMapping("/api/admin/ib")
public class AdminIbApplyController {
  private final IbApplyService service;

  public AdminIbApplyController(IbApplyService service) {
    this.service = service;
  }

  /** 三步向导预填 + 按钮状态。parent 不传 = 客户的默认上级；传空串 = 成为顶级 */
  @GetMapping("/apply/preview")
  @RequiresPermission({"KH-14", "SP-08"})
  public Map<String, Object> preview(@RequestParam long customerId, @RequestParam(required = false) String parent,
      @RequestParam(required = false) Long planId, HttpServletRequest req) {
    return service.preview(AdminContext.of(req), customerId, parent, planId);
  }

  @PostMapping("/apply")
  @RequiresPermission("KH-14")
  public Map<String, Object> submit(@RequestBody IbApplyService.SubmitReq body, HttpServletRequest req) {
    return service.submit(AdminContext.of(req), body);
  }

  @NoDataScope("IB 申请列表：只有 IB 申请审核权限（运营、超管，数据范围全部）能看")
  @GetMapping("/applications")
  @RequiresPermission("SP-08")
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) String status, @RequestParam(required = false) String source,
      @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to,
      @RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    return service.list(status, source, span, from, to, size, after);
  }

  @GetMapping("/applications/{no}")
  @RequiresPermission({"SP-08", "KH-14"})
  public Map<String, Object> detail(@PathVariable String no, HttpServletRequest req) {
    return service.detail(AdminContext.of(req), no);
  }

  /** 审核人保存三步（领取人；rev 防并发覆盖） */
  @PutMapping("/applications/{no}/draft")
  @RequiresPermission("SP-08")
  public Map<String, Object> saveDraft(@PathVariable String no, @RequestBody IbApplyService.DraftReq body, HttpServletRequest req) {
    return service.saveDraft(AdminContext.of(req), no, body);
  }
}
