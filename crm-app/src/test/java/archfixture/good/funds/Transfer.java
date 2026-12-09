package archfixture.good.funds;

import archfixture.good.customer.api.CustomerApi;

/** 正例：funds 只调 customer 的 api。 */
public class Transfer {
  public String run() {
    return new CustomerApi().name();
  }
}
