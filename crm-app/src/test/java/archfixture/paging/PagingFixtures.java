package archfixture.paging;

import app.crm.common.web.Paging.Page;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.RestController;

/** PagingEndpointsTest 的反例和正例（只在测试代码里，不进生产 jar） */
public final class PagingFixtures {
  private PagingFixtures() {}

  @RestController
  public static class Bad {
    /** 反例 1：直接返回 List */
    @GetMapping("/api/admin/f1")
    public List<String> list() {
      return List.of();
    }

    /** 反例 2：返回 Map（里面装 items），没分页参数，也没登记"不是列表" */
    @GetMapping("/api/admin/f2")
    public Map<String, Object> mapList() {
      return Map.of("items", List.of());
    }

    /** 反例 3：返回 Page 但只有页码，没有 size、after */
    @GetMapping("/api/admin/f3")
    public Page<String> noSize(@RequestParam(required = false) Integer page) {
      return null;
    }

    /** 反例 7：有 size，没有游标 after */
    @GetMapping("/api/admin/f7")
    public Page<String> noAfter(@RequestParam(required = false) Integer size) {
      return null;
    }

    /** 反例 4：带路径变量的"某个对象的历史"返回数组 */
    @GetMapping("/api/admin/f4/{id}/history")
    public String[] history(@PathVariable long id) {
      return new String[0];
    }

    /** 反例 5：Stream */
    @GetMapping(path = "/api/admin/f5")
    public Stream<String> stream() {
      return Stream.empty();
    }

    /** 反例 8：有 size、after，还收页码（又能按页码 OFFSET 跳着取了） */
    @GetMapping("/api/admin/f8")
    public Page<String> alsoPage(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after,
        @RequestParam(required = false) Integer page) {
      return null;
    }

    /** 反例 9：@RequestMapping(method = GET) 写法（PR #18 测试审查 🟡6：原来只认 @GetMapping） */
    @RequestMapping(path = "/api/admin/f9", method = RequestMethod.GET)
    public List<String> viaRequestMapping() {
      return List.of();
    }

    /** 反例 12：页码藏在 @ModelAttribute 对象的字段里（对象参数的字段都算查询参数） */
    @GetMapping("/api/admin/f12")
    public Page<String> viaObject(@org.springframework.web.bind.annotation.ModelAttribute PageQ q) {
      return null;
    }

    /** 反例 11：@RequestMapping 不写方法（GET 也接） */
    @RequestMapping("/api/admin/f11")
    public List<String> anyMethod() {
      return List.of();
    }
  }

  /** 反例 6：路径写在类上的 @RequestMapping，方法上只写后半段 */
  @RestController
  @RequestMapping("/api/admin/f6")
  public static class BadPrefix {
    @GetMapping
    public List<String> list() {
      return List.of();
    }
  }

  /** 反例 10：@Controller + @ResponseBody（不是 @RestController，原来看不见） */
  @Controller
  public static class BadPlain {
    @GetMapping("/api/admin/f10")
    @ResponseBody
    public List<String> list() {
      return List.of();
    }
  }

  /** 带页码的查询对象（反例 12） */
  public record PageQ(Integer size, String after, Integer page) {}

  /** 只带 size、after 的查询对象（正例 g3：不写注解的对象参数，字段展开后合规） */
  public record CursorQ(Integer size, String after) {}

  @RestController
  public static class Good {
    @GetMapping("/api/admin/g3")
    public Page<String> viaObject(CursorQ q) {
      return null;
    }

    @GetMapping("/api/admin/g1")
    public Page<String> list(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
      return null;
    }

    @GetMapping("/api/admin/g1/{id}")
    public Map<String, Object> detail(@PathVariable long id) {
      return Map.of();
    }

    /** 不是 /api/admin 的不管 */
    @GetMapping("/api/ping2")
    public List<String> other() {
      return List.of();
    }

    /** 不是 GET 的不管 */
    @RequestMapping(path = "/api/admin/g2", method = RequestMethod.POST)
    public List<String> post() {
      return List.of();
    }
  }
}
