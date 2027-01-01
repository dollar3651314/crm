package app.crm.rebate.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import app.crm.rebate.internal.Cells.Cap;
import app.crm.rebate.internal.Cells.Cell;
import app.crm.rebate.internal.Cells.Rate;
import app.crm.rebate.internal.RebateService;
import app.crm.rebate.internal.RebateService.ChainInput;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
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
 * 后台：返佣方案与链路额度（第 5 批 B5-1；任务书 -3 写死的接口 + 页面要的几个读接口，PR 说明"超出要求"里列了）。
 * 权限：方案 FY-01、链路额度 FY-02、应用到 IB FY-03；复核走审批中心（FY-04），复核页的改前改后读 {@code /reviews/{approvalNo}}。
 */
@RestController
@RequestMapping("/api/admin/rebate")
public class AdminRebateController {
  private final RebateService service;

  public AdminRebateController(RebateService service) {
    this.service = service;
  }

  /** 一格上限（页面一行） */
  public record CellBody(String group, String symbolGroup, String symbol, @tools.jackson.databind.annotation.JsonDeserialize(using = app.crm.common.money.Amounts.Strict.class) BigDecimal cap) {}

  /** 一格一人的每手额度；rate 为空 = 没填 */
  public record RateBody(String group, String symbolGroup, String symbol, long ib, @tools.jackson.databind.annotation.JsonDeserialize(using = app.crm.common.money.Amounts.Strict.class) BigDecimal rate) {}

  public record ChainBody(long bottomIbId, List<RateBody> rates) {}

  public record CreateBody(String name, List<CellBody> cells) {}

  public record DraftBody(List<CellBody> cells) {}

  public record SubmitBody(List<CellBody> cells, String reason, List<ChainBody> chains) {}

  public record ApplyBody(Long topIbId, String reason, List<ChainBody> chains) {}

  public record QuotaBody(String reason, List<RateBody> rates) {}

  static List<Cap> caps(List<CellBody> in) {
    if (in == null) return null;
    List<Cap> out = new ArrayList<>();
    for (CellBody c : in) out.add(c == null ? null : new Cap(new Cell(c.group(), c.symbolGroup(), c.symbol()), c.cap()));
    return out;
  }

  static List<Rate> rates(List<RateBody> in) {
    List<Rate> out = new ArrayList<>();
    if (in == null) return out;
    for (RateBody r : in) out.add(r == null ? null : new Rate(new Cell(r.group(), r.symbolGroup(), r.symbol()), r.ib(), r.rate()));
    return out;
  }

  static List<ChainInput> chains(List<ChainBody> in) {
    List<ChainInput> out = new ArrayList<>();
    if (in == null) return out;
    for (ChainBody c : in) out.add(c == null ? null : new ChainInput(c.bottomIbId(), rates(c.rates())));
    return out;
  }

  /** 读接口：返佣四个权限点（方案、链路额度、应用方案、复核）任一即可看（Amos 2026-12-20 定）；写接口照旧只认自己那一个 */
  @GetMapping("/plans")
  @RequiresPermission({"FY-01", "FY-02", "FY-03", "FY-04"})
  @NoDataScope("返佣方案是公司级配置，不属于哪位客户、不按销售归属分")
  public Paging.Page<Map<String, Object>> plans(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    return service.plans(size, after);
  }

  @GetMapping("/plans/{planId}")
  @RequiresPermission({"FY-01", "FY-02", "FY-03", "FY-04"})
  public Map<String, Object> plan(@PathVariable long planId) {
    return service.detail(planId);
  }

  @GetMapping("/plans/{planId}/chains")
  @RequiresPermission({"FY-01", "FY-02", "FY-03", "FY-04"})
  @NoDataScope("方案的 IB 链是返佣配置（运营按方案看全部链），不按销售归属分；IB 客户资料不在这里出")
  public Paging.Page<Map<String, Object>> chains(@PathVariable long planId, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after, @RequestParam(required = false) String q, @RequestParam(required = false) String span,
      @RequestParam(required = false) String from, @RequestParam(required = false) String to) {
    // 第 6 批 B6-9g LB-2（AC-35-06 L21）：按额度生效时间；页面默认"全部"不带时间参数（LB-2 例外，同 L11）
    return service.chains(planId, size, after, q, span, from, to);
  }

  @GetMapping("/plans/{planId}/apply-preview")
  @RequiresPermission("FY-03")
  public Map<String, Object> applyPreview(@PathVariable long planId, @RequestParam long topIbId) {
    return service.applyPreview(planId, topIbId);
  }

  @GetMapping("/options")
  @RequiresPermission({"FY-01", "FY-02", "FY-03", "FY-04"})
  public Map<String, Object> options() {
    return service.options();
  }

  @GetMapping("/reviews/{approvalNo}")
  @RequiresPermission("FY-04")
  public Map<String, Object> review(@PathVariable String approvalNo) {
    return service.review(approvalNo);
  }

  @PostMapping("/plans")
  @RequiresPermission("FY-01")
  public Map<String, Object> create(@RequestBody CreateBody body, HttpServletRequest req) {
    long id = service.create(AdminContext.of(req), body.name(), caps(body.cells()));
    return service.detail(id);
  }

  @PutMapping("/plans/{planId}/draft")
  @RequiresPermission("FY-01")
  public Map<String, Object> draft(@PathVariable long planId, @RequestBody DraftBody body, HttpServletRequest req) {
    service.saveDraft(AdminContext.of(req), planId, caps(body.cells()));
    return service.detail(planId);
  }

  @PostMapping("/plans/{planId}/submit")
  @RequiresPermission("FY-01")
  public Map<String, Object> submit(@PathVariable long planId, @RequestBody SubmitBody body, HttpServletRequest req) {
    return service.submit(AdminContext.of(req), planId, caps(body.cells()), body.reason(), chains(body.chains()));
  }

  @PostMapping("/plans/{planId}/apply")
  @RequiresPermission("FY-03")
  public Map<String, Object> apply(@PathVariable long planId, @RequestBody ApplyBody body, HttpServletRequest req) {
    return service.apply(AdminContext.of(req), planId, body.topIbId(), body.reason(), chains(body.chains()));
  }

  @PostMapping("/chains/{bottomIbId}/quota")
  @RequiresPermission("FY-02")
  public Map<String, Object> quota(@PathVariable long bottomIbId, @RequestBody QuotaBody body, HttpServletRequest req) {
    return service.submitQuota(AdminContext.of(req), bottomIbId, body.reason(), rates(body.rates()));
  }
}
