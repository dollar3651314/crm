package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.DataScoped;
import app.crm.admin.api.NoDataScope;
import app.crm.arch.PagingEndpointsTest.Endpoint;
import app.crm.common.web.DataScope;
import app.crm.common.web.Paging;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.BaseStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查 M9（第 1 批 D4-a1，R-31-02、35 的 LB-7）：后台每个列表接口都要说明数据范围——标 {@link DataScoped}（按看的人的数据范围过滤，
 * 用 {@link DataScope#clause} 拼条件），或者 {@link NoDataScope} 写明为什么不按（理由不能是空白）。
 *
 * <p>接在 M4 {@link PagingEndpointsTest} 上：读编译后的类（ArchUnit 导入 + 反射读注解，不读源码、不用正则），"GET 接口"的认法、路径拼法用它的
 * {@link PagingEndpointsTest#endpoints}。"列表接口" = {@code /api/admin} 下的 GET，返回 {@link Paging.Page}，或者返回集合 / 数组 / Stream，
 * 或者登记在 M4 的 {@link PagingEndpointsTest#EXEMPT}（还没分页的老列表，例如审批列表返回 Map）；M4 的 {@link PagingEndpointsTest#NOT_LIST}
 * （下拉选项、固定目录、角标）不算。全量扫 {@code app.crm} 的正式代码。
 * <p>四条规则，报错带规则原文：① 两个注解都没标；② {@code @NoDataScope} 理由是空白；③ 两个都标了；④ {@link #WHITELIST}（按完整类名，整个控制器不查）
 * 里的类找不到、或者它没有后台列表接口（白名单不能悄悄过期）。每条规则一个反例（{@code archfixture.datascope}），每个反例只违反这一条。
 * <p>看不到的：返回 {@code Object} / {@code ResponseEntity<?>} 再塞列表的、不在 {@code /api/admin} 下的接口（门户随门户批次加）——和 M4 一样。
 */
class DataScopeEndpointsTest {
  /** 整个控制器都不用说明数据范围的（完整类名 → 不需要理由，因为理由写在类上没有地方放；现在没有）。宁可每个方法标 @NoDataScope */
  static final Set<String> WHITELIST = Set.of();

  static final String MISSING = "规则 1：后台列表接口要标 @DataScoped 或 @NoDataScope(\"理由\")";
  static final String BLANK = "规则 2：@NoDataScope 要写不按数据范围的理由，不能是空白";
  static final String BOTH = "规则 3：@DataScoped 和 @NoDataScope 只能标一个";
  static final String STALE = "规则 4：白名单（完整类名）里的类要存在、并且有后台列表接口";

  /** 是不是后台列表接口（M4 的 NOT_LIST 里登记过"不是列表"的——下拉选项、固定目录——不算） */
  static boolean isAdminList(Endpoint e, Set<String> exempt, Set<String> notList) {
    if (!e.path().startsWith("/api/admin") || notList.contains(e.path())) return false;
    Class<?> rt = e.m().getReturnType();
    return Paging.Page.class.isAssignableFrom(rt) || Collection.class.isAssignableFrom(rt) || Iterable.class.isAssignableFrom(rt) || rt.isArray()
        || BaseStream.class.isAssignableFrom(rt) || exempt.contains(e.path());
  }

  /** 违反规则的地方（每条带规则原文） */
  static List<String> problems(Iterable<JavaClass> classes, Set<String> whitelist, Set<String> exempt, Set<String> notList) {
    List<String> bad = new ArrayList<>();
    Set<String> listClasses = new TreeSet<>();
    for (Endpoint e : PagingEndpointsTest.endpoints(classes)) {
      if (!isAdminList(e, exempt, notList)) continue;
      String cls = e.m().getDeclaringClass().getName();
      listClasses.add(cls);
      if (whitelist.contains(cls)) continue;
      String where = e.path() + "（" + cls + "#" + e.m().getName() + "）：";
      boolean scoped = e.m().isAnnotationPresent(DataScoped.class);
      NoDataScope no = e.m().getAnnotation(NoDataScope.class);
      if (scoped && no != null) bad.add(where + BOTH);
      else if (!scoped && no == null) bad.add(where + MISSING);
      else if (no != null && no.value().isBlank()) bad.add(where + BLANK);
    }
    for (String cls : new TreeSet<>(whitelist)) if (!listClasses.contains(cls)) bad.add(cls + "：" + STALE);
    return bad;
  }

  static Iterable<JavaClass> production() {
    return new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
  }

  static Iterable<JavaClass> fixtures() {
    return new ClassFileImporter().importPackages("archfixture.datascope");
  }

  @Test
  @DisplayName("M9（D4-a1）：crm-app 后台的列表接口（返回 Page、集合，或 M4 的 EXEMPT；NOT_LIST 除外）都标了 @DataScoped 或 @NoDataScope(\"理由\")")
  void 后台列表都要说明数据范围() {
    var classes = production();
    Set<String> notList = PagingEndpointsTest.NOT_LIST.keySet();
    assertThat(problems(classes, WHITELIST, PagingEndpointsTest.EXEMPT, notList)).isEmpty();
    List<String> lists = new ArrayList<>();
    for (Endpoint e : PagingEndpointsTest.endpoints(classes)) if (isAdminList(e, PagingEndpointsTest.EXEMPT, notList)) lists.add(e.path());
    assertThat(lists).as("扫到的后台列表接口（包名没写错、老列表也算进来）")
        .containsExactlyInAnyOrder("/api/admin/audit", "/api/admin/notices", "/api/admin/staff", "/api/admin/roles", "/api/admin/approvals");
  }

  @Test
  @DisplayName("M9 反例：规则 1（Page、List、EXEMPT 里的 Map 三种列表各一个）、规则 2、规则 3 各报一条且带规则原文；标对的、门户路径、不是列表的不报")
  void 反例各违反一条() {
    List<String> bad = problems(fixtures(), Set.of(), Set.of("/api/admin/ds-exempt"), Set.of());
    assertThat(bad).filteredOn(s -> s.startsWith("/api/admin/ds-missing（")).singleElement().asString().endsWith(MISSING);
    assertThat(bad).filteredOn(s -> s.startsWith("/api/admin/ds-old（")).singleElement().asString().endsWith(MISSING);
    assertThat(bad).filteredOn(s -> s.startsWith("/api/admin/ds-exempt（")).singleElement().asString().endsWith(MISSING);
    assertThat(bad).filteredOn(s -> s.startsWith("/api/admin/ds-blank（")).singleElement().asString().endsWith(BLANK);
    assertThat(bad).filteredOn(s -> s.startsWith("/api/admin/ds-both（")).singleElement().asString().endsWith(BOTH);
    assertThat(bad).as("一共五条，不多不少（ds-ok、/api/portal/ds-something、ds-map 都不报）").hasSize(5);
    assertThat(problems(fixtures(), Set.of(), Set.of(), Set.of())).as("返回 Map 的不在 EXEMPT 里就不是列表")
        .noneMatch(s -> s.startsWith("/api/admin/ds-exempt（")).hasSize(4);
    assertThat(problems(fixtures(), Set.of(), Set.of("/api/admin/ds-exempt"), Set.of("/api/admin/ds-old"))).as("返回 List 但在 M4 的 NOT_LIST 里登记成不是列表的不算")
        .noneMatch(s -> s.startsWith("/api/admin/ds-old（")).hasSize(4);
  }

  @Test
  @DisplayName("M9 反例：规则 4——白名单里的类不存在、或者没有后台列表接口（门户控制器、只有非列表接口的）都报；在白名单里的控制器整个不查")
  void 白名单按完整类名() {
    Set<String> exempt = Set.of("/api/admin/ds-exempt");
    List<String> wl = problems(fixtures(), Set.of("archfixture.datascope.DsMissingController"), exempt, Set.of());
    assertThat(wl).as("白名单里的控制器不查，别的照查").noneMatch(s -> s.startsWith("/api/admin/ds-missing（")).hasSize(4);
    for (String stale : List.of("archfixture.datascope.NoSuchController", "archfixture.datascope.DsNonAdminController", "archfixture.datascope.DsNotPageController",
        "DsMissingController")) {
      List<String> p = problems(fixtures(), Set.of(stale), exempt, Set.of());
      assertThat(p).as(stale).filteredOn(s -> s.startsWith(stale + "：")).singleElement().asString().endsWith(STALE);
      assertThat(p).as(stale + "：别的照报").hasSize(6);
    }
  }

  @Test
  @DisplayName("D4-a1：DataScope 认不出的值（空、拼错）按最严的 OWN；ALL / TEAM / OWN 不论大小写和首尾空格")
  void 数据范围解析() {
    assertThat(DataScope.of("ALL")).isEqualTo(DataScope.ALL);
    assertThat(DataScope.of(" team ")).isEqualTo(DataScope.TEAM);
    assertThat(DataScope.of("own")).isEqualTo(DataScope.OWN);
    assertThat(DataScope.of("SOMETHING")).isEqualTo(DataScope.OWN);
    assertThat(DataScope.of("")).isEqualTo(DataScope.OWN);
    assertThat(DataScope.of(null)).isEqualTo(DataScope.OWN);
    assertThat(DataScope.ALL.seesAll()).isTrue();
    assertThat(DataScope.TEAM.seesAll()).isFalse();
    assertThat(DataScope.OWN.seesAll()).isFalse();
  }

  @Test
  @DisplayName("D4-a1：DataScope.clause 拼条件——ALL 不限、OWN 等于本人、TEAM 在团队里（总含本人、去重、没给团队只有本人）；列名不合法直接拒")
  void 数据范围拼条件() {
    assertThat(DataScope.ALL.clause("c.sales_id", 7, List.of(8L))).isEqualTo(new DataScope.Clause("1 = 1", List.of()));
    assertThat(DataScope.OWN.clause("c.sales_id", 7, List.of(8L))).isEqualTo(new DataScope.Clause("c.sales_id = ?", List.of(7L)));
    assertThat(DataScope.TEAM.clause("c.sales_id", 7, List.of(8L, 7L, 9L))).isEqualTo(new DataScope.Clause("c.sales_id IN (?, ?, ?)", List.of(7L, 8L, 9L)));
    assertThat(DataScope.TEAM.clause("sales_id", 7, null)).isEqualTo(new DataScope.Clause("sales_id IN (?)", List.of(7L)));
    assertThat(DataScope.TEAM.clause("sales_id", 7, List.of())).isEqualTo(new DataScope.Clause("sales_id IN (?)", List.of(7L)));
    for (String bad : new String[] {null, "", "c.sales_id = 1 OR 1", "c.sales_id;", "a.b.c", "1col", "c.`x`"}) {
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> DataScope.OWN.clause(bad, 7, null)).as(String.valueOf(bad))
          .isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith("数据范围的列名不合法");
    }
  }
}
