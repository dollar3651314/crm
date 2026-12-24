package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（crm-wallet-odku-deadlock#1，#197 审查跟进）：建钱包 {@code createBoth}（两句 ODKU）只许两处调——
 * {@code WalletRepo.ensureBoth}（事务外确保在，事务里调抛错）和注册 {@code PortalAuthService}（新客户钱包还不在，ODKU 不撞键）。
 * 别处在事务里 ODKU 撞上已有钱包，会在钱包主键 supremum 上留锁，两个事务同时入账互等 → 1213。读编译后的类（ArchUnit，{@link CallSites}：调用、方法引用都算），
 * 接口 {@code Wallets} 和实现 {@code WalletRepo} 上的调用都查；白名单按方法签名（#196 复审 🟡B，不放整个类）。
 * 另查生产源码里手写往 wallet 表插行的 SQL（INSERT / REPLACE，含 IGNORE、省略 INTO、反引号、库名）只许 {@code WalletRepo} 一个文件（绕过 createBoth 自己写 ODKU 的看这里）。
 * 看不到的：SQL 拼成多段字符串、表名放变量里（靠审查）。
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

  /** 往 wallet 表插行的 SQL：INSERT / REPLACE，可带修饰词、可省略 INTO，表名可带反引号、库名；wallet 后面不能再接字母数字下划线（排除 wallet_ledger 等） */
  static final java.util.regex.Pattern WALLET_INSERT = java.util.regex.Pattern.compile(
      "\\b(?:INSERT|REPLACE)(?:\\s+(?:LOW_PRIORITY|DELAYED|HIGH_PRIORITY|IGNORE))*(?:\\s+INTO)?\\s+(?:`?\\w+`?\\.)?`?wallet`?(?![\\w])",
      java.util.regex.Pattern.CASE_INSENSITIVE);

  static final String WALLET_REPO = "app/crm/funds/internal/WalletRepo.java";

  static Set<String> walletInserts(java.nio.file.Path root) throws java.io.IOException {
    TreeSet<String> out = new TreeSet<>();
    try (var files = java.nio.file.Files.walk(root)) {
      for (var f : (Iterable<java.nio.file.Path>) files.filter(x -> x.toString().endsWith(".java"))::iterator) {
        String rel = root.relativize(f).toString().replace('\\', '/');
        if (rel.equals(WALLET_REPO)) continue;
        List<String> lines = java.nio.file.Files.readAllLines(f);
        for (int i = 0; i < lines.size(); i++) if (WALLET_INSERT.matcher(lines.get(i)).find()) out.add(rel + ":" + (i + 1));
      }
    }
    return out;
  }

  @Test
  @DisplayName("生产源码里手写往 wallet 表插行的 SQL 只许 WalletRepo 一处")
  void 手写插钱包只许WalletRepo() throws Exception {
    java.nio.file.Path main = java.nio.file.Path.of("src/main/java");
    assertThat(main.resolve(WALLET_REPO)).as("找得到 WalletRepo（工作目录是 crm-app）").exists();
    assertThat(WALLET_INSERT.matcher(java.nio.file.Files.readString(main.resolve(WALLET_REPO))).find()).as("WalletRepo 里本身有插钱包的 SQL（正则没写坏）").isTrue();
    assertThat(walletInserts(main)).as("手写 INSERT / REPLACE wallet 只许在 WalletRepo（别处要建钱包调 Wallets.ensureBoth）").isEmpty();
  }

  @Test
  @DisplayName("反例：各种写法的插钱包 SQL 都认得；wallet_ledger 等别的表不算")
  void 插钱包正则() {
    for (String hit : List.of("INSERT INTO wallet (customer_id) VALUES (?)", "insert ignore into `wallet` (a) values (1)", "INSERT wallet (a) VALUES (1)",
        "REPLACE INTO crm.wallet (a) VALUES (1)", "INSERT LOW_PRIORITY INTO `crm`.`wallet`(a) VALUES (1)", "\"INSERT INTO wallet\"")) {
      assertThat(WALLET_INSERT.matcher(hit).find()).as(hit).isTrue();
    }
    for (String miss : List.of("INSERT INTO wallet_ledger (a) VALUES (1)", "INSERT INTO wallets_x (a) VALUES (1)", "SELECT * FROM wallet", "UPDATE wallet SET a = 1")) {
      assertThat(WALLET_INSERT.matcher(miss).find()).as(miss).isFalse();
    }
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
