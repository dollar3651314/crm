package archfixture.datascope;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 反例 5：返回 Map 的老列表（登记在分页检查的 EXEMPT 里，例如审批列表）也是列表，没标数据范围注解；不在 EXEMPT 里就不算列表。 */
@RestController
public class DsExemptController {
  @GetMapping("/api/admin/ds-exempt")
  public Map<String, Object> list() {
    return Map.of();
  }
}
