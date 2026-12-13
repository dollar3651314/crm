package archfixture.datascope;

import app.crm.admin.api.NoDataScope;
import app.crm.common.web.Paging;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 反例 2：标了 @NoDataScope 但理由是空白。 */
@RestController
public class DsBlankReasonController {
  @NoDataScope("   ")
  @GetMapping("/api/admin/ds-blank")
  public Paging.Page<String> list() {
    return null;
  }
}
