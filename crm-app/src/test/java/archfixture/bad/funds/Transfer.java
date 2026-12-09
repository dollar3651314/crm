package archfixture.bad.funds;

import archfixture.bad.customer.internal.CustomerRepo;

/** 反例：funds 直接调 customer 的内部类。 */
public class Transfer {
  public String run() {
    return new CustomerRepo().name();
  }
}
