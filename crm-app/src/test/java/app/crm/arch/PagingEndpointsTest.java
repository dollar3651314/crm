package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.web.Paging;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.BaseStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 机器检查 M4（第 1 批 D3a，D3 方案；PR #17 运维审查要列表分页，"从第一个就分页"）：后台的列表接口都分页。读编译后的类（ArchUnit 导入 + 反射读注解），
 * 不靠正则扫源码。规则：{@code /api/admin} 下的每个 GET 接口——
 * <ol>
 *   <li>返回 {@link Paging.Page} 的，要有 page、size、asOf 三个查询参数（每页条数由 {@link Paging#of} 限定 10 / 20 / 50）；</li>
 *   <li>返回集合、数组、Stream 的一律报（要改成 Page），带不带路径变量都一样；</li>
 *   <li>返回别的（Map……）、又没有路径变量的，要么登记在 {@link #NOT_LIST}（不是列表：角标、我是谁、筛选项、固定目录，写明理由），
 *       要么在 {@link #EXEMPT}（D3 之前就有、还没分页的列表；只减不增，补了分页就删掉）；</li>
 *   <li>两张表里的每一条都要对得上一个真的接口（代码删了、改了就删掉登记），EXEMPT 不许比现在多。</li>
 * </ol>
 * 看不到的：返回 {@code Object} / {@code ResponseEntity<?>} 再在运行时塞列表的、不在 {@code /api/admin} 下的接口（门户的接口随门户批次加进来）。
 */
class PagingEndpointsTest {
  /** 不是列表的 GET 接口（路径 → 理由） */
  static final Map<String, String> NOT_LIST = Map.of(
      "/api/admin/me", "我是谁（一个对象）",
      "/api/admin/approvals/badge", "角标数字",
      "/api/admin/notices/badge", "角标数字",
      "/api/admin/audit/options", "筛选项（类别、经办人、动作各最多 200 个）",
      "/api/admin/roles/permissions", "权限点目录（固定的 31 张表，几十条）",
      "/api/admin/staff/roles", "员工页的角色下拉（角色数有限）");

  /** D3 之前就有、还没分页的列表（只减不增；审批列表的分页另开一批，见项目索引第 8 节） */
  static final Set<String> EXEMPT = Set.of("/api/admin/staff", "/api/admin/roles", "/api/admin/approvals");
  static final int EXEMPT_MAX = 3;

  record Endpoint(String path, Method m) {}

  static List<Endpoint> endpoints(Iterable<JavaClass> classes) {
    List<Endpoint> out = new ArrayList<>();
    for (JavaClass jc : classes) {
      Class<?> c = jc.reflect();
      if (!AnnotatedElementUtils.hasAnnotation(c, RestController.class)) continue;
      RequestMapping base = AnnotatedElementUtils.findMergedAnnotation(c, RequestMapping.class);
      List<String> prefixes = base == null || base.path().length == 0 ? List.of("") : List.of(base.path());
      for (Method m : c.getDeclaredMethods()) {
        GetMapping g = AnnotatedElementUtils.findMergedAnnotation(m, GetMapping.class);
        if (g == null) continue;
        List<String> paths = g.path().length == 0 ? List.of("") : List.of(g.path());
        for (String pre : prefixes) for (String p : paths) out.add(new Endpoint(pre + p, m));
      }
    }
    return out;
  }

  static Set<String> params(Method m) {
    Set<String> out = new HashSet<>();
    for (Parameter p : m.getParameters()) {
      RequestParam rp = p.getAnnotation(RequestParam.class);
      if (rp == null) continue;
      String n = !rp.name().isEmpty() ? rp.name() : !rp.value().isEmpty() ? rp.value() : p.isNamePresent() ? p.getName() : "?";
      out.add(n);
    }
    return out;
  }

  /** 违反规则的地方；used 收集用到的登记 */
  static List<String> problems(Iterable<JavaClass> classes, Map<String, String> notList, Set<String> exempt, Set<String> used) {
    List<String> bad = new ArrayList<>();
    for (Endpoint e : endpoints(classes)) {
      if (!e.path().startsWith("/api/admin")) continue;
      Class<?> rt = e.m().getReturnType();
      String where = e.path() + "（" + e.m().getDeclaringClass().getSimpleName() + "#" + e.m().getName() + "）";
      boolean registered = notList.containsKey(e.path()) || exempt.contains(e.path());
      if (registered) used.add(e.path());
      if (rt == Paging.Page.class) {
        if (!params(e.m()).containsAll(List.of("page", "size", "asOf"))) bad.add(where + "：返回 Page 但没有 page、size、asOf 三个参数");
      } else if (Collection.class.isAssignableFrom(rt) || Iterable.class.isAssignableFrom(rt) || rt.isArray() || BaseStream.class.isAssignableFrom(rt)) {
        if (!registered) bad.add(where + "：列表接口直接返回 " + rt.getSimpleName() + "，要改成 Paging.Page");
      } else if (!e.path().contains("{") && !registered) {
        bad.add(where + "：没有路径变量、返回 " + rt.getSimpleName() + "：是列表就改成 Paging.Page；不是列表登记进 NOT_LIST 并写明理由");
      }
    }
    for (String p : notList.keySet()) if (!used.contains(p)) bad.add("NOT_LIST 里的 " + p + " 没有对应的接口（删掉这条）");
    for (String p : exempt) if (!used.contains(p)) bad.add("EXEMPT 里的 " + p + " 没有对应的接口（补了分页、删了接口就删掉这条）");
    if (exempt.size() > EXEMPT_MAX) bad.add("EXEMPT 只减不增：现在 " + exempt.size() + " 条，最多 " + EXEMPT_MAX);
    return bad;
  }

  @Test
  @DisplayName("M4：crm-app 后台的 GET 接口——列表都返回 Paging.Page 且带 page、size、asOf；不是列表的都登记了理由；没分页的老列表只减不增")
  void 后台列表接口都分页() {
    var classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    Set<String> used = new HashSet<>();
    assertThat(problems(classes, NOT_LIST, EXEMPT, used)).isEmpty();
    assertThat(endpoints(classes)).as("扫到了现有的后台接口（包名没写错）").extracting(Endpoint::path).contains("/api/admin/notices", "/api/admin/audit");
  }

  @Test
  @DisplayName("M4 反例：直接返回 List、返回 Map 没登记、Page 少了 size / asOf、只少 asOf、带路径变量返回数组、Stream、路径写在类上，都报；正例不报")
  void 反例() {
    var classes = new ClassFileImporter().importPackages("archfixture.paging");
    List<String> bad = problems(classes, Map.of(), Set.of(), new HashSet<>());
    assertThat(bad).anyMatch(s -> s.startsWith("/api/admin/f1（")).anyMatch(s -> s.startsWith("/api/admin/f2（")).anyMatch(s -> s.startsWith("/api/admin/f3（"))
        .anyMatch(s -> s.startsWith("/api/admin/f4/{id}/history（")).anyMatch(s -> s.startsWith("/api/admin/f5（")).anyMatch(s -> s.startsWith("/api/admin/f6（"))
        .anyMatch(s -> s.startsWith("/api/admin/f7（"));
    assertThat(bad).noneMatch(s -> s.contains("/api/admin/g1")).noneMatch(s -> s.contains("/api/ping2"));
    assertThat(bad).hasSize(7);
  }

  @Test
  @DisplayName("M4 反例：登记了不存在的接口、EXEMPT 比现在多一条，都报（登记表不能悄悄变成后门）")
  void 登记表反例() {
    var classes = new ClassFileImporter().importPackages("archfixture.paging");
    Set<String> more = new HashSet<>(Set.of("/api/admin/f1", "/api/admin/f5", "/api/admin/f6", "/api/admin/f4/{id}/history"));
    List<String> bad = problems(classes, Map.of("/api/admin/f2", "测试", "/api/admin/nothing", "不存在"), more, new HashSet<>());
    assertThat(bad).anyMatch(s -> s.contains("/api/admin/nothing") && s.contains("没有对应的接口")).anyMatch(s -> s.contains("只减不增"));
    assertThat(bad).noneMatch(s -> s.startsWith("/api/admin/f1（")).noneMatch(s -> s.startsWith("/api/admin/f2（"));
  }
}
