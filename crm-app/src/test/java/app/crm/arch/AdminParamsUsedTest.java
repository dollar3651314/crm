package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查 M7（C165；PR #18 产品审查 🟡7b：后端支持按对象筛、页面没有入口——PR #17 之后同类第 2 次）：{@code /api/admin} 下每个 GET 接口的
 * 每个查询参数（{@code @RequestParam}），后台前端（web/admin/src，不含 *.test.*）都要真的发出去，或者登记在 {@link #ALLOW} 写明理由。
 *
 * <p>"真的发出去"只认这几种写法，而且要写在<b>调了这个接口的文件</b>里（文件里出现这个接口的路径，后面紧跟 ? ' " ` 或 ${，
 * 免得 /api/admin/audit 被 /api/admin/audit/options 冒充）：
 * <ol>
 *   <li>{@code xx.set('name', …)} / {@code xx.append('name', …)}；</li>
 *   <li>{@code new URLSearchParams({ name: … })} 里的键；</li>
 *   <li>字符串 / 模板里的 {@code name=}（例如 {@code `/api/admin/approvals?tab=${tab}`}）；</li>
 *   <li>{@code for (const k of ['name', …]) … .set(k, …)}。</li>
 * </ol>
 * 注释先去掉。只在类型定义、表格列（{@code dataIndex: 'name'}）、别的文件里出现都不算。
 * 看不到的：参数发了但值永远是空的、前端有入口但藏在条件里永远走不到——这些靠截图和产品审查。
 */
class AdminParamsUsedTest {
  /** 不用前端发的参数（接口 + 参数 → 理由）；每条都要对得上真的接口和参数 */
  static final Map<String, String> ALLOW = Map.of();

  static final Path WEB = Path.of("../web/admin/src");

  /** 读前端源码（文件名 → 内容），不含测试文件 */
  static Map<String, String> sources(Path root) throws IOException {
    Map<String, String> out = new TreeMap<>();
    try (Stream<Path> s = Files.walk(root)) {
      for (Path p : s.filter(Files::isRegularFile).toList()) {
        String n = p.toString();
        if (!(n.endsWith(".ts") || n.endsWith(".tsx")) || n.contains(".test.")) continue;
        out.put(root.relativize(p).toString(), Files.readString(p));
      }
    }
    return out;
  }

  static String stripComments(String s) {
    String noBlock = s.replaceAll("(?s)/\\*.*?\\*/", " ");
    return noBlock.replaceAll("(?m)(^|[\\s;{}(),])//.*$", "$1");
  }

  /** 接口路径 → 在前端源码里找它的正则（路径变量匹配 ${…} 或一段字面量） */
  static Pattern callOf(String path) {
    StringBuilder r = new StringBuilder();
    Matcher m = Pattern.compile("\\{[^}]+}").matcher(path);
    int last = 0;
    while (m.find()) {
      r.append(Pattern.quote(path.substring(last, m.start()))).append("(?:\\$\\{[^}]+}|[^/?'\"`$]+)");
      last = m.end();
    }
    r.append(Pattern.quote(path.substring(last)));
    return Pattern.compile(r + "(?=[?'\"`]|\\$\\{)");
  }

  /** 这个文件里"发出去"的参数名（四种写法） */
  static Set<String> sent(String src) {
    Set<String> out = new HashSet<>();
    Matcher m = Pattern.compile("\\.(?:set|append)\\(\\s*['\"`](\\w+)['\"`]").matcher(src);
    while (m.find()) out.add(m.group(1));
    m = Pattern.compile("new\\s+URLSearchParams\\(\\s*\\{([^}]*)}").matcher(src);
    while (m.find()) {
      Matcher k = Pattern.compile("(?:^|,)\\s*['\"]?(\\w+)['\"]?\\s*(?=[:,]|$)").matcher(m.group(1));
      while (k.find()) out.add(k.group(1));
    }
    m = Pattern.compile("[?&](\\w+)=").matcher(src);
    while (m.find()) out.add(m.group(1));
    m = Pattern.compile("for\\s*\\(\\s*const\\s+(\\w+)\\s+of\\s+\\[([^\\]]*)]").matcher(src);
    while (m.find()) {
      String body = src.substring(m.end(), Math.min(src.length(), m.end() + 300));
      if (!Pattern.compile("\\.(?:set|append)\\(\\s*" + Pattern.quote(m.group(1)) + "\\b").matcher(body).find()) continue;
      Matcher k = Pattern.compile("['\"](\\w+)['\"]").matcher(m.group(2));
      while (k.find()) out.add(k.group(1));
    }
    return out;
  }

  static List<String> problems(Iterable<JavaClass> classes, Map<String, String> web, Map<String, String> allow) {
    Map<String, String> clean = new LinkedHashMap<>();
    web.forEach((k, v) -> clean.put(k, stripComments(v)));
    List<String> bad = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (PagingEndpointsTest.Endpoint e : PagingEndpointsTest.endpoints(classes)) {
      if (!e.path().startsWith("/api/admin")) continue;
      Set<String> ps = PagingEndpointsTest.params(e.m());
      if (ps.isEmpty()) continue;
      Pattern call = callOf(e.path());
      Set<String> used = new HashSet<>();
      List<String> callers = new ArrayList<>();
      clean.forEach((f, src) -> {
        if (call.matcher(src).find()) {
          callers.add(f);
          used.addAll(sent(src));
        }
      });
      for (String p : new java.util.TreeSet<>(ps)) {
        String key = e.path() + " " + p;
        seen.add(key);
        if (allow.containsKey(key)) continue;
        if (!used.contains(p)) {
          bad.add(key + "：后台前端" + (callers.isEmpty() ? "没有调这个接口" : "调这个接口的文件 " + callers + " 没有发这个参数")
              + "——给页面加上入口，或者登记进 ALLOW 写明为什么不用");
        }
      }
    }
    allow.forEach((k, why) -> {
      if (!seen.contains(k)) bad.add("ALLOW 里的 " + k + " 没有对应的接口参数（删掉这条）");
      if (why == null || why.isBlank()) bad.add("ALLOW 里的 " + k + " 没写理由");
    });
    return bad;
  }

  @Test
  @DisplayName("M7（C165）：后台每个 GET 接口的每个查询参数，后台前端都真的发了，或者登记了理由")
  void 后台接口参数前端都用到() throws IOException {
    var classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    Map<String, String> web = sources(WEB);
    assertThat(web).as("读到了后台前端源码（路径没写错）").containsKeys("pages/AuditPage.tsx", "pages/NoticePage.tsx");
    assertThat(problems(classes, web, ALLOW)).isEmpty();
  }

  static final String GOOD = """
      const ps = new URLSearchParams({ a: '1', 'b': x });
      ps.set('c', v);
      ps.append("d", v);
      for (const k of ['e', 'f'] as const) {
        if (f[k]) ps.set(k, f[k]);
      }
      api(`/api/admin/h1?${ps}&i=${x}`);
      api(`/api/admin/h2/${id}?k=${k}`);
      """;

  @Test
  @DisplayName("M7 反例：参数只在类型定义 / 表格列里、只在注释里、只在没调这个接口的文件里、for 循环里没 set、前端只调了 /h1/sub，都报；四种正经写法不报")
  void 反例() {
    var classes = new ClassFileImporter().importPackages("archfixture.params");
    String caller = GOOD + """
        interface Row { g: string }
        const cols = [{ dataIndex: 'g' }];
        // ps.set('h', v);
        /* ps.set('j', v); */
        for (const k of ['h'] as const) console.log(k);
        api(`/api/admin/h1/sub?m=1`);
        """;
    String other = "ps.set('j', v); ps.set('h', v); ps.set('m', v);";
    List<String> bad = problems(classes, Map.of("caller.tsx", caller, "other.ts", other), Map.of());
    assertThat(bad).anyMatch(s -> s.startsWith("/api/admin/h1 g：")).anyMatch(s -> s.startsWith("/api/admin/h1 h："))
        .anyMatch(s -> s.startsWith("/api/admin/h1 j：")).anyMatch(s -> s.startsWith("/api/admin/h3 m：") && s.contains("没有调这个接口"));
    assertThat(bad).as("a～f、i、k 是正经写法").noneMatch(s -> s.matches("/api/admin/h[12] [a-fik]：.*"));
    assertThat(bad).hasSize(4);
  }

  @Test
  @DisplayName("M7 反例：ALLOW 登记了不存在的参数、没写理由，都报；登记了的参数不再报")
  void 登记表反例() {
    var classes = new ClassFileImporter().importPackages("archfixture.params");
    List<String> bad = problems(classes, Map.of("caller.tsx", GOOD), Map.of("/api/admin/h1 g", "测试", "/api/admin/h1 h", " ", "/api/admin/h1 j", "x",
        "/api/admin/h3 m", "x", "/api/admin/h1 nothing", "不存在"));
    assertThat(bad).containsExactlyInAnyOrder("ALLOW 里的 /api/admin/h1 nothing 没有对应的接口参数（删掉这条）", "ALLOW 里的 /api/admin/h1 h 没写理由");
  }
}
