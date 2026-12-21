package app.crm.rebate.web;

import app.crm.common.error.BizException;
import app.crm.common.web.ClientIp;
import app.crm.identity.api.PortalCustomerId;
import app.crm.rebate.internal.CommissionWithdrawalRepo;
import app.crm.rebate.internal.CommissionWithdrawalService;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * IB 门户"提佣"（第 5 批 B5-4；任务书 -4 B5-4"接口写死"）：提到自己的 crm 主钱包。回应里不放自增 id、提佣单号，用请求编号认单（C162，第 5 批 Q9 A）。
 * 不是 IB 回 404 NOT_IB。
 */
@RestController
@RequestMapping("/api/portal/ib/withdrawals")
public class PortalIbWithdrawalsController {
  private final CommissionWithdrawalService service;

  public PortalIbWithdrawalsController(CommissionWithdrawalService service) {
    this.service = service;
  }

  public record SubmitReq(String amount, String requestId) {}

  @GetMapping
  public Map<String, Object> list() {
    long customerId = PortalCustomerId.current();
    service.ibOf(customerId);
    List<Map<String, Object>> items = service.repo().history(customerId, 50).stream().map(this::row).toList();
    return Map.of("items", items);
  }

  @GetMapping("/{requestId}")
  public Map<String, Object> detail(@PathVariable String requestId) {
    long customerId = PortalCustomerId.current();
    CommissionWithdrawalRepo.Row r = service.repo().byRequest(customerId, requestId);
    if (r == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "没有这笔提佣");
    return row(r);
  }

  @PostMapping
  public Map<String, Object> submit(@RequestBody(required = false) SubmitReq body, HttpServletRequest req) {
    if (body == null) throw new BizException(400, "BODY_REQUIRED", "请填写提佣金额");
    long customerId = PortalCustomerId.current();
    return row(service.submit(customerId, amount(body.amount()), body.requestId(), ClientIp.of(req)));
  }

  @PostMapping("/{requestId}/cancel")
  public Map<String, Object> cancel(@PathVariable String requestId, HttpServletRequest req) {
    return row(service.cancel(PortalCustomerId.current(), requestId, ClientIp.of(req)));
  }

  private static BigDecimal amount(String s) {
    try {
      return new BigDecimal(s == null ? "" : s.strip());
    } catch (RuntimeException e) {
      throw new BizException(400, "AMOUNT_INVALID", "金额格式不对");
    }
  }

  private Map<String, Object> row(CommissionWithdrawalRepo.Row r) {
    Map<String, Object> m = new LinkedHashMap<>();
    // 键名不以 id 结尾（ExternalIdLeakContractTest：对外键名带 id 的一律算内部 id）；值是门户自己生成的请求编号
    m.put("ref", r.requestId());
    m.put("amount", r.amount().setScale(2).toPlainString());
    m.put("status", r.status());
    m.put("cancellable", service.cancellable(r));
    // 待审核但已有人领取：撤回按钮灰、提示"财务已在处理"（S-Q37，AC-11-53）
    m.put("processing", "PENDING".equals(r.status()) && !service.cancellable(r));
    if ("REJECTED".equals(r.status()) && r.reason() != null) m.put("reason", r.reason().replaceFirst("^提佣审批驳回：", ""));
    m.put("createdAt", String.valueOf(r.createdAt()));
    m.put("updatedAt", String.valueOf(r.updatedAt()));
    return m;
  }
}
