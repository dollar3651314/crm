package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（crm-wallet-odku-deadlock#1，#197 审查跟进）：建钱包 {@code createBoth}（两句 ODKU）只许两处调——
 * {@code WalletRepo.ensureBoth}（事务外确保在，事务里调抛错）和注册 {@code PortalAuthService}（新客户钱包还不在，ODKU 不撞键）。
 * 别处在事务里 ODKU 撞上已有钱包，会在钱包主键 supremum 上留锁，两个事务同时入账互等 → 1213。读编译后的类（ArchUnit，{@link CallSites}：调用、方法引用都算），
 * 接口 {@code Wallets} 和实现 {@code WalletRepo} 上的调用都查。
 */
class CreateBothCallersTest {
  static final Set<String> OWNERS = Set.of("app.crm.funds.api.Wallets", "app.crm.funds.internal.WalletRepo");
  static final Set<String> ALLOWED = Set.of("app.crm.funds.internal.WalletRepo.ensureBoth(long)", "app.crm.identity.internal.PortalAuthService");

  static Set<String> callers(Iterable<JavaClass> classes) {
    TreeSet<String> out = new TreeSet<>();
    for (JavaClass c : classes) {
      for (CallSites.Site s : CallSites.uses(c, t -> OWNERS.contains(t.getName()), "createBoth"::equals)) {
        String where = s.origin().getFullName();
        boolean ok = ALLOWED.contains(where) || ALLOWED.contains(CallSites.top(s.origin().getOwner()));
        if (!ok) out.add(where + "（" + s.form() + " " + s.owner() + ".createBoth）");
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
