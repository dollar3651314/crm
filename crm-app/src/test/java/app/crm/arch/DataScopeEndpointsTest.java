package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.DataScoped;
import app.crm.admin.api.NoDataScope;
import app.crm.common.web.Paging;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.stereotype.Controller;

/**
 * D4-a1：后台每个列表接口（{@code /api/admin} 下返回 {@link Paging.Page} 的 GET）都要说明数据范围——
 * 要么 {@link DataScoped}，要么 {@link NoDataScope} 加理由。
 *
 * <p>用编译产物（ArchUnit 的 {@code ClassFileImporter}）判断，不读源码、不用正则，所以改了注释、换了写法都不会漏。
 * 白名单按<b>完整类名</b>记（{@code app.crm.xxx.Controller}），找不到对应的控制器也算错——白名单不能悄悄过期。
 * 每种漏写各有一个反例（{@code archfixture.datascope}），每个反例只违反一条规则，断言用 {@code singleElement()} 带规则原文。
 */
class DataScopeEndpointsTest {
  /** 明确不需要数据范围的控制器（完整类名）。现在是空集：两个列表接口都标了 @NoDataScope。 */
  static final Set<String> WHITELIST = Set.of();

  static final String MISSING = "没有标 @DataScoped 或 @NoDataScope";
  static final String BLANK = "@NoDataScope 没写理由";
  static final String BOTH = "同时标了 @DataScoped 和 @NoDataScope";
  static final String STALE = "白名单里的控制器找不到";
  static final String STALE_INTENT = "白名单里的控制器不是后台列表控制器";

  record Endpoint(String path, Method m) {}

  static boolean isAdminList(Endpoint e) {
    return e.path().startsWith("/api/admin") && Paging.Page.class.isAssignableFrom(e.m().getReturnType());
  }

  static List<Endpoint> endpoints(Iterable<JavaClass> classes) {
    List<Endpoint> out = new ArrayList<>();
    for (JavaClass jc : classes) {
      Class<?> c = jc.reflect();
      if (!AnnotatedElementUtils.hasAnnotation(c, Controller.class) && !AnnotatedElementUtils.hasAnnotation(c, RestController.class)) continue;
      RequestMapping base = AnnotatedElementUtils.findMergedAnnotation(c, RequestMapping.class);
      List<String> prefixes = base == null || base.path().length == 0 ? List.of("") : List.of(base.path());
      for (Method m : c.getDeclaredMethods()) {
        RequestMapping g = AnnotatedElementUtils.findMergedAnnotation(m, RequestMapping.class);
        if (g == null) continue;
        if (g.method().length > 0 && !List.of(g.method()).contains(RequestMethod.GET)) continue;
        List<String> paths = g.path().length == 0 ? List.of("") : List.of(g.path());
        for (String pre : prefixes) for (String p : paths) out.add(new Endpoint(pre + p, m));
      }
    }
    return out;
  }

  /** 规则本身：返回每条问题的原文，测试和反例都走这一个函数 */
  static List<String> problems(Iterable<JavaClass> classes, Set<String> whitelist) {
    List<String> bad = new ArrayList<>();
    Set<String> seen = new TreeSet<>();
    for (Endpoint e : endpoints(classes)) {
      if (!isAdminList(e)) continue;
      String where = e.path() + "(" + e.m().getDeclaringClass().getName() + "#" + e.m().getName() + ")";
      seen.add(e.m().getDeclaringClass().getName());
      boolean scoped = e.m().isAnnotationPresent(DataScoped.class);
      NoDataScope no = e.m().getAnnotation(NoDataScope.class);
      if (scoped && no != null) bad.add(where + ": " + BOTH);
      else if (!scoped && no == null) bad.add(where + ": " + MISSING);
      else if (no != null && no.value().isBlank()) bad.add(where + ": " + BLANK);
    }
    for (String cls : whitelist) {
      if (!seen.contains(cls)) bad.add(cls + ": " + STALE + "（或不是后台列表控制器，" + STALE_INTENT + "）");
    }
    return bad;
  }

  @Test
  @DisplayName("D4-a1：/api/admin 下返回 Paging.Page 的 GET 都要标 @DataScoped 或 @NoDataScope（白名单按完整类名，过期的也算错）")
  void 后台列表都要说明数据范围() {
    var classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    assertThat(problems(classes, WHITELIST)).isEmpty();
    assertThat(endpoints(classes)).as("两个列表接口都要在扫到的范围里").extracting(Endpoint::path)
        .contains("/api/admin/audit", "/api/admin/notices");
  }

  @Test
  @DisplayName("D4-a1 反例：漏标、空白理由、两个都标各只报一条，断言对得上规则原文")
  void 反例各违反一条() {
    var classes = new ClassFileImporter().importPackages("archfixture.datascope");
    List<String> bad = problems(classes, Set.of());
    assertThat(bad).filteredOn(s -> s.contains("/api/admin/ds-missing")).singleElement().asString().contains(MISSING);
    assertThat(bad).filteredOn(s -> s.contains("/api/admin/ds-blank")).singleElement().asString().contains(BLANK);
    assertThat(bad).filteredOn(s -> s.contains("/api/admin/ds-both")).singleElement().asString().contains(BOTH);
    assertThat(bad).as("标对了的、非后台的、不是列表的都不报").noneMatch(s -> s.contains("/api/admin/ds-ok"))
        .noneMatch(s -> s.contains("/api/portal/ds-something")).noneMatch(s -> s.contains("/api/admin/ds-map"));
    assertThat(bad).as("一共三条，不多不少").hasSize(3);
  }

  @Test
  @DisplayName("D4-a1 白名单：写错的完整类名要报错，写对的不报")
  void 白名单按完整类名() {
    var classes = new ClassFileImporter().importPackages("archfixture.datascope");
    List<String> ok = problems(classes, Set.of("archfixture.datascope.DsOkController"));
    assertThat(ok).as("标对了的进白名单也不多报").hasSize(3);
    List<String> stale = problems(classes, Set.of("archfixture.datascope.NoSuchController"));
    assertThat(stale).filteredOn(s -> s.startsWith("archfixture.datascope.NoSuchController")).singleElement().asString().contains(STALE);
  }

  @Test
  @DisplayName("D4-a1：DataScope 认不出的值按最严的 OWN，ALL/TEAM/OWN 不受大小写影响")
  void 数据范围解析() {
    assertThat(app.crm.common.web.DataScope.of("ALL")).isEqualTo(app.crm.common.web.DataScope.ALL);
    assertThat(app.crm.common.web.DataScope.of(" team ")).isEqualTo(app.crm.common.web.DataScope.TEAM);
    assertThat(app.crm.common.web.DataScope.of("OWN")).isEqualTo(app.crm.common.web.DataScope.OWN);
    assertThat(app.crm.common.web.DataScope.of("SOMETHING")).isEqualTo(app.crm.common.web.DataScope.OWN);
    assertThat(app.crm.common.web.DataScope.of(null)).isEqualTo(app.crm.common.web.DataScope.OWN);
    assertThat(app.crm.common.web.DataScope.ALL.seesAll()).isTrue();
    assertThat(app.crm.common.web.DataScope.OWN.seesAll()).isFalse();
  }
}
