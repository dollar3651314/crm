package archfixture.params;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** AdminParamsUsedTest 的接口（只在测试代码里）：看接口清单和登记表对不对得上 */
public final class ParamFixtures {
  private ParamFixtures() {}

  @RestController
  public static class Api {
    @GetMapping("/api/admin/h1")
    public Map<String, Object> h1(@RequestParam(required = false) String a, @RequestParam(name = "b") String renamed) {
      return Map.of();
    }

    /** 带路径变量 */
    @GetMapping("/api/admin/h2/{id}")
    public Map<String, Object> h2(@PathVariable long id, @RequestParam(required = false) String k) {
      return Map.of();
    }

    /** 没有查询参数的不进清单 */
    @GetMapping("/api/admin/h3")
    public Map<String, Object> h3() {
      return Map.of();
    }

    /** 不是 GET 的不进清单 */
    @PostMapping("/api/admin/h4")
    public Map<String, Object> h4(@RequestParam String x) {
      return Map.of();
    }

    /** 不在 /api/admin 下的不进清单 */
    @GetMapping("/api/ping3")
    public Map<String, Object> ping(@RequestParam String y) {
      return Map.of();
    }
  }
}
