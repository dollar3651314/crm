package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 按单号的后台写接口都要有数据范围探测用例（crm-batch-b#3；#278 审查 🔴1 → #328 同类第 2 次，按 C165 ③ 升成机器检查）。
 * <p>借 Spring MVC 自己的映射（{@link AdminEndpointsListedTest#actual}，即 RequestMappingHandlerMapping 的算法）枚举 {@code /api/admin/**} 下全部接口，
 * 挑出<b>不是 GET、路径里带路径变量</b>（{@code {id}}、{@code {no}}、{@code {customerId}} ……）的写接口。每个必须二选一：
 * <ul>
 *   <li>登记在 {@link #PROBES}：接口 → 探测用例（"包.类#方法"，包从 {@code app.crm} 下算）。这个方法要存在、标 {@code @Test}、
 *       标 {@link ScopeProbe} 并在里面列了这个接口（用例自己声明探的是谁，表和用例两头对得上）；</li>
 *   <li>登记在 {@link #EXEMPT} 写理由（不是客户数据、列表本来就不按数据范围……）。豁免只许删不许加（{@code scripts/check-shrink-only.mjs} 和目标分支比）。</li>
 * </ul>
 * 探测用例的口径：名下范围的员工拿范围外的单号、不存在的单号各调一次，响应（状态码 + body，去掉追踪号）一模一样，单子不变。
 * <p><b>这个检查自己能被怎么骗</b>：拦了（下面的自测）：新加按单号写接口没登记；登记的用例类 / 方法不存在；方法不是 @Test；方法没标 @ScopeProbe 或没列这个接口；
 * 同一接口既探测又豁免；表里的接口已经没有了。拦不了（靠审查）：用例标了注解但没真的调这个接口、没比不存在的单号；GET 接口（读接口的范围由 DataScopeEndpointsTest 和各详情用例管）；
 * 函数式路由（{@link AdminEndpointsListedTest} 另有断言后台没有）。
 */
class ScopeProbeRegistryTest {
  static final String P = "admin.auth.ScopeByIdProbeTest#";

  /** 按单号的写接口 → 探测用例 */
  static final Map<String, String> PROBES = Map.ofEntries(
      Map.entry("POST /api/admin/recon/diffs/{id}/rejudge", P + "withdrawalRejudge"),
      Map.entry("POST /api/admin/recon/diffs/{id}/makeup", P + "makeup"),
      Map.entry("POST /api/admin/recon/diffs/{id}/claim", P + "reconDiffActions"),
      Map.entry("POST /api/admin/recon/diffs/{id}/release", P + "reconDiffActions"),
      Map.entry("POST /api/admin/recon/diffs/{id}/acknowledge", P + "reconDiffActions"),
      Map.entry("POST /api/admin/recon/diffs/{id}/close", P + "reconDiffActions"),
      Map.entry("POST /api/admin/risk/restrictions/{id}/release", P + "restrictionRelease"),
      Map.entry("POST /api/admin/risk/commission-freezes/{id}/release", P + "restrictionRelease"),
      Map.entry("POST /api/admin/funds/deposit-exceptions/{id}/claim", P + "depositExceptions"),
      Map.entry("POST /api/admin/funds/deposit-exceptions/{id}/not-credit", P + "depositExceptions"),
      Map.entry("POST /api/admin/funds/deposit-exceptions/{id}/adjustment", P + "depositExceptions"),
      Map.entry("POST /api/admin/funds/restore-check/items/{id}/checked", P + "restoreCheck"),
      Map.entry("POST /api/admin/funds/restore-check/withdrawals/{id}/verdict", P + "restoreCheck"),
      Map.entry("POST /api/admin/funds/withdrawals/{id}/refund", P + "withdrawalRefund"),
      Map.entry("POST /api/admin/funds/adjustments/{id}/ack-exec-failed", P + "adjustmentAck"),
      Map.entry("POST /api/admin/funds/transfers/{id}/mark-done", P + "transferMarks"),
      Map.entry("POST /api/admin/funds/transfers/{id}/mark-failed", P + "transferMarks"),
      Map.entry("POST /api/admin/funds/transfers/{id}/pick-deal", P + "transferMarks"),
      Map.entry("POST /api/admin/customers/{id}/disable", P + "customerActions"),
      Map.entry("POST /api/admin/customers/{id}/enable", P + "customerActions"),
      Map.entry("POST /api/admin/customers/{id}/notes", P + "customerActions"),
      Map.entry("POST /api/admin/customers/{id}/follow-ups", P + "customerActions"),
      Map.entry("POST /api/admin/customers/{id}/tags", P + "customerActions"),
      Map.entry("DELETE /api/admin/customers/{id}/tags/{tagId}", P + "customerActions"),
      Map.entry("POST /api/admin/customers/{id}/withdraw-addresses/block", P + "customerActions"),
      Map.entry("POST /api/admin/kyc/customers/{customerId}/revoke", P + "kycCustomers"),
      Map.entry("POST /api/admin/kyc/customers/{customerId}/reset-reject", P + "kycCustomers"),
      Map.entry("POST /api/admin/kyc/customers/{customerId}/doc-no", P + "kycCustomers"),
      Map.entry("POST /api/admin/kyc/customers/{customerId}/purge", P + "kycCustomers"),
      Map.entry("POST /api/admin/kyc/approvals/{approvalId}/reject", P + "approvals"),
      Map.entry("POST /api/admin/approvals/{id}/claim", P + "approvals"),
      Map.entry("POST /api/admin/approvals/{id}/release", P + "approvals"),
      Map.entry("POST /api/admin/approvals/{id}/approve", P + "approvals"),
      Map.entry("POST /api/admin/approvals/{id}/reject", P + "approvals"),
      Map.entry("POST /api/admin/approvals/{id}/withdraw", P + "approvals"));

  /** 不写探测用例的按单号写接口 → 理由。只许删不许加（check-shrink-only 和目标分支比） */
  static final Map<String, String> EXEMPT = Map.ofEntries(
      Map.entry("DELETE /api/admin/alert-recipients/{id}", "提醒收件人是系统设置（XT 权限点），不是客户数据，没有数据范围"),
      Map.entry("POST /api/admin/alert-recipients/{id}/retry", "提醒收件人是系统设置（XT 权限点），不是客户数据，没有数据范围"),
      Map.entry("POST /api/admin/approvals/{id}/test-suspend", "只在非生产环境开放（nonProdOnly），先判数据范围；只对测试类型 TEST 的审批单（不涉及客户，只按权限点），别的类型一律拒"),
      Map.entry("POST /api/admin/approvals/{id}/test-unsuspend/{suspendId}", "只在非生产环境开放（nonProdOnly），先判数据范围；只对测试类型 TEST 的审批单（不涉及客户，只按权限点），别的类型一律拒"),
      Map.entry("POST /api/admin/ib/accounts/{login}/owner", "列表已是 @NoDataScope，自定义名下角色拿到这个权限点也看全部，属于设计（要不要加数据范围待产品定，遗留 crm-scope-fix-1 第 8 条）；IB 名下账号按 IB 查、不按销售归属（AdminIbController 列表 @NoDataScope），改归属和列表口径一致"),
      Map.entry("PUT /api/admin/ib/applications/{no}/draft", "列表已是 @NoDataScope，自定义名下角色拿到这个权限点也看全部，属于设计（要不要加数据范围待产品定，遗留 crm-scope-fix-1 第 8 条）；IB 申请只有审核权限（运营、超管，数据范围全部）能看（AdminIbApplyController 列表 @NoDataScope）"),
      Map.entry("POST /api/admin/mail-templates/{key}", "通知模板是系统设置，不是客户数据"),
      Map.entry("POST /api/admin/mail-templates/{key}/preview", "通知模板是系统设置，不是客户数据"),
      Map.entry("POST /api/admin/mt/account-types/{code}", "账户类型是平台配置，不是客户数据"),
      Map.entry("POST /api/admin/mt/alerts/{id}/ack", "MT5 提醒队列是平台运维（列表 @NoDataScope），不挂客户归属"),
      Map.entry("POST /api/admin/mt/alerts/{id}/ignore", "MT5 提醒队列是平台运维（列表 @NoDataScope），不挂客户归属"),
      Map.entry("POST /api/admin/mt/sync-baseline/{id}/cancel", "MT5 同步基线是平台运维（列表 @NoDataScope），不挂客户归属"),
      Map.entry("POST /api/admin/mt/leverage/orders/{id}/check", "列表已是 @NoDataScope，自定义名下角色拿到这个权限点也看全部，属于设计（要不要加数据范围待产品定，遗留 crm-scope-fix-1 第 8 条）；改杠杆单审批 / 核对队列按单据状态取、审核人不按客户数据范围（列表 @NoDataScope）"),
      Map.entry("POST /api/admin/mt/leverage/orders/{id}/manual", "列表已是 @NoDataScope，自定义名下角色拿到这个权限点也看全部，属于设计（要不要加数据范围待产品定，遗留 crm-scope-fix-1 第 8 条）；改杠杆单审批 / 核对队列按单据状态取、审核人不按客户数据范围（列表 @NoDataScope）"),
      Map.entry("POST /api/admin/mt/open/orders/{id}/check", "列表已是 @NoDataScope，自定义名下角色拿到这个权限点也看全部，属于设计（要不要加数据范围待产品定，遗留 crm-scope-fix-1 第 8 条）；开户单审批 / 核对队列按单据状态取、审核人不按客户数据范围（列表 @NoDataScope）"),
      Map.entry("POST /api/admin/mt/open/orders/{id}/manual", "列表已是 @NoDataScope，自定义名下角色拿到这个权限点也看全部，属于设计（要不要加数据范围待产品定，遗留 crm-scope-fix-1 第 8 条）；开户单审批 / 核对队列按单据状态取、审核人不按客户数据范围（列表 @NoDataScope）"),
      Map.entry("POST /api/admin/commission/deals/{deal}/recalc", "列表已是 @NoDataScope，自定义名下角色拿到这个权限点也看全部，属于设计（要不要加数据范围待产品定，遗留 crm-scope-fix-1 第 8 条）；返佣财务口径，佣金明细、跳过的成交不按销售归属分（列表 @NoDataScope）"),
      Map.entry("POST /api/admin/rebate/chains/{bottomIbId}/quota", "返佣方案和 IB 链是公司级配置，不按销售归属分（列表 @NoDataScope）"),
      Map.entry("POST /api/admin/rebate/plans/{planId}/apply", "返佣方案是公司级配置，不属于哪位客户（列表 @NoDataScope）"),
      Map.entry("POST /api/admin/rebate/plans/{planId}/submit", "返佣方案是公司级配置，不属于哪位客户（列表 @NoDataScope）"),
      Map.entry("PUT /api/admin/rebate/plans/{planId}/draft", "返佣方案是公司级配置，不属于哪位客户（列表 @NoDataScope）"),
      Map.entry("POST /api/admin/notices/{id}/read", "员工自己的站内信，按收件员工本人过滤（staff_id = 自己），和客户数据范围无关"),
      Map.entry("POST /api/admin/roles/{id}", "角色管理，不是客户数据（XT 权限点）"),
      Map.entry("POST /api/admin/roles/{id}/disable", "角色管理，不是客户数据（XT 权限点）"),
      Map.entry("POST /api/admin/roles/{id}/enable", "角色管理，不是客户数据（XT 权限点）"),
      Map.entry("POST /api/admin/staff/{id}/disable", "员工管理，不是客户数据（XT 权限点）"),
      Map.entry("POST /api/admin/staff/{id}/resend-invite", "员工管理，不是客户数据（XT 权限点）"),
      Map.entry("POST /api/admin/staff/{id}/reset-2fa", "员工管理，不是客户数据（XT 权限点）"),
      Map.entry("POST /api/admin/staff/{id}/restore", "员工管理，不是客户数据（XT 权限点）"),
      Map.entry("POST /api/admin/staff/{id}/role", "员工管理，不是客户数据（XT 权限点）"),
      Map.entry("POST /api/admin/staff/{id}/team", "员工管理，不是客户数据（XT 权限点）"),
      Map.entry("PUT /api/admin/settings/params/{key}", "系统参数，不是客户数据"));

  /** 要登记的接口：不是 GET（含不写方法的 ALL）、路径里带路径变量 */
  static List<String> byIdWrites(List<String> endpoints) {
    List<String> out = new ArrayList<>();
    for (String e : endpoints) if (!e.startsWith("GET ") && e.contains("{")) out.add(e);
    return out;
  }

  /** "包.类#方法"（包从 app.crm 下算）→ 方法；类或方法不存在返回 null */
  static Method resolve(String ref) {
    int i = ref.indexOf('#');
    if (i < 0) return null;
    try {
      Class<?> c = Class.forName("app.crm." + ref.substring(0, i));
      for (Method m : c.getDeclaredMethods()) if (m.getName().equals(ref.substring(i + 1)) && m.getParameterCount() == 0) return m;
      return null;
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  static List<String> problems(List<String> endpoints, Map<String, String> probes, Map<String, String> exempt, Function<String, Method> resolver) {
    List<String> bad = new ArrayList<>();
    List<String> need = byIdWrites(endpoints);
    for (String e : need) {
      boolean p = probes.containsKey(e);
      boolean x = exempt.containsKey(e);
      if (!p && !x) bad.add("按单号的写接口 " + e + " 没登记：写一条数据范围探测用例登记进 PROBES，或者（不是客户数据的）登记进 EXEMPT 写理由");
      if (p && x) bad.add(e + " 既登记了探测用例又登记了豁免，只能选一个");
    }
    for (Map.Entry<String, String> en : probes.entrySet()) {
      String e = en.getKey();
      if (!need.contains(e)) bad.add("PROBES 里的 " + e + " 不是现有的按单号写接口（删掉这条）");
      Method m = resolver.apply(en.getValue());
      if (m == null) {
        bad.add(e + " 登记的探测用例 " + en.getValue() + " 不存在");
        continue;
      }
      if (!m.isAnnotationPresent(Test.class)) bad.add(e + " 登记的探测用例 " + en.getValue() + " 不是 @Test");
      ScopeProbe sp = m.getAnnotation(ScopeProbe.class);
      if (sp == null || !Arrays.asList(sp.value()).contains(e)) bad.add(e + " 登记的探测用例 " + en.getValue() + " 没有在 @ScopeProbe 里列这个接口");
    }
    for (Map.Entry<String, String> en : exempt.entrySet()) {
      if (!need.contains(en.getKey())) bad.add("EXEMPT 里的 " + en.getKey() + " 不是现有的按单号写接口（删掉这条）");
      if (en.getValue() == null || en.getValue().isBlank()) bad.add("EXEMPT 里的 " + en.getKey() + " 没写理由");
    }
    return bad;
  }

  @Test
  @DisplayName("按单号的后台写接口（不是 GET、路径带变量）都登记了数据范围探测用例（用例存在、是 @Test、@ScopeProbe 列了它）或写了理由的豁免")
  void 按单号写接口都有探测用例() {
    var classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    List<String> all = AdminEndpointsListedTest.actual(classes);
    assertThat(byIdWrites(all)).as("扫到了现有的按单号写接口（包名没写错）").contains("POST /api/admin/recon/diffs/{id}/makeup", "POST /api/admin/staff/{id}/disable");
    assertThat(problems(all, PROBES, EXEMPT, ScopeProbeRegistryTest::resolve)).isEmpty();
  }

  // ---------------------------------------------------------------- 自测：必拦

  static final String NEW = "POST /api/admin/widgets/{id}/zap";

  @ScopeProbe("POST /api/admin/widgets/{id}/zap")
  @Test
  void fixtureProbe() {
    // 自测用的"探测用例"：只为让 resolve 找得到一个标了 @ScopeProbe 的 @Test 方法
  }

  void notATest() {}

  @Test
  @DisplayName("自测：新加一个按单号写接口没登记 → 报；登记了但用例类 / 方法不存在 → 报；方法不是 @Test、没标 @ScopeProbe / 没列这个接口 → 报；登记对了 → 不报")
  void 自测必拦() {
    List<String> eps = List.of("GET /api/admin/widgets/{id}", NEW, "POST /api/admin/widgets");
    Function<String, Method> r = ScopeProbeRegistryTest::resolve;
    assertThat(byIdWrites(eps)).as("GET 和不带路径变量的不算").containsExactly(NEW);
    assertThat(problems(eps, Map.of(), Map.of(), r)).singleElement().asString().contains("没登记");
    assertThat(problems(eps, Map.of(NEW, "arch.NoSuchProbeTest#x"), Map.of(), r)).singleElement().asString().contains("不存在");
    assertThat(problems(eps, Map.of(NEW, "arch.ScopeProbeRegistryTest#noSuchMethod"), Map.of(), r)).singleElement().asString().contains("不存在");
    assertThat(problems(eps, Map.of(NEW, "arch.ScopeProbeRegistryTest#notATest"), Map.of(), r)).anyMatch(s -> s.contains("不是 @Test"))
        .anyMatch(s -> s.contains("没有在 @ScopeProbe 里列"));
    assertThat(problems(eps, Map.of(NEW, "arch.ScopeProbeRegistryTest#自测必拦"), Map.of(), r)).singleElement().asString().contains("没有在 @ScopeProbe 里列");
    assertThat(problems(eps, Map.of(NEW, "arch.ScopeProbeRegistryTest#fixtureProbe"), Map.of(), r)).as("登记对了").isEmpty();
    assertThat(problems(eps, Map.of(), Map.of(NEW, "不是客户数据"), r)).as("豁免写了理由").isEmpty();
    assertThat(problems(eps, Map.of(), Map.of(NEW, " "), r)).singleElement().asString().contains("没写理由");
    assertThat(problems(eps, Map.of(NEW, "arch.ScopeProbeRegistryTest#fixtureProbe"), Map.of(NEW, "x"), r)).anyMatch(s -> s.contains("只能选一个"));
    assertThat(problems(List.of(), Map.of(NEW, "arch.ScopeProbeRegistryTest#fixtureProbe"), Map.of("POST /x/{id}", "y"), r)).hasSize(2)
        .allMatch(s -> s.contains("删掉这条"));
  }
}
