package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 机器检查 M7 的后端一半（C165；PR #18 产品审查 🟡7b：后端支持按对象筛、页面没有入口——PR #17 之后同类第 2 次）。
 * 规则："{@code /api/admin} 下每个 GET 接口的每个查询参数，后台前端都真的发出去，或者登记理由"。分两半，各用现成的解析器读自己那一边：
 * <ol>
 *   <li>这里（后端）：读编译后的控制器（ArchUnit + 反射，和 M4 {@link PagingEndpointsTest} 同一套），算出"接口 → 查询参数"清单，
 *       必须和 {@code web/admin/src/config/adminQueryParams.json} 一字不差（加了参数、改了名、删了接口都要同步改清单，清单不能悄悄少一条）；</li>
 *   <li>前端：{@code web/admin/src/adminParams.test.ts}（vitest）用 TypeScript 编译器的语法树读前端源码，核对清单里每个参数都在调这个接口的文件里发了，
 *       或者登记在那边的 ALLOW 里写明理由。</li>
 * </ol>
 * 不在这里用正则读 TypeScript（问题索引《机器检查自己能被绕过》第 6 次的做法：结构化输入用现成的解析器）。
 */
class AdminParamsUsedTest {
  static final Path MANIFEST = Path.of("../web/admin/src/config/adminQueryParams.json");

  /** 后端的"接口 → 查询参数"：/api/admin 下、GET、至少一个 @RequestParam */
  static Map<String, List<String>> actual(Iterable<JavaClass> classes) {
    Map<String, List<String>> out = new TreeMap<>();
    for (PagingEndpointsTest.Endpoint e : PagingEndpointsTest.endpoints(classes)) {
      if (!e.path().startsWith("/api/admin")) continue;
      var ps = new TreeSet<>(PagingEndpointsTest.params(e.m()));
      if (!ps.isEmpty()) out.put(e.path(), new ArrayList<>(ps));
    }
    return out;
  }

  /** 清单文件里的 endpoints（排好序） */
  static Map<String, List<String>> manifest(JsonNode m) {
    Map<String, List<String>> out = new TreeMap<>();
    JsonNode eps = m.get("endpoints");
    if (eps == null) return out;
    for (var e : eps.properties()) {
      TreeSet<String> ps = new TreeSet<>();
      for (JsonNode p : e.getValue()) ps.add(p.asString());
      out.put(e.getKey(), new ArrayList<>(ps));
    }
    return out;
  }

  static List<String> problems(Map<String, List<String>> actual, Map<String, List<String>> listed) {
    List<String> bad = new ArrayList<>();
    actual.forEach((path, ps) -> {
      if (!listed.containsKey(path)) bad.add("清单里没有接口 " + path + " " + ps);
      else if (!listed.get(path).equals(ps)) bad.add("接口 " + path + " 的参数是 " + ps + "，清单写的是 " + listed.get(path));
    });
    listed.keySet().stream().filter(p -> !actual.containsKey(p)).forEach(p -> bad.add("清单里的 " + p + " 没有对应的接口（或者它已经没有查询参数）"));
    return bad;
  }

  @Test
  @DisplayName("M7（C165）后端一半：/api/admin 下 GET 接口的查询参数清单和 web/admin/src/config/adminQueryParams.json 一字不差")
  void 接口参数清单和代码一致() throws IOException {
    var classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    Map<String, List<String>> a = actual(classes);
    assertThat(a).as("扫到了现有的接口（包名没写错）").containsKeys("/api/admin/audit", "/api/admin/notices");
    Map<String, List<String>> listed = manifest(JsonMapper.builder().build().readTree(Files.readString(MANIFEST)));
    assertThat(problems(a, listed)).as("把清单改成：" + JsonMapper.builder().build().writeValueAsString(a)).isEmpty();
  }

  @Test
  @DisplayName("M7 反例：清单少了接口、少了参数、多了参数、多了不存在的接口，都报；@RequestMapping(GET)、@Controller + @ResponseBody、不写 @RequestParam 的参数、@ModelAttribute 记录的字段都认得出；没参数的、POST、不在 /api/admin 下的不进清单")
  void 反例() {
    var classes = new ClassFileImporter().importPackages("archfixture.params");
    Map<String, List<String>> a = actual(classes);
    assertThat(a).isEqualTo(Map.of("/api/admin/h1", List.of("a", "b"), "/api/admin/h2/{id}", List.of("k"), "/api/admin/h5", List.of("r"),
        "/api/admin/h6", List.of("s"), "/api/admin/h7", List.of("t", "u", "v")));
    assertThat(problems(a, a)).isEmpty();
    Map<String, List<String>> listed = new java.util.HashMap<>(a);
    listed.put("/api/admin/h1", List.of("a"));
    listed.remove("/api/admin/h2/{id}");
    listed.put("/api/admin/nothing", List.of("x"));
    List<String> bad = problems(a, listed);
    assertThat(bad).containsExactlyInAnyOrder("清单里没有接口 /api/admin/h2/{id} [k]", "接口 /api/admin/h1 的参数是 [a, b]，清单写的是 [a]",
        "清单里的 /api/admin/nothing 没有对应的接口（或者它已经没有查询参数）");
    Map<String, List<String>> more = new java.util.HashMap<>(a);
    more.put("/api/admin/h1", List.of("a", "b", "c"));
    assertThat(problems(a, more)).singleElement().asString().contains("[a, b, c]");
  }
}
