package archfixture.paging;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;
import org.springframework.core.annotation.AliasFor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * PagingEndpointsTest 的反例（PR #26 联合审查 🟡2）：映射不直接写在控制器自己的方法上，以前扫不到或拼错路径。每个都直接返回 List，应该报。
 */
public final class MappingFixtures {
  private MappingFixtures() {}

  /** 反例 13：抽象父类（不带 @Controller）上的 @GetMapping，被 @RestController 子类继承 */
  public abstract static class ListBase {
    @GetMapping("/api/admin/f13")
    public List<String> list() {
      return List.of();
    }
  }

  @RestController
  public static class Inherits extends ListBase {
  }

  /** 反例 14：类上 "/api"、方法上 "admin/f14"（不带开头的 /），Spring 合并成 /api/admin/f14，以前拼成 /apiadmin/f14 漏判 */
  @RestController
  @RequestMapping("/api")
  public static class Relative {
    @GetMapping("admin/f14")
    public List<String> list() {
      return List.of();
    }
  }

  /** 反例 15：接口方法上的映射，控制器只实现它 */
  public interface ListApi {
    @GetMapping("/api/admin/f15")
    List<String> list();
  }

  @RestController
  public static class Implements implements ListApi {
    @Override
    public List<String> list() {
      return List.of();
    }
  }

  /** 组合注解：自己定义的注解上带 @RequestMapping(GET)，路径经 @AliasFor 传过去（@GetMapping 本身不能标在注解上） */
  @Retention(RetentionPolicy.RUNTIME)
  @Target(ElementType.METHOD)
  @RequestMapping(method = RequestMethod.GET)
  public @interface ListGet {
    @AliasFor(annotation = RequestMapping.class, attribute = "path")
    String[] value() default {};
  }

  /** 反例 16：组合注解 */
  @RestController
  public static class Composed {
    @ListGet("/api/admin/f16")
    public List<String> list() {
      return List.of();
    }
  }
}
