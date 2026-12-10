package archfixture.paging;

import app.crm.common.web.Paging.Page;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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

    /** 反例 3：返回 Page 但少了 size、asOf */
    @GetMapping("/api/admin/f3")
    public Page<String> noSize(@RequestParam(required = false) Integer page) {
      return null;
    }

    /** 反例 7：有 page、size，只少了快照号 asOf（翻页时新来的会插进来、挤掉一条；PagingEndpointsTest 变异"只查 page、size"抓到这条缺口后补） */
    @GetMapping("/api/admin/f7")
    public Page<String> noAsOf(@RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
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

  @RestController
  public static class Good {
    @GetMapping("/api/admin/g1")
    public Page<String> list(@RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size,
        @RequestParam(required = false) Long asOf) {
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
  }
}
