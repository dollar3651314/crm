package app.crm.funds.adjustment;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 后台：资金管理 · 调账（B4-3；ZJ-07 发起 / 查看，审核走审批中心 ZJ-08）。 */
@RestController
@RequestMapping("/api/admin/funds/adjustments")
public class AdminAdjustmentsController {
  private final AdjustmentService service;
  private final AdjustmentExecFailedAck acks;

  public AdminAdjustmentsController(AdjustmentService service, AdjustmentExecFailedAck acks) {
    this.service = service;
    this.acks = acks;
  }

  @GetMapping
  @RequiresPermission("ZJ-07")
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after,
      @RequestParam(required = false) String status, @RequestParam(required = false) String source, @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to, HttpServletRequest req) {
    return service.list(AdminContext.of(req), size, after, status, source, span, from, to);
  }

  @PostMapping
  @RequiresPermission("ZJ-07")
  public Map<String, Object> create(@RequestBody CreateBody body, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    long id = service.create(ctx, body.customerNo(), body.walletKind(), body.direction(), body.amount(), body.source(), body.reconDiffId(), body.reason());
    return service.detail(id, ctx);
  }

  @GetMapping("/{id}")
  @RequiresPermission("ZJ-07")
  public Map<String, Object> detail(@PathVariable long id, HttpServletRequest req) {
    Map<String, Object> out = service.detail(id, AdminContext.of(req));
    out.put("execFailedAck", acks.info(id).orElse(null)); // #346 复审 crm-review#83 🟡1：执行失败已核（谁、什么时候、说明）
    return out;
  }

  /** 执行失败·可用不足的调账标"已核"（说明必填，记审计；#346 复审 crm-review#83 🟡1） */
  @PostMapping("/{id}/ack-exec-failed")
  @RequiresPermission("ZJ-07")
  public Map<String, Object> ackExecFailed(@PathVariable long id, @RequestBody AckBody body, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    acks.ack(id, body == null ? null : body.note(), ctx);
    return detail(id, req);
  }

  public record AckBody(String note) {}

  /** walletKind：空 = 主钱包；COMMISSION = 佣金钱包（B5-8，同一地址加钱包种类参数） */
  /** amount 按严格写法解析（crm-accept-fix#1，{@link app.crm.common.money.Amounts.Strict}） */
  public record CreateBody(String customerNo, String direction, @tools.jackson.databind.annotation.JsonDeserialize(using = app.crm.common.money.Amounts.Strict.class) BigDecimal amount, String source, Long reconDiffId, String reason, String walletKind) {}
}
