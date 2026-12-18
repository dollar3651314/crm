package archfixture.emailclaim;

import app.crm.common.email.EmailOwners;
import app.crm.customer.api.Customers;

/** EmailClaimRuleTest 的反例和正例（不运行，只给 ArchUnit 读字节码） */
public class Entries {
  Customers customers;
  EmailOwners owners;

  /** 反例：建客户前没拿邮箱锁 */
  long noClaim(Customers.NewCustomer c) {
    return customers.create(c);
  }

  /** 反例：拿锁在建客户之后 */
  long claimAfter(Customers.NewCustomer c) {
    long id = customers.create(c);
    owners.claim(c.emailLc());
    return id;
  }

  /** 正例 */
  long ok(Customers.NewCustomer c) {
    owners.claim(c.emailLc());
    return customers.create(c);
  }

  /** 正例：在 lambda 里（和 PortalAuthService.register 一样） */
  java.util.function.Supplier<Long> okLambda(Customers.NewCustomer c) {
    return () -> {
      owners.claim(c.emailLc());
      return customers.create(c);
    };
  }
}
