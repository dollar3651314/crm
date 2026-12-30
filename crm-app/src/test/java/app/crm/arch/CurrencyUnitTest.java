package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查：金额单位全站只写 USDT（crm-regression-fix-a#1 第 4 项；"USD / USDT 混用"第 2 次：#240 入金站内信 / 邮件、
 * 这次测试经理回归的出金邮件、佣金、大额提醒 → C165 ③）。前端（TS / TSX 字面量、JSX 文字、i18n）由 scripts/check-usdt.mjs 管。
 * <ul>
 *   <li>编译后的生产代码（{@code target/classes}）常量池里的字符串常量：javac 已把字符串拼接折叠进常量（拼接配方也是字符串常量），
 *       不许出现单独的 "USD"（前一个字不是英文字母、后一个字不是英文字母 / 数字 / 下划线；EURUSD、XAUUSD 这类交易品种名和 USDT 不算）；</li>
 *   <li>通知模板种子：V70 以后的迁移不许写单独的 "USD"；V70 及以前已经种进库的（模板只许追加、迁移改不了，TemplateSeedTest M3）
 *       必须正好是 {@link #LEGACY_SEEDS} 这几个键——它们在《运维/上线检查清单》G1 登记了上线前在后台手改；名单只减不增。</li>
 * </ul>
 * 拦不了（靠审查）：从配置、数据库读出来的文字；把 "US" 和 "D" 分开拼（运行时 StringBuilder.append 两段）；注释里写的 USD（不给人看）。
 */
class CurrencyUnitTest {
  static final String WORD = "USD";
  /** 迁移版本号大于它的新迁移，种子里不许写单独的 USD */
  static final int LAST_LEGACY_VERSION = 70;
  /** V70 及以前种子里写了 USD 的模板键（上线清单 G1 逐个登记了后台改成 USDT） */
  static final Set<String> LEGACY_SEEDS = Set.of(
      "CUST_WITHDRAW_SUBMITTED", "CUST_WITHDRAW_REJECTED", "CUST_WITHDRAW_COMPLETED", "CUST_DEPOSIT_RECEIVED",
      "CUST_CWD_REJECTED", "CUST_COMMISSION_SETTLED");

  /** 文字里有没有单独的 USD（逐字比，不用正则） */
  static boolean hasBareUsd(String s) {
    for (int i = s.indexOf(WORD); i >= 0; i = s.indexOf(WORD, i + 1)) {
      boolean before = i > 0 && isAsciiLetter(s.charAt(i - 1));
      int j = i + WORD.length();
      boolean after = j < s.length() && (isAsciiLetter(s.charAt(j)) || Character.isDigit(s.charAt(j)) || s.charAt(j) == '_');
      if (!before && !after) return true;
    }
    return false;
  }

  static boolean isAsciiLetter(char c) {
    return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
  }

  /** 目录下全部类里写了单独 USD 的字符串常量："类名：常量" */
  static List<String> classProblems(Path root) throws IOException {
    List<String> bad = new ArrayList<>();
    try (Stream<Path> s = Files.walk(root)) {
      for (Path p : s.filter(x -> x.toString().endsWith(".class")).sorted().toList()) {
        String name = root.relativize(p).toString().replace('\\', '/').replace(".class", "").replace('/', '.');
        for (String c : OutboxSqlTest.pool(Files.readAllBytes(p)).strings()) {
          if (hasBareUsd(c)) bad.add(name + "：" + c);
        }
      }
    }
    return bad;
  }

  @Test
  @DisplayName("判断单独的 USD：USD、100.00USD、（USD）、USD/手 算；USDT、EURUSD、XAUUSD、USD1、USD_X 不算")
  void bareUsd() {
    for (String s : List.of("USD", "100.00 USD", "100.00USD", "（USD）", "USD / 手", "金额 USD", "Total USD {{v}}", "\u0001 USD"))
      assertThat(hasBareUsd(s)).as(s).isTrue();
    for (String s : List.of("USDT", "100.00 USDT", "EURUSD", "XAUUSD、GBPUSD", "USD1", "USD_X", "usd", ""))
      assertThat(hasBareUsd(s)).as(s).isFalse();
  }

  @Test
  @DisplayName("生产代码的字符串常量里没有单独的 USD（站内信、提醒、审批摘要、错误提示都写 USDT）")
  void productionClasses() throws IOException {
    assertThat(classProblems(AuditTableRefsTest.CLASSES)).isEmpty();
  }

  @Test
  @DisplayName("反例：测试类里故意写的 USD 能扫出来（证明扫描生效）")
  void scannerSeesUsd() throws IOException {
    assertThat(classProblems(AuditTableRefsTest.TEST_CLASSES.resolve("app/crm/arch")))
        .anyMatch(x -> x.startsWith("CurrencyUnitTest：") && x.contains("100.00USD"));
  }

  @Test
  @DisplayName("通知模板种子：V70 以后不许写 USD；V70 及以前写了 USD 的正好是上线清单 G1 登记的这几个键")
  void templateSeeds() throws Exception {
    Set<String> legacy = new TreeSet<>();
    List<String> bad = new ArrayList<>();
    for (TemplateSeedTest.Seed s : TemplateSeedTest.seeds(TemplateSeedTest.migrations(TemplateSeedTest.MIGRATIONS))) {
      if (!hasBareUsd(s.subject()) && !hasBareUsd(s.body())) continue;
      if (TemplateSeedTest.versionOf(s.file()) > LAST_LEGACY_VERSION) bad.add(s.file() + " " + s.key() + "/" + s.lang());
      else legacy.add(s.key());
    }
    assertThat(bad).as("新迁移的模板写 USDT").isEmpty();
    assertThat(legacy).as("V70 及以前写了 USD 的种子 = 上线清单 G1 的名单（改了名单要同步改清单）").isEqualTo(LEGACY_SEEDS);
  }
}
