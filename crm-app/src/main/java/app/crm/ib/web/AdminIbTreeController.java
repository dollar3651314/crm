package app.crm.ib.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import app.crm.ib.internal.IbListService;
import app.crm.ib.internal.IbMoveService;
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
 * 后台 IB 列表、详情下钻、换上级（第 5 批 B5-7；说明书 10；任务书 -6 B5-7"接口写死"）。查看 IB-01（运营；财务只读，AC-10-62），
 * 发起换上级 IB-02，审批走审批中心的通用接口（IB-03）。页面只认 IB 本人的客户号 / 推广码，不给 ib_node 内部 id。
 */
@RestController
@RequestMapping("/api/admin/ib")
public class AdminIbTreeController {
  private final IbListService list;
  private final IbMoveService moves;

  public AdminIbTreeController(IbListService list, IbMoveService moves) {
    this.list = list;
    this.moves = moves;
  }

  @NoDataScope("IB 列表：IB-01（运营、财务），数据范围全部（说明书 10.4）")
  @GetMapping("/list")
  @RequiresPermission("IB-01")
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) String q, @RequestParam(required = false) Integer level,
      @RequestParam(required = false) Long planId, @RequestParam(required = false) String status, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after, @RequestParam(required = false) String span, @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    // 第 6 批 B6-9g LB-2（AC-35-06 L19）：按成为 IB 的时间；页面默认"全部"不带时间参数（LB-2 例外，同 L11）
    return list.list(q, level, planId, status, size, after, span, from, to);
  }

  @NoDataScope("换上级单列表：IB-01，数据范围全部")
  @GetMapping("/move-orders")
  @RequiresPermission("IB-01")
  public Paging.Page<Map<String, Object>> moveOrders(@RequestParam(required = false) String status, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after) {
    return moves.list(status, size, after);
  }

  @GetMapping("/move-orders/{no}")
  @RequiresPermission({"IB-01", "IB-03"})
  public Map<String, Object> moveOrder(@PathVariable String no) {
    return moves.detail(no);
  }

  /** 换上级弹窗 + 重填页预填：ib、parent 是 IB 本人的客户号或推广码；withSubtree 默认 true */
  @GetMapping("/move/preview")
  @RequiresPermission("IB-02")
  public Map<String, Object> preview(@RequestParam String ib, @RequestParam String parent, @RequestParam(required = false) Boolean withSubtree) {
    return moves.preview(ib, parent, withSubtree == null || withSubtree);
  }

  @PostMapping("/move")
  @RequiresPermission("IB-02")
  public Map<String, Object> submit(@RequestBody IbMoveService.SubmitReq body, HttpServletRequest req) {
    return moves.submit(AdminContext.of(req), body);
  }

  @GetMapping("/{customerNo}")
  @RequiresPermission("IB-01")
  public Map<String, Object> detail(@PathVariable String customerNo) {
    return list.detail(customerNo);
  }

  @NoDataScope("IB 的直属下级：IB-01，数据范围全部")
  @GetMapping("/{customerNo}/sub-ibs")
  @RequiresPermission("IB-01")
  public Paging.Page<Map<String, Object>> subIbs(@PathVariable String customerNo, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after) {
    return list.subIbs(customerNo, size, after);
  }

  @NoDataScope("IB 的直属客户：IB-01，数据范围全部")
  @GetMapping("/{customerNo}/customers")
  @RequiresPermission("IB-01")
  public Paging.Page<Map<String, Object>> customers(@PathVariable String customerNo, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after) {
    return list.customers(customerNo, size, after);
  }
}
