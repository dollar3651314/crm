package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 机器检查（crm-accept-fix#1，整体验收 🟡1：门户划转收了 "1e0"、全角 "１"，后台调账收了 JSON 数字 1e1）：人填的金额只许经 {@code common.money.Amounts} 的严格解析。
 * <ol>
 *   <li>控制器 {@code @RequestBody} 的请求体（连同里面嵌的 record、List 里的 record）里每个 BigDecimal 字段都标了
 *       {@code @JsonDeserialize(using = Amounts.Strict.class)}——不标的话 Jackson 照收 1e1、"1e1"，变成 10。</li>
 *   <li>控制器里不自己 {@code new BigDecimal(String)}（字符串金额走 {@code Amounts.parse}；BigDecimal 的字符串构造认科学计数、全角数字）。</li>
 * </ol>
 * 不是人填的金额、或有自己更严的写法校验的，按完整签名逐个登记在 {@link #EXEMPT}；登记了没再命中的报"没匹配到"，删掉那一行。
 * <p>看不到：控制器把字符串交给 service、service 里再 new BigDecimal 的（这类入口逐个列在项目地图「金额写法」，各有用例）；@RequestParam 的 BigDecimal（现在没有）。
 */
class AmountEntryStrictTest {
  static final String STRICT = "app.crm.common.money.Amounts$Strict";

  /** 例外（字段写成 类名#字段，构造调用写成 调用方完整签名）→ 为什么 */
  static final Map<String, String> EXEMPT = exempt();

  private static Map<String, String> exempt() {
    Map<String, String> m = new TreeMap<>();
    String sim = "模拟控制台（只在测试环境、不动真钱）：先用只认半角数字的正则（AMOUNT / LOTS / PROFIT，最多 6 位小数）核过写法再 new BigDecimal";
    m.put("app.crm.admin.auth.SimConsoleController.deposit(java.util.Map, jakarta.servlet.http.HttpServletRequest)", sim);
    m.put("app.crm.admin.auth.SimConsoleController.replay(java.util.Map, jakarta.servlet.http.HttpServletRequest)", sim);
    m.put("app.crm.admin.auth.SimConsoleController.trade(java.util.Map, jakarta.servlet.http.HttpServletRequest)", sim + "；手数、盈亏不是资金金额");
    m.put("app.crm.admin.auth.SimConsoleController.dealLots(java.util.Map, jakarta.servlet.http.HttpServletRequest)", sim + "；手数不是资金金额");
    return m;
  }

  static List<String> problems(Iterable<JavaClass> classes, Map<String, String> exempt) {
    Set<String> found = new java.util.LinkedHashSet<>();
    Set<String> hit = new HashSet<>();
    for (JavaClass c : classes) {
      if (!c.isAnnotatedWith(RestController.class)) continue;
      Class<?> k = c.reflect();
      for (Method m : k.getDeclaredMethods()) {
        for (int i = 0; i < m.getParameterCount(); i++) {
          if (m.getParameters()[i].isAnnotationPresent(RequestBody.class)) walk(m.getGenericParameterTypes()[i], new HashSet<>(), found, hit, exempt);
        }
      }
      for (var call : c.getConstructorCallsFromSelf()) {
        if (!call.getTargetOwner().isEquivalentTo(BigDecimal.class)) continue;
        List<JavaClass> ps = call.getTarget().getRawParameterTypes();
        if (ps.size() != 1 || !ps.get(0).isEquivalentTo(String.class)) continue;
        String origin = call.getOrigin().getFullName();
        if (exempt.containsKey(origin)) {
          hit.add(origin);
          continue;
        }
        found.add(origin + " 在控制器里 new BigDecimal(String)：人填的金额改用 Amounts.parse（只认半角数字和小数点，拒科学计数、全角数字）");
      }
    }
    List<String> out = new ArrayList<>(found);
    for (String e : exempt.keySet()) if (!hit.contains(e)) out.add("登记的 " + e + " 没匹配到（代码改了就把这一行删掉）");
    out.sort(null);
    return out;
  }

  private static void walk(Type t, Set<Class<?>> seen, Set<String> out, Set<String> hit, Map<String, String> exempt) {
    if (t instanceof ParameterizedType p) {
      for (Type a : p.getActualTypeArguments()) walk(a, seen, out, hit, exempt);
      return;
    }
    if (!(t instanceof Class<?> k) || !k.isRecord() || !seen.add(k)) return;
    for (RecordComponent rc : k.getRecordComponents()) {
      if (rc.getType() == BigDecimal.class) {
        String key = k.getName() + "#" + rc.getName();
        JsonDeserialize d = rc.getAccessor().getAnnotation(JsonDeserialize.class);
        if (d == null) d = field(k, rc.getName());
        boolean strict = d != null && d.using().getName().equals(STRICT);
        if (strict) continue;
        if (exempt.containsKey(key)) {
          hit.add(key);
          continue;
        }
        out.add(key + " 是请求体里的 BigDecimal，没标 @JsonDeserialize(using = Amounts.Strict.class)：JSON 数字 1e1、字符串 \"1e1\" 会被当成 10 收下");
      } else {
        walk(rc.getGenericType(), seen, out, hit, exempt);
      }
    }
  }

  private static JsonDeserialize field(Class<?> k, String name) {
    try {
      return k.getDeclaredField(name).getAnnotation(JsonDeserialize.class);
    } catch (NoSuchFieldException e) {
      return null;
    }
  }

  @Test
  @DisplayName("生产代码：控制器请求体里的 BigDecimal 都走严格解析、控制器里不自己 new BigDecimal(String)，例外逐个登记")
  void 生产代码() {
    var prod = new ClassFileImporter().importPackages("app.crm").stream()
        .filter(c -> c.getSource().map(s -> s.getUri().toString().contains("/target/classes/")).orElse(false)).toList();
    assertThat(problems(prod, EXEMPT)).isEmpty();
  }

  @Test
  @DisplayName("反例：请求体顶层、List 里嵌的 record 没标的 BigDecimal 各报一条，标了的不报；控制器里 new BigDecimal(String) 报，走 Amounts.parse 的不报；登记了没匹配到的也报")
  void 反例() {
    var fx = new ClassFileImporter().importPackages("archfixture.amountentry");
    List<String> p = problems(fx, Map.of());
    assertThat(p).hasSize(3);
    assertThat(p).anySatisfy(x -> assertThat(x).startsWith("archfixture.amountentry.AmountEntryFixtures$Body#amount "));
    assertThat(p).anySatisfy(x -> assertThat(x).startsWith("archfixture.amountentry.AmountEntryFixtures$Inner#bad "));
    assertThat(p).anySatisfy(x -> assertThat(x).startsWith("archfixture.amountentry.AmountEntryFixtures$BadController.parse(").contains("new BigDecimal(String)"));
    List<String> stale = problems(fx, Map.of("archfixture.amountentry.Nope#x", "试试"));
    assertThat(stale).anySatisfy(x -> assertThat(x).contains("没匹配到"));
  }
}
