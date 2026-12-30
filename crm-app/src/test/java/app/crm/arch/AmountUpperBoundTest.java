package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（crm-regression-fix-a#1 X09；"输入超过库列能存的 → 撞库 500"第 4 次：原因长度 PR #12、分页参数 PR #18、KYC 证件号 PR-③ 🟡6、
 * 这次调账 / 划转金额 20 位数字，C165 ③）：一个方法里按"金额规则"查了 BigDecimal（同时调了 {@code signum()} 和 {@code scale()}），
 * 就必须也调 {@code common.money.Amounts}（单笔上限 9999999999.99，资金金额列 DECIMAL(18,2)）。
 * <p>不是资金金额、或有自己更小上限的，逐个按调用方完整签名登记在 {@link #EXEMPT} 并写明为什么；登记的方法代码改了没再命中，这里报"没匹配到"，把那一行删掉。
 * <p>看得到：方法本体里的调用（按字节码，lambda / 内部类按各自的签名算）。看不到：把 signum、scale 拆到两个方法里查的；金额先转成 double 再比的。
 */
class AmountUpperBoundTest {
  static final String BIG_DECIMAL = "java.math.BigDecimal";
  static final String AMOUNTS = "app.crm.common.money.Amounts";

  /** 不用 Amounts 也可以的方法（调用方完整签名）→ 为什么 */
  static final Map<String, String> EXEMPT = exempt();

  private static Map<String, String> exempt() {
    Map<String, String> m = new TreeMap<>();
    m.put("app.crm.common.param.SystemParams.moneyOrNull(java.lang.String, boolean)",
        "系统参数的金额：和 AMOUNT_MAX 比（读字段，不是方法调用，这里看不到；AMOUNT_MAX 就是 Amounts.MAX，AmountsTest 核对）");
    m.put("app.crm.mtsync.api.MtGatewayClient.tradeBalance(long, java.math.BigDecimal, java.lang.String, boolean)",
        "发给 MT5 网关的带符号金额，来自已经建好的资金单（入口查过上限）；这里只查不是 0、两位小数");
    m.put("app.crm.rebate.internal.Cells.money(java.math.BigDecimal, java.lang.String)",
        "返佣方案每手金额 / 额度：有自己更小的上限 Cells.MAX（100000.00）");
    return m;
  }

  static List<String> problems(Iterable<JavaClass> classes, Map<String, String> exempt) {
    Map<String, Set<String>> calls = new HashMap<>();
    Map<String, String> where = new HashMap<>();
    for (JavaClass c : classes) {
      if (c.getName().equals(AMOUNTS)) continue;
      for (CallSites.Access a : CallSites.accesses(c)) {
        String origin = a.origin().getFullName();
        where.putIfAbsent(origin, CallSites.top(c));
        Set<String> s = calls.computeIfAbsent(origin, k -> new HashSet<>());
        if (a.owner().getName().equals(BIG_DECIMAL) && (a.name().equals("signum") || a.name().equals("scale"))) s.add(a.name());
        if (a.owner().getName().equals(AMOUNTS)) s.add("Amounts");
      }
    }
    List<String> out = new ArrayList<>();
    Set<String> hit = new HashSet<>();
    new TreeMap<>(calls).forEach((origin, s) -> {
      if (!s.contains("signum") || !s.contains("scale") || s.contains("Amounts")) return;
      if (exempt.containsKey(origin)) {
        hit.add(origin);
        return;
      }
      out.add(where.get(origin) + "：" + origin + " 按金额规则查了 BigDecimal（signum + scale），没查上限——调 Amounts.requirePositive / requireNotTooLarge"
          + "（单笔最多 9999999999.99，超了会撞库 500）");
    });
    for (String e : exempt.keySet()) if (!hit.contains(e)) out.add("登记的方法 " + e + " 没匹配到（代码改了就把这一行删掉）");
    return out;
  }

  @Test
  @DisplayName("生产代码：按金额规则查 BigDecimal 的方法都查了单笔上限（Amounts），例外逐个登记")
  void 生产代码() {
    var prod = new ClassFileImporter().importPackages("app.crm").stream()
        .filter(c -> c.getSource().map(s -> s.getUri().toString().contains("/target/classes/")).orElse(false)).toList();
    assertThat(problems(prod, EXEMPT)).isEmpty();
  }

  @Test
  @DisplayName("反例：只查 >0 和两位小数的红；查了 Amounts 的、只查 signum 的不报；登记了却没匹配到的也红")
  void 反例() {
    var fx = new ClassFileImporter().importPackages("archfixture.amountbound");
    List<String> p = problems(fx, Map.of());
    assertThat(p).hasSize(1);
    assertThat(p.get(0)).startsWith("archfixture.amountbound.NoUpperBound：archfixture.amountbound.NoUpperBound.check(java.math.BigDecimal)");
    List<String> stale = problems(fx, Map.of("archfixture.amountbound.WithAmounts.x()", "试试"));
    assertThat(stale).anySatisfy(x -> assertThat(x).contains("没匹配到"));
  }
}
