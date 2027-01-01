package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.funds.withdraw.WithdrawalPayoutService;
import java.lang.reflect.Method;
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
 * （{@code WithdrawalPayoutService.RefundBlockCode} 枚举，409 {@code WITHDRAW_REFUND_BLOCKED} 的 {@code extra.reason}）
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

  static Set<String> backendCodes() {
    Set<String> codes = new TreeSet<>();
    for (WithdrawalPayoutService.RefundBlockCode c : WithdrawalPayoutService.RefundBlockCode.values()) codes.add(c.name());
    return codes;
  }

  /**
   * #340 审查 crm-review#65 🟡1：原因码只能是枚举，不能是字符串（拼个字符串传进去，上面按枚举收码的检查就看不见）。
   * 核 owner 和它的内部类：叫 code 的记录字段、叫 refundBlocked / no 的方法的第一个参数，类型都得是 {@code RefundBlockCode}；返回违规的地方
   */
  static List<String> stringCodeProblems(Class<?> owner, Class<?> codeType) {
    List<String> out = new ArrayList<>();
    List<Class<?>> all = new ArrayList<>(List.of(owner));
    all.addAll(List.of(owner.getDeclaredClasses()));
    int seen = 0;
    for (Class<?> c : all) {
      if (c.isRecord()) {
        for (var rc : c.getRecordComponents()) {
          if (!rc.getName().equals("code")) continue;
          seen++;
          if (rc.getType() != codeType) out.add(c.getSimpleName() + ".code 是 " + rc.getType().getSimpleName());
        }
      }
      for (Method m : c.getDeclaredMethods()) {
        if (!m.getName().equals("refundBlocked") && !(c.isRecord() && m.getName().equals("no"))) continue;
        seen++;
        Class<?>[] ps = m.getParameterTypes();
        if (ps.length == 0 || ps[0] != codeType) out.add(c.getSimpleName() + "." + m.getName() + " 第一个参数是 " + (ps.length == 0 ? "（没有）" : ps[0].getSimpleName()));
      }
    }
    if (seen == 0) out.add(owner.getSimpleName() + " 里一处原因码都没认出来（检查失效）");
    return out;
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
  @DisplayName("#340 审查 crm-review#65 🟡1：refundBlocked、RefundInfo、RefundBlock 的原因码只收枚举 RefundBlockCode，不收字符串")
  void codesAreEnumOnly() {
    assertThat(stringCodeProblems(WithdrawalPayoutService.class, WithdrawalPayoutService.RefundBlockCode.class)).isEmpty();
  }

  enum FakeCode { A }

  /** 必拦自测用：回到字符串原因码的样子 */
  static final class StringCodes {
    record Info(boolean ok, String code) {
      static Info no(String code, String reason) { return new Info(false, code); }
    }
    static RuntimeException refundBlocked(String code, String reason, Long diff) { return new RuntimeException(code); }
  }

  /** 必拦自测用：都是枚举 */
  static final class EnumCodes {
    record Info(boolean ok, FakeCode code) {
      static Info no(FakeCode code, String reason) { return new Info(false, code); }
    }
    static RuntimeException refundBlocked(FakeCode code, String reason, Long diff) { return new RuntimeException(code.name()); }
  }

  @Test
  @DisplayName("必拦自测：原因码字段、refundBlocked、no 的第一个参数是字符串 → 报；都是枚举 → 不报；一处都认不出 → 报检查失效")
  void stringCodeSelfTest() {
    assertThat(stringCodeProblems(StringCodes.class, FakeCode.class))
        .containsExactlyInAnyOrder("Info.code 是 String", "Info.no 第一个参数是 String", "StringCodes.refundBlocked 第一个参数是 String");
    assertThat(stringCodeProblems(EnumCodes.class, FakeCode.class)).isEmpty();
    assertThat(stringCodeProblems(FakeCode.class, FakeCode.class)).containsExactly("FakeCode 里一处原因码都没认出来（检查失效）");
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
