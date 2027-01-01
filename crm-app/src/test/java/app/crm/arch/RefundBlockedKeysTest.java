package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.funds.withdraw.WithdrawalPayoutService;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 机器检查（crm-batch-b#1，#327 审查 crm-review#57 🟡3；"英文键漏了"第 3 次，C165 ③）：出金"不能退回"的原因码
 * （{@code WithdrawalPayoutService} 里 {@code RB_} 开头的常量，409 {@code WITHDRAW_REFUND_BLOCKED} 的 {@code extra.reason}）
 * 和后台 {@code err.WITHDRAW_REFUND_BLOCKED_<码>}（退回被拒的报错）、{@code funds.refundBlocked.<码>}（详情页置灰原因）的中英文键一一对应：后端加了码前端没键，英文界面就退回通用句子、中文界面显示后端原话；
 * 前端多出来的键说明码改名或删了没同步。
 */
class RefundBlockedKeysTest {
  static final String PREFIX = "WITHDRAW_REFUND_BLOCKED_";

  /** 后端的原因码 + 某个语言 err 下的键 → 对不上的地方（空 = 一一对应） */
  static List<String> problems(Set<String> codes, Set<String> errKeys, String lang) {
    Set<String> keys = new TreeSet<>();
    for (String k : errKeys) if (k.startsWith(PREFIX)) keys.add(k.substring(PREFIX.length()));
    List<String> out = new ArrayList<>();
    for (String c : new TreeSet<>(codes)) if (!keys.contains(c)) out.add(lang + " 缺 err." + PREFIX + c);
    for (String k : keys) if (!codes.contains(k)) out.add(lang + " 多了 err." + PREFIX + k + "（后端没有这个原因码）");
    return out;
  }

  static Set<String> backendCodes() throws IllegalAccessException {
    Set<String> codes = new TreeSet<>();
    for (Field f : WithdrawalPayoutService.class.getDeclaredFields()) {
      if (f.getName().startsWith("RB_") && Modifier.isStatic(f.getModifiers()) && f.getType() == String.class) {
        f.setAccessible(true);
        codes.add((String) f.get(null));
      }
    }
    return codes;
  }

  static Set<String> errKeys(String file) throws java.io.IOException {
    return keysUnder(file, "err", "");
  }

  /** 详情页置灰原因用的 funds.refundBlocked.<码>（{@code FundsPage.refundBlockedText}），前面补上 PREFIX 好和 err 用同一个比法 */
  static Set<String> detailKeys(String file) throws java.io.IOException {
    return keysUnder(file, "funds.refundBlocked", PREFIX);
  }

  private static Set<String> keysUnder(String file, String path, String prefix) throws java.io.IOException {
    JsonNode n = tools.jackson.databind.json.JsonMapper.builder().build().readTree(Files.readString(Path.of("../web/admin/src/i18n/" + file)));
    for (String p : path.split("\\.")) n = n.get(p);
    Set<String> keys = new TreeSet<>();
    n.propertyNames().forEach(k -> keys.add(prefix + k));
    return keys;
  }

  @Test
  @DisplayName("出金不能退回的原因码和后台中英文 err.WITHDRAW_REFUND_BLOCKED_<码> 一一对应")
  void codesMatchKeys() throws Exception {
    Set<String> codes = backendCodes();
    assertThat(codes).as("认出来的原因码（认不出就是这个检查失效了）").hasSizeGreaterThanOrEqualTo(9).contains("PAID_DIFF", "UNDER_24H");
    List<String> out = new ArrayList<>(problems(codes, errKeys("zh-CN.json"), "zh-CN"));
    out.addAll(problems(codes, errKeys("en.json"), "en"));
    out.addAll(problems(codes, detailKeys("zh-CN.json"), "zh-CN funds.refundBlocked"));
    out.addAll(problems(codes, detailKeys("en.json"), "en funds.refundBlocked"));
    assertThat(out).isEmpty();
  }

  @Test
  @DisplayName("必拦自测：英文少一个键、中文多一个键 → 报；一一对应 → 不报；别的 err 键不管")
  void selfTest() {
    Set<String> codes = Set.of("A", "B");
    assertThat(problems(codes, Set.of(PREFIX + "A", PREFIX + "B", "OTHER"), "en")).isEmpty();
    assertThat(problems(codes, Set.of(PREFIX + "A"), "en")).containsExactly("en 缺 err." + PREFIX + "B");
    assertThat(problems(codes, Set.of(PREFIX + "A", PREFIX + "B", PREFIX + "C"), "zh-CN"))
        .containsExactly("zh-CN 多了 err." + PREFIX + "C（后端没有这个原因码）");
  }
}
