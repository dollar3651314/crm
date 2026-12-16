package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 机器检查"后台接口都要有页面入口"的后端一半（C165 ③；《后端有能力界面没入口》第 3 次：PR #43 撤销认证、重置驳回次数、清理证件资料后端都有、档案上没按钮）。
 * 和 M7（{@link AdminParamsUsedTest}，管查询参数）同一个做法，范围从"参数"扩到"接口"：
 * <ol>
 *   <li>这里：借 Spring MVC 自己的映射（{@link PagingEndpointsTest.Mappings}：父类 / 接口上的映射、组合注解都认）算出 {@code /api/admin/**} 下全部接口，
 *       每个写成"方法 路径"（不写方法的 {@code @RequestMapping} 写成 {@code ALL 路径}），必须和 {@code web/admin/src/config/adminEndpoints.json} 一字不差；</li>
 *   <li>前端：{@code scripts/check-admin-entries.mjs}（CI basic）用 TypeScript 编译器读后台前端源码，核对清单里每个接口都被页面代码按这个方法调了，
 *       否则必须登记在 {@code web/admin/src/config/adminEntryExempt.json} 写明理由（豁免只许删不许加，和 staging 上的比）。</li>
 * </ol>
 * 拦不了：函数式路由（RouterFunction）注册的后台接口不在 RequestMappingHandlerMapping 里——下面另有一条测试断言正式代码里没有函数式路由 bean 落在 /api/admin 下（看返回类型）。
 */
class AdminEndpointsListedTest {
  static final Path MANIFEST = Path.of("../web/admin/src/config/adminEndpoints.json");

  /** 后端的"方法 路径"清单：/api/admin 下全部接口 */
  static List<String> actual(Iterable<JavaClass> classes) {
    PagingEndpointsTest.Mappings mappings = new PagingEndpointsTest.Mappings();
    TreeSet<String> out = new TreeSet<>();
    for (JavaClass jc : classes) {
      Class<?> c = jc.reflect();
      if (c.isInterface() || Modifier.isAbstract(c.getModifiers()) || !AnnotatedElementUtils.hasAnnotation(c, Controller.class)) continue;
      for (RequestMappingInfo info : mappings.of(c).values()) {
        Set<RequestMethod> ms = info.getMethodsCondition().getMethods();
        for (String p : info.getPatternValues()) {
          if (!(p.equals("/api/admin") || p.startsWith("/api/admin/"))) continue;
          if (ms.isEmpty()) out.add("ALL " + p);
          else for (RequestMethod m : ms) out.add(m.name() + " " + p);
        }
      }
    }
    return new ArrayList<>(out);
  }

  static List<String> manifest(JsonNode m) {
    TreeSet<String> out = new TreeSet<>();
    JsonNode eps = m.get("endpoints");
    if (eps != null) for (JsonNode e : eps) out.add(e.asString());
    return new ArrayList<>(out);
  }

  static List<String> problems(List<String> actual, List<String> listed) {
    List<String> bad = new ArrayList<>();
    for (String a : actual) if (!listed.contains(a)) bad.add("清单里没有接口 " + a);
    for (String l : listed) if (!actual.contains(l)) bad.add("清单里的 " + l + " 没有对应的接口");
    return bad;
  }

  @Test
  @DisplayName("后台接口入口（C165 ③）后端一半：/api/admin 下全部接口的清单和 web/admin/src/config/adminEndpoints.json 一字不差")
  void 接口清单和代码一致() throws IOException {
    var classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    List<String> a = actual(classes);
    assertThat(a).as("扫到了现有的接口（包名没写错）").contains("GET /api/admin/audit", "POST /api/admin/kyc/customers/{customerId}/revoke");
    JsonNode m = JsonMapper.builder().build().readTree(Files.readString(MANIFEST));
    List<String> listed = manifest(m);
    assertThat(m.get("endpoints").size()).as("清单里没有重复").isEqualTo(listed.size());
    assertThat(problems(a, listed)).as("把清单的 endpoints 改成：" + JsonMapper.builder().build().writeValueAsString(a)).isEmpty();
  }

  @Test
  @DisplayName("后台接口入口 反例：清单少一条、多一条都报；POST、@RequestMapping(GET)、@Controller + @ResponseBody 都认得出；不在 /api/admin 下的不进清单")
  void 反例() {
    var classes = new ClassFileImporter().importPackages("archfixture.params");
    List<String> a = actual(classes);
    assertThat(a).contains("GET /api/admin/h1", "GET /api/admin/h2/{id}", "POST /api/admin/h4", "GET /api/admin/h5", "GET /api/admin/h6")
        .noneMatch(x -> x.contains("/api/ping3"));
    assertThat(problems(a, a)).isEmpty();
    List<String> less = new ArrayList<>(a);
    less.remove("POST /api/admin/h4");
    less.add("DELETE /api/admin/nothing");
    assertThat(problems(a, less)).containsExactlyInAnyOrder("清单里没有接口 POST /api/admin/h4", "清单里的 DELETE /api/admin/nothing 没有对应的接口");
  }

  @Test
  @DisplayName("后台接口入口：正式代码里没有函数式路由（RouterFunction），后台接口都在上面的清单里")
  void 没有函数式路由() {
    var classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    List<String> routers = new ArrayList<>();
    for (JavaClass jc : classes) {
      jc.getMethods().stream().filter(m -> m.getRawReturnType().isAssignableTo("org.springframework.web.servlet.function.RouterFunction"))
          .forEach(m -> routers.add(m.getFullName()));
    }
    assertThat(routers).as("有函数式路由就要把它们也列进清单（这个检查现在只认注解映射）").isEmpty();
  }
}
