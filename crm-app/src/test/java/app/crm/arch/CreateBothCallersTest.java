package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（crm-wallet-odku-deadlock#1，#197 审查跟进）：建钱包 {@code createBoth}（两句 ODKU）只许两处调——
 * {@code WalletRepo.ensureBoth}（事务外确保在，事务里调抛错）和注册 {@code PortalAuthService}（新客户钱包还不在，ODKU 不撞键）。
 * 别处在事务里 ODKU 撞上已有钱包，会在钱包主键 supremum 上留锁，两个事务同时入账互等 → 1213。读编译后的类（ArchUnit，{@link CallSites}：调用、方法引用都算），
 * 接口 {@code Wallets} 和实现 {@code WalletRepo} 上的调用都查；白名单按方法签名（#196 复审 🟡B，不放整个类）。
 * 另查生产源码里手写往 wallet 表插行的 SQL（INSERT / REPLACE，含修饰词、省略 INTO、反引号、库名、字符串相加）只许 {@code WalletRepo} 一个文件
 * （用 Java 解析器取字符串，复用 {@link TableOwnershipTest#writes}，不用正则）。看不到的：表名放变量里、StringBuilder 拼（靠审查）。
 */
class CreateBothCallersTest {
  static final Set<String> OWNERS = Set.of("app.crm.funds.api.Wallets", "app.crm.funds.internal.WalletRepo");
  /** 调用方的完整签名（方法级，不放整个类；#196 复审 🟡B） */
  static final Set<String> ALLOWED = Set.of("app.crm.funds.internal.WalletRepo.ensureBoth(long)", 
      "app.crm.identity.internal.PortalAuthService.register(app.crm.identity.api.PortalAuth$Registration, java.lang.String)");

  static Set<String> callers(Iterable<JavaClass> classes) {
    TreeSet<String> out = new TreeSet<>();
    for (JavaClass c : classes) {
      for (CallSites.Site s : CallSites.uses(c, t -> OWNERS.contains(t.getName()), "createBoth"::equals)) {
        String where = s.origin().getFullName();
        if (!ALLOWED.contains(where)) out.add(where + "（" + s.form() + " " + s.owner() + ".createBoth）");
      }
    }
    return out;
  }

  @Test
  @DisplayName("createBoth 只许 WalletRepo.ensureBoth 和注册调用；别的地方用 ensureBoth（事务外）")
  void 只许两处() {
    var prod = new ClassFileImporter().importPackages("app.crm").stream()
        .filter(c -> c.getSource().map(s -> s.getUri().toString().contains("/target/classes/")).orElse(false)).toList();
    assertThat(prod).as("读到了生产类").hasSizeGreaterThan(100);
    assertThat(callers(prod)).as("createBoth 的调用方只能是 ensureBoth 和注册（事务里 ODKU 撞已有钱包会死锁，见项目索引第 7 节 #197）").isEmpty();
  }

  static final String WALLET_REPO = "funds/internal/WalletRepo.java";
  static final Set<String> INSERT_MODIFIERS = Set.of("LOW_PRIORITY", "DELAYED", "HIGH_PRIORITY", "IGNORE");

  /**
   * 一段 SQL 文字里往哪些表插行（不用正则，ParserFirstTest）：按空白切词（{@link TableOwnershipTest#words}），关键字不分大小写，
   * {@code INSERT / REPLACE} 后面可带修饰词、可省略 INTO；表名去反引号、截到括号 / 逗号（{@link TableOwnershipTest#tableWord}），带库名的取点后面那段
   */
  static List<String> insertTables(String sql) {
    List<String> w = TableOwnershipTest.words(sql);
    List<String> out = new java.util.ArrayList<>();
    for (int i = 0; i < w.size(); i++) {
      String k = w.get(i).toUpperCase(java.util.Locale.ROOT);
      if (!k.equals("INSERT") && !k.equals("REPLACE")) continue;
      int j = i + 1;
      while (j < w.size() && INSERT_MODIFIERS.contains(w.get(j).toUpperCase(java.util.Locale.ROOT))) j++;
      if (j < w.size() && w.get(j).toUpperCase(java.util.Locale.ROOT).equals("INTO")) j++;
      if (j >= w.size()) continue;
      String t = TableOwnershipTest.tableWord(w.get(j));
      out.add(t.substring(t.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT));
    }
    return out;
  }

  /** 生产源码里往 wallet 插行的地方（WalletRepo 以外），"文件:行" */
  static Set<String> walletInserts(Map<String, String> sources) {
    TreeSet<String> out = new TreeSet<>();
    for (var w : TableOwnershipTest.writes(sources, Set.of("wallet"), CreateBothCallersTest::insertTables)) {
      if (!w.where().startsWith(WALLET_REPO + ":")) out.add(w.where());
    }
    return out;
  }

  @Test
  @DisplayName("生产源码里手写往 wallet 表插行的 SQL 只许 WalletRepo 一处")
  void 手写插钱包只许WalletRepo() throws Exception {
    Map<String, String> src = TableOwnershipTest.mainSources();
    assertThat(src).as("找得到 WalletRepo（工作目录是 crm-app）").containsKey(WALLET_REPO);
    assertThat(TableOwnershipTest.writes(Map.of(WALLET_REPO, src.get(WALLET_REPO)), Set.of("wallet"), CreateBothCallersTest::insertTables))
        .as("WalletRepo 里本身认得出插钱包的 SQL（检查没写坏）").isNotEmpty();
    assertThat(walletInserts(src)).as("手写 INSERT / REPLACE wallet 只许在 WalletRepo（别处要建钱包调 Wallets.ensureBoth）").isEmpty();
  }

  @Test
  @DisplayName("反例：各种写法的插钱包 SQL 都认得（含字符串相加、换行）；wallet_ledger、只读、UPDATE 不算")
  void 插钱包认法() {
    for (String hit : List.of("INSERT INTO wallet (customer_id) VALUES (?)", "insert ignore into `wallet` (a) values (1)", "INSERT wallet (a) VALUES (1)",
        "REPLACE INTO crm.wallet (a) VALUES (1)", "INSERT LOW_PRIORITY INTO `crm`.`wallet`(a) VALUES (1)", "INSERT INTO\n  wallet(a) VALUES (1)")) {
      assertThat(insertTables(hit)).as(hit).contains("wallet");
    }
    for (String miss : List.of("INSERT INTO wallet_ledger (a) VALUES (1)", "INSERT INTO wallets_x (a) VALUES (1)", "SELECT * FROM wallet", "UPDATE wallet SET a = 1")) {
      assertThat(insertTables(miss)).as(miss).doesNotContain("wallet");
    }
    String fx = "class X { void a(String t) { q(\"INSERT INTO \" + \"wallet (a) VALUES (\" + t + \")\"); } void q(String s) {} }";
    assertThat(walletInserts(Map.of("other/X.java", fx))).as("字符串相加拼出来的也认得").containsExactly("other/X.java:1");
  }

  @Test
  @DisplayName("反例：别处直接调 createBoth（调用、方法引用）会被报出来；ensureBoth 和注册不报")
  void 反例() {
    var fx = new ClassFileImporter().importClasses(Bad.class);
    assertThat(callers(fx)).hasSize(2).allMatch(s -> s.contains("CreateBothCallersTest$Bad"));
  }

  static class Bad {
    app.crm.funds.api.Wallets w;

    void direct() {
      w.createBoth(1L);
    }

    void ref() {
      java.util.function.LongConsumer c = w::createBoth;
      c.accept(1L);
    }
  }
}
