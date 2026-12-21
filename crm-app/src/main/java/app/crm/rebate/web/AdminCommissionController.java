package app.crm.rebate.web;

import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import app.crm.rebate.internal.CommissionQuery;
import app.crm.rebate.internal.SettlementQuery;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 后台：佣金明细（第 5 批 B5-2）、日结单（B5-3），FY-05；任务书 -3 B5-2、-4 B5-3"接口写死" */
@RestController
@RequestMapping("/api/admin/commission")
public class AdminCommissionController {
  private final CommissionQuery query;
  private final SettlementQuery settlements;

  public AdminCommissionController(CommissionQuery query, SettlementQuery settlements) {
    this.query = query;
    this.settlements = settlements;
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
