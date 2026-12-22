package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.RequiresPermission;
import app.crm.arch.PagingEndpointsTest.Endpoint;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;

/**
 * 机器检查（B6-12，#124 审查 🔴1）：后台"不带客户"的全局列表不许用"看某个客户的 xx"这类权限点放行。
 *
 * <p>KH-02～KH-18 是客户详情里的一块（看客户的 KYC 档案、交易账号、入金记录、划转记录……），只该在看某一个客户时用；
 * 全局列表（路径里没有 {@code {…}}）要守它自己那页的权限点（资金管理 ZJ-01 等）。以前资金管理的出金、划转列表守 KH-17，
 * 只核了"有 ZJ-01 的角色都有 KH-17"一个方向，没核反方向"有 KH-17 没有 ZJ-01 的角色（客服、销售）直接输网址能看全部"。
 * 这条按接口查反方向：列表的 {@code @RequiresPermission} 里（多个 = 任一即可）只要出现 KH-02～KH-18 就红。
 * 预置角色逐个核两个方向的实测在 {@code admin/auth/FundListPermTest}。
 *
 * <p>"列表"的认法、路径拼法和 M9 {@link DataScopeEndpointsTest} 一样；KH-01（客户列表本身）不算客户详情权限点。
 */
class GlobalListPermTest {
  static final String RULE = "全局列表（路径不带客户号）不能用客户详情权限点（KH-02～KH-18）放行，要守它那一页自己的权限点";

  /** 是不是"看某个客户的 xx"这类权限点：KH-02～KH-18（KH-01 是客户列表本身） */
  static boolean customerDetailPerm(String p) {
    if (!p.startsWith("KH-")) return false;
    int n = Integer.parseInt(p.substring(3));
    return n >= 2;
  }

  static List<String> problems(Iterable<JavaClass> classes) {
    Set<String> notList = PagingEndpointsTest.NOT_LIST.keySet();
    Set<String> wrapped = DataScopeEndpointsTest.WRAPPED.keySet();
    List<String> bad = new ArrayList<>();
    for (Endpoint e : PagingEndpointsTest.endpoints(classes)) {
      if (e.path().contains("{")) continue;
      if (!DataScopeEndpointsTest.isAdminList(e, PagingEndpointsTest.EXEMPT, notList, wrapped)) continue;
      RequiresPermission rp = AnnotatedElementUtils.findMergedAnnotation(e.m(), RequiresPermission.class);
      if (rp == null) rp = AnnotatedElementUtils.findMergedAnnotation(e.handler(), RequiresPermission.class);
      if (rp == null) continue;
      List<String> kh = Arrays.stream(rp.value()).filter(GlobalListPermTest::customerDetailPerm).toList();
      if (!kh.isEmpty()) bad.add(e.path() + "（" + e.handler().getSimpleName() + "#" + e.m().getName() + "，" + String.join("、", kh) + "）：" + RULE);
    }
    return bad;
  }

  @Test
  @DisplayName("B6-12：crm-app 后台不带客户号的列表接口，没有一个用 KH-02～KH-18 放行")
  void 全局列表不用客户详情权限点() {
    assertThat(problems(DataScopeEndpointsTest.production())).isEmpty();
  }

  @Test
  @DisplayName("B6-12 反例：守 KH-17 的全局列表红（单个、任一即可里混一个都红）；带 {id} 的、守 ZJ-01 的、守 KH-01 的不红")
  void 反例() {
    var classes = new ClassFileImporter().importPackages("archfixture.globallist");
    assertThat(problems(classes)).containsExactlyInAnyOrder(
        "/api/admin/fixture-glp/a（GlpFixtureController#kh17，KH-17）：" + RULE,
        "/api/admin/fixture-glp/b（GlpFixtureController#anyOf，KH-16）：" + RULE);
  }
}
