package archfixture.datascope;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 反例 4：还没分页的老列表（直接返回 List）也是列表，没标数据范围注解。 */
@RestController
public class DsOldListController {
  @GetMapping("/api/admin/ds-old")
  public List<String> list() {
    return List.of();
  }
}
