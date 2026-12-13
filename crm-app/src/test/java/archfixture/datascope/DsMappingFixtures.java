package archfixture.datascope;

import app.crm.admin.api.NoDataScope;
import app.crm.common.web.Paging;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;
import java.util.Map;
import org.springframework.core.annotation.AliasFor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * DataScopeEndpointsTest（M9）的反例（PR #26 联合审查 🟡2、🟡3）：映射不直接写在控制器自己的方法上的四种，各漏标一个；
 * 一个"用 Map 包着的列表"漏标；一个接口上标了 @NoDataScope、实现类继承下来的正例。
 */
public final class DsMappingFixtures {
  private DsMappingFixtures() {}

  /** 反例：抽象父类（不带 @Controller）上的列表，子类继承 */
  public abstract static class Base {
    @GetMapping("/api/admin/ds-inherit")
    public Paging.Page<String> list() {
      return null;
    }
  }

  @RestController
  public static class Inherits extends Base {
  }

  /** 反例：类上 "/api"、方法上 "admin/ds-relative" */
  @RestController
  @RequestMapping("/api")
  public static class Relative {
    @GetMapping("admin/ds-relative")
    public List<String> list() {
      return List.of();
    }
  }

  /** 反例：接口方法上的映射 */
  public interface Api {
    @GetMapping("/api/admin/ds-iface")
    List<String> list();
  }

  @RestController
  public static class Implements implements Api {
    @Override
    public List<String> list() {
      return List.of();
    }
  }

  @Retention(RetentionPolicy.RUNTIME)
  @Target(ElementType.METHOD)
  @RequestMapping(method = RequestMethod.GET)
  public @interface ListGet {
    @AliasFor(annotation = RequestMapping.class, attribute = "path")
    String[] value() default {};
  }

  /** 反例：组合注解 */
  @RestController
  public static class Composed {
    @ListGet("/api/admin/ds-composed")
    public List<String> list() {
      return List.of();
    }
  }

  /** 反例：返回 Map、里面装列表（像首页待办），登记在"用 Map 包着的列表"名单里就要标 */
  @RestController
  public static class Wrapped {
    @GetMapping("/api/admin/ds-wrapped")
    public Map<String, Object> list() {
      return Map.of("items", List.of());
    }
  }

  /** 正例：接口方法上标了 @NoDataScope，实现类没重复标，也算标了 */
  public interface ScopedApi {
    @NoDataScope("测试：接口上标的理由")
    @GetMapping("/api/admin/ds-iface-ok")
    List<String> list();
  }

  @RestController
  public static class ImplementsOk implements ScopedApi {
    @Override
    public List<String> list() {
      return List.of();
    }
  }
}
