package archfixture.datascope;

import app.crm.common.web.Paging;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 不是后台路径：不归这条规则管。 */
@RestController
public class DsNonAdminController {
  @GetMapping("/api/portal/ds-something")
  public Paging.Page<String> list() {
    return null;
  }
}
