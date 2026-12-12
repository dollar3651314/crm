package archfixture.datascope;

import app.crm.admin.api.DataScoped;
import app.crm.admin.api.NoDataScope;
import app.crm.common.web.Paging;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 反例 3：两个注解同时标，说不清到底按哪个。 */
@RestController
public class DsBothController {
  @DataScoped
  @NoDataScope("重复标注")
  @GetMapping("/api/admin/ds-both")
  public Paging.Page<String> list() {
    return null;
  }
}
