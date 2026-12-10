package archfixture.params;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** AdminParamsUsedTest 的接口（只在测试代码里）：配上测试里的假前端源码，看哪些查询参数算"前端用到了" */
public final class ParamFixtures {
  private ParamFixtures() {}

  @RestController
  public static class Api {
    /** 参数 a～j：测试里的假前端分别用各种写法用到 / 没用到 */
    @GetMapping("/api/admin/h1")
    public Map<String, Object> h1(@RequestParam(required = false) String a, @RequestParam(required = false) String b,
        @RequestParam(required = false) String c, @RequestParam(required = false) String d, @RequestParam(required = false) String e,
        @RequestParam(required = false) String f, @RequestParam(required = false) String g, @RequestParam(required = false) String h,
        @RequestParam(name = "i") String renamed, @RequestParam(required = false) String j) {
      return Map.of();
    }

    /** 带路径变量 */
    @GetMapping("/api/admin/h2/{id}")
    public Map<String, Object> h2(@PathVariable long id, @RequestParam(required = false) String k) {
      return Map.of();
    }

    /** 前端只调了 /api/admin/h1/sub、没调它 */
    @GetMapping("/api/admin/h3")
    public Map<String, Object> h3(@RequestParam(required = false) String m) {
      return Map.of();
    }

    @GetMapping("/api/admin/h1/sub")
    public Map<String, Object> h1sub() {
      return Map.of();
    }
  }
}
