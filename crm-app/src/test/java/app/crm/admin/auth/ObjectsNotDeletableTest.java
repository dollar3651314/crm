package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 第 6 批 B6-8 口径总核 AC-30-01：7 种对象（资金单、钱包流水、佣金明细、日结单、审批单、审计日志、成交副本）后台没有删除入口，改错只能作废或冲正。
 * 读 Spring 实际注册的路由（不是清单）：DELETE 只许下面两个（都不是这 7 种对象），任何路径都不许带 delete / remove / purge / truncate 动作词（KH-18 清理证件资料除外）。
 */
class ObjectsNotDeletableTest extends AdminTestSupport {
  /** 现有的 DELETE：提醒邮箱（XT-04）、客户标签（KH-11）——都不是 AC-30-01 的 7 种对象 */
  static final Set<String> DELETE_ALLOWED = Set.of("/api/admin/alert-recipients/{id}", "/api/admin/customers/{id}/tags/{tagId}");
  /** 带删除动作词、但不是这 7 种对象的：KH-18 清理证件资料（S-Q48，只清证件文件，客户和 KYC 记录留着） */
  static final Set<String> VERB_ALLOWED = Set.of("/api/admin/kyc/customers/{customerId}/purge");

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  RequestMappingHandlerMapping mapping;

  @Test
  @DisplayName("AC-30-01 7 种对象后台没有删除入口：实际注册的 DELETE 只有提醒邮箱和客户标签，没有别的路径带删除动作词（KH-18 清理证件除外）")
  void AC_30_01_七种对象没有删除入口() {
    Set<String> deletes = new TreeSet<>();
    Set<String> verbs = new TreeSet<>();
    mapping.getHandlerMethods().forEach((info, method) -> {
      Set<String> paths = info.getPatternValues();
      if (info.getMethodsCondition().getMethods().contains(RequestMethod.DELETE)) deletes.addAll(paths);
      for (String p : paths) {
        String low = p.toLowerCase(Locale.ROOT);
        if ((low.contains("delete") || low.contains("remove") || low.contains("purge") || low.contains("truncate")) && !VERB_ALLOWED.contains(p)) verbs.add(p);
      }
    });
    assertThat(deletes).as("DELETE 接口").isEqualTo(DELETE_ALLOWED);
    assertThat(verbs).as("带删除动作词的路径").isEmpty();
  }

  @Test
  @DisplayName("AC-35-06 LB-10 没有导出：实际注册的路由里没有 export / download / csv / xlsx（第一期不做导出，FL-Q28）")
  void AC_35_06_没有导出接口() {
    Set<String> hits = new TreeSet<>();
    mapping.getHandlerMethods().forEach((info, method) -> {
      for (String p : info.getPatternValues()) {
        String low = p.toLowerCase(Locale.ROOT);
        if (low.contains("export") || low.contains("download") || low.contains("csv") || low.contains("xlsx")) hits.add(p);
      }
    });
    assertThat(mapping.getHandlerMethods()).as("真读到了路由").hasSizeGreaterThan(100);
    assertThat(hits).as("导出类接口").isEmpty();
  }
}
