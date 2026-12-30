package app.crm.funds.transfer;

import app.crm.funds.api.FundTx;
import app.crm.identity.api.PortalCustomerId;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 门户「资金 · 划转」（B3-5）：列表、最多可转、钱包→MT5、MT5→钱包。
 * 回应里不放自增 id、MT5 组名、TopUP 编号或 CRM 单号（C162 编号泄露契约）。
 */
@RestController
@RequestMapping("/api/portal/transfers")
public class PortalTransferController {
  private final TransferService service;
  private final AccountTransferService accountTransfers;
  private final app.crm.tradeacct.api.LiveCache live;

  public PortalTransferController(TransferService service, AccountTransferService accountTransfers, app.crm.tradeacct.api.LiveCache live) {
    this.service = service;
    this.accountTransfers = accountTransfers;
    this.live = live;
  }

  public record TransferReq(Long login, String amount, String requestId) {}

  public record AccountTransferReq(Long fromLogin, Long toLogin, String amount, String requestId) {}

  @GetMapping
  public Map<String, Object> list() {
    return Map.of("items", service.history(PortalCustomerId.current()));
  }

  @GetMapping("/max")
  public Map<String, Object> max(@RequestParam long login) {
    TransferService.MaxView m = service.max(PortalCustomerId.current(), login);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("balance", m.balance());
    out.put("marginFree", m.marginFree());
    out.put("inFlight", m.inFlight());
    out.put("max", m.max());
    return out;
  }

  @PostMapping("/wallet-to-mt5")
  public Map<String, Object> walletToMt5(@RequestBody(required = false) TransferReq body) {
    require(body);
    FundTx f = service.walletToMt5(PortalCustomerId.current(), body.login(), amount(body.amount()), body.requestId());
    live.forget(body.login()); // 交易账号页马上取新的余额、净值（crm-regression-fix-b#1 第 6 项）
    return result(f);
  }

  @PostMapping("/mt5-to-wallet")
  public Map<String, Object> mt5ToWallet(@RequestBody(required = false) TransferReq body) {
    require(body);
    FundTx f = service.mt5ToWallet(PortalCustomerId.current(), body.login(), amount(body.amount()), body.requestId());
    live.forget(body.login());
    return result(f);
  }

  @PostMapping("/account-to-account")
  public Map<String, Object> accountToAccount(@RequestBody(required = false) AccountTransferReq body) {
    if (body == null || body.fromLogin() == null || body.toLogin() == null) {
      throw new app.crm.common.error.BizException(400, "LOGIN_INVALID", "请填写转出和转入账号");
    }
    AccountTransferService.View v = accountTransfers.submit(PortalCustomerId.current(), body.fromLogin(),
        body.toLogin(), amount(body.amount()), body.requestId());
    live.forget(body.fromLogin());
    live.forget(body.toLogin());
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("type", "TRANSFER_PARENT");
    out.put("status", v.parent().status().name());
    out.put("login", v.fromLogin());
    out.put("toLogin", v.toLogin());
    out.put("amount", v.parent().amount());
    return out;
  }

  private static void require(TransferReq body) {
    if (body == null || body.login() == null) {
      throw new app.crm.common.error.BizException(400, "LOGIN_INVALID", "请填写交易账号");
    }
  }

  private static BigDecimal amount(String s) {
    try {
      return new BigDecimal(s);
    } catch (RuntimeException e) {
      throw new app.crm.common.error.BizException(400, "AMOUNT_INVALID", "金额格式不对");
    }
  }

  private static Map<String, Object> result(FundTx f) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("type", f.type().name());
    out.put("status", f.status().name());
    out.put("login", f.login());
    out.put("amount", f.amount());
    return out;
  }
}
