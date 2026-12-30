package app.crm.rebate.web;

import app.crm.common.web.Paging;
import app.crm.identity.api.PortalCustomerId;
import app.crm.rebate.internal.SettlementQuery;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * IB 门户"佣金"（第 5 批 B5-3；任务书 -4 B5-3"接口写死" {@code GET /api/portal/ib/commission-summary}）：待结算、佣金钱包余额、冻结、可提；
 * 本人的佣金明细 {@code GET /api/portal/ib/commissions}（任务书 -3 写死；crm-proto-gap-2 H3 加成交号 / 状态 / 产品筛选、统计（成交笔数、计佣手数、我拿合计）和"按哪版规则"；每行只有自己那一层，AC-11-57；显示 MT5 成交号和交易账号，Q9 Amos 12-20 定 A）。不是 IB 回 404 NOT_IB。回应里不放自增 id（C162）。
 */
@RestController
@RequestMapping("/api/portal/ib")
public class PortalIbCommissionController {
  private final SettlementQuery query;

  public PortalIbCommissionController(SettlementQuery query) {
    this.query = query;
  }

  @GetMapping("/commission-summary")
  public Map<String, Object> summary() {
    return query.summary(PortalCustomerId.current());
  }

  @GetMapping("/commissions")
  public Paging.Page<Map<String, Object>> items(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after,
      @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to,
      @RequestParam(required = false) String deal, @RequestParam(required = false) String status, @RequestParam(required = false) String symbol) {
    // 第 6 批 B6-9g LB-2（AC-35-06 L18）：按成交时间；"前端显式发"，不带时间参数不筛。crm-proto-gap-2 H3：成交号、状态、产品筛选，统计按筛完的全部行
    return query.myItems(PortalCustomerId.current(), size, after, span, from, to, new SettlementQuery.MyFilter(deal, status, symbol));
  }
}
