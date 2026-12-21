package app.crm.rebate.web;

import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import app.crm.admin.api.AdminContext;
import app.crm.rebate.internal.CommissionQuery;
import app.crm.rebate.internal.CommissionRecalc;
import jakarta.servlet.http.HttpServletRequest;
import app.crm.rebate.internal.SettlementQuery;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 后台：佣金明细（第 5 批 B5-2）、日结单（B5-3），FY-05；任务书 -3 B5-2、-4 B5-3"接口写死" */
@RestController
@RequestMapping("/api/admin/commission")
public class AdminCommissionController {
  private final CommissionQuery query;
  private final SettlementQuery settlements;
  private final CommissionRecalc recalc;

  public AdminCommissionController(CommissionQuery query, SettlementQuery settlements, CommissionRecalc recalc) {
    this.query = query;
    this.settlements = settlements;
    this.recalc = recalc;
  }

  /** B5-5：跳过·数据不完整的成交（R-11-19），佣金明细页"跳过"筛选 */
  @GetMapping("/skipped-deals")
  @RequiresPermission("FY-05")
  @NoDataScope("跳过的成交是返佣财务口径（FY-05 看全部），同佣金明细不按销售归属分")
  public Paging.Page<Map<String, Object>> skipped(@RequestParam(required = false) Long login, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after) {
    return recalc.skipped(login, size, after);
  }

  /** B5-5：重新计算一笔跳过的成交（FY-07 ★：二次确认 + 原因必填 + 审计；明细进点的那天的日结单，AC-11-64） */
  public record RecalcRequest(String reason, Boolean confirm) {}

  @PostMapping("/deals/{deal}/recalc")
  @RequiresPermission("FY-07")
  public Map<String, Object> recalc(@PathVariable long deal, @RequestBody(required = false) RecalcRequest body, HttpServletRequest req) {
    return recalc.recalc(AdminContext.of(req), deal, body == null ? null : body.reason(), body != null && Boolean.TRUE.equals(body.confirm()));
  }

  @GetMapping("/items")
  @RequiresPermission("FY-05")
  @NoDataScope("佣金明细是返佣财务口径（FY-05 给运营、财务看全部 IB 的佣金和日结），不按销售归属分；要不要按销售范围分已列给产品定")
  public Paging.Page<Map<String, Object>> items(@RequestParam(required = false) String from, @RequestParam(required = false) String to,
      @RequestParam(required = false) Long login, @RequestParam(required = false) Long deal, @RequestParam(required = false) String ibNo,
      @RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    return query.items(new CommissionQuery.Filter(from, to, login, deal, ibNo), size, after);
  }

  @GetMapping("/settlements")
  @RequiresPermission("FY-05")
  @NoDataScope("日结单是返佣财务口径（FY-05 给运营、财务看全部 IB 的佣金和日结），不按销售归属分；同佣金明细，要不要按销售范围分已列给产品定")
  public Paging.Page<Map<String, Object>> settlements(@RequestParam(required = false) String from, @RequestParam(required = false) String to,
      @RequestParam(required = false) String ibNo, @RequestParam(required = false) String status, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after) {
    return settlements.settlements(new SettlementQuery.Filter(from, to, ibNo, status), size, after);
  }
}
