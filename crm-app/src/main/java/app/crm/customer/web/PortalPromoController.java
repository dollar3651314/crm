package app.crm.customer.web;

import app.crm.customer.internal.IbPromoService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 门户推广落地页（B2-6）：按推广码返回 IB 与绑定组。注册时带 code 走同一校验（{@link IbPromoService#resolve}）。
 * 不返回 IB 的客户号、邮箱这类内部信息。
 */
@RestController
@RequestMapping("/api/portal/promo")
public class PortalPromoController {
  private final IbPromoService service;

  public PortalPromoController(IbPromoService service) {
    this.service = service;
  }

  @GetMapping("/{code}")
  public Map<String, Object> page(@PathVariable String code, @RequestParam(required = false) String group) {
    return service.resolve(code, group);
  }
}
