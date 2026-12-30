package app.crm.rebate.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.time.ServerTime;
import app.crm.common.web.Paging;
import app.crm.rebate.internal.CommissionQuery;
import app.crm.rebate.internal.CommissionRecalc;
import app.crm.rebate.internal.CommissionWithdrawalReview;
import app.crm.rebate.internal.CommissionWithdrawalService;
import app.crm.rebate.internal.SettlementQuery;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 后台：佣金明细（第 5 批 B5-2）、日结单（B5-3），FY-05；提佣单列表、提佣审批核对（B5-4），SP-07；任务书 -3 B5-2、-4 B5-3 / B5-4"接口写死" */
@RestController
@RequestMapping("/api/admin/commission")
public class AdminCommissionController {
  private final CommissionQuery query;
  private final SettlementQuery settlements;
  private final CommissionRecalc recalc;
  private final CommissionWithdrawalService withdrawals;
  private final CommissionWithdrawalReview review;
  private final java.time.Clock clock;

  public AdminCommissionController(CommissionQuery query, SettlementQuery settlements, CommissionRecalc recalc, CommissionWithdrawalService withdrawals,
      CommissionWithdrawalReview review, java.time.Clock clock) {
    this.query = query;
    this.settlements = settlements;
    this.recalc = recalc;
    this.withdrawals = withdrawals;
    this.review = review;
    this.clock = clock;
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

  @GetMapping("/withdrawals")
  @RequiresPermission("SP-07")
  @NoDataScope("提佣单由财务按 SP-07 每笔都审（R-11-10），看全部 IB 的提佣单，不按销售归属分；同佣金明细，要不要按销售范围分已列给产品定")
  public Paging.Page<Map<String, Object>> withdrawals(@RequestParam(required = false) String status, @RequestParam(required = false) String ibNo,
      @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to,
      @RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    return withdrawals.adminList(status, ibNo, span, from, to, size, after);
  }

  /** 提佣审批核对（审批单详情里"提佣核对"一块）：id 是审批单的关联单号（fund_tx.id） */
  @GetMapping("/withdrawals/{id}")
  @RequiresPermission("SP-07")
  public Map<String, Object> withdrawal(@PathVariable long id) {
    return review.review(id, ServerTime.serverDay(clock.instant()));
  }

  @GetMapping("/items")
  @RequiresPermission("FY-05")
  @NoDataScope("佣金明细是返佣财务口径（FY-05 给运营、财务看全部 IB 的佣金和日结），不按销售归属分；要不要按销售范围分已列给产品定")
  public Paging.Page<Map<String, Object>> items(@RequestParam(required = false) String span, @RequestParam(required = false) String from,
      @RequestParam(required = false) String to, @RequestParam(required = false) Long login, @RequestParam(required = false) Long deal,
      @RequestParam(required = false) String ibNo, @RequestParam(required = false) Integer size, @RequestParam(required = false) String after,
      @RequestParam(required = false) Boolean unconfigured) {
    return query.items(new CommissionQuery.Filter(span, from, to, login, deal, ibNo, Boolean.TRUE.equals(unconfigured)), size, after);
  }

  @GetMapping("/settlements")
  @RequiresPermission("FY-05")
  @NoDataScope("日结单是返佣财务口径（FY-05 给运营、财务看全部 IB 的佣金和日结），不按销售归属分；同佣金明细，要不要按销售范围分已列给产品定")
  public Paging.Page<Map<String, Object>> settlements(@RequestParam(required = false) String span, @RequestParam(required = false) String from,
      @RequestParam(required = false) String to, @RequestParam(required = false) String ibNo, @RequestParam(required = false) String status,
      @RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    return settlements.settlements(new SettlementQuery.Filter(span, from, to, ibNo, status), size, after);
  }
}
