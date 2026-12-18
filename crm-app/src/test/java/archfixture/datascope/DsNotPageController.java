package archfixture.datascope;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 后台路径但返回 Map，不是列表：不归这条规则管。 */
@RestController
public class DsNotPageController {
  @GetMapping("/api/admin/ds-map")
  public Map<String, Object> one() {
    return Map.of();
  }
}
