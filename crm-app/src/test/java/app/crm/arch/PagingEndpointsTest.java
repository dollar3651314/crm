package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.web.Paging;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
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
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.SessionAttribute;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 机器检查 M4（第 1 批 D3a，D3 方案；PR #17 运维审查要列表分页，"从第一个就分页"）：后台的列表接口都分页。读编译后的类（ArchUnit 导入 + 反射读注解），
 * 不靠正则扫源码。规则：{@code /api/admin} 下的每个 GET 接口——
 * <ol>
 *   <li>返回 {@link Paging.Page} 的，要有 size、after 两个查询参数（游标翻页，PR #18 测试审查 🟡2），不许有 page、offset、asOf（不许按页码跳着取、不许 OFFSET）；</li>
 *   <li>返回集合、数组、Stream 的一律报（要改成 Page），带不带路径变量都一样；</li>
 *   <li>返回别的（Map……）、又没有路径变量的，要么登记在 {@link #NOT_LIST}（不是列表：角标、我是谁、筛选项、固定目录，写明理由），
 *       要么在 {@link #EXEMPT}（D3 之前就有、还没分页的列表；只减不增，补了分页就删掉）；</li>
 *   <li>两张表里的每一条都要对得上一个真的接口（代码删了、改了就删掉登记），EXEMPT 不许比现在多。</li>
 * </ol>
 * 怎么算"GET 接口"（PR #18 测试审查 🟡6、PR #26 联合审查 🟡2 改）：具体的（不是抽象类、接口）{@code @Controller}（含 {@code @RestController}）类，
 * 用 Spring MVC 自己的 {@code RequestMappingHandlerMapping} 算出的映射（见 {@link Mappings}：父类、接口上的映射、组合注解都认，路径按 Spring 的规则合并），
 * 方法为空或含 GET。
 * 怎么算"查询参数"：除了 {@code @PathVariable}、{@code @RequestBody}、{@code @RequestHeader}、{@code @CookieValue}、{@code @RequestAttribute}、
 * {@code @SessionAttribute} 和 Servlet 自己的对象（请求、响应、会话）以外的参数都算——不写 {@code @RequestParam} 的简单参数、
 * {@code @ModelAttribute} 或不加注解的记录 / 对象（Spring 按它的字段从查询串绑定，就把字段都算上）。
 * 看不到的：返回 {@code Object} / {@code ResponseEntity<?>} 再在运行时塞列表的、不在 {@code /api/admin} 下的接口（门户的接口随门户批次加进来）；
 * 不经注解注册的接口（{@code RouterFunction}、手写 {@code HandlerMapping}、Servlet）；运行时配置的路径前缀（{@code configurePathMatch} 的 addPathPrefix，现在没用）；
 * 查询参数只看 Spring 调的那个方法自己的参数注解（参数注解只写在接口方法上的认不出）。
 */
class PagingEndpointsTest {
  /** 不是列表的 GET 接口（路径 → 理由） */
  static final Map<String, String> NOT_LIST = Map.ofEntries(
      Map.entry("/api/admin/me", "我是谁（一个对象）"),
      // crm-sync-baseline#1：MT5 同步记录页"以本轮为新基线"那一块（能不能发起 + 最近一条基线，一个对象）
      Map.entry("/api/admin/mt/sync-baseline", "MT5 同步基线（能不能发起 + 最近一条，一个对象，不是列表）"),
      // crm-sim-mailbox#1：模拟邮箱（仅测试环境、只给超管）：mt5-sim 假邮箱最近固定 20 封（假邮箱自己最多存 200 封、重启清空），不是业务数据列表，不按客户归属
      Map.entry("/api/admin/sim-mailbox", "模拟邮箱最近 20 封（仅测试环境、只给超管；假邮箱在内存里最多 200 封，不翻页）"),
      // crm-sim-console#1：测试环境页的模拟器状态（仅测试环境、只给超管）：一段状态文字 + 最近 5 条回调，不是列表
      Map.entry("/api/admin/sim-console", "模拟器状态（仅测试环境、只给超管）：在不在跑、暂停没有、最近 5 条回调，不是列表"),
      // 第 5 批 B5-9：业绩看板（一个服务器日一个对象：合计 + 每人一行，行数 = 数据范围内当天有业绩的销售，主管是本团队人数）
      Map.entry("/api/admin/perf/board", "业绩看板（一个服务器日的合计 + 每人一行，按数据范围；不翻页）"),
      // 第 5 批 B5-6：升级为 IB 三步向导的预填（一位客户的一份草稿 + 按钮状态；行数 = 方案的格子数）
      Map.entry("/api/admin/ib/apply/preview", "升级为 IB 向导预填（一位客户一份草稿，不是列表）"),
      // 第 5 批 B5-7：换上级弹窗预填（一次换上级的影响 + 每条受影响链一份草稿；链数受层级上限 5 和子树限制）
      Map.entry("/api/admin/ib/move/preview", "换上级预填（一次换上级的影响和草稿，不是列表）"),
      Map.entry("/api/admin/approvals/badge", "角标数字"),
      Map.entry("/api/admin/notices/badge", "角标数字"),
      Map.entry("/api/admin/audit/options", "筛选项（类别、经办人、动作各最多 200 个）"),
      Map.entry("/api/admin/roles/permissions", "权限点目录（固定的 31 张表，几十条）"),
      Map.entry("/api/admin/staff/roles", "员工页的角色下拉（角色数有限）"),
      Map.entry("/api/admin/mail-templates", "通知模板目录（固定 17 个，代码里的 TemplateKey：员工和安全提醒 10 个、客户 5 个、提醒邮箱 2 个）"),
      Map.entry("/api/admin/home/todos", "首页待办（第 1 批 D4-b：审批合成一条、没绑 2FA 的员工每人一条、提醒邮箱一条，条数随员工数，量小）"),
      Map.entry("/api/admin/home/dashboard", "首页经营看板（固定 4 张卡 + 近 7 天每天，一个对象；第 1 批 D4-b，crm-proto-gap#1 接上日报）"),
      Map.entry("/api/admin/restore/status", "恢复数据待确认的状态（单行表的一个对象；第 7 批 B7-1 后台红条）"),
      // 第 7 批 B7-3：恢复核对页一次取全（单子量 = 恢复那一刻的在途单，几类清单 + 计数；B7-4 放行前要核完全部，不分页）
      Map.entry("/api/admin/funds/restore-check", "恢复核对页（恢复状态 + 待财务确认的出金 / 待核对 / 等执行几类清单和计数，量 = 恢复那一刻的在途单；不翻页）"),
      Map.entry("/api/admin/funds/restore-check/orphans", "恢复后孤儿差异块（汇总 + 孤儿差异最多 500 条 + 最近 20 次导入；量 = 恢复点之后对不上的单，第 7 批 B7-5；不翻页）"),
      Map.entry("/api/admin/alert-recipients", "提醒邮箱设置（固定 6 类，每类几个邮箱，一个对象；第 1 批 D4-c）"),
      Map.entry("/api/admin/register/switch", "应急开关\"注册\"现在开着还是关着、关的原因（一个对象；第 2 批收尾 AC-01-06）"),
      Map.entry("/api/admin/mt/open/pause", "应急开关\"开户\"现在开着还是关着（一个对象；第 2 批收尾，设置 › 应急开关）"),
      Map.entry("/api/admin/settings/deposit", "应急开关\"入金\"现在开着还是关着、关的原因、固定 3 条链（一个对象 View；第 3 批 B3-1，设置 › 应急开关）"),
      Map.entry("/api/admin/settings/withdraw", "出金设置（一个对象：开关、上下限、补单时长、限流次数；第 4 批 B4-4，设置 › 应急开关）"),
      Map.entry("/api/admin/settings/params", "系统参数（固定 5 项，一个对象；crm-proto-gap#1 第 4 项，设置 › 系统参数）"),
      Map.entry("/api/admin/settings/transfer", "应急开关\"划转 / 互转\"现在开着还是关着（一个对象 {enabled}；第七批验收插队 crm-transfer-switch，设置 › 应急开关）"),
      Map.entry("/api/admin/customers/handover-preview", "离职交接核对清单（一个对象：名下客户数等几项计数；AC-12-54）"),
      Map.entry("/api/admin/customers/sales-options", "销售下拉（角色带 XS-02 / XS-03 或名下有客户的员工，人数有限；后台第 2 批客户页面）"),
      Map.entry("/api/admin/mt/overview", "MT5 概览（一个对象：账号 / 组 / 品种数、待处理提醒数、最近一次同步；后台 MT5 页面第 2 批去掉了原来没用的 size / after）"),
      Map.entry("/api/admin/auth/session", "会话查询（204 / 401 / 403，没有响应体；给 web 的 Nginx auth_request 用，PR #29 第 3 轮）"),
      Map.entry("/api/admin/rebate/options", "返佣方案编辑器的下拉（一个对象：用户组、产品组、没删的产品、顶级 IB；第 5 批 B5-1）"));

  /** D3 之前就有、还没分页的列表（只减不增；审批列表的分页另开一批，见项目索引第 8 节） */
  static final Set<String> EXEMPT = Set.of("/api/admin/staff", "/api/admin/roles", "/api/admin/approvals");
  static final int EXEMPT_MAX = 3;

  /** 一个 GET 接口：路径、Spring 会调的方法（可能是父类、接口上声明的）、处理它的控制器类 */
  record Endpoint(String path, Method m, Class<?> handler) {}

  /**
   * 借 Spring MVC 自己的 {@link RequestMappingHandlerMapping} 算映射（PR #26 联合审查 🟡2：以前自己 getDeclaredMethods + 字符串拼路径，
   * 父类 / 接口上的映射扫不到，类上 "/api" + 方法上 "admin/x" 拼成 "/apiadmin/x"）。和应用启动时注册接口是同一段代码：
   * 方法按 {@link MethodIntrospector#selectMethods} 沿父类、接口取，注解按合并语义找（组合注解、接口上的注解都认），路径用 PathPatternParser 合并。
   */
  static final class Mappings extends RequestMappingHandlerMapping {
    Mappings() {
      afterPropertiesSet();
    }

    @Override
    protected void initHandlerMethods() {
      // 不从 Spring 上下文里找 bean：只用它算映射
    }

    Map<Method, RequestMappingInfo> of(Class<?> c) {
      return MethodIntrospector.selectMethods(c, (MethodIntrospector.MetadataLookup<RequestMappingInfo>) m -> getMappingForMethod(m, c));
    }
  }

  static List<Endpoint> endpoints(Iterable<JavaClass> classes) {
    Mappings mappings = new Mappings();
    List<Endpoint> out = new ArrayList<>();
    for (JavaClass jc : classes) {
      Class<?> c = jc.reflect();
      // Spring 只把具体的控制器类注册成接口；抽象类、接口上的映射由实现它的控制器带出来
      if (c.isInterface() || Modifier.isAbstract(c.getModifiers()) || !AnnotatedElementUtils.hasAnnotation(c, Controller.class)) continue;
      for (var e : mappings.of(c).entrySet()) {
        RequestMappingInfo info = e.getValue();
        Set<RequestMethod> ms = info.getMethodsCondition().getMethods();
        if (!ms.isEmpty() && !ms.contains(RequestMethod.GET)) continue;
        for (String p : info.getPatternValues()) out.add(new Endpoint(p, e.getKey(), c));
      }
    }
    out.sort(java.util.Comparator.comparing(Endpoint::path));
    return out;
  }

  /** 不是查询参数的注解 */
  static final List<Class<? extends java.lang.annotation.Annotation>> NOT_QUERY = List.of(PathVariable.class, RequestBody.class, RequestHeader.class,
      CookieValue.class, RequestAttribute.class, SessionAttribute.class);

  /** 一个接口的查询参数名 */
  static Set<String> params(Method m) {
    Set<String> out = new HashSet<>();
    for (Parameter p : m.getParameters()) {
      if (NOT_QUERY.stream().anyMatch(p::isAnnotationPresent)) continue;
      Class<?> t = p.getType();
      if (ServletRequest.class.isAssignableFrom(t) || ServletResponse.class.isAssignableFrom(t) || HttpSession.class.isAssignableFrom(t)) continue;
      RequestParam rp = p.getAnnotation(RequestParam.class);
      String named = rp == null ? "" : !rp.name().isEmpty() ? rp.name() : rp.value();
      if (!named.isEmpty()) out.add(named);
      else if (rp == null && !BeanUtils.isSimpleProperty(t) && !java.util.Map.class.isAssignableFrom(t)) out.addAll(fields(t));
      else out.add(p.isNamePresent() ? p.getName() : "?" + p.getName());
    }
    return out;
  }

  /** 记录 / 对象从查询串绑定的字段（记录的组件、可写属性） */
  static Set<String> fields(Class<?> t) {
    Set<String> out = new HashSet<>();
    if (t.isRecord()) {
      for (var rc : t.getRecordComponents()) out.add(rc.getName());
    } else {
      for (var pd : BeanUtils.getPropertyDescriptors(t)) if (pd.getWriteMethod() != null) out.add(pd.getName());
    }
    if (out.isEmpty()) out.add("?" + t.getSimpleName());
    return out;
  }

  /** 违反规则的地方；used 收集用到的登记 */
  static List<String> problems(Iterable<JavaClass> classes, Map<String, String> notList, Set<String> exempt, Set<String> used) {
    List<String> bad = new ArrayList<>();
    for (Endpoint e : endpoints(classes)) {
      if (!e.path().startsWith("/api/admin")) continue;
      Class<?> rt = e.m().getReturnType();
      String where = e.path() + "（" + e.handler().getSimpleName() + "#" + e.m().getName() + "）";
      boolean registered = notList.containsKey(e.path()) || exempt.contains(e.path());
      if (registered) used.add(e.path());
      if (rt == Paging.Page.class) {
        Set<String> ps = params(e.m());
        if (!ps.containsAll(List.of("size", "after"))) bad.add(where + "：返回 Page 但没有 size、after 两个参数（游标翻页）");
        for (String no : List.of("page", "offset", "asOf")) if (ps.contains(no)) bad.add(where + "：返回 Page 还收 " + no + "（只许游标翻页，不许页码 / OFFSET / 快照号）");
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
  @DisplayName("M4：crm-app 后台的 GET 接口——列表都返回 Paging.Page 且带 size、after（不许 page、offset、asOf）；不是列表的都登记了理由；没分页的老列表只减不增")
  void 后台列表接口都分页() {
    var classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("app.crm");
    Set<String> used = new HashSet<>();
    assertThat(problems(classes, NOT_LIST, EXEMPT, used)).isEmpty();
    assertThat(endpoints(classes)).as("扫到了现有的后台接口（包名没写错）").extracting(Endpoint::path).contains("/api/admin/notices", "/api/admin/audit");
  }

  @Test
  @DisplayName("M4 反例：直接返回 List、返回 Map 没登记、Page 只有页码、只少 after、还收页码、带路径变量返回数组、Stream、路径写在类上、@RequestMapping(GET)、不写方法的 @RequestMapping、@Controller + @ResponseBody、@ModelAttribute 对象里带页码，都报；父类上的映射、类上 /api + 方法上相对路径、接口上的映射、组合注解（PR #26 联合审查 🟡2）也报；正例（含不写注解的查询对象）、POST 不报")
  void 反例() {
    var classes = new ClassFileImporter().importPackages("archfixture.paging");
    List<String> bad = problems(classes, Map.of(), Set.of(), new HashSet<>());
    for (String f : List.of("f1", "f2", "f3", "f4/{id}/history", "f5", "f6", "f7", "f8", "f9", "f10", "f11", "f12", "f13", "f14", "f15", "f16")) {
      assertThat(bad).as(f).anyMatch(s -> s.startsWith("/api/admin/" + f + "（"));
    }
    assertThat(bad).anyMatch(s -> s.startsWith("/api/admin/f8（") && s.contains("还收 page"));
    assertThat(bad).as("对象参数的字段也算").anyMatch(s -> s.startsWith("/api/admin/f12（") && s.contains("还收 page"));
    assertThat(bad).noneMatch(s -> s.contains("/api/admin/g1")).noneMatch(s -> s.contains("/api/ping2")).noneMatch(s -> s.contains("/api/admin/g2")).noneMatch(s -> s.contains("/api/admin/g3"));
    assertThat(bad).as("PR #26 联合审查 🟡2：类上 /api + 方法上 admin/x 按 Spring 合并，不拼成 /apiadmin/x").noneMatch(s -> s.startsWith("/apiadmin"));
    assertThat(bad).as("f3 两条：缺 size、after，又收 page；f13～f16 各一条").hasSize(17);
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
