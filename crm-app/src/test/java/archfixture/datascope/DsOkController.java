package archfixture.datascope;

import app.crm.admin.api.DataScoped;
import app.crm.common.web.Paging;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 反例 0：标对了，不该报。 */
@RestController
public class DsOkController {
  @DataScoped
  @GetMapping("/api/admin/ds-ok")
  public Paging.Page<String> list() {
    return null;
  }
}
