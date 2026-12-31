package app.crm.funds.withdraw;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** B6-11b 客户档案"银行和钱包地址"块：出金钱包地址（KH-06）、停用出金地址（KH-07★）。见 {@link WithdrawAddressService}。 */
@RestController
@RequestMapping("/api/admin/customers/{id}/withdraw-addresses")
public class AdminWithdrawAddressController {
  /** ref：地址列表里那一行的 ref（不收地址原文，#144 审查 🟡3） */
  public record BlockReq(Long ref, String reason) {}

  private final WithdrawAddressService service;

  public AdminWithdrawAddressController(WithdrawAddressService service) {
    this.service = service;
  }

  @GetMapping
  @RequiresPermission("KH-06")
  @DataScoped
  public Map<String, Object> list(@PathVariable long id, HttpServletRequest req) {
    return service.list(AdminContext.of(req), id);
  }

  @PostMapping("/block")
  @RequiresPermission("KH-07")
  public Map<String, Object> block(@PathVariable long id, @RequestBody BlockReq body, HttpServletRequest req) {
    service.checkVisible(AdminContext.of(req), id, "POST /api/admin/customers/{id}/withdraw-addresses/block");
    return service.block(AdminContext.of(req), id, body.ref(), body.reason());
  }
}
