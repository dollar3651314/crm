package archfixture.params;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.RestController;

/** AdminParamsUsedTest 的接口（只在测试代码里）：看接口清单和登记表对不对得上，以及各种写法的查询参数都认得出来 */
public final class ParamFixtures {
  private ParamFixtures() {}

  /** 用 @ModelAttribute 绑定的查询条件：字段 u、v 都是查询参数 */
  public record Q(String u, Integer v) {}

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

    /** 没有查询参数的不进清单（请求对象、请求头不算） */
    @GetMapping("/api/admin/h3")
    public Map<String, Object> h3(HttpServletRequest req, @RequestHeader("X-Trace") String trace) {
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

    /** PR #18 测试审查 🟡6 的写法 ①：@RequestMapping(method = GET)，@RequestParam 写 value */
    @RequestMapping(path = "/api/admin/h5", method = RequestMethod.GET)
    public Map<String, Object> h5(@RequestParam("r") String renamed) {
      return Map.of();
    }

    /** 写法 ③：不写 @RequestParam 的简单参数（Spring 照样从查询串取）、@ModelAttribute 记录（字段都是查询参数） */
    @GetMapping("/api/admin/h7")
    public Map<String, Object> h7(String t, @ModelAttribute Q q) {
      return Map.of();
    }
  }

  /** 写法 ②：@Controller + @ResponseBody */
  @Controller
  public static class Plain {
    @GetMapping("/api/admin/h6")
    @ResponseBody
    public Map<String, Object> h6(@RequestParam String s) {
      return Map.of();
    }
  }
}
