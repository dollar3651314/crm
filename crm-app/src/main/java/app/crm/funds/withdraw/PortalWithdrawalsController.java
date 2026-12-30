package app.crm.funds.withdraw;

import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.web.ClientIp;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.identity.api.PortalAuth;
import app.crm.identity.api.PortalCustomerId;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 门户「资金 · 出金」（B4-1）。路径写死，回应里不放自增 id、出金单号、TopUP 付款编号；客户用 requestId 认单。
 * 提交时验证码沿用 {@code POST /api/portal/auth/code} 的 withdraw 用途；限流、金额上下限等其余拦截在 B4-4。
 */
@RestController
@RequestMapping("/api/portal/withdrawals")
public class PortalWithdrawalsController {
  private final WithdrawalPayoutService service;
  private final PortalAuth auth;
  private final Customers customers;
  private final WalletOps wallet;
  private final ApprovalCenter approvals;
  private final WithdrawSettings settings;
  private final TransactionTemplate tx;

  public PortalWithdrawalsController(WithdrawalPayoutService service, PortalAuth auth, Customers customers, WalletOps wallet,
      ApprovalCenter approvals, WithdrawSettings settings, PlatformTransactionManager txm) {
    this.service = service;
    this.auth = auth;
    this.customers = customers;
    this.wallet = wallet;
    this.approvals = approvals;
    this.settings = settings;
    this.tx = new TransactionTemplate(txm);
  }

  public record SubmitReq(String chain, String address, String amount, String code, String requestId) {}

  @GetMapping
  public Map<String, Object> list() {
    long customerId = PortalCustomerId.current();
    List<Map<String, Object>> items = service.repo().history(customerId, 50).stream().map(this::portalRow).toList();
    return Map.of("items", items);
  }

  @GetMapping("/{requestId}")
  public Map<String, Object> detail(@PathVariable String requestId) {
    long customerId = PortalCustomerId.current();
    WithdrawalRepo.Row row = service.repo().byRequest(customerId, requestId);
    if (row == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "没有这笔出金");
    return portalRow(row);
  }

  @PostMapping
  public Map<String, Object> submit(@RequestBody(required = false) SubmitReq body, HttpServletRequest req) {
    if (body == null) throw new BizException(400, "BODY_REQUIRED", "请填写出金信息");
    long customerId = PortalCustomerId.current();
    String code = body.code() == null ? "" : body.code().strip();
    if (code.isEmpty()) throw new BizException(400, "CODE_REQUIRED", "请填写验证码");
    // 先核码（错了照样记次数），再查金额、限制、地址；全部通过后在建单事务里用掉码（crm-regression-fix-a#1 X11 / X34：被拒的提交不用掉码）
    long codeId = auth.checkWithdrawCode(customerId, code, ClientIp.of(req));
    BigDecimal amount = amount(body.amount());
    WithdrawalPayoutOps.View with = service.submit(customerId, body.chain(), body.address(), amount, body.requestId(),
        () -> auth.consumeWithdrawCode(codeId));
    return portalRow(service.repo().byId(with.id()));
  }

  /** 客户撤回：审批阶段照旧走审批中心，待付款挂起中走 B4-6（R-05-09 / R-05-10）。 */
  @PostMapping("/{requestId}/cancel")
  public Map<String, Object> cancel(@PathVariable String requestId, HttpServletRequest req) {
    long customerId = PortalCustomerId.current();
    WithdrawalRepo.Row row = service.repo().byRequest(customerId, requestId);
    if (row == null) throw new BizException(404, "WITHDRAWAL_NOT_FOUND", "没有这笔出金");
    service.withdrawByCustomer(customerId, row.id(), ClientIp.of(req));
    return portalRow(service.repo().byId(row.id()));
  }

  @GetMapping("/quote")
  public Map<String, Object> quote(@RequestParam String chain) {
    long customerId = PortalCustomerId.current();
    String c = chain == null ? "" : chain.strip().toUpperCase(java.util.Locale.ROOT);
    if (!List.of("TRC20", "ERC20", "BSC").contains(c)) throw new BizException(400, "CHAIN_INVALID", "只支持 TRC20、ERC20、BSC");
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("chain", c);
    out.put("available", wallet.read(customerId, Wallets.MAIN).available());
    WithdrawSettings.Snapshot s = settings.snapshot();
    out.put("min", s.min());
    out.put("max", s.maxPerTx());
    out.put("fee", BigDecimal.ZERO);
    out.put("currency", "USDT");
    return out;
  }

  private static BigDecimal amount(String s) {
    try {
      return new BigDecimal(s);
    } catch (RuntimeException e) {
      throw new BizException(400, "AMOUNT_INVALID", "金额格式不对");
    }
  }

  private Map<String, Object> portalRow(WithdrawalRepo.Row r) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("requestId", r.requestId());
    // B7-2：恢复数据后的"待财务确认"对门户就是付款处理中（不露恢复数据的内部状态），不能撤回
    m.put("status", "PENDING_FIN_CONFIRM".equals(r.status()) ? "PAYING" : r.status());
    m.put("statusText", statusText(r.status()));
    m.put("cancellable", "PENDING".equals(r.status())
        || ("WAIT_PAYMENT".equals(r.status()) && !service.activeReasons(r.id()).isEmpty()));
    if ("PAYOUT_UNKNOWN".equals(r.status())) {
      m.put("statusHint", "出金结果不明，请勿重复提交，稍后查看");
    }
    m.put("chain", r.chain());
    m.put("address", r.address());
    m.put("amount", r.amount());
    m.put("fee", BigDecimal.ZERO);
    m.put("currency", "USDT");
    m.put("txHash", r.txHash());
    m.put("createdAt", r.createdAt());
    m.put("sentAt", r.sentAt());
    return m;
  }

  private static String statusText(String status) {
    return switch (status == null ? "" : status) {
      case "PENDING" -> "待审批";
      case "PAYING", "WAIT_PAYMENT", "PAYOUT_UNKNOWN", "PENDING_FIN_CONFIRM" -> "付款处理中";
      case "REFUNDED" -> "已退回钱包";
      case "DONE" -> "已完成";
      case "FAILED", "REJECTED" -> "已拒绝";
      case "WITHDRAWN" -> "已撤回";
      default -> "处理中";
    };
  }

}
