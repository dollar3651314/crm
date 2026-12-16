package archfixture.datascope;

import app.crm.common.web.Paging;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 反例 1：后台分页列表没标任何数据范围注解。 */
@RestController
public class DsMissingController {
  @GetMapping("/api/admin/ds-missing")
  public Paging.Page<String> list() {
    return null;
  }
}
