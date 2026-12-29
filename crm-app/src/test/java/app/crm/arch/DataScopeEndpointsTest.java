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
import org.springframework.core.annotation.AnnotatedElementUtils;

/**
 * 机器检查 M9（第 1 批 D4-a1，R-31-02、35 的 LB-7）：后台每个列表接口都要说明数据范围——标 {@link DataScoped}（按看的人的数据范围过滤，
 * 用 {@link DataScope#clause} 拼条件），或者 {@link NoDataScope} 写明为什么不按（理由不能是空白）。
 *
 * <p>接在 M4 {@link PagingEndpointsTest} 上：读编译后的类（ArchUnit 导入 + 反射读注解，不读源码、不用正则），"GET 接口"的认法、路径拼法用它的
 * {@link PagingEndpointsTest#endpoints}。"列表接口" = {@code /api/admin} 下的 GET，返回 {@link Paging.Page}，或者返回集合 / 数组 / Stream，
 * 或者登记在 M4 的 {@link PagingEndpointsTest#EXEMPT}（还没分页的老列表，例如审批列表返回 Map）；M4 的 {@link PagingEndpointsTest#NOT_LIST}
 * （下拉选项、固定目录、角标）不算。全量扫 {@code app.crm} 的正式代码。
 * 另外 {@link #WRAPPED}（用 Map 包着的列表，例如首页待办）登记在 NOT_LIST 里也算列表（PR #26 联合审查 🟡3）。
 * <p>五条规则，报错带规则原文：① 两个注解都没标；② {@code @NoDataScope} 理由是空白；③ 两个都标了；④ {@link #WHITELIST}（按完整类名，整个控制器不查）
 * 里的类找不到、或者它没有后台列表接口（白名单不能悄悄过期）；⑤ {@link #WRAPPED} 里的路径没有接口。每条规则一个反例（{@code archfixture.datascope}），每个反例只违反这一条；
 * 映射写在父类、接口、组合注解上、类上和方法上路径要合并的四种各一个反例（PR #26 联合审查 🟡2）。注解按合并语义找（父类、接口方法上标的也算）。
 * <p>看不到的：返回 {@code Object} / {@code ResponseEntity<?>} 再塞列表的、不在 {@code /api/admin} 下的接口（门户随门户批次加）——和 M4 一样。
 */
class DataScopeEndpointsTest {
  /** 整个控制器都不用说明数据范围的（完整类名 → 不需要理由，因为理由写在类上没有地方放；现在没有）。宁可每个方法标 @NoDataScope */
  static final Set<String> WHITELIST = Set.of();

  /**
   * 用 Map 包着的列表（PR #26 联合审查 🟡3）：返回一个对象、里面装着一串记录，M4 按"不是要翻页的列表"登记在 NOT_LIST（条数有上限），
   * 但它列的是什么人的东西照样要说明数据范围。路径 → 为什么算列表。名单里的路径要有对应的接口（规则 5）。
   */
  static final java.util.Map<String, String> WRAPPED = java.util.Map.of(
      "/api/admin/home/todos", "首页待办：items 是一串待办（审批单张数、员工、提醒邮箱），包在对象里带 now",
      "/api/admin/perf/board", "业绩看板（B5-9）：rows 是每个销售一行，包在对象里带合计和服务器日");

  static final String MISSING = "规则 1：后台列表接口要标 @DataScoped 或 @NoDataScope(\"理由\")";
  static final String BLANK = "规则 2：@NoDataScope 要写不按数据范围的理由，不能是空白";
  static final String BOTH = "规则 3：@DataScoped 和 @NoDataScope 只能标一个";
  static final String STALE = "规则 4：白名单（完整类名）里的类要存在、并且有后台列表接口";
  static final String WRAPPED_STALE = "规则 5：\"用 Map 包着的列表\"名单里的路径要有对应的后台接口";

  /** 是不是后台列表接口（M4 的 NOT_LIST 里登记过"不是列表"的——下拉选项、固定目录——不算，除非也在"用 Map 包着的列表"名单里） */
  static boolean isAdminList(Endpoint e, Set<String> exempt, Set<String> notList, Set<String> wrapped) {
    if (!e.path().startsWith("/api/admin")) return false;
    if (wrapped.contains(e.path())) return true;
    if (notList.contains(e.path())) return false;
    Class<?> rt = e.m().getReturnType();
    return Paging.Page.class.isAssignableFrom(rt) || Collection.class.isAssignableFrom(rt) || Iterable.class.isAssignableFrom(rt) || rt.isArray()
        || BaseStream.class.isAssignableFrom(rt) || exempt.contains(e.path());
  }

  /** 违反规则的地方（每条带规则原文） */
  static List<String> problems(Iterable<JavaClass> classes, Set<String> whitelist, Set<String> exempt, Set<String> notList, Set<String> wrapped) {
    List<String> bad = new ArrayList<>();
    Set<String> listClasses = new TreeSet<>();
    Set<String> paths = new TreeSet<>();
    for (Endpoint e : PagingEndpointsTest.endpoints(classes)) {
      paths.add(e.path());
      if (!isAdminList(e, exempt, notList, wrapped)) continue;
      String cls = e.handler().getName();
      listClasses.add(cls);
      if (whitelist.contains(cls)) continue;
      String where = e.path() + "（" + cls + "#" + e.m().getName() + "）：";
      // 按合并语义找（父类、接口方法上标的也算，和 Spring 认映射一样）
      boolean scoped = AnnotatedElementUtils.hasAnnotation(e.m(), DataScoped.class);
      NoDataScope no = AnnotatedElementUtils.findMergedAnnotation(e.m(), NoDataScope.class);
      if (scoped && no != null) bad.add(where + BOTH);
      else if (!scoped && no == null) bad.add(where + MISSING);
      else if (no != null && no.value().isBlank()) bad.add(where + BLANK);
    }
    for (String cls : new TreeSet<>(whitelist)) if (!listClasses.contains(cls)) bad.add(cls + "：" + STALE);
    for (String p : new TreeSet<>(wrapped)) if (!paths.contains(p)) bad.add(p + "：" + WRAPPED_STALE);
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
    assertThat(problems(classes, WHITELIST, PagingEndpointsTest.EXEMPT, notList, WRAPPED.keySet())).isEmpty();
    List<String> lists = new ArrayList<>();
    for (Endpoint e : PagingEndpointsTest.endpoints(classes)) if (isAdminList(e, PagingEndpointsTest.EXEMPT, notList, WRAPPED.keySet())) lists.add(e.path());
    assertThat(lists).as("扫到的后台列表接口（包名没写错、老列表、用 Map 包着的列表也算进来）")
        .containsExactlyInAnyOrder("/api/admin/audit", "/api/admin/notices", "/api/admin/staff", "/api/admin/teams", "/api/admin/roles", "/api/admin/approvals", "/api/admin/home/todos",
            // B2-2～B2-8（外包第 2 版）：客户、IB 推广与归属、MT5 账号类型 / 同步 / 开户 / 改杠杆的后台列表，共 14 个（第 2 轮：去掉推广码列表、加账号类型）
            "/api/admin/customers", "/api/admin/customers/tags",
            // 第 6 批 B6-11a：客户档案的登录记录（KH-08）、操作记录（KH-09），先核这位客户在数据范围内
            "/api/admin/customers/{id}/activity", "/api/admin/customers/{id}/login-logs",
            // 第 6 批 B6-11b：客户档案的备注（KH-10），先核这位客户在数据范围内（出金钱包地址回 Map，扫描不算列表；范围由 CustomerActionsTest 核）
            "/api/admin/customers/{id}/notes",
            // 第 6 批 B6-11c：客户档案的划转 / 互转（KH-17），先核这位客户在数据范围内
            "/api/admin/customers/{id}/transfers",
            "/api/admin/ib/accounts", "/api/admin/ib/default-parent",
            "/api/admin/mt/account-types", "/api/admin/mt/accounts", "/api/admin/mt/alerts", "/api/admin/mt/changes", "/api/admin/mt/groups",
            "/api/admin/mt/symbols", "/api/admin/mt/sync-runs", "/api/admin/mt/leverage/orders", "/api/admin/mt/open/orders",
            // 第 2 批收尾（#46 偏离第 4 条）：MT5 产品组
            "/api/admin/mt/symbol-groups",
            // 第 3 批 B3-5：划转记录（ZJ-01，B6-12 前是 KH-17；@DataScoped）
            "/api/admin/funds/transfers",
            // 第 3 批 B3-7：日报（ZJ-02，@DataScoped）
            "/api/admin/reports/daily",
            // 第 4 批派工前我方登记（路径照第 4 批任务书（二），@DataScoped）：只登 B4-1 的出金列表。调账列表（B4-3）、风控限制列表（B4-2）
            // 等 B4-3 / B4-2 派工前再登（先不做的入口不开：B4-1 第一轮为了让这里变绿造了两个空壳 controller，退回）。
            // 外包实现之前这条接口不存在、这里是红的，所以放在不合并的登记分支里，外包 merge 进自己的分支
            "/api/admin/funds/withdrawals",
            // 第 4 批 B4-2 派工前我方登记（2026-12-19，路径照第 4 批任务书（四），@DataScoped）：风控·客户限制列表。
            // 外包实现之前这条接口不存在、这里是红的，放在不合并的登记分支 claude/dev-crm-b4-2-register-red，外包 merge 进自己的分支
            "/api/admin/risk/restrictions",
            // 第 4 批 B4-3 派工前我方登记（2026-12-19，路径照第 4 批任务书（四），@DataScoped）：调账单（主钱包）列表。
            // 外包实现之前这条接口不存在、这里是红的，放在不合并的登记分支 claude/dev-crm-b4-3-register-red，外包 merge 进自己的分支
            "/api/admin/funds/adjustments",
            // 第 4 批 B4-3 同批实现的入金回调待财务列表（登记分支补登；ZJ-03，@DataScoped）
            "/api/admin/funds/deposit-exceptions",
            // crm-funds-list#1：资金管理 › 全部流水 / 入金（ZJ-01，@DataScoped；按客户所属销售看范围）
            "/api/admin/funds/ledger",
            // 第 5 批 B5-1 派工前我方登记（2026-12-20，路径照第 5 批任务书（三）B5-1"接口写死"）：返佣方案列表、使用这个方案的 IB 链（分页、按 IB 搜）。
            // 外包实现之前这两条接口不存在、这里是红的，放在不合并的登记分支 claude/dev-crm-b5-1-register，外包 merge 进自己的分支
            "/api/admin/rebate/plans", "/api/admin/rebate/plans/{planId}/chains",
            // 第 5 批 B5-2（我方做，路径照第 5 批任务书（三）B5-2"接口写死"）：佣金明细
            "/api/admin/commission/items",
            // 第 5 批 B5-3（我方做，路径照第 5 批任务书（四）B5-3"接口写死"）：日结单
            "/api/admin/commission/settlements",
            // 第 5 批 B5-4（我方做，路径照第 5 批任务书（四）B5-4"接口写死"）：提佣单
            "/api/admin/commission/withdrawals",
            // 第 5 批 B5-5（我方做，路径照第 5 批任务书（五）B5-5"接口写死"）：跳过·数据不完整的成交
            "/api/admin/commission/skipped-deals",
            // 第 5 批 B5-6（我方做，路径照第 5 批任务书（五）B5-6"接口写死"）：IB 申请列表（SP-08，@NoDataScope）
            "/api/admin/ib/applications",
            // 第 5 批 B5-7（我方做，路径照第 5 批任务书（六）B5-7"接口写死"）：IB 列表、下级 IB、名下客户、换上级单（IB-01，@NoDataScope）
            "/api/admin/ib/list", "/api/admin/ib/move-orders", "/api/admin/ib/{customerNo}/sub-ibs", "/api/admin/ib/{customerNo}/customers",
            // 第 5 批 B5-9（我方做）：业绩看板（XS-01，@DataScoped；用 Map 包着的列表，登在 WRAPPED）
            "/api/admin/perf/board",
            // 第 6 批 B6-3：对账差异列表（ZJ-09，@DataScoped；按差异的客户的销售看范围，不是看全部的不看没对上客户的）
            "/api/admin/recon/diffs",
            // 第 6 批 B6-3（#115 审查 🔴1）：对账批次列表（ZJ-09，@DataScoped；一致 / 差异条数只给看全部的，未处理条数按差异的客户算范围）
            "/api/admin/recon/batches");
  }

  @Test
  @DisplayName("M9 反例：规则 1（Page、List、EXEMPT 里的 Map 三种列表各一个）、规则 2、规则 3 各报一条且带规则原文；标对的、门户路径、不是列表的不报")
  void 反例各违反一条() {
    List<String> bad = problems(fixtures(), Set.of(), Set.of("/api/admin/ds-exempt"), Set.of(), Set.of());
    assertThat(bad).filteredOn(s -> s.startsWith("/api/admin/ds-missing（")).singleElement().asString().endsWith(MISSING);
    assertThat(bad).filteredOn(s -> s.startsWith("/api/admin/ds-old（")).singleElement().asString().endsWith(MISSING);
    assertThat(bad).filteredOn(s -> s.startsWith("/api/admin/ds-exempt（")).singleElement().asString().endsWith(MISSING);
    assertThat(bad).filteredOn(s -> s.startsWith("/api/admin/ds-blank（")).singleElement().asString().endsWith(BLANK);
    assertThat(bad).filteredOn(s -> s.startsWith("/api/admin/ds-both（")).singleElement().asString().endsWith(BOTH);
    // PR #26 联合审查 🟡2：映射不在控制器自己的方法上的四种
    for (String p : List.of("ds-inherit", "ds-relative", "ds-iface", "ds-composed")) {
      assertThat(bad).as(p).filteredOn(s -> s.startsWith("/api/admin/" + p + "（")).singleElement().asString().endsWith(MISSING);
    }
    assertThat(bad).as("接口方法上标的 @NoDataScope 也算标了").noneMatch(s -> s.startsWith("/api/admin/ds-iface-ok（"));
    assertThat(bad).as("一共九条，不多不少（ds-ok、ds-iface-ok、/api/portal/ds-something、ds-map、ds-wrapped 都不报）").hasSize(9);
    assertThat(problems(fixtures(), Set.of(), Set.of(), Set.of(), Set.of())).as("返回 Map 的不在 EXEMPT 里就不是列表")
        .noneMatch(s -> s.startsWith("/api/admin/ds-exempt（")).hasSize(8);
    assertThat(problems(fixtures(), Set.of(), Set.of("/api/admin/ds-exempt"), Set.of("/api/admin/ds-old"), Set.of())).as("返回 List 但在 M4 的 NOT_LIST 里登记成不是列表的不算")
        .noneMatch(s -> s.startsWith("/api/admin/ds-old（")).hasSize(8);
  }

  @Test
  @DisplayName("M9 反例（PR #26 联合审查 🟡3）：用 Map 包着的列表登记在 M4 的 NOT_LIST 里也躲不开——在\"用 Map 包着的列表\"名单里就要标；名单里的路径没有接口报规则 5")
  void 用Map包着的列表() {
    Set<String> notList = Set.of("/api/admin/ds-wrapped");
    List<String> bad = problems(fixtures(), Set.of(), Set.of(), notList, Set.of("/api/admin/ds-wrapped"));
    assertThat(bad).filteredOn(s -> s.startsWith("/api/admin/ds-wrapped（")).singleElement().asString().endsWith(MISSING);
    assertThat(problems(fixtures(), Set.of(), Set.of(), notList, Set.of())).as("不在名单里：NOT_LIST 照旧不算列表").noneMatch(s -> s.startsWith("/api/admin/ds-wrapped"));
    List<String> stale = problems(fixtures(), Set.of(), Set.of(), notList, Set.of("/api/admin/ds-wrapped", "/api/admin/no-such"));
    assertThat(stale).filteredOn(s -> s.startsWith("/api/admin/no-such：")).singleElement().asString().endsWith(WRAPPED_STALE);
    assertThat(WRAPPED).as("正式名单：首页待办、业绩看板（B5-9）").containsOnlyKeys("/api/admin/home/todos", "/api/admin/perf/board");
  }

  @Test
  @DisplayName("M9 反例：规则 4——白名单里的类不存在、或者没有后台列表接口（门户控制器、只有非列表接口的）都报；在白名单里的控制器整个不查")
  void 白名单按完整类名() {
    Set<String> exempt = Set.of("/api/admin/ds-exempt");
    List<String> wl = problems(fixtures(), Set.of("archfixture.datascope.DsMissingController"), exempt, Set.of(), Set.of());
    assertThat(wl).as("白名单里的控制器不查，别的照查").noneMatch(s -> s.startsWith("/api/admin/ds-missing（")).hasSize(8);
    for (String stale : List.of("archfixture.datascope.NoSuchController", "archfixture.datascope.DsNonAdminController", "archfixture.datascope.DsNotPageController",
        "DsMissingController")) {
      List<String> p = problems(fixtures(), Set.of(stale), exempt, Set.of(), Set.of());
      assertThat(p).as(stale).filteredOn(s -> s.startsWith(stale + "：")).singleElement().asString().endsWith(STALE);
      assertThat(p).as(stale + "：别的照报").hasSize(10);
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
