package app.crm.funds.transfer;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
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
 * 后台：划转记录、详情、财务标完成 / 标失败（ZJ-01 / ZJ-04，★ 人工处理；互转子单分到 {@link AccountTransferService}，crm-transfer-child-manual#1）。
 * <p>B6-12：列表、详情是资金管理页（L2）的全局流水，守 ZJ-01"看资金流水"；原来守 KH-17"看客户的划转、互转记录"（客户详情里的一块），
 * 客服、销售有 KH-17 没有 ZJ-01，直接输网址就能看全部（客服范围全部）或名下客户的流水（#124 审查实测）。数据范围照旧。
 */
@RestController
@RequestMapping("/api/admin/funds/transfers")
public class AdminFundTransfersController {
  private final TransferService service;
  private final AccountTransferService accountTransfers;
  private final TransferDupPickService dupPick;

  public AdminFundTransfersController(TransferService service, AccountTransferService accountTransfers, TransferDupPickService dupPick) {
    this.service = service;
    this.accountTransfers = accountTransfers;
    this.dupPick = dupPick;
  }

  public record ReasonReq(String reason, Boolean confirm) {}

  public record PickReq(String ticket, String reason, Boolean confirm) {}

  @GetMapping
  @RequiresPermission("ZJ-01")
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after, @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to,
      @RequestParam(required = false) String no, HttpServletRequest req) {
    return service.list(AdminContext.of(req), size, after, span, from, to, no);
  }

  @GetMapping("/{id}")
  @RequiresPermission("ZJ-01")
  public Map<String, Object> detail(@PathVariable long id, HttpServletRequest req) {
    return service.detail(AdminContext.of(req), id);
  }

  @PostMapping("/{id}/mark-done")
  @RequiresPermission("ZJ-04")
  public Map<String, Object> markDone(@PathVariable long id, @RequestBody(required = false) ReasonReq body,
      HttpServletRequest req) {
    String why = reason(body);
    // crm-transfer-child-manual#1：互转子单走互转的人工处理（父单按两段结果推进），钱包 ↔ MT5 单照旧
    if (service.isTransferChild(id)) return accountTransfers.markDone(AdminContext.of(req), id, why);
    return service.markDone(AdminContext.of(req), id, why);
  }

  @PostMapping("/{id}/mark-failed")
  @RequiresPermission("ZJ-04")
  public Map<String, Object> markFailed(@PathVariable long id, @RequestBody(required = false) ReasonReq body,
      HttpServletRequest req) {
    String why = reason(body);
    if (service.isTransferChild(id)) return accountTransfers.markFailed(AdminContext.of(req), id, why);
    return service.markFailed(AdminContext.of(req), id, why);
  }

  /** 资金第 4 条（Amos 01-01 定）：MT5 同单号多笔的待人工单，看 MT5 现在按单号查到的那几笔（选一笔弹窗用） */
  @GetMapping("/{id}/same-no-deals")
  @RequiresPermission("ZJ-04")
  public Map<String, Object> sameNoDeals(@PathVariable long id, HttpServletRequest req) {
    return dupPick.deals(AdminContext.of(req), id);
  }

  /** 资金第 4 条：选其中金额对得上的一笔提交复核（另一位有 ZJ-04 的同事在审批中心通过才记完成；其余几笔转对账差异，不自动退款） */
  @PostMapping("/{id}/pick-deal")
  @RequiresPermission("ZJ-04")
  public Map<String, Object> pickDeal(@PathVariable long id, @RequestBody(required = false) PickReq body, HttpServletRequest req) {
    if (body == null || !Boolean.TRUE.equals(body.confirm())) {
      throw new app.crm.common.error.BizException(400, "CONFIRM_REQUIRED", "请二次确认");
    }
    return dupPick.pick(AdminContext.of(req), id, body.ticket(), body.reason());
  }

  private static String reason(ReasonReq body) {
    if (body == null || !Boolean.TRUE.equals(body.confirm())) {
      throw new app.crm.common.error.BizException(400, "CONFIRM_REQUIRED", "请二次确认");
    }
    return body.reason();
  }
}
